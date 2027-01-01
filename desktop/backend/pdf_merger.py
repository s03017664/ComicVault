from __future__ import annotations

import hashlib
import io
import tempfile
from pathlib import Path
from typing import Any

import img2pdf
from PIL import Image
from pypdf import PdfReader, PdfWriter

from .config import COVERS_DIR, ensure_data_dirs


def _thumbnail_cache_path(pdf_path: str, size_key: str) -> Path:
    ensure_data_dirs()
    p = Path(pdf_path)
    try:
        stat = p.stat()
        fingerprint = f"{p.resolve()}|{stat.st_mtime_ns}|{stat.st_size}|{size_key}"
    except Exception:
        fingerprint = f"{pdf_path}|{size_key}"
    digest = hashlib.sha1(fingerprint.encode("utf-8")).hexdigest()[:20]
    return COVERS_DIR / f"{digest}_{size_key}.jpg"


def render_pdf_thumbnail(pdf_path: str, size: str = "thumb") -> Path | None:
    """Renders and caches page 0 of a PDF as JPEG using PyMuPDF (fitz) with pypdf fallback."""
    p = Path(pdf_path)
    if not p.exists() or not p.is_file():
        return None

    size_key = "large" if size == "large" else "thumb"
    target_w = 960 if size_key == "large" else 220
    quality = 88 if size_key == "large" else 82

    cache_file = _thumbnail_cache_path(str(p), size_key)
    if cache_file.exists():
        return cache_file

    # Primary: PyMuPDF renders any PDF page (images, vectors, text) accurately & fast
    try:
        import pymupdf

        with pymupdf.open(str(p)) as doc:
            if doc.page_count > 0:
                page = doc.load_page(0)
                rect = page.rect
                scale = target_w / max(1.0, float(rect.width))
                scale = max(0.15, min(scale, 3.0))
                pix = page.get_pixmap(matrix=pymupdf.Matrix(scale, scale), alpha=False)
                img = Image.frombytes("RGB", [pix.width, pix.height], pix.samples)
                img.save(cache_file, format="JPEG", quality=quality, optimize=True)
                return cache_file
    except Exception:
        pass

    # Fallback: extract first embedded image via pypdf
    try:
        reader = PdfReader(str(p))
        if reader.pages and reader.pages[0].images:
            img_obj = next(iter(reader.pages[0].images))
            with Image.open(io.BytesIO(img_obj.data)) as im:
                im_rgb = im.convert("RGB")
                im_rgb.thumbnail((target_w, int(target_w * 1.6)), Image.Resampling.LANCZOS)
                im_rgb.save(cache_file, format="JPEG", quality=quality)
            return cache_file
    except Exception:
        pass

    return None


def get_cached_cover_for_pdf(pdf_path: str) -> Path | None:
    return render_pdf_thumbnail(pdf_path, size="thumb")


def _prepare_image_buffers(
    image_paths: list[str],
    quality_mode: str = "lossless",
    optimized_width: int = 1600,
) -> tuple[list[bytes], list[Path]]:
    prepared_buffers: list[bytes] = []
    valid_paths: list[Path] = []
    optimized = quality_mode == "optimized"
    target_w = max(600, int(optimized_width or 1600))

    for raw_path in image_paths:
        p = Path(raw_path)
        if not p.exists():
            continue
        valid_paths.append(p)
        suffix = p.suffix.lower()

        if not optimized and suffix in (".jpg", ".jpeg"):
            prepared_buffers.append(p.read_bytes())
        else:
            with Image.open(p) as im:
                if im.mode in ("RGBA", "LA", "P"):
                    rgb = Image.new("RGB", im.size, (255, 255, 255))
                    rgba = im.convert("RGBA")
                    rgb.paste(rgba, mask=rgba.split()[-1])
                    im_final = rgb
                elif im.mode != "RGB":
                    im_final = im.convert("RGB")
                else:
                    im_final = im

                if optimized and im_final.width > target_w:
                    ratio = target_w / float(im_final.width)
                    new_h = max(1, int(im_final.height * ratio))
                    im_final = im_final.resize((target_w, new_h), Image.Resampling.LANCZOS)

                buf = io.BytesIO()
                if optimized:
                    im_final.save(buf, format="JPEG", quality=85, optimize=True)
                else:
                    im_final.save(buf, format="JPEG", quality=95, subsampling=0)
                prepared_buffers.append(buf.getvalue())

    return prepared_buffers, valid_paths


def merge_images_to_pdf(
    image_paths: list[str],
    output_pdf_path: str,
    delete_temp_images: bool = False,
    quality_mode: str = "lossless",
    optimized_width: int = 1600,
) -> dict[str, Any]:
    if not image_paths:
        raise ValueError("沒有可合併的圖片檔案。")

    out_path = Path(output_pdf_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)

    prepared_buffers, valid_paths = _prepare_image_buffers(
        image_paths, quality_mode=quality_mode, optimized_width=optimized_width
    )
    if not prepared_buffers:
        raise ValueError("所有圖片皆無法讀取，無法合併 PDF。")

    pdf_bytes = img2pdf.convert(prepared_buffers)
    out_path.write_bytes(pdf_bytes)

    render_pdf_thumbnail(str(out_path), size="thumb")

    if delete_temp_images:
        for p in valid_paths:
            try:
                p.unlink(missing_ok=True)
            except Exception:
                pass

    return {
        "pdf_path": str(out_path),
        "page_count": len(prepared_buffers),
        "file_size": out_path.stat().st_size if out_path.exists() else 0,
    }


