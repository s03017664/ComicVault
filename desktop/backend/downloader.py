from __future__ import annotations

import asyncio
import mimetypes
import re
from pathlib import Path
from typing import Any, Awaitable, Callable
from urllib.parse import urlparse

import httpx

from ..config import DEFAULT_USER_AGENT
from ..session_manager import session_manager


ProgressCallback = Callable[[dict[str, Any]], Awaitable[None]]


def sanitize_folder_name(name: str, fallback: str = "ComicVault_Download") -> str:
    cleaned = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", (name or "").strip())
    cleaned = re.sub(r"\s+", " ", cleaned).strip(". ")
    return (cleaned[:96] or fallback)


def guess_extension(url: str, content_type: str = "") -> str:
    path = urlparse(url).path.lower()
    for ext in (".jpg", ".jpeg", ".png", ".webp", ".gif", ".avif"):
        if path.endswith(ext):
            return ".jpg" if ext == ".jpeg" else ext
    if content_type:
        ct = content_type.split(";")[0].strip().lower()
        guessed = mimetypes.guess_extension(ct)
        if guessed in (".jpe", ".jpeg"):
            return ".jpg"
        if guessed:
            return guessed
    return ".jpg"


async def _fetch_single_image_with_backoff(
    client: httpx.AsyncClient,
    img_url: str,
    headers: dict[str, str],
    target_dir: Path,
    seq_index: int,
    max_retries: int = 3,
) -> tuple[str | None, str]:
    last_error = ""
    for attempt in range(max_retries + 1):
        try:
            resp = await client.get(img_url, headers=headers)
            if resp.status_code == 429 or resp.status_code >= 500:
                retry_after = resp.headers.get("Retry-After")
                wait_sec = float(retry_after) if (retry_after and retry_after.isdigit()) else (1.5 * (2 ** attempt))
                last_error = f"HTTP {resp.status_code}"
                if attempt < max_retries:
                    await asyncio.sleep(min(wait_sec, 20.0))
                    continue
                return None, last_error
            resp.raise_for_status()
            ext = guess_extension(img_url, resp.headers.get("content-type", ""))
            out_path = target_dir / f"{seq_index:03d}{ext}"
            out_path.write_bytes(resp.content)
            return str(out_path), ""
        except Exception as exc:
            last_error = str(exc)
            if attempt < max_retries:
                await asyncio.sleep(min(1.0 * (2 ** attempt), 12.0))
    return None, last_error


async def download_images(
    task_id: str,
    title: str,
    source_url: str,
    images: list[dict[str, Any]],
    output_dir: str,
    create_subfolder: bool = True,
    cookie_header: str = "",
    user_agent: str = DEFAULT_USER_AGENT,
    concurrency: int = 3,
    request_delay_sec: float = 0.0,
    on_progress: ProgressCallback | None = None,
) -> dict[str, Any]:
    base_dir = Path(output_dir)
    target_dir = base_dir / sanitize_folder_name(title) if create_subfolder else base_dir
    target_dir.mkdir(parents=True, exist_ok=True)

    selected_images = [img for img in images if img.get("selected", True)]
    total = len(selected_images)
    sem = asyncio.Semaphore(max(1, min(6, int(concurrency or 3))))

    if not cookie_header:
        cookie_header = await session_manager.extract_cookies_for_url(source_url)

    ordered_results: list[str | None] = [None] * total
    failed_items: list[dict[str, Any]] = []
    completed = 0
    success_count = 0
    lock = asyncio.Lock()

    async with httpx.AsyncClient(follow_redirects=True, timeout=45.0) as client:
        async def worker(pos: int, img: dict[str, Any]) -> None:
            nonlocal completed, success_count
            seq_idx = pos + 1
            img_url = img["url"]
            referer = img.get("referer") or img.get("source_page") or source_url
            headers = session_manager.build_download_headers(
                image_url=img_url,
                source_page_url=referer,
                cookie_header=cookie_header,
                user_agent=user_agent,
            )
            async with sem:
                saved_path, err = await _fetch_single_image_with_backoff(
                    client, img_url, headers, target_dir, seq_idx
                )
                if request_delay_sec > 0:
                    await asyncio.sleep(min(request_delay_sec, 5.0) * 0.25)

            async with lock:
                completed += 1
                if saved_path:
                    ordered_results[pos] = saved_path
                    success_count += 1
                else:
                    failed_items.append(
                        {"index": seq_idx, "url": img_url, "referer": referer, "error": err}
                    )
                if on_progress:
                    await on_progress(
                        {
                            "type": "download_progress",
                            "task_id": task_id,
                            "current": completed,
                            "total": total,
                            "success_count": success_count,
                            "fail_count": len(failed_items),
                        }
                    )

        await asyncio.gather(*(worker(i, img) for i, img in enumerate(selected_images)))

    downloaded_files = [p for p in ordered_results if p is not None]
    failed_items.sort(key=lambda x: x["index"])
    return {
        "target_dir": str(target_dir),
        "downloaded_files": downloaded_files,
        "failed_items": failed_items,
        "success_count": len(downloaded_files),
        "fail_count": len(failed_items),
    }


async def retry_single_failed_image(
    target_dir: str,
    seq_index: int,
    img_url: str,
    referer: str,
    source_url: str,
    cookie_header: str = "",
    user_agent: str = DEFAULT_USER_AGENT,
) -> tuple[str | None, str]:
    """Retries a single failed image without re-downloading the rest of the batch."""
    if not cookie_header:
        cookie_header = await session_manager.extract_cookies_for_url(source_url)
    headers = session_manager.build_download_headers(
        image_url=img_url,
        source_page_url=referer or source_url,
        cookie_header=cookie_header,
        user_agent=user_agent,
    )
    out_dir = Path(target_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    async with httpx.AsyncClient(follow_redirects=True, timeout=45.0) as client:
        return await _fetch_single_image_with_backoff(client, img_url, headers, out_dir, seq_index)
