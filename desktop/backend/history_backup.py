from __future__ import annotations

import json
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from .config import (
    APP_NAME,
    APP_VERSION,
    HISTORY_FILE,
    AppSettings,
    ensure_data_dirs,
    load_settings,
    save_settings,
)
from .session_manager import session_manager


def load_history() -> list[dict[str, Any]]:
    ensure_data_dirs()
    if HISTORY_FILE.exists():
        try:
            data = json.loads(HISTORY_FILE.read_text(encoding="utf-8"))
            if isinstance(data, list):
                return data
        except Exception:
            pass
    return []


def save_history(records: list[dict[str, Any]]) -> None:
    ensure_data_dirs()
    HISTORY_FILE.write_text(
        json.dumps(records, indent=2, ensure_ascii=False),
        encoding="utf-8",
    )


def add_history_record(
    url: str,
    title: str,
    image_count: int,
    output_path: str,
    output_mode: str,
    page_count: int = 0,
    file_size: int = 0,
) -> dict[str, Any]:
    records = load_history()
    if file_size == 0 and output_path:
        p = Path(output_path)
        if p.exists() and p.is_file():
            file_size = p.stat().st_size

    record = {
        "url": url,
        "title": title,
        "image_count": image_count,
        "page_count": page_count or image_count,
        "file_size": file_size,
        "output_path": output_path,
        "output_mode": output_mode,
        "downloaded_at": datetime.now(timezone.utc).isoformat(),
    }
    records = [r for r in records if r.get("url") != url or r.get("output_path") != output_path]
    records.insert(0, record)
    save_history(records[:2000])
    return record


def export_backup(include_cookies: bool = False) -> dict[str, Any]:
    payload: dict[str, Any] = {
        "app": APP_NAME,
        "version": APP_VERSION,
        "exported_at": datetime.now(timezone.utc).isoformat(),
        "settings": load_settings().model_dump(),
        "history": load_history(),
    }
    if include_cookies:
        payload["manual_cookies"] = session_manager.load_manual_cookies()
    return payload


def import_backup(payload: dict[str, Any]) -> dict[str, Any]:
    imported_settings = False
    imported_history = 0
    imported_cookies = 0

    if isinstance(payload.get("settings"), dict):
        save_settings(AppSettings(**payload["settings"]))
        imported_settings = True

    if isinstance(payload.get("history"), list):
        existing = load_history()
        existing_urls = {r.get("url") for r in existing}
        for item in payload["history"]:
            if isinstance(item, dict) and item.get("url") and item["url"] not in existing_urls:
                existing.append(item)
                existing_urls.add(item["url"])
                imported_history += 1
        save_history(existing)

    if isinstance(payload.get("manual_cookies"), dict):
        for domain, cookie_str in payload["manual_cookies"].items():
            session_manager.save_manual_cookie(str(domain), str(cookie_str))
            imported_cookies += 1

    return {
        "imported_settings": imported_settings,
        "imported_history": imported_history,
        "imported_cookies": imported_cookies,
    }