def merge_batch_chapters_to_single_pdf(
    chapters: list[dict[str, Any]],
    output_pdf_path: str,
    quality_mode: str = "lossless",
    optimized_width: int = 1600,
    delete_temp_files: bool = False,
) -> dict[str, Any]:
    """
    Combines multiple downloaded tasks into ONE single PDF with chapter Outline bookmarks.
    Each chapter dict has: {title: str, image_paths: list[str], pdf_path: str}
    """
    if not chapters:
        raise ValueError("沒有可合併的任務章節。")

    out_path = Path(output_pdf_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)

    writer = PdfWriter()
    total_pages = 0
    bookmarks: list[dict[str, Any]] = []
    temp_files_to_clean: list[Path] = []
    source_files_to_clean: list[Path] = []

    try:
        for chap in chapters:
            chap_title = (chap.get("title") or "Chapter").strip()
            chap_pdf = chap.get("pdf_path") or ""
            chap_images = chap.get("image_paths") or []

            src_pdf_path: Path | None = None
            if chap_pdf and Path(chap_pdf).exists() and Path(chap_pdf).suffix.lower() == ".pdf":
                src_pdf_path = Path(chap_pdf)
                source_files_to_clean.append(src_pdf_path)
            elif chap_images:
                buffers, valid_imgs = _prepare_image_buffers(
                    chap_images, quality_mode=quality_mode, optimized_width=optimized_width
                )
                if buffers:
                    tmp = tempfile.NamedTemporaryFile(delete=False, suffix=".pdf")
                    tmp.write(img2pdf.convert(buffers))
                    tmp.close()
                    src_pdf_path = Path(tmp.name)
                    temp_files_to_clean.append(src_pdf_path)
                    source_files_to_clean.extend(valid_imgs)

            if not src_pdf_path or not src_pdf_path.exists():
                continue

            reader = PdfReader(str(src_pdf_path))
            page_count = len(reader.pages)
            if page_count == 0:
                continue

            start_page = total_pages + 1
            writer.append(str(src_pdf_path), outline_item=chap_title)
            bookmarks.append({"title": chap_title, "page": start_page, "pages": page_count})
            total_pages += page_count

        if total_pages == 0:
            raise ValueError("選取的任務中沒有可合併的頁面，請確認任務已完成下載。")

        with out_path.open("wb") as f:
            writer.write(f)
    finally:
        writer.close()
        for tmp in temp_files_to_clean:
            try:
                tmp.unlink(missing_ok=True)
            except Exception:
                pass

    render_pdf_thumbnail(str(out_path), size="thumb")

    if delete_temp_files:
        resolved_out = out_path.resolve()
        for src in source_files_to_clean:
            try:
                if src.exists() and src.resolve() != resolved_out:
                    src.unlink(missing_ok=True)
            except Exception:
                pass

    return {
        "output_path": str(out_path),
        "page_count": total_pages,
        "file_size": out_path.stat().st_size if out_path.exists() else 0,
        "bookmarks": bookmarks,
    }


def inspect_pdf(path: str) -> dict[str, Any]:
    p = Path(path)
    if not p.exists() or not p.is_file():
        return {"path": path, "name": p.name, "exists": False, "page_count": 0, "file_size": 0}
    try:
        reader = PdfReader(str(p))
        page_count = len(reader.pages)
    except Exception:
        page_count = 0
    return {
        "path": str(p),
        "name": p.name,
        "exists": True,
        "page_count": page_count,
        "file_size": p.stat().st_size,
    }


def merge_pdfs_with_bookmarks(
    pdf_paths: list[str],
    output_pdf_path: str,
    delete_originals: bool = False,
) -> dict[str, Any]:
    valid_paths = [Path(p) for p in pdf_paths if Path(p).exists() and Path(p).is_file()]
    if len(valid_paths) < 2:
        raise ValueError("請至少選取兩個有效的 PDF 檔案進行合併。")

    out_path = Path(output_pdf_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)

    writer = PdfWriter()
    total_pages = 0
    bookmarks: list[dict[str, Any]] = []

    for src in valid_paths:
        chapter_title = src.stem
        start_page = total_pages
        reader = PdfReader(str(src))
        count = len(reader.pages)
        writer.append(str(src), outline_item=chapter_title)
        bookmarks.append({"title": chapter_title, "page": start_page + 1, "pages": count})
        total_pages += count

    with out_path.open("wb") as f:
        writer.write(f)
    writer.close()

    render_pdf_thumbnail(str(out_path), size="thumb")

    deleted_count = 0
    if delete_originals:
        resolved_out = out_path.resolve()
        for src in valid_paths:
            if src.resolve() != resolved_out:
                try:
                    src.unlink(missing_ok=True)
                    deleted_count += 1
                except Exception:
                    pass

    return {
        "output_path": str(out_path),
        "page_count": total_pages,
        "file_size": out_path.stat().st_size if out_path.exists() else 0,
        "bookmarks": bookmarks,
        "deleted_originals": deleted_count,
    }
