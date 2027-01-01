from __future__ import annotations

import asyncio
import re
from typing import Any
from urllib.parse import urljoin, urlparse

from playwright.async_api import async_playwright

from ..config import BROWSER_PROFILE_DIR, DEFAULT_USER_AGENT
from ..session_manager import session_manager
from .pagination import NEXT_LINK_JS, resolve_next_url


EXTRACT_IMAGES_JS = """
() => {
    const parseSrcset = (srcset) => {
        if (!srcset) return null;
        let bestUrl = null;
        let bestScore = -1;
        for (const item of srcset.split(',')) {
            const parts = item.trim().split(/\\s+/);
            if (!parts[0]) continue;
            let score = 1;
            if (parts[1]) {
                const m = parts[1].match(/^(\\d+(?:\\.\\d+)?)(w|x)$/i);
                if (m) score = parseFloat(m[1]) * (m[2].toLowerCase() === 'w' ? 1 : 1000);
            }
            if (score > bestScore) {
                bestScore = score;
                bestUrl = parts[0];
            }
        }
        return bestUrl;
    };

    const results = [];
    const seen = new Set();
    const imgs = Array.from(document.querySelectorAll('img'));

    for (const img of imgs) {
        const candidates = [
            img.getAttribute('data-original'),
            img.getAttribute('data-src'),
            img.getAttribute('data-lazy-src'),
            img.getAttribute('data-actualsrc'),
            parseSrcset(img.getAttribute('data-srcset')),
            parseSrcset(img.getAttribute('srcset')),
            img.currentSrc,
            img.getAttribute('src')
        ];
        let chosen = candidates.find(u => u && !u.startsWith('data:') && !u.startsWith('blob:'));
        if (!chosen) continue;

        try {
            chosen = new URL(chosen, window.location.href).href;
        } catch (e) {
            continue;
        }

        if (seen.has(chosen)) continue;
        seen.add(chosen);

        const rect = img.getBoundingClientRect();
        const width = img.naturalWidth || Math.round(rect.width) || 0;
        const height = img.naturalHeight || Math.round(rect.height) || 0;

        results.push({
            url: chosen,
            width,
            height,
            alt: (img.getAttribute('alt') || '').trim()
        });
    }

    // Also inspect direct links wrapping images (common in gallery/manga sites)
    const links = Array.from(document.querySelectorAll('a[href]'));
    for (const a of links) {
        const href = a.href || '';
        if (/\\.(jpe?g|png|webp|gif)(\\?.*)?$/i.test(href) && !seen.has(href)) {
            seen.add(href);
            results.push({
                url: href,
                width: 0,
                height: 0,
                alt: (a.getAttribute('title') || '').trim()
            });
        }
    }

    return {
        title: document.title || '',
        images: results
    };
}
"""

PIXIV_ARTWORK_RE = re.compile(r"pixiv\.net/(?:[a-z]{2}/)?artworks/(\d+)", re.IGNORECASE)


async def _extract_pixiv_artwork(page: Any, illust_id: str, source_url: str) -> dict[str, Any]:
    """Extracts all original-resolution pages from a Pixiv artwork via logged-in browser context."""
    await page.goto(source_url, wait_until="domcontentloaded", timeout=45000)

    detail = await page.evaluate(
        """async (id) => {
            const r1 = await fetch(`/ajax/illust/${id}`, { credentials: 'include' });
            const j1 = await r1.json();
            const r2 = await fetch(`/ajax/illust/${id}/pages`, { credentials: 'include' });
            const j2 = await r2.json();
            return { detail: j1, pages: j2 };
        }""",
        illust_id,
    )

    title = f"pixiv_{illust_id}"
    body = detail.get("detail", {}).get("body") or {}
    if isinstance(body, dict) and body.get("illustTitle"):
        title = f"{illust_id}_{body['illustTitle']}"

    images: list[dict[str, Any]] = []
    pages_body = detail.get("pages", {}).get("body") or []
    if isinstance(pages_body, list):
        for idx, item in enumerate(pages_body, start=1):
            urls = item.get("urls") or {}
            orig = urls.get("original") or urls.get("regular") or urls.get("small")
            if orig:
                images.append(
                    {
                        "url": orig,
                        "width": int(item.get("width") or 0),
                        "height": int(item.get("height") or 0),
                        "alt": f"{title}_p{idx}",
                        "source_page": source_url,
                        "referer": "https://www.pixiv.net/",
                    }
                )

    return {
        "title": title,
        "pages_crawled": 1,
        "images": images,
        "cookie_header": await _cookies_to_header(page.context, "https://www.pixiv.net/"),
    }


