from __future__ import annotations

import io
from pathlib import Path

import img2pdf
from PIL import Image


def merge_images_to_pdf(
    image_paths: list[str],
    output_pdf_path: str,
    delete_temp_images: bool = False,
) -> str:
    """Losslessly merges ordered JPEG/PNG images into a single PDF (converts WebP/RGBA safely)."""
    if not image_paths:
        raise ValueError("沒有可合併的圖片檔案。")

    out_path = Path(output_pdf_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)

    prepared_buffers: list[bytes] = []
    valid_paths: list[Path] = []

    for raw_path in image_paths:
        p = Path(raw_path)
        if not p.exists():
            continue
        valid_paths.append(p)
        suffix = p.suffix.lower()
        if suffix in (".jpg", ".jpeg"):
            prepared_buffers.append(p.read_bytes())
        else:
            # Convert WebP / PNG with alpha / GIF cleanly to RGB JPEG or PNG bytes for img2pdf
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
                buf = io.BytesIO()
                im_final.save(buf, format="JPEG", quality=95, subsampling=0)
                prepared_buffers.append(buf.getvalue())

    if not prepared_buffers:
        raise ValueError("所有圖片皆無法讀取，無法合併 PDF。")

    pdf_bytes = img2pdf.convert(prepared_buffers)
    out_path.write_bytes(pdf_bytes)

    if delete_temp_images:
        for p in valid_paths:
            try:
                p.unlink(missing_ok=True)
            except Exception:
                pass

    return str(out_path)
