from __future__ import annotations

import re
from urllib.parse import parse_qs, urlencode, urljoin, urlparse, urlunparse


NEXT_LINK_JS = """
() => {
    const linkRel = document.querySelector('link[rel="next"]');
    if (linkRel && linkRel.href) return linkRel.href;

    const aRel = document.querySelector('a[rel="next"]');
    if (aRel && aRel.href) return aRel.href;

    const nextPatterns = [
        /^下一[頁页]$/i,
        /^次へ$/i,
        /^next(\\s*page)?$/i,
        /^>$/,
        /^»$/,
        /^→$/
    ];
    const anchors = Array.from(document.querySelectorAll('a[href]'));
    for (const a of anchors) {
        const text = (a.innerText || a.textContent || '').trim();
        const aria = (a.getAttribute('aria-label') || '').trim();
        const title = (a.getAttribute('title') || '').trim();
        const cls = (a.className || '').toString().toLowerCase();
        if (
            nextPatterns.some(p => p.test(text) || p.test(aria) || p.test(title)) ||
            /\\bnext\\b/.test(cls)
        ) {
            if (a.href && !a.href.startsWith('javascript:')) {
                return a.href;
            }
        }
    }
    return null;
}
"""


def guess_next_page_by_url(current_url: str) -> str | None:
    """Fallback heuristic for URLs containing explicit page query or /page/N segment."""
    parsed = urlparse(current_url)
    qs = parse_qs(parsed.query, keep_blank_values=True)
    for key in ("page", "p", "pg"):
        if key in qs and qs[key] and qs[key][0].isdigit():
            next_num = int(qs[key][0]) + 1
            qs[key] = [str(next_num)]
            new_query = urlencode(qs, doseq=True)
            return urlunparse(parsed._replace(query=new_query))

    match = re.search(r"(/page/)(\d+)(/?$)", parsed.path, re.IGNORECASE)
    if match:
        next_num = int(match.group(2)) + 1
        new_path = (
            parsed.path[: match.start(2)]
            + str(next_num)
            + parsed.path[match.end(2) :]
        )
        return urlunparse(parsed._replace(path=new_path))

    return None


def resolve_next_url(current_url: str, detected_href: str | None) -> str | None:
    if detected_href:
        resolved = urljoin(current_url, detected_href)
        if resolved != current_url:
            return resolved
    return None