async def _cookies_to_header(context: Any, url: str) -> str:
    cookies = await context.cookies([url])
    return "; ".join(f"{c['name']}={c['value']}" for c in cookies)


async def _auto_scroll(page: Any, max_steps: int = 12) -> None:
    for _ in range(max_steps):
        prev_height = await page.evaluate("document.body ? document.body.scrollHeight : 0")
        await page.evaluate("window.scrollBy(0, window.innerHeight * 0.85)")
        await asyncio.sleep(0.35)
        curr_pos = await page.evaluate("window.scrollY + window.innerHeight")
        new_height = await page.evaluate("document.body ? document.body.scrollHeight : 0")
        if curr_pos >= new_height - 50 and new_height == prev_height:
            break


async def extract_images_from_url(
    url: str,
    max_pages: int = 10,
    request_delay_sec: float = 1.5,
    min_width: int = 300,
    min_height: int = 300,
    user_agent: str = DEFAULT_USER_AGENT,
) -> dict[str, Any]:
    """Parses a URL (including dynamic JS rendering and auto-pagination) using Playwright."""
    async with session_manager._browser_lock:
        async with async_playwright() as p:
            context = await p.chromium.launch_persistent_context(
                user_data_dir=str(BROWSER_PROFILE_DIR),
                headless=True,
                viewport={"width": 1440, "height": 960},
                user_agent=user_agent,
            )
            try:
                await session_manager.apply_manual_cookies_to_context(context)
                page = context.pages[0] if context.pages else await context.new_page()

                pixiv_match = PIXIV_ARTWORK_RE.search(url)
                if pixiv_match:
                    result = await _extract_pixiv_artwork(page, pixiv_match.group(1), url)
                    return _finalize_extraction(result, min_width, min_height)

                visited: set[str] = set()
                current_url: str | None = url
                all_images: list[dict[str, Any]] = []
                seen_img_urls: set[str] = set()
                page_title = ""
                pages_crawled = 0

                while current_url and pages_crawled < max(1, max_pages):
                    if current_url in visited:
                        break
                    visited.add(current_url)
                    pages_crawled += 1

                    await page.goto(current_url, wait_until="domcontentloaded", timeout=45000)
                    try:
                        await page.wait_for_load_state("networkidle", timeout=8000)
                    except Exception:
                        pass

                    await _auto_scroll(page)
                    extracted = await page.evaluate(EXTRACT_IMAGES_JS)
                    if not page_title and extracted.get("title"):
                        page_title = extracted["title"].strip()

                    for img in extracted.get("images", []):
                        img_url = img.get("url", "")
                        if not img_url or img_url in seen_img_urls:
                            continue
                        seen_img_urls.add(img_url)
                        all_images.append(
                            {
                                "url": img_url,
                                "width": int(img.get("width") or 0),
                                "height": int(img.get("height") or 0),
                                "alt": img.get("alt") or "",
                                "source_page": current_url,
                                "referer": current_url,
                            }
                        )

                    if pages_crawled >= max(1, max_pages):
                        break

                    detected_next = await page.evaluate(NEXT_LINK_JS)
                    next_url = resolve_next_url(current_url, detected_next)
                    if not next_url or next_url in visited:
                        break

                    current_url = next_url
                    if request_delay_sec > 0:
                        await asyncio.sleep(request_delay_sec)

                cookie_header = await _cookies_to_header(context, url)
                return _finalize_extraction(
                    {
                        "title": page_title or urlparse(url).hostname or "ComicVault_Task",
                        "pages_crawled": pages_crawled,
                        "images": all_images,
                        "cookie_header": cookie_header,
                    },
                    min_width,
                    min_height,
                )
            finally:
                await context.close()


def _finalize_extraction(
    raw: dict[str, Any], min_width: int, min_height: int
) -> dict[str, Any]:
    images = raw.get("images", [])
    for idx, img in enumerate(images):
        w = img.get("width", 0)
        h = img.get("height", 0)
        # Keep images with unknown dimensions (0x0) selected by default; filter known tiny icons/ads
        too_small = (w > 0 and w < min_width) or (h > 0 and h < min_height)
        img["index"] = idx + 1
        img["selected"] = not too_small
        img["filtered_small"] = too_small
    raw["total_count"] = len(images)
    return raw
