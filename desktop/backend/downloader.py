from __future__ import annotations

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
    return (cleaned[:80] or fallback)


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


async def download_images(
    task_id: str,
    title: str,
    source_url: str,
    images: list[dict[str, Any]],
    output_dir: str,
    create_subfolder: bool = True,
    cookie_header: str = "",
    user_agent: str = DEFAULT_USER_AGENT,
    on_progress: ProgressCallback | None = None,
) -> dict[str, Any]:
    base_dir = Path(output_dir)
    target_dir = base_dir / sanitize_folder_name(title) if create_subfolder else base_dir
    target_dir.mkdir(parents=True, exist_ok=True)

    selected_images = [img for img in images if img.get("selected", True)]
    total = len(selected_images)
    downloaded_files: list[str] = []
    failed_items: list[dict[str, Any]] = []

    if not cookie_header:
        cookie_header = await session_manager.extract_cookies_for_url(source_url)

    async with httpx.AsyncClient(follow_redirects=True, timeout=45.0) as client:
        for idx, img in enumerate(selected_images, start=1):
            img_url = img["url"]
            referer = img.get("referer") or img.get("source_page") or source_url
            headers = session_manager.build_download_headers(
                image_url=img_url,
                source_page_url=referer,
                cookie_header=cookie_header,
                user_agent=user_agent,
            )

            saved_path: Path | None = None
            last_error = ""
            for attempt in range(3):
                try:
                    resp = await client.get(img_url, headers=headers)
                    resp.raise_for_status()
                    ext = guess_extension(img_url, resp.headers.get("content-type", ""))
                    filename = f"{idx:03d}{ext}"
                    out_path = target_dir / filename
                    out_path.write_bytes(resp.content)
                    saved_path = out_path
                    break
                except Exception as exc:
                    last_error = str(exc)

            if saved_path:
                downloaded_files.append(str(saved_path))
            else:
                failed_items.append({"index": idx, "url": img_url, "error": last_error})

            if on_progress:
                await on_progress(
                    {
                        "type": "download_progress",
                        "task_id": task_id,
                        "current": idx,
                        "total": total,
                        "success_count": len(downloaded_files),
                        "fail_count": len(failed_items),
                    }
                )

    return {
        "target_dir": str(target_dir),
        "downloaded_files": downloaded_files,
        "failed_items": failed_items,
        "success_count": len(downloaded_files),
        "fail_count": len(failed_items),
    }
