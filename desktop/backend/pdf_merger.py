from __future__ import annotations

import hashlib
import io
from pathlib import Path
from typing import Any

import img2pdf
from PIL import Image
from pypdf import PdfReader, PdfWriter

from .config import COVERS_DIR, ensure_data_dirs


def save_cover_thumbnail(first_image_path: str, target_pdf_path: str) -> str:
    """Generates and caches a compact cover thumbnail JPEG for bookshelf display."""
    ensure_data_dirs()
    key = hashlib.sha1(str(Path(target_pdf_path).resolve()).encode("utf-8")).hexdigest()[:16]
    cover_file = COVERS_DIR / f"{key}.jpg"
    try:
        with Image.open(first_image_path) as im:
            im_rgb = im.convert("RGB")
            im_rgb.thumbnail((360, 520), Image.Resampling.LANCZOS)
            im_rgb.save(cover_file, format="JPEG", quality=82)
        return str(cover_file)
    except Exception:
        return ""


def get_cached_cover_for_pdf(pdf_path: str) -> Path | None:
    """Returns cached cover JPEG or extracts first embedded image from PDF if available."""
    ensure_data_dirs()
    resolved = str(Path(pdf_path).resolve())
    key = hashlib.sha1(resolved.encode("utf-8")).hexdigest()[:16]
    cover_file = COVERS_DIR / f"{key}.jpg"
    if cover_file.exists():
        return cover_file

    p = Path(pdf_path)
    if not p.exists():
        return None
    try:
        reader = PdfReader(str(p))
        if reader.pages and reader.pages[0].images:
            img_obj = next(iter(reader.pages[0].images))
            with Image.open(io.BytesIO(img_obj.data)) as im:
                im_rgb = im.convert("RGB")
                im_rgb.thumbnail((360, 520), Image.Resampling.LANCZOS)
                im_rgb.save(cover_file, format="JPEG", quality=82)
            return cover_file
    except Exception:
        pass
    return None


def merge_images_to_pdf(
    image_paths: list[str],
    output_pdf_path: str,
    delete_temp_images: bool = False,
    quality_mode: str = "lossless",
    optimized_width: int = 1600,
) -> dict[str, Any]:
    """
    Merges ordered images into a single PDF.
    - lossless: keeps original JPEG bytes losslessly, converts non-JPEG cleanly at high quality.
    - optimized: unifies page width (default 1600px) and compresses to 85% JPEG for smooth reading.
    """
    if not image_paths:
        raise ValueError("沒有可合併的圖片檔案。")

    out_path = Path(output_pdf_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)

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

    if not prepared_buffers:
        raise ValueError("所有圖片皆無法讀取，無法合併 PDF。")

    pdf_bytes = img2pdf.convert(prepared_buffers)
    out_path.write_bytes(pdf_bytes)

    cover_path = save_cover_thumbnail(str(valid_paths[0]), str(out_path)) if valid_paths else ""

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
        "cover_path": cover_path,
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
    """Losslessly merges multiple PDFs in custom order and adds chapter bookmarks by filename."""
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

    # Copy/generate cover from first PDF
    get_cached_cover_for_pdf(str(out_path))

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
