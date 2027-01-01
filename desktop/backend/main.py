from __future__ import annotations

import asyncio
import os
import uuid
from pathlib import Path
from typing import Any

import httpx
from fastapi import FastAPI, HTTPException, Query, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, Response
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
from .downloader import (
    download_images,
    retry_single_failed_image,
    sanitize_folder_name,
)
from .history_backup import (
    add_history_record,
    export_backup,
    import_backup,
    load_history,
    save_history,
)
from .parser.extractor import extract_images_from_url
from .pdf_merger import (
    get_cached_cover_for_pdf,
    inspect_pdf,
    merge_images_to_pdf,
    merge_pdfs_with_bookmarks,
)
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
    pdf_quality_mode: str | None = None


class RetrySingleImageRequest(BaseModel):
    index: int
    url: str
    referer: str = ""


class LoginWindowRequest(BaseModel):
    url: str


class ManualCookieRequest(BaseModel):
    domain: str
    cookie: str


class PdfToolboxInspectRequest(BaseModel):
    paths: list[str]


class PdfToolboxMergeRequest(BaseModel):
    pdf_paths: list[str]
    output_name: str
    output_dir: str | None = None
    delete_originals: bool = False


class OpenFileRequest(BaseModel):
    path: str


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


@app.post("/api/pdf-toolbox/pick-files")
async def api_pick_pdf_files() -> dict[str, list[dict[str, Any]]]:
    def _pick() -> list[str]:
        try:
            import tkinter as tk
            from tkinter import filedialog

            root = tk.Tk()
            root.withdraw()
            root.attributes("-topmost", True)
            files = filedialog.askopenfilenames(
                title="選取要合併的 PDF 檔案",
                filetypes=[("PDF 檔案", "*.pdf")],
            )
            root.destroy()
            return list(files or [])
        except Exception:
            return []

    paths = await asyncio.to_thread(_pick)
    inspected = [await asyncio.to_thread(inspect_pdf, p) for p in paths]
    return {"files": inspected}


@app.post("/api/pdf-toolbox/inspect")
async def api_inspect_pdfs(req: PdfToolboxInspectRequest) -> dict[str, list[dict[str, Any]]]:
    inspected = [await asyncio.to_thread(inspect_pdf, p) for p in req.paths]
    return {"files": inspected}


@app.post("/api/pdf-toolbox/merge")
async def api_merge_pdfs(req: PdfToolboxMergeRequest) -> dict[str, Any]:
    settings = load_settings()
    out_dir = Path(req.output_dir or settings.output_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    clean_name = sanitize_folder_name(req.output_name or "ComicVault_Merged")
    if not clean_name.lower().endswith(".pdf"):
        clean_name += ".pdf"
    output_pdf_path = str(out_dir / clean_name)

    try:
        result = await asyncio.to_thread(
            merge_pdfs_with_bookmarks,
            req.pdf_paths,
            output_pdf_path,
            req.delete_originals,
        )
        add_history_record(
            url=f"local://merged/{clean_name}",
            title=Path(clean_name).stem,
            image_count=result["page_count"],
            output_path=result["output_path"],
            output_mode="pdf",
            page_count=result["page_count"],
            file_size=result["file_size"],
        )
        return result
    except Exception as exc:
        raise HTTPException(status_code=400, detail=str(exc))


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
            "status": "queued",
            "already_downloaded": url in history_urls,
            "skip_preview": skip_preview,
            "pages_crawled": 0,
            "images": [],
            "failed_items": [],
            "target_dir": "",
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
    override_pdf_quality: str | None = None,
) -> None:
    task["status"] = "downloading"
    task["error"] = ""
    task["failed_items"] = []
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
            concurrency=settings.concurrency,
            request_delay_sec=settings.request_delay_sec,
            on_progress=on_prog,
        )
        task["target_dir"] = dl["target_dir"]
        task["failed_items"] = dl["failed_items"]

        output_mode = override_output_mode or settings.output_mode
        pdf_quality = override_pdf_quality or settings.pdf_quality_mode
        final_output = dl["target_dir"]
        page_count = dl["success_count"]
        file_size = 0

        if output_mode == "pdf" and dl["downloaded_files"]:
            task["status"] = "merging"
            await hub.broadcast({"type": "task_update", "task": task})
            pdf_name = f"{sanitize_folder_name(task['title'])}.pdf"
            pdf_path = str(Path(settings.output_dir) / pdf_name)
            pdf_info = await asyncio.to_thread(
                merge_images_to_pdf,
                dl["downloaded_files"],
                pdf_path,
                settings.delete_temp_after_pdf,
                pdf_quality,
                settings.pdf_optimized_width,
            )
            final_output = pdf_info["pdf_path"]
            page_count = pdf_info["page_count"]
            file_size = pdf_info["file_size"]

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
                page_count=page_count,
                file_size=file_size,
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
    asyncio.create_task(
        _download_single_task(task, settings, req.output_mode, req.pdf_quality_mode)
    )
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


