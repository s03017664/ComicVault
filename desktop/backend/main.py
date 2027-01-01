from __future__ import annotations

import asyncio
import uuid
from pathlib import Path
from typing import Any

import httpx
from fastapi import FastAPI, HTTPException, Query, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import Response
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from .config import (
    APP_NAME,
    APP_VERSION,
    DESKTOP_ROOT,
    AppSettings,
    ensure_data_dirs,
    load_settings,
    save_settings,
)
from .downloader import download_images, sanitize_folder_name
from .history_backup import (
    add_history_record,
    export_backup,
    import_backup,
    load_history,
    save_history,
)
from .parser.extractor import extract_images_from_url
from .pdf_merger import merge_images_to_pdf
from .session_manager import PRESET_LOGIN_SITES, session_manager

ensure_data_dirs()

app = FastAPI(title=f"{APP_NAME} {APP_VERSION}")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


class ConnectionHub:
    def __init__(self) -> None:
        self.clients: set[WebSocket] = set()

    async def connect(self, ws: WebSocket) -> None:
        await ws.accept()
        self.clients.add(ws)

    def disconnect(self, ws: WebSocket) -> None:
        self.clients.discard(ws)

    async def broadcast(self, event: dict[str, Any]) -> None:
        dead: list[WebSocket] = []
        for ws in list(self.clients):
            try:
                await ws.send_json(event)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.clients.discard(ws)


hub = ConnectionHub()
TASKS: dict[str, dict[str, Any]] = {}


class EnqueueRequest(BaseModel):
    urls: list[str]
    skip_preview: bool | None = None


class DownloadConfirmRequest(BaseModel):
    task_id: str
    selected_urls: list[str] | None = None
    output_mode: str | None = None


class LoginWindowRequest(BaseModel):
    url: str


class ManualCookieRequest(BaseModel):
    domain: str
    cookie: str


@app.websocket("/ws")
async def websocket_endpoint(ws: WebSocket) -> None:
    await hub.connect(ws)
    try:
        while True:
            await ws.receive_text()
    except WebSocketDisconnect:
        hub.disconnect(ws)


@app.get("/api/info")
async def get_info() -> dict[str, Any]:
    return {
        "name": APP_NAME,
        "version": APP_VERSION,
        "preset_sites": PRESET_LOGIN_SITES,
    }


@app.get("/api/settings")
async def api_get_settings() -> AppSettings:
    return load_settings()


@app.put("/api/settings")
async def api_update_settings(settings: AppSettings) -> AppSettings:
    return save_settings(settings)


@app.post("/api/pick-folder")
async def api_pick_folder() -> dict[str, str]:
    """Opens native Windows folder picker dialog."""
    def _pick() -> str:
        try:
            import tkinter as tk
            from tkinter import filedialog

            root = tk.Tk()
            root.withdraw()
            root.attributes("-topmost", True)
            folder = filedialog.askdirectory(title="選擇 ComicVault 輸出資料夾")
            root.destroy()
            return folder or ""
        except Exception:
            return ""

    folder = await asyncio.to_thread(_pick)
    return {"path": folder}


@app.post("/api/login/open")
async def api_open_login(req: LoginWindowRequest) -> dict[str, Any]:
    if not req.url.startswith(("http://", "https://")):
        raise HTTPException(status_code=400, detail="請輸入有效的 http:// 或 https:// 網址")
    return await session_manager.open_login_window(req.url)


@app.get("/api/cookies")
async def api_get_cookies() -> dict[str, str]:
    return session_manager.load_manual_cookies()


@app.post("/api/cookies")
async def api_save_cookie(req: ManualCookieRequest) -> dict[str, str]:
    if not req.domain.strip():
        raise HTTPException(status_code=400, detail="請輸入網域名稱")
    return session_manager.save_manual_cookie(req.domain, req.cookie)


@app.delete("/api/cookies")
async def api_delete_cookie(domain: str = Query(...)) -> dict[str, str]:
    return session_manager.delete_manual_cookie(domain)


