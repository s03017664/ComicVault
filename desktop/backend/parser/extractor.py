from __future__ import annotations

import asyncio
import re
from typing import Any, Awaitable, Callable
from urllib.parse import urlparse

import httpx
from playwright.async_api import async_playwright

from ..config import BROWSER_PROFILE_DIR, DEFAULT_USER_AGENT
from ..session_manager import session_manager
from .pagination import (
    ADVANCE_PAGINATION_JS,
    DETECT_PAGINATION_PLAN_JS,
    infer_page_url_template,
    resolve_next_url,
)


ParseProgressCallback = Callable[[int, int, int], Awaitable[None]]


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

    const authorMeta =
        document.querySelector('meta[name="author"]')?.getAttribute('content') ||
        document.querySelector('meta[property="article:author"]')?.getAttribute('content') ||
        '';

    return {
        title: (document.title || '').trim(),
        author: authorMeta.trim(),
        images: results
    };
}
"""

PIXIV_ARTWORK_RE = re.compile(r"pixiv\.net/(?:[a-z]{2}/)?artworks/(\d+)", re.IGNORECASE)


async def _goto_with_retry(page: Any, target_url: str, retries: int = 2) -> None:
    last_exc: Exception | None = None
    for attempt in range(retries):
        try:
            await page.goto(target_url, wait_until="domcontentloaded", timeout=60000)
            try:
                await page.wait_for_load_state("networkidle", timeout=7000)
            except Exception:
                pass
            return
        except Exception as exc:
            last_exc = exc
            if attempt + 1 < retries:
                await asyncio.sleep(1.5)
    if last_exc:
        raise last_exc


async def _extract_pixiv_direct_api(
    illust_id: str,
    source_url: str,
    user_agent: str,
) -> dict[str, Any] | None:
    cookie_header = await session_manager.extract_cookies_for_url("https://www.pixiv.net/")
    if not cookie_header:
        return None

    headers = {
        "User-Agent": user_agent,
        "Referer": source_url,
        "Cookie": cookie_header,
        "Accept": "application/json",
    }

    try:
        async with httpx.AsyncClient(follow_redirects=True, timeout=20.0) as client:
            r_detail, r_pages = await asyncio.gather(
                client.get(f"https://www.pixiv.net/ajax/illust/{illust_id}", headers=headers),
                client.get(f"https://www.pixiv.net/ajax/illust/{illust_id}/pages", headers=headers),
            )
            if r_pages.status_code != 200:
                return None

            pages_json = r_pages.json()
            if pages_json.get("error"):
                return None
            pages_body = pages_json.get("body") or []
            if not isinstance(pages_body, list) or not pages_body:
                return None

            title = f"pixiv_{illust_id}"
            if r_detail.status_code == 200:
                detail_body = (r_detail.json().get("body") or {})
                if isinstance(detail_body, dict):
                    illust_title = (detail_body.get("illustTitle") or "").strip()
                    author_name = (detail_body.get("userName") or "").strip()
                    parts = [p for p in [illust_id, author_name, illust_title] if p]
                    if parts:
                        title = "_".join(parts)

            images: list[dict[str, Any]] = []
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

            if not images:
                return None

            return {
                "title": title,
                "pages_crawled": 1,
                "pages_total_hint": 1,
                "images": images,
                "cookie_header": cookie_header,
            }
    except Exception:
        return None


async def _extract_pixiv_artwork_browser(page: Any, illust_id: str, source_url: str) -> dict[str, Any]:
    await _goto_with_retry(page, source_url)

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
    if isinstance(body, dict):
        illust_title = (body.get("illustTitle") or "").strip()
        author_name = (body.get("userName") or "").strip()
        parts = [p for p in [illust_id, author_name, illust_title] if p]
        if parts:
            title = "_".join(parts)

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
        "pages_total_hint": 1,
        "images": images,
        "cookie_header": await _cookies_to_header(page.context, "https://www.pixiv.net/"),
    }


async def _cookies_to_header(context: Any, url: str) -> str:
    cookies = await context.cookies([url])
    return "; ".join(f"{c['name']}={c['value']}" for c in cookies)


async def _auto_scroll_to_bottom(page: Any, max_steps: int = 30) -> None:
    stagnant_rounds = 0
    for _ in range(max_steps):
        metrics = await page.evaluate(
            """() => {
                const sh = document.body ? document.body.scrollHeight : document.documentElement.scrollHeight;
                const y = window.scrollY;
                const vh = window.innerHeight;
                window.scrollBy(0, Math.max(400, Math.floor(vh * 0.85)));
                return { sh, y, vh };
            }"""
        )
        await asyncio.sleep(0.35)
        after = await page.evaluate(
            """() => {
                const sh = document.body ? document.body.scrollHeight : document.documentElement.scrollHeight;
                return { sh, atBottom: (window.scrollY + window.innerHeight) >= (sh - 40) };
            }"""
        )
        if after["atBottom"] and after["sh"] == metrics["sh"]:
            stagnant_rounds += 1
            if stagnant_rounds >= 2:
                break
        else:
            stagnant_rounds = 0
    await page.evaluate("window.scrollTo(0, 0)")
    await asyncio.sleep(0.2)


async def _wait_for_spa_page_change(
    page: Any,
    prev_url: str,
    prev_img_urls: set[str],
    timeout_sec: float = 8.0,
) -> bool:
    deadline = asyncio.get_event_loop().time() + timeout_sec
    while asyncio.get_event_loop().time() < deadline:
        await asyncio.sleep(0.4)
        try:
            if page.url != prev_url:
                try:
                    await page.wait_for_load_state("domcontentloaded", timeout=5000)
                except Exception:
                    pass
                return True
            curr_urls = set(
                await page.evaluate(
                    "() => Array.from(document.querySelectorAll('img')).map(i => i.getAttribute('data-original') || i.getAttribute('data-src') || i.currentSrc || i.src || '').filter(Boolean)"
                )
            )
            if curr_urls and curr_urls != prev_img_urls and len(curr_urls - prev_img_urls) > 0:
                return True
        except Exception:
            pass
    return False


async def extract_images_from_url(
    url: str,
    max_pages: int = 50,
    request_delay_sec: float = 1.5,
    min_width: int = 300,
    min_height: int = 300,
    user_agent: str = DEFAULT_USER_AGENT,
    on_parse_progress: ParseProgressCallback | None = None,
    explicit_page_urls: list[str] | None = None,
) -> dict[str, Any]:
    """
    Automatic total-page detection + URL template reverse-engineering:
    1) On Page 1, detects totalPages from <select> and pagination bar (ignoring "...").
    2) Reverse-engineers {page} URL template from any discovered page link (e.g. page 2 / page 13).
    3) Generates and crawls pages 1..min(totalPages, max_pages) directly without relying on "Next" buttons.
    """
    if not explicit_page_urls:
        pixiv_match = PIXIV_ARTWORK_RE.search(url)
        if pixiv_match:
            fast_res = await _extract_pixiv_direct_api(pixiv_match.group(1), url, user_agent)
            if fast_res and fast_res.get("images"):
                print(f"[Pagination] Pixiv 極速接口抓取完成: {url}，共 {len(fast_res['images'])} 張圖", flush=True)
                if on_parse_progress:
                    await on_parse_progress(1, 1, len(fast_res["images"]))
                return _finalize_extraction(fast_res, min_width, min_height)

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

                if not explicit_page_urls:
                    pixiv_match = PIXIV_ARTWORK_RE.search(url)
                    if pixiv_match:
                        result = await _extract_pixiv_artwork_browser(page, pixiv_match.group(1), url)
                        if on_parse_progress:
                            await on_parse_progress(1, 1, len(result.get("images", [])))
                        return _finalize_extraction(result, min_width, min_height)

                all_images: list[dict[str, Any]] = []
                seen_img_urls: set[str] = set()
                page_title = ""

                async def collect_current_page(source_page_url: str) -> tuple[int, set[str]]:
                    nonlocal page_title
                    await _auto_scroll_to_bottom(page)
                    extracted = await page.evaluate(EXTRACT_IMAGES_JS)
                    if not page_title:
                        page_title = _pick_title(extracted)
                    curr_set: set[str] = set()
                    new_added = 0
                    for img in extracted.get("images", []):
                        img_url = img.get("url", "")
                        if not img_url:
                            continue
                        curr_set.add(img_url)
                        if img_url in seen_img_urls:
                            continue
                        seen_img_urls.add(img_url)
                        new_added += 1
                        all_images.append(
                            {
                                "url": img_url,
                                "width": int(img.get("width") or 0),
                                "height": int(img.get("height") or 0),
                                "alt": img.get("alt") or "",
                                "source_page": source_page_url,
                                "referer": source_page_url,
                            }
                        )
                    return new_added, curr_set

                # Mode A: Explicit {page} template URLs provided by user
                if explicit_page_urls:
                    total_target = len(explicit_page_urls)
                    for idx, target_url in enumerate(explicit_page_urls, start=1):
                        try:
                            await _goto_with_retry(page, target_url)
                            new_added, _ = await collect_current_page(target_url)
                        except Exception as exc:
                            print(f"[Pagination] 第 {idx}/{total_target} 頁載入略過 ({exc}): {target_url}", flush=True)
                            new_added = 0

                        print(
                            f"[Pagination] 正在抓取第 {idx}/{total_target} 頁: {target_url}，本頁新增 {new_added} 張，累計 {len(all_images)} 張圖",
                            flush=True,
                        )
                        if on_parse_progress:
                            await on_parse_progress(idx, total_target, len(all_images))
                        if idx < total_target and request_delay_sec > 0:
                            await asyncio.sleep(request_delay_sec)

                    cookie_header = await _cookies_to_header(context, explicit_page_urls[0])
                    return _finalize_extraction(
                        {
                            "title": page_title or urlparse(url).hostname or "ComicVault_Task",
                            "pages_crawled": total_target,
                            "pages_total_hint": total_target,
                            "images": all_images,
                            "cookie_header": cookie_header,
                        },
                        min_width,
                        min_height,
                    )

                # Mode B: Automatic Page 1 -> Total Pages & URL Template Inference -> Direct Full Crawl
                page_limit = max(1, int(max_pages))
                await _goto_with_retry(page, url)
                page1_url = page.url or url
                new_added_p1, prev_img_set = await collect_current_page(page1_url)

                plan = await page.evaluate(DETECT_PAGINATION_PLAN_JS)
                pages_total_hint = int((plan or {}).get("totalPages") or 0)
                known_page_urls: dict[int, str] = {}
                for k, v in ((plan or {}).get("pageUrls") or {}).items():
                    try:
                        known_page_urls[int(k)] = str(v)
                    except Exception:
                        pass
                pattern_prefix = (plan or {}).get("patternPrefix")
                pattern_suffix = (plan or {}).get("patternSuffix") or ""

                target_total = min(pages_total_hint, page_limit) if pages_total_hint > 0 else 0
                total_label = f"/{target_total}" if target_total > 0 else ""
                print(
                    f"[Pagination] 正在抓取第 1{total_label} 頁: {page1_url}，本頁新增 {new_added_p1} 張，累計 {len(all_images)} 張圖",
                    flush=True,
                )
                if on_parse_progress:
                    await on_parse_progress(1, target_total, len(all_images))

                pages_crawled = 1

                # Direct template crawl when totalPages > 1 and a URL template can be inferred
                inferred_template = (
                    infer_page_url_template(page1_url, known_page_urls, pattern_prefix, pattern_suffix)
                    if pages_total_hint > 1
                    else None
                )

                if inferred_template and target_total > 1:
                    print(
                        f"[Pagination] 偵測到總頁數 {pages_total_hint} 頁，自動推算範本: {inferred_template}（預計抓取 {target_total} 頁）",
                        flush=True,
                    )
                    consecutive_no_new = 0
                    for page_num in range(2, target_total + 1):
                        next_url = known_page_urls.get(page_num) or inferred_template.replace("{page}", str(page_num))
                        if request_delay_sec > 0:
                            await asyncio.sleep(request_delay_sec)
                        try:
                            await _goto_with_retry(page, next_url)
                            new_added, _ = await collect_current_page(page.url or next_url)
                        except Exception as exc:
                            print(f"[Pagination] 第 {page_num}/{target_total} 頁載入異常 ({exc}): {next_url}", flush=True)
                            new_added = 0

                        pages_crawled = page_num
                        print(
                            f"[Pagination] 正在抓取第 {page_num}/{target_total} 頁: {next_url}，本頁新增 {new_added} 張，累計 {len(all_images)} 張圖",
                            flush=True,
                        )
                        if on_parse_progress:
                            await on_parse_progress(page_num, target_total, len(all_images))

                        if new_added == 0:
                            consecutive_no_new += 1
                            if consecutive_no_new >= 2:
                                print("[Pagination] 連續兩頁無新圖片，提前結束翻頁。", flush=True)
                                break
                        else:
                            consecutive_no_new = 0
                else:
                    # Fallback for SPA / AJAX or single-next-button sites without totalPages
                    visited_urls: set[str] = {page1_url}
                    consecutive_no_new = 0
                    while pages_crawled < page_limit:
                        step = await page.evaluate(ADVANCE_PAGINATION_JS)
                        action = (step or {}).get("action", "none")
                        current_url = page.url or page1_url

                        if action == "navigate":
                            next_url = resolve_next_url(current_url, step.get("url"))
                            if not next_url or next_url in visited_urls:
                                break
                            visited_urls.add(next_url)
                            if request_delay_sec > 0:
                                await asyncio.sleep(request_delay_sec)
                            await _goto_with_retry(page, next_url)
                        elif action == "clicked":
                            if request_delay_sec > 0:
                                await asyncio.sleep(request_delay_sec)
                            changed = await _wait_for_spa_page_change(page, current_url, prev_img_set)
                            if not changed:
                                break
                        else:
                            break

                        pages_crawled += 1
                        new_added, prev_img_set = await collect_current_page(page.url or current_url)
                        print(
                            f"[Pagination] 正在抓取第 {pages_crawled} 頁: {page.url or current_url}，本頁新增 {new_added} 張，累計 {len(all_images)} 張圖",
                            flush=True,
                        )
                        if on_parse_progress:
                            await on_parse_progress(pages_crawled, target_total, len(all_images))

                        if new_added == 0:
                            consecutive_no_new += 1
                            if consecutive_no_new >= 2:
                                break
                        else:
                            consecutive_no_new = 0

                cookie_header = await _cookies_to_header(context, url)
                return _finalize_extraction(
                    {
                        "title": page_title or urlparse(url).hostname or "ComicVault_Task",
                        "pages_crawled": pages_crawled,
                        "pages_total_hint": pages_total_hint or pages_crawled,
                        "images": all_images,
                        "cookie_header": cookie_header,
                    },
                    min_width,
                    min_height,
                )
            finally:
                await context.close()


def _pick_title(extracted: dict[str, Any]) -> str:
    raw_title = (extracted.get("title") or "").strip()
    raw_author = (extracted.get("author") or "").strip()
    if raw_author and raw_title and raw_author.lower() not in raw_title.lower():
        return f"{raw_author}_{raw_title}"
    return raw_title


def _finalize_extraction(
    raw: dict[str, Any], min_width: int, min_height: int
) -> dict[str, Any]:
    images = raw.get("images", [])
    for idx, img in enumerate(images):
        w = img.get("width", 0)
        h = img.get("height", 0)
        too_small = (w > 0 and w < min_width) or (h > 0 and h < min_height)
        img["index"] = idx + 1
        img["selected"] = not too_small
        img["filtered_small"] = too_small
    raw["total_count"] = len(images)
    return raw
