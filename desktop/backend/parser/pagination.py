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

    // 1. Scan <select> dropdowns ("跳到頁數" etc.)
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

    // 2. Scan all <a> links for numeric pagination & path-number + query pattern (e.g. .../2?id=709944)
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

        // Match path ending in /{num} with matching query/id (e.g. .../4?id=709944)
        const pathMatch = u.pathname.match(/^(.*\\/)(\\d+)\\/?$/);
        const sameId = !currentId || u.searchParams.get('id') === currentId;
        if (pathMatch && sameId && u.origin === currentUrlObj.origin) {
            const pNum = parseInt(pathMatch[2], 10);
            if (pNum >= 1 && pNum <= 2000) {
                if (pNum > maxPage) maxPage = pNum;
                pageUrls[String(pNum)] = absHref;
                if (!patternPrefix) {
                    patternPrefix = u.origin + pathMatch[1];
                    patternSuffix = u.search || '';
                }
            }
        } else if (/^\\d{1,4}$/.test(txt) && sameId && u.origin === currentUrlObj.origin) {
            const pNum = parseInt(txt, 10);
            if (pNum >= 1 && pNum <= 2000) {
                if (pNum > maxPage) maxPage = pNum;
                if (!pageUrls[String(pNum)]) pageUrls[String(pNum)] = absHref;
            }
        }
    }

    // 3. Also check pagination containers for plain text max page (e.g. 1 2 3 ... 13)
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

    // 4. If current URL itself is .../{num}?id=... and no patternPrefix was captured yet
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

    // Priority 1: rel="next" & standard/symbol Next buttons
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

    // Priority 2: Active/Current page number + 1 detection
    const pagContainers = Array.from(document.querySelectorAll(
        'nav, .pagination, .pager, .pages, .page-nav, .page-numbers, [class*="paginat"], [class*="pager"], [id*="pag"]'
    ));
    for (const container of pagContainers) {
        const items = Array.from(container.querySelectorAll('a, button, span, strong, em, li'));
        let activeEl = null;
        let currentNum = null;
        for (const item of items) {
            const txt = (item.innerText || item.textContent || '').trim();
            if (!/^\\d{1,4}$/.test(txt)) continue;
            const cls = (item.className || '').toString().toLowerCase();
            const isCurrent =
                item.getAttribute('aria-current') === 'page' ||
                /\\b(active|current|selected|on|now|is-active|is-current)\\b/.test(cls) ||
                item.tagName === 'STRONG' || item.tagName === 'EM' ||
                (item.tagName === 'SPAN' && !item.querySelector('a'));
            if (isCurrent) {
                activeEl = item;
                currentNum = parseInt(txt, 10);
                break;
            }
        }
        if (currentNum !== null) {
            const targetText = String(currentNum + 1);
            const sib = activeEl && activeEl.nextElementSibling;
            if (sib && !isDisabled(sib) && (sib.innerText || sib.textContent || '').trim() === targetText) {
                const href = getNavigableHref(sib);
                if (href) return { action: 'navigate', url: href, reason: 'active-sibling-href' };
                (sib.querySelector('a, button') || sib).click();
                return { action: 'clicked', url: null, reason: 'active-sibling-click' };
            }
            for (const el of container.querySelectorAll('a, button')) {
                if (isDisabled(el)) continue;
                if ((el.innerText || el.textContent || '').trim() === targetText) {
                    const href = getNavigableHref(el);
                    if (href) return { action: 'navigate', url: href, reason: 'active-plus1-href' };
                    el.click();
                    return { action: 'clicked', url: null, reason: 'active-plus1-click' };
                }
            }
        }
    }

    // Priority 3: "跳到頁數" <select> dropdown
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


def build_path_number_url(
    current_url: str,
    next_page_num: int,
    pattern_prefix: str | None = None,
    pattern_suffix: str | None = None,
) -> str | None:
    """
    Constructs the next page URL for path-number + query-param patterns like:
      - https://example.com/D/1?id=709944  -> .../2?id=709944
      - https://example.com/D?id=709944    -> .../2?id=709944 (when totalPages > 1)
    """
    if pattern_prefix:
        return f"{pattern_prefix}{next_page_num}{pattern_suffix or ''}"

    parsed = urlparse(current_url)
    # Case 1: path already ends in /{digits}
    m = re.match(r"^(.*/)(\d+)/?$", parsed.path)
    if m:
        new_path = f"{m.group(1)}{next_page_num}"
        return urlunparse(parsed._replace(path=new_path))

    # Case 2: query param has page/p/pg
    qs = parse_qs(parsed.query, keep_blank_values=True)
    for key in ("page", "p", "pg"):
        if key in qs and qs[key] and qs[key][0].isdigit():
            qs[key] = [str(next_page_num)]
            return urlunparse(parsed._replace(query=urlencode(qs, doseq=True)))

    # Case 3: page 1 has no trailing page number, e.g. /D?id=709944 -> /D/2?id=709944
    if parsed.path and parsed.path != "/":
        clean_path = parsed.path.rstrip("/")
        return urlunparse(parsed._replace(path=f"{clean_path}/{next_page_num}"))

    return None


def expand_page_template(template_url: str, start_page: int, end_page: int) -> list[str]:
    """Expands a URL template containing {page} into an ordered list of page URLs."""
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