@app.get("/api/tasks")
async def api_list_tasks() -> list[dict[str, Any]]:
    return list(TASKS.values())


@app.delete("/api/tasks")
async def api_clear_tasks() -> dict[str, str]:
    TASKS.clear()
    await hub.broadcast({"type": "tasks_updated", "tasks": []})
    return {"status": "cleared"}


@app.post("/api/tasks/enqueue")
async def api_enqueue_tasks(req: EnqueueRequest) -> list[dict[str, Any]]:
    settings = load_settings()
    history_urls = {r.get("url") for r in load_history()}
    skip_preview = (
        req.skip_preview
        if req.skip_preview is not None
        else settings.skip_preview_for_batch
    )

    created: list[dict[str, Any]] = []
    for raw in req.urls:
        url = raw.strip()
        if not url.startswith(("http://", "https://")):
            continue
        task_id = uuid.uuid4().hex[:10]
        task = {
            "id": task_id,
            "url": url,
            "title": url,
            "status": "queued",  # queued | parsing | ready_preview | downloading | merging | done | error
            "already_downloaded": url in history_urls,
            "skip_preview": skip_preview,
            "pages_crawled": 0,
            "images": [],
            "cookie_header": "",
            "progress_current": 0,
            "progress_total": 0,
            "success_count": 0,
            "fail_count": 0,
            "output_path": "",
            "error": "",
        }
        TASKS[task_id] = task
        created.append(task)

    await hub.broadcast({"type": "tasks_updated", "tasks": list(TASKS.values())})
    asyncio.create_task(_process_queued_tasks([t["id"] for t in created]))
    return created


async def _process_queued_tasks(task_ids: list[str]) -> None:
    settings = load_settings()
    for task_id in task_ids:
        task = TASKS.get(task_id)
        if not task:
            continue
        await _parse_single_task(task, settings)
        if task["status"] == "ready_preview" and task.get("skip_preview"):
            await _download_single_task(task, settings)


async def _parse_single_task(task: dict[str, Any], settings: AppSettings) -> None:
    task["status"] = "parsing"
    task["error"] = ""
    await hub.broadcast({"type": "task_update", "task": task})
    try:
        result = await extract_images_from_url(
            url=task["url"],
            max_pages=settings.max_pages,
            request_delay_sec=settings.request_delay_sec,
            min_width=settings.min_image_width,
            min_height=settings.min_image_height,
            user_agent=settings.user_agent,
        )
        task["title"] = result.get("title") or task["url"]
        task["pages_crawled"] = result.get("pages_crawled", 1)
        task["images"] = result.get("images", [])
        task["cookie_header"] = result.get("cookie_header", "")
        task["progress_total"] = len([i for i in task["images"] if i.get("selected", True)])
        task["status"] = "ready_preview" if task["images"] else "error"
        if not task["images"]:
            task["error"] = "未偵測到圖片（若需登入，請先於「登入管理」完成網站登入）。"
    except Exception as exc:
        task["status"] = "error"
        task["error"] = str(exc)
    await hub.broadcast({"type": "task_update", "task": task})


