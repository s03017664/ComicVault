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
from .parser.pagination import expand_page_template
from .pdf_merger import (
    inspect_pdf,
    merge_batch_chapters_to_single_pdf,
    merge_images_to_pdf,
    merge_pdfs_with_bookmarks,
    render_pdf_thumbnail,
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


@app.middleware("http")
async def no_cache_frontend_assets(request, call_next):
    response = await call_next(request)
    path = request.url.path.lower()
    if path == "/" or path.endswith((".html", ".js", ".css", ".json")):
        response.headers["Cache-Control"] = "no-cache, no-store, must-revalidate"
    return response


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
TASK_ORDER: list[str] = []


def ordered_tasks() -> list[dict[str, Any]]:
    return [TASKS[tid] for tid in TASK_ORDER if tid in TASKS]


class EnqueueRequest(BaseModel):
    urls: list[str]
    skip_preview: bool | None = None
    output_mode: str | None = None
    pdf_batch_mode: str | None = None  # "individual" | "combined"
    combined_pdf_name: str | None = None
    delete_temp_after_pdf: bool | None = None


class EnqueueTemplateRequest(BaseModel):
    template_url: str
    start_page: int = 1
    end_page: int = 10
    skip_preview: bool | None = None
    output_mode: str | None = None
    delete_temp_after_pdf: bool | None = None


class DownloadConfirmRequest(BaseModel):
    task_id: str
    selected_urls: list[str] | None = None
    output_mode: str | None = None
    pdf_quality_mode: str | None = None


class ReorderTasksRequest(BaseModel):
    task_ids: list[str]


class ToggleTaskIncludeRequest(BaseModel):
    include_in_merge: bool


class CombineTasksRequest(BaseModel):
    task_ids: list[str]
    output_name: str
    pdf_quality_mode: str | None = None
    delete_temp_files: bool = False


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


@app.get("/api/pdf/thumbnail")
async def api_pdf_thumbnail(
    path: str = Query(...),
    size: str = Query("thumb"),
) -> Response:
    """Renders & caches first page of a PDF via PyMuPDF (thumb or large preview)."""
    thumb = await asyncio.to_thread(render_pdf_thumbnail, path, size)
    if thumb and thumb.exists():
        return FileResponse(
            str(thumb),
            media_type="image/jpeg",
            headers={"Cache-Control": "public, max-age=3600"},
        )
    raise HTTPException(status_code=404, detail="無法產生 PDF 封面縮圖")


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
    return ordered_tasks()


@app.delete("/api/tasks")
async def api_clear_tasks() -> dict[str, str]:
    TASKS.clear()
    TASK_ORDER.clear()
    await hub.broadcast({"type": "tasks_updated", "tasks": []})
    return {"status": "cleared"}


@app.post("/api/tasks/reorder")
async def api_reorder_tasks(req: ReorderTasksRequest) -> list[dict[str, Any]]:
    valid = [tid for tid in req.task_ids if tid in TASKS]
    remaining = [tid for tid in TASK_ORDER if tid not in valid and tid in TASKS]
    TASK_ORDER[:] = valid + remaining
    tasks = ordered_tasks()
    await hub.broadcast({"type": "tasks_updated", "tasks": tasks})
    return tasks


@app.patch("/api/tasks/{task_id}/include")
async def api_toggle_task_include(task_id: str, req: ToggleTaskIncludeRequest) -> dict[str, Any]:
    task = TASKS.get(task_id)
    if not task:
        raise HTTPException(status_code=404, detail="找不到指定任務")
    task["include_in_merge"] = req.include_in_merge
    await hub.broadcast({"type": "task_update", "task": task})
    return task


@app.post("/api/tasks/combine-pdf")
async def api_combine_tasks_pdf(req: CombineTasksRequest) -> dict[str, Any]:
    """Combines selected downloaded queue tasks in exact order into one single PDF with chapter bookmarks."""
    settings = load_settings()
    target_ids = [tid for tid in req.task_ids if tid in TASKS]
    if not target_ids:
        raise HTTPException(status_code=400, detail="請至少勾選一個已完成下載的任務。")

    chapters: list[dict[str, Any]] = []
    for tid in target_ids:
        t = TASKS[tid]
        if t.get("downloaded_files") or (t.get("output_path", "").lower().endswith(".pdf")):
            chapters.append(
                {
                    "title": t.get("title") or t.get("url") or tid,
                    "image_paths": t.get("downloaded_files") or [],
                    "pdf_path": t.get("output_path") if t.get("output_path", "").lower().endswith(".pdf") else "",
                }
            )

    if not chapters:
        raise HTTPException(status_code=400, detail="勾選的任務尚未下載完成，請先完成下載或重試失敗連結。")

    out_dir = Path(settings.output_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    clean_name = sanitize_folder_name(req.output_name or "ComicVault_Batch_Combined")
    if not clean_name.lower().endswith(".pdf"):
        clean_name += ".pdf"
    output_pdf_path = str(out_dir / clean_name)

    try:
        result = await asyncio.to_thread(
            merge_batch_chapters_to_single_pdf,
            chapters,
            output_pdf_path,
            req.pdf_quality_mode or settings.pdf_quality_mode,
            settings.pdf_optimized_width,
            req.delete_temp_files,
        )
        add_history_record(
            url=f"local://batch-combined/{clean_name}",
            title=Path(clean_name).stem,
            image_count=result["page_count"],
            output_path=result["output_path"],
            output_mode="pdf",
            page_count=result["page_count"],
            file_size=result["file_size"],
        )
        await hub.broadcast({"type": "batch_combined", "result": result})
        return result
    except Exception as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.post("/api/tasks/enqueue-template")
async def api_enqueue_template(req: EnqueueTemplateRequest) -> dict[str, Any]:
    """Expands a {page} template URL from start_page..end_page as ONE single comic task."""
    settings = load_settings()
    try:
        expanded_urls = expand_page_template(req.template_url, req.start_page, req.end_page)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))

    skip_preview = (
        req.skip_preview
        if req.skip_preview is not None
        else settings.skip_preview_for_batch
    )
    output_mode = req.output_mode or settings.output_mode
    delete_temp = (
        req.delete_temp_after_pdf
        if req.delete_temp_after_pdf is not None
        else settings.delete_temp_after_pdf
    )

    task_id = uuid.uuid4().hex[:10]
    task = {
        "id": task_id,
        "url": expanded_urls[0],
        "title": f"{req.template_url} ({req.start_page}-{req.end_page} 頁)",
        "status": "queued",
        "already_downloaded": False,
        "skip_preview": skip_preview,
        "include_in_merge": True,
        "explicit_page_urls": expanded_urls,
        "pages_crawled": 0,
        "pages_total_hint": len(expanded_urls),
        "parse_status": "",
        "images": [],
        "downloaded_files": [],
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
    TASK_ORDER.append(task_id)
    await hub.broadcast({"type": "tasks_updated", "tasks": ordered_tasks()})
    asyncio.create_task(
        _process_queued_tasks(
            [task_id],
            output_mode=output_mode,
            pdf_batch_mode="individual",
            delete_temp=delete_temp,
        )
    )
    return task


@app.post("/api/tasks/enqueue")
async def api_enqueue_tasks(req: EnqueueRequest) -> list[dict[str, Any]]:
    settings = load_settings()
    history_urls = {r.get("url") for r in load_history()}
    skip_preview = (
        req.skip_preview
        if req.skip_preview is not None
        else settings.skip_preview_for_batch
    )
    output_mode = req.output_mode or settings.output_mode
    pdf_batch_mode = req.pdf_batch_mode or settings.pdf_batch_mode
    combined_name = (req.combined_pdf_name or "ComicVault_Batch_Combined").strip()
    delete_temp = (
        req.delete_temp_after_pdf
        if req.delete_temp_after_pdf is not None
        else settings.delete_temp_after_pdf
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
            "include_in_merge": True,
            "pages_crawled": 0,
            "images": [],
            "downloaded_files": [],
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
        TASK_ORDER.append(task_id)
        created.append(task)

    await hub.broadcast({"type": "tasks_updated", "tasks": ordered_tasks()})
    asyncio.create_task(
        _process_queued_tasks(
            [t["id"] for t in created],
            output_mode=output_mode,
            pdf_batch_mode=pdf_batch_mode,
            combined_name=combined_name,
            delete_temp=delete_temp,
        )
    )
    return created


async def _process_queued_tasks(
    task_ids: list[str],
    output_mode: str = "folder",
    pdf_batch_mode: str = "individual",
    combined_name: str = "ComicVault_Batch_Combined",
    delete_temp: bool = False,
) -> None:
    settings = load_settings()
    combine_after = output_mode == "pdf" and pdf_batch_mode == "combined"

    for task_id in task_ids:
        task = TASKS.get(task_id)
        if not task:
            continue
        await _parse_single_task(task, settings)
        if task["status"] == "ready_preview" and task.get("skip_preview"):
            # When combining into one PDF at the end, download images first without individual PDF merge
            dl_mode = "folder" if combine_after else output_mode
            await _download_single_task(task, settings, override_output_mode=dl_mode)

    # Auto-combine if all batch tasks succeeded and skip_preview was enabled
    if combine_after and task_ids:
        ready_tasks = [
            TASKS[tid]
            for tid in task_ids
            if tid in TASKS and TASKS[tid].get("include_in_merge", True) and TASKS[tid].get("status") == "done"
        ]
        all_done = len(ready_tasks) == len([tid for tid in task_ids if tid in TASKS and TASKS[tid].get("include_in_merge", True)])
        if ready_tasks and all_done:
            out_dir = Path(settings.output_dir)
            clean_name = sanitize_folder_name(combined_name or "ComicVault_Batch_Combined")
            if not clean_name.lower().endswith(".pdf"):
                clean_name += ".pdf"
            chapters = [
                {
                    "title": t["title"],
                    "image_paths": t.get("downloaded_files") or [],
                    "pdf_path": t.get("output_path") if t.get("output_path", "").lower().endswith(".pdf") else "",
                }
                for t in ready_tasks
            ]
            try:
                result = await asyncio.to_thread(
                    merge_batch_chapters_to_single_pdf,
                    chapters,
                    str(out_dir / clean_name),
                    settings.pdf_quality_mode,
                    settings.pdf_optimized_width,
                    delete_temp,
                )
                add_history_record(
                    url=f"local://batch-combined/{clean_name}",
                    title=Path(clean_name).stem,
                    image_count=result["page_count"],
                    output_path=result["output_path"],
                    output_mode="pdf",
                    page_count=result["page_count"],
                    file_size=result["file_size"],
                )
                await hub.broadcast({"type": "batch_combined", "result": result})
            except Exception as exc:
                await hub.broadcast({"type": "batch_combine_error", "error": str(exc)})


async def _parse_single_task(task: dict[str, Any], settings: AppSettings) -> None:
    task["status"] = "parsing"
    task["error"] = ""
    task["parse_status"] = "正在載入第 1 頁..."
    await hub.broadcast({"type": "task_update", "task": task})

    async def on_parse_prog(cur_page: int, total_hint: int, img_count: int) -> None:
        task["pages_crawled"] = cur_page
        task["pages_total_hint"] = total_hint
        if total_hint > 0:
            task["parse_status"] = f"正在解析第 {cur_page} / {total_hint} 頁，已累計 {img_count} 張圖片"
        else:
            task["parse_status"] = f"正在解析第 {cur_page} 頁，已累計 {img_count} 張圖片"
        await hub.broadcast({"type": "task_update", "task": task})

    try:
        result = await extract_images_from_url(
            url=task["url"],
            max_pages=settings.max_pages,
            request_delay_sec=settings.request_delay_sec,
            min_width=settings.min_image_width,
            min_height=settings.min_image_height,
            user_agent=settings.user_agent,
            on_parse_progress=on_parse_prog,
            explicit_page_urls=task.get("explicit_page_urls"),
        )
        task["title"] = result.get("title") or task["url"]
        task["pages_crawled"] = result.get("pages_crawled", 1)
        task["pages_total_hint"] = result.get("pages_total_hint", task["pages_crawled"])
        task["images"] = result.get("images", [])
        task["cookie_header"] = result.get("cookie_header", "")
        task["progress_total"] = len([i for i in task["images"] if i.get("selected", True)])
        task["parse_status"] = f"解析完成（共 {task['pages_crawled']} 頁，{len(task['images'])} 張圖片）"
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
        task["downloaded_files"] = dl["downloaded_files"]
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
        dl_mode = "folder" if (settings.output_mode == "pdf" and settings.pdf_batch_mode == "combined") else settings.output_mode
        asyncio.create_task(_download_single_task(task, settings, override_output_mode=dl_mode))
    else:
        asyncio.create_task(_process_queued_tasks([task_id], output_mode=settings.output_mode, pdf_batch_mode=settings.pdf_batch_mode))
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
        files = list(task.get("downloaded_files") or [])
        if saved not in files:
            files.append(saved)
            files.sort()
        task["downloaded_files"] = files
        task["success_count"] = len(files)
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
    cover = await asyncio.to_thread(render_pdf_thumbnail, path, "thumb")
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
