from __future__ import annotations

import re
from urllib.parse import parse_qs, urlencode, urljoin, urlparse, urlunparse


DETECT_PAGINATION_PLAN_JS = """
() => {
    let maxPage = 0;
    const pageUrls = {};
    let patternPrefix = null;
    let patternSuffix = null;

    const currentUrlObj = new URL(window.location.href);
    const currentQuery = currentUrlObj.search || '';
    const currentId = currentUrlObj.searchParams.get('id') || '';

    // 1. Priority: Scan <select> dropdowns ("跳到頁數" etc.) for exact totalPages
    for (const sel of document.querySelectorAll('select')) {
        const meta = (
            (sel.name || '') + ' ' + (sel.id || '') + ' ' + (sel.className || '') + ' ' +
            (sel.getAttribute('aria-label') || '') + ' ' +
            (sel.parentElement ? (sel.parentElement.innerText || '').slice(0, 80) : '')
        ).toLowerCase();
        const opts = Array.from(sel.options || []);
        const numericOpts = opts.filter(o => /^\\s*(第?\\s*)?\\d+(\\s*[頁页])?\\s*$/.test((o.text || o.value || '').trim()));
        if ((opts.length >= 2 && numericOpts.length >= Math.max(2, opts.length * 0.7)) || /跳到|頁|页|page|goto/.test(meta)) {
            if (opts.length > maxPage) maxPage = opts.length;
            for (const o of opts) {
                const mText = (o.text || '').trim().match(/(\\d+)/);
                const mVal = (o.value || '').trim().match(/^(\\d+)$/);
                const n = mVal ? parseInt(mVal[1], 10) : (mText ? parseInt(mText[1], 10) : 0);
                if (n > maxPage && n <= 2000) maxPage = n;
                if (n > 0 && /^(https?:\\/\\/|\\/)/i.test((o.value || '').trim())) {
                    try {
                        pageUrls[String(n)] = new URL(o.value.trim(), window.location.href).href;
                    } catch (e) {}
                }
            }
        }
    }

    // 2. Scan ALL <a> links for numeric page links (e.g. 1 2 3 4 5 6 7 ... 13 >)
    for (const a of document.querySelectorAll('a[href]')) {
        const rawHref = (a.getAttribute('href') || '').trim();
        if (!rawHref || rawHref === '#' || rawHref.toLowerCase().startsWith('javascript:')) continue;
        let absHref = '';
        try {
            absHref = new URL(rawHref, window.location.href).href;
        } catch (e) {
            continue;
        }
        const txt = (a.innerText || a.textContent || '').trim();
        const u = new URL(absHref);
        if (u.origin !== currentUrlObj.origin) continue;

        const sameId = !currentId || u.searchParams.get('id') === currentId;
        const pathMatch = u.pathname.match(/^(.*\\/)(\\d+)\\/?$/);

        if (pathMatch && sameId) {
            const pNum = parseInt(pathMatch[2], 10);
            if (pNum >= 1 && pNum <= 2000) {
                if (pNum > maxPage) maxPage = pNum;
                pageUrls[String(pNum)] = absHref;
                if (!patternPrefix) {
                    patternPrefix = u.origin + pathMatch[1];
                    patternSuffix = u.search || '';
                }
            }
        } else if (/^\\d{1,4}$/.test(txt) && sameId) {
            const pNum = parseInt(txt, 10);
            if (pNum >= 1 && pNum <= 2000) {
                if (pNum > maxPage) maxPage = pNum;
                if (!pageUrls[String(pNum)]) pageUrls[String(pNum)] = absHref;
            }
        }
    }

    // 3. Scan pagination containers ignoring "..." to catch plain-text max page numbers
    const pagContainers = Array.from(document.querySelectorAll(
        'nav, .pagination, .pager, .pages, .page-nav, .page-numbers, [class*="paginat"], [class*="pager"], [id*="pag"]'
    ));
    for (const root of pagContainers) {
        for (const el of root.querySelectorAll('a, button, span, li')) {
            const t = (el.innerText || el.textContent || '').trim();
            if (/^\\d{1,4}$/.test(t)) {
                const n = parseInt(t, 10);
                if (n > maxPage && n <= 2000) maxPage = n;
            }
        }
    }

    // 4. Fallback: inspect current URL if it ends with /{num}
    if (!patternPrefix) {
        const curMatch = currentUrlObj.pathname.match(/^(.*\\/)(\\d+)\\/?$/);
        if (curMatch) {
            patternPrefix = currentUrlObj.origin + curMatch[1];
            patternSuffix = currentQuery;
        }
    }

    return {
        totalPages: maxPage,
        pageUrls,
        patternPrefix,
        patternSuffix
    };
}
"""


