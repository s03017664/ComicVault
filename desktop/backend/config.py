from __future__ import annotations

import json
from pathlib import Path
from pydantic import BaseModel, Field

APP_NAME = "ComicVault"
APP_VERSION = "v1.0.0"

DESKTOP_ROOT = Path(__file__).resolve().parent.parent
DATA_DIR = DESKTOP_ROOT / "data"
BROWSER_PROFILE_DIR = DATA_DIR / "browser_profile"
DEFAULT_DOWNLOAD_DIR = DATA_DIR / "downloads"
SETTINGS_FILE = DATA_DIR / "settings.json"
HISTORY_FILE = DATA_DIR / "history.json"
MANUAL_COOKIES_FILE = DATA_DIR / "manual_cookies.json"

DEFAULT_USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/128.0.0.0 Safari/537.36"
)


class AppSettings(BaseModel):
    output_dir: str = Field(default_factory=lambda: str(DEFAULT_DOWNLOAD_DIR))
    output_mode: str = "folder"  # "folder" | "pdf"
    create_subfolder: bool = True
    delete_temp_after_pdf: bool = False
    max_pages: int = 10
    request_delay_sec: float = 1.5
    min_image_width: int = 300
    min_image_height: int = 300
    skip_preview_for_batch: bool = False
    dark_mode: str = "dark"  # "system" | "dark" | "light"
    user_agent: str = DEFAULT_USER_AGENT


def ensure_data_dirs() -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    BROWSER_PROFILE_DIR.mkdir(parents=True, exist_ok=True)
    DEFAULT_DOWNLOAD_DIR.mkdir(parents=True, exist_ok=True)


def load_settings() -> AppSettings:
    ensure_data_dirs()
    if SETTINGS_FILE.exists():
        try:
            raw = json.loads(SETTINGS_FILE.read_text(encoding="utf-8"))
            return AppSettings(**raw)
        except Exception:
            pass
    settings = AppSettings()
    save_settings(settings)
    return settings


def save_settings(settings: AppSettings) -> AppSettings:
    ensure_data_dirs()
    SETTINGS_FILE.write_text(
        settings.model_dump_json(indent=2),
        encoding="utf-8",
    )
    return settings
