from __future__ import annotations

import asyncio
import json
from typing import Any
from urllib.parse import urlparse

from playwright.async_api import async_playwright

from .config import (
    BROWSER_PROFILE_DIR,
    DEFAULT_USER_AGENT,
    MANUAL_COOKIES_FILE,
    ensure_data_dirs,
)


PRESET_LOGIN_SITES = [
    {"name": "Pixiv", "domain": "pixiv.net", "url": "https://accounts.pixiv.net/login"},
    {"name": "DMM / FANZA", "domain": "dmm.co.jp", "url": "https://accounts.dmm.co.jp/service/login/password"},
]


class SessionManager:
    """Manages Playwright persistent browser profile and manual cookie overrides."""

    def __init__(self) -> None:
        ensure_data_dirs()
        self._browser_lock = asyncio.Lock()
        self._login_active = False

    def load_manual_cookies(self) -> dict[str, str]:
        ensure_data_dirs()
        if MANUAL_COOKIES_FILE.exists():
            try:
                data = json.loads(MANUAL_COOKIES_FILE.read_text(encoding="utf-8"))
                if isinstance(data, dict):
                    return {str(k): str(v) for k, v in data.items()}
            except Exception:
                pass
        return {}

    def save_manual_cookie(self, domain: str, cookie_string: str) -> dict[str, str]:
        clean_domain = self._normalize_domain(domain)
        cookies = self.load_manual_cookies()
        if cookie_string.strip():
            cookies[clean_domain] = cookie_string.strip()
        else:
            cookies.pop(clean_domain, None)
        MANUAL_COOKIES_FILE.write_text(
            json.dumps(cookies, indent=2, ensure_ascii=False),
            encoding="utf-8",
        )
        return cookies

    def delete_manual_cookie(self, domain: str) -> dict[str, str]:
        clean_domain = self._normalize_domain(domain)
        cookies = self.load_manual_cookies()
        cookies.pop(clean_domain, None)
        MANUAL_COOKIES_FILE.write_text(
            json.dumps(cookies, indent=2, ensure_ascii=False),
            encoding="utf-8",
        )
        return cookies

    @staticmethod
    def _normalize_domain(domain_or_url: str) -> str:
        text = domain_or_url.strip().lower()
        if "://" in text:
            text = urlparse(text).hostname or text
        return text.lstrip(".")

    @staticmethod
    def parse_cookie_header(cookie_string: str, domain: str) -> list[dict[str, Any]]:
        result: list[dict[str, Any]] = []
        for part in cookie_string.split(";"):
            item = part.strip()
            if "=" not in item:
                continue
            name, value = item.split("=", 1)
            name = name.strip()
            value = value.strip()
            if not name:
                continue
            result.append(
                {
                    "name": name,
                    "value": value,
                    "domain": f".{domain}" if not domain.startswith(".") else domain,
                    "path": "/",
                }
            )
        return result

    async def apply_manual_cookies_to_context(self, context: Any) -> None:
        manual = self.load_manual_cookies()
        all_cookies: list[dict[str, Any]] = []
        for domain, cookie_str in manual.items():
            all_cookies.extend(self.parse_cookie_header(cookie_str, domain))
        if all_cookies:
            try:
                await context.add_cookies(all_cookies)
            except Exception:
                pass

    async def open_login_window(self, url: str) -> dict[str, Any]:
        """Launches a visible Chromium window backed by the persistent profile."""
        if self._login_active:
            return {"status": "already_open", "message": "登入視窗已開啟，請在瀏覽器完成登入後關閉視窗。"}

        async with self._browser_lock:
            self._login_active = True
            try:
                async with async_playwright() as p:
                    context = await p.chromium.launch_persistent_context(
                        user_data_dir=str(BROWSER_PROFILE_DIR),
                        headless=False,
                        viewport={"width": 1280, "height": 860},
                        user_agent=DEFAULT_USER_AGENT,
                    )
                    await self.apply_manual_cookies_to_context(context)
                    page = context.pages[0] if context.pages else await context.new_page()
                    await page.goto(url, wait_until="domcontentloaded", timeout=60000)

                    # Wait until user closes the browser window
                    close_event = asyncio.Event()
                    context.on("close", lambda: close_event.set())
                    while not close_event.is_set() and len(context.pages) > 0:
                        await asyncio.sleep(0.5)
                    try:
                        await context.close()
                    except Exception:
                        pass
                return {"status": "closed", "message": "登入視窗已關閉，登入狀態已持久化儲存。"}
            finally:
                self._login_active = False

    async def extract_cookies_for_url(self, target_url: str) -> str:
        """Returns Cookie header string merging Playwright profile + manual cookies."""
        parsed = urlparse(target_url)
        host = (parsed.hostname or "").lower()
        merged: dict[str, str] = {}

        # Read cookies from persistent browser profile (headless quick read)
        if not self._login_active:
            async with self._browser_lock:
                try:
                    async with async_playwright() as p:
                        context = await p.chromium.launch_persistent_context(
                            user_data_dir=str(BROWSER_PROFILE_DIR),
                            headless=True,
                            user_agent=DEFAULT_USER_AGENT,
                        )
                        try:
                            # For image CDNs like i.pximg.net, also pull pixiv.net cookies
                            lookup_urls = [target_url]
                            if "pximg.net" in host:
                                lookup_urls.append("https://www.pixiv.net/")
                            elif "dmm.co.jp" in host or "dmm.com" in host:
                                lookup_urls.append("https://www.dmm.co.jp/")
                            pw_cookies = await context.cookies(lookup_urls)
                            for c in pw_cookies:
                                merged[c["name"]] = c["value"]
                        finally:
                            await context.close()
                except Exception:
                    pass

        # Overlay manual cookies matching host
        for domain, cookie_str in self.load_manual_cookies().items():
            if host == domain or host.endswith(f".{domain}") or (
                "pximg.net" in host and "pixiv.net" in domain
            ):
                for part in cookie_str.split(";"):
                    if "=" in part:
                        k, v = part.strip().split("=", 1)
                        if k.strip():
                            merged[k.strip()] = v.strip()

        return "; ".join(f"{k}={v}" for k, v in merged.items())

    @staticmethod
    def build_download_headers(
        image_url: str,
        source_page_url: str = "",
        cookie_header: str = "",
        user_agent: str = DEFAULT_USER_AGENT,
    ) -> dict[str, str]:
        host = (urlparse(image_url).hostname or "").lower()
        headers = {
            "User-Agent": user_agent,
            "Accept": "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
        }
        if "pximg.net" in host or "pixiv.net" in host:
            headers["Referer"] = "https://www.pixiv.net/"
        elif "dmm.co.jp" in host or "dmm.com" in host:
            headers["Referer"] = source_page_url or "https://www.dmm.co.jp/"
        elif source_page_url:
            headers["Referer"] = source_page_url

        if cookie_header:
            headers["Cookie"] = cookie_header
        return headers


session_manager = SessionManager()