ADVANCE_PAGINATION_JS = """
() => {
    const isDisabled = (el) => {
        if (!el) return true;
        if (el.disabled) return true;
        if (el.getAttribute('aria-disabled') === 'true') return true;
        const cls = (el.className || '').toString().toLowerCase();
        if (/\\b(disabled|inactive|is-disabled)\\b/.test(cls)) return true;
        const parentCls = (el.parentElement && el.parentElement.className ? el.parentElement.className.toString().toLowerCase() : '');
        if (/\\b(disabled|is-disabled)\\b/.test(parentCls)) return true;
        const style = window.getComputedStyle(el);
        if (style.display === 'none' || style.visibility === 'hidden' || style.pointerEvents === 'none') return true;
        return false;
    };

    const getNavigableHref = (el) => {
        if (!el) return null;
        const tag = (el.tagName || '').toUpperCase();
        const a = tag === 'A' ? el : el.querySelector && el.querySelector('a[href]');
        if (!a) return null;
        const raw = (a.getAttribute('href') || '').trim();
        if (!raw || raw === '#' || raw.toLowerCase().startsWith('javascript:')) return null;
        try {
            const abs = new URL(raw, window.location.href).href;
            if (abs === window.location.href) return null;
            return abs;
        } catch (e) {
            return null;
        }
    };

    const linkRel = document.querySelector('link[rel="next"]');
    if (linkRel && linkRel.href && linkRel.href !== window.location.href) {
        return { action: 'navigate', url: linkRel.href, reason: 'link-rel-next' };
    }
    const aRel = document.querySelector('a[rel="next"]');
    if (aRel && !isDisabled(aRel)) {
        const href = getNavigableHref(aRel);
        if (href) return { action: 'navigate', url: href, reason: 'a-rel-next' };
        aRel.click();
        return { action: 'clicked', url: null, reason: 'a-rel-next-click' };
    }

    const nextTextPatterns = [
        /^下一[頁页]$/i,
        /下一[頁页]/i,
        /^次へ$/,
        /^next(\\s*page)?$/i,
        /^>$/,
        /^›$/,
        /^»$/,
        /^→$/
    ];
    for (const el of document.querySelectorAll('a, button, [role="button"]')) {
        if (isDisabled(el)) continue;
        const text = (el.innerText || el.textContent || '').trim();
        const aria = (el.getAttribute('aria-label') || '').trim();
        const title = (el.getAttribute('title') || '').trim();
        const cls = (el.className || '').toString().toLowerCase();
        const matched =
            nextTextPatterns.some(p => p.test(text) || p.test(aria) || p.test(title)) ||
            (/\\bnext\\b/.test(cls) && !/\\bprev\\b/.test(cls) && text.length <= 20);
        if (!matched) continue;
        const href = getNavigableHref(el);
        if (href) return { action: 'navigate', url: href, reason: 'next-btn-href' };
        el.click();
        return { action: 'clicked', url: null, reason: 'next-btn-click' };
    }

    for (const sel of document.querySelectorAll('select')) {
        if (isDisabled(sel)) continue;
        const opts = Array.from(sel.options || []);
        if (opts.length < 2) continue;
        const meta = (
            (sel.name || '') + ' ' + (sel.id || '') + ' ' + (sel.className || '') + ' ' +
            (sel.getAttribute('aria-label') || '') + ' ' +
            (sel.parentElement ? (sel.parentElement.innerText || '').slice(0, 80) : '')
        ).toLowerCase();
        const numericOpts = opts.filter(o => /^\\s*(第?\\s*)?\\d+(\\s*[頁页])?\\s*$/.test((o.text || o.value || '').trim()));
        if (numericOpts.length < Math.max(2, opts.length * 0.7) && !/跳到|頁|页|page|goto/.test(meta)) continue;

        const nextIdx = sel.selectedIndex + 1;
        if (nextIdx >= 0 && nextIdx < opts.length) {
            const nextVal = (opts[nextIdx].value || '').trim();
            if (/^(https?:\\/\\/|\\/)/i.test(nextVal)) {
                try {
                    const abs = new URL(nextVal, window.location.href).href;
                    if (abs !== window.location.href) return { action: 'navigate', url: abs, reason: 'select-option-url' };
                } catch (e) {}
            }
            sel.selectedIndex = nextIdx;
            sel.value = opts[nextIdx].value;
            sel.dispatchEvent(new Event('input', { bubbles: true }));
            sel.dispatchEvent(new Event('change', { bubbles: true }));
            return { action: 'clicked', url: null, reason: 'select-change' };
        }
    }

    return { action: 'none', url: null, reason: 'end-of-pages' };
}
"""