async def _download_single_task(
    task: dict[str, Any],
    settings: AppSettings,
    override_output_mode: str | None = None,
) -> None:
    task["status"] = "downloading"
    task["error"] = ""
    await hub.broadcast({"type": "task_update", "task": task})

    async def on_prog(ev: dict[str, Any]) -> None:
        task["progress_current"] = ev["current"]
        task["progress_total"] = ev["total"]
        task["success_count"] = ev["success_count"]
        task["fail_count"] = ev["fail_count"]
        await hub.broadcast({"type": "task_update", "task": task})

    try:
        dl = await download_images(
            task_id=task["id"],
            title=task["title"],
            source_url=task["url"],
            images=task["images"],
            output_dir=settings.output_dir,
            create_subfolder=settings.create_subfolder,
            cookie_header=task.get("cookie_header", ""),
            user_agent=settings.user_agent,
            on_progress=on_prog,
        )
        output_mode = override_output_mode or settings.output_mode
        final_output = dl["target_dir"]

        if output_mode == "pdf" and dl["downloaded_files"]:
            task["status"] = "merging"
            await hub.broadcast({"type": "task_update", "task": task})
            pdf_name = f"{sanitize_folder_name(task['title'])}.pdf"
            pdf_path = str(Path(settings.output_dir) / pdf_name)
            final_output = await asyncio.to_thread(
                merge_images_to_pdf,
                dl["downloaded_files"],
                pdf_path,
                settings.delete_temp_after_pdf,
            )

        task["output_path"] = final_output
        task["status"] = "done" if dl["success_count"] > 0 else "error"
        if dl["success_count"] == 0:
            task["error"] = "所有圖片下載失敗，請檢查網路或登入 Cookie。"
        else:
            add_history_record(
                url=task["url"],
                title=task["title"],
                image_count=dl["success_count"],
                output_path=final_output,
                output_mode=output_mode,
            )
            task["already_downloaded"] = True
    except Exception as exc:
        task["status"] = "error"
        task["error"] = str(exc)

    await hub.broadcast({"type": "task_update", "task": task})


@app.post("/api/tasks/download")
async def api_confirm_download(req: DownloadConfirmRequest) -> dict[str, Any]:
    task = TASKS.get(req.task_id)
    if not task:
        raise HTTPException(status_code=404, detail="找不到指定任務")
    if req.selected_urls is not None:
        selected_set = set(req.selected_urls)
        for img in task["images"]:
            img["selected"] = img["url"] in selected_set
    settings = load_settings()
    asyncio.create_task(_download_single_task(task, settings, req.output_mode))
    return {"status": "started", "task_id": task["id"]}


@app.post("/api/tasks/{task_id}/retry")
async def api_retry_task(task_id: str) -> dict[str, Any]:
    task = TASKS.get(task_id)
    if not task:
        raise HTTPException(status_code=404, detail="找不到指定任務")
    settings = load_settings()
    if task.get("images"):
        asyncio.create_task(_download_single_task(task, settings))
    else:
        asyncio.create_task(_process_queued_tasks([task_id]))
    return {"status": "retrying", "task_id": task_id}


@app.get("/api/proxy-image")
async def api_proxy_image(
    url: str = Query(...),
    referer: str = Query(""),
) -> Response:
    """Proxies preview thumbnails with domain Referer & Cookie so Pixiv/DMM previews load cleanly."""
    settings = load_settings()
    cookie_header = await session_manager.extract_cookies_for_url(referer or url)
    headers = session_manager.build_download_headers(
        image_url=url,
        source_page_url=referer,
        cookie_header=cookie_header,
        user_agent=settings.user_agent,
    )
    async with httpx.AsyncClient(follow_redirects=True, timeout=20.0) as client:
        try:
            resp = await client.get(url, headers=headers)
            resp.raise_for_status()
            return Response(
                content=resp.content,
                media_type=resp.headers.get("content-type", "image/jpeg"),
                headers={"Cache-Control": "public, max-age=600"},
            )
        except Exception as exc:
            raise HTTPException(status_code=502, detail=f"圖片預覽載入失敗: {exc}")


@app.get("/api/history")
async def api_get_history() -> list[dict[str, Any]]:
    return load_history()


@app.delete("/api/history")
async def api_clear_history() -> dict[str, str]:
    save_history([])
    return {"status": "cleared"}


@app.get("/api/backup/export")
async def api_export_backup(include_cookies: bool = Query(False)) -> dict[str, Any]:
    return export_backup(include_cookies=include_cookies)


@app.post("/api/backup/import")
async def api_import_backup(payload: dict[str, Any]) -> dict[str, Any]:
    return import_backup(payload)


WEB_DIR = DESKTOP_ROOT / "web"
if WEB_DIR.exists():
    app.mount("/", StaticFiles(directory=str(WEB_DIR), html=True), name="web")