@app.post("/api/tasks/{task_id}/retry-image")
async def api_retry_single_image(task_id: str, req: RetrySingleImageRequest) -> dict[str, Any]:
    task = TASKS.get(task_id)
    if not task:
        raise HTTPException(status_code=404, detail="找不到指定任務")
    settings = load_settings()
    target_dir = task.get("target_dir") or settings.output_dir
    saved, err = await retry_single_failed_image(
        target_dir=target_dir,
        seq_index=req.index,
        img_url=req.url,
        referer=req.referer,
        source_url=task["url"],
        cookie_header=task.get("cookie_header", ""),
        user_agent=settings.user_agent,
    )
    if saved:
        task["failed_items"] = [f for f in task.get("failed_items", []) if f["index"] != req.index]
        task["success_count"] = int(task.get("success_count", 0)) + 1
        task["fail_count"] = len(task["failed_items"])
        await hub.broadcast({"type": "task_update", "task": task})
        return {"status": "ok", "saved_path": saved}
    raise HTTPException(status_code=502, detail=f"補抓失敗：{err}")


@app.get("/api/proxy-image")
async def api_proxy_image(
    url: str = Query(...),
    referer: str = Query(""),
) -> Response:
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


@app.get("/api/bookshelf")
async def api_get_bookshelf() -> list[dict[str, Any]]:
    """Returns downloaded PDFs & history items with page count, size, and cover availability."""
    settings = load_settings()
    records = load_history()
    seen_paths: set[str] = set()
    shelf: list[dict[str, Any]] = []

    for r in records:
        out_path = r.get("output_path") or ""
        p = Path(out_path) if out_path else None
        is_pdf = bool(p and p.suffix.lower() == ".pdf" and p.exists())
        if is_pdf and p:
            seen_paths.add(str(p.resolve()))
            info = await asyncio.to_thread(inspect_pdf, str(p))
            shelf.append(
                {
                    "title": r.get("title") or p.stem,
                    "url": r.get("url") or "",
                    "output_path": str(p),
                    "is_pdf": True,
                    "page_count": info["page_count"] or r.get("page_count") or r.get("image_count", 0),
                    "file_size": info["file_size"],
                    "downloaded_at": r.get("downloaded_at", ""),
                }
            )
        else:
            shelf.append(
                {
                    "title": r.get("title") or out_path,
                    "url": r.get("url") or "",
                    "output_path": out_path,
                    "is_pdf": False,
                    "page_count": r.get("image_count", 0),
                    "file_size": r.get("file_size", 0),
                    "downloaded_at": r.get("downloaded_at", ""),
                }
            )

    # Also scan output_dir for any local PDFs not yet in history
    out_dir = Path(settings.output_dir)
    if out_dir.exists():
        for pdf_file in sorted(out_dir.glob("*.pdf"), key=lambda x: x.stat().st_mtime, reverse=True):
            resolved = str(pdf_file.resolve())
            if resolved not in seen_paths:
                info = await asyncio.to_thread(inspect_pdf, str(pdf_file))
                shelf.append(
                    {
                        "title": pdf_file.stem,
                        "url": "",
                        "output_path": str(pdf_file),
                        "is_pdf": True,
                        "page_count": info["page_count"],
                        "file_size": info["file_size"],
                        "downloaded_at": "",
                    }
                )
    return shelf


@app.get("/api/bookshelf/cover")
async def api_bookshelf_cover(path: str = Query(...)) -> Response:
    cover = await asyncio.to_thread(get_cached_cover_for_pdf, path)
    if cover and cover.exists():
        return FileResponse(str(cover), media_type="image/jpeg")
    raise HTTPException(status_code=404, detail="無封面縮圖")


@app.post("/api/bookshelf/open")
async def api_bookshelf_open(req: OpenFileRequest) -> dict[str, str]:
    p = Path(req.path)
    if not p.exists():
        raise HTTPException(status_code=404, detail="找不到檔案或資料夾")
    try:
        os.startfile(str(p))  # type: ignore[attr-defined]
        return {"status": "opened"}
    except Exception as exc:
        raise HTTPException(status_code=500, detail=str(exc))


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