def _diff_two_page_urls(num_a: int, url_a: str, num_b: int, url_b: str) -> str | None:
    """Finds exact {page} template by diffing two pagination URLs (e.g. page 2 vs page 13)."""
    if num_a == num_b or url_a == url_b:
        return None
    sa, sb = str(num_a), str(num_b)

    # Longest common prefix
    max_p = min(len(url_a), len(url_b))
    p_len = 0
    while p_len < max_p and url_a[p_len] == url_b[p_len]:
        p_len += 1

    # Longest common suffix (non-overlapping with prefix)
    rem_a = len(url_a) - p_len
    rem_b = len(url_b) - p_len
    s_len = 0
    while s_len < min(rem_a, rem_b) and url_a[len(url_a) - 1 - s_len] == url_b[len(url_b) - 1 - s_len]:
        s_len += 1

    # Backtrack prefix/suffix if digits of page numbers happened to share leading/trailing digit
    # (e.g. page 12 vs page 13 share '1', page 2 vs page 12 share '2')
    while p_len > 0 and url_a[p_len - 1].isdigit():
        p_len -= 1
    while s_len > 0 and url_a[len(url_a) - s_len].isdigit():
        s_len -= 1

    mid_a = url_a[p_len : len(url_a) - s_len if s_len else len(url_a)]
    mid_b = url_b[p_len : len(url_b) - s_len if s_len else len(url_b)]
    if mid_a == sa and mid_b == sb:
        prefix = url_a[:p_len]
        suffix = url_a[len(url_a) - s_len :] if s_len else ""
        return f"{prefix}{{page}}{suffix}"
    return None


def infer_page_url_template(
    current_url: str,
    page_urls: dict[int, str],
    pattern_prefix: str | None = None,
    pattern_suffix: str | None = None,
) -> str | None:
    """
    Reverse-engineers a {page} URL template from discovered pagination links on page 1.
    Works for any URL style: .../2?id=709944, ...?id=709944&page=2, .../ch-2.html, etc.
    """
    # 1. Exact 2-link diff (most reliable!)
    sorted_items = sorted((k, v) for k, v in page_urls.items() if k >= 2 and v)
    if len(sorted_items) >= 2:
        for i in range(len(sorted_items) - 1):
            tpl = _diff_two_page_urls(
                sorted_items[i][0], sorted_items[i][1],
                sorted_items[-1][0], sorted_items[-1][1],
            )
            if tpl:
                return tpl

    # 2. Single-link diff against page 1 URL (e.g. page 2 link .../2?id=709944)
    if sorted_items:
        k, url_k = sorted_items[0]
        # Try replacing standalone token k in path or query
        parsed_k = urlparse(url_k)
        # Path ending /{k}
        m_path = re.match(rf"^(.*/){k}/?$", parsed_k.path)
        if m_path:
            return urlunparse(parsed_k._replace(path=f"{m_path.group(1)}{{page}}"))
        # Query param =k
        qs = parse_qs(parsed_k.query, keep_blank_values=True)
        for qk, qv in qs.items():
            if qv and qv[0] == str(k) and qk.lower() in ("page", "p", "pg", "pn", "index"):
                qs[qk] = ["{page}"]
                return urlunparse(parsed_k._replace(query=urlencode(qs, doseq=True))).replace("%7Bpage%7D", "{page}")
        # General standalone number replacement in URL (after origin)
        origin = f"{parsed_k.scheme}://{parsed_k.netloc}"
        rest = url_k[len(origin) :]
        replaced, count = re.subn(rf"(?<!\d){k}(?!\d)", "{page}", rest, count=1)
        if count == 1:
            return origin + replaced

    # 3. DOM patternPrefix / patternSuffix
    if pattern_prefix:
        return f"{pattern_prefix}{{page}}{pattern_suffix or ''}"

    # 4. Fallback: infer from current_url itself
    built_2 = build_path_number_url(current_url, 2)
    built_3 = build_path_number_url(current_url, 3)
    if built_2 and built_3:
        return _diff_two_page_urls(2, built_2, 3, built_3)

    return None


def build_path_number_url(
    current_url: str,
    next_page_num: int,
    pattern_prefix: str | None = None,
    pattern_suffix: str | None = None,
) -> str | None:
    if pattern_prefix:
        return f"{pattern_prefix}{next_page_num}{pattern_suffix or ''}"

    parsed = urlparse(current_url)
    m = re.match(r"^(.*/)(\d+)/?$", parsed.path)
    if m:
        new_path = f"{m.group(1)}{next_page_num}"
        return urlunparse(parsed._replace(path=new_path))

    qs = parse_qs(parsed.query, keep_blank_values=True)
    for key in ("page", "p", "pg"):
        if key in qs and qs[key] and qs[key][0].isdigit():
            qs[key] = [str(next_page_num)]
            return urlunparse(parsed._replace(query=urlencode(qs, doseq=True)))

    if parsed.path and parsed.path != "/":
        clean_path = parsed.path.rstrip("/")
        return urlunparse(parsed._replace(path=f"{clean_path}/{next_page_num}"))

    return None


def expand_page_template(template_url: str, start_page: int, end_page: int) -> list[str]:
    tpl = template_url.strip()
    if "{page}" not in tpl:
        raise ValueError("範本網址必須包含 {page} 佔位符（例如 https://example.com/D/{page}?id=709944）")
    s = max(1, int(start_page))
    e = max(s, int(end_page))
    if e - s + 1 > 500:
        raise ValueError("單次頁數範本展開上限為 500 頁。")
    return [tpl.replace("{page}", str(p)) for p in range(s, e + 1)]


def resolve_next_url(current_url: str, detected_href: str | None) -> str | None:
    if detected_href:
        resolved = urljoin(current_url, detected_href)
        if resolved != current_url:
            return resolved
    return None
