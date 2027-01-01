from __future__ import annotations

import re
from urllib.parse import parse_qs, urlencode, urljoin, urlparse, urlunparse


DETECT_TOTAL_PAGES_JS = """
() => {
    let maxPage = 0;

    // 1. Check page-jump <select> options count / numeric values
    for (const sel of document.querySelectorAll('select')) {
        const meta = (
            (sel.name || '') + ' ' + (sel.id || '') + ' ' + (sel.className || '') + ' ' +
            (sel.getAttribute('aria-label') || '') + ' ' +
            (sel.parentElement ? (sel.parentElement.innerText || '').slice(0, 60) : '')
        ).toLowerCase();
        const opts = Array.from(sel.options || []);
        const numericOpts = opts.filter(o => /^\\s*(第?\\s*)?\\d+(\\s*[頁页])?\\s*$/.test((o.text || o.value || '').trim()));
        if ((opts.length >= 2 && numericOpts.length >= Math.max(2, opts.length * 0.7)) || /跳到|頁|页|page|goto/.test(meta)) {
            if (opts.length > maxPage) maxPage = opts.length;
        }
    }

    // 2. Check numeric pagination links/buttons (e.g. 1 2 3 ... 13 >)
    const pagContainers = Array.from(document.querySelectorAll(
        'nav, .pagination, .pager, .pages, .page-nav, .page-numbers, [class*="paginat"], [class*="pager"], [id*="pag"]'
    ));
    const searchRoots = pagContainers.length ? pagContainers : [document.body];
    for (const root of searchRoots) {
        if (!root) continue;
        for (const el of root.querySelectorAll('a, button, span, li')) {
            const t = (el.innerText || el.textContent || '').trim();
            if (/^\\d{1,4}$/.test(t)) {
                const n = parseInt(t, 10);
                if (n > maxPage && n <= 2000) maxPage = n;
            }
        }
    }
    return maxPage;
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

    // Priority 1: rel="next" and standard/symbol Next buttons (<a> / <button> / [role="button"])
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
    const candidates = Array.from(document.querySelectorAll('a, button, [role="button"]'));
    for (const el of candidates) {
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

    // Priority 2: Active/Current page number + 1 detection (e.g. [1] 2 3 ... 13)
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
            // Check next sibling first
            const sib = activeEl && activeEl.nextElementSibling;
            if (sib && !isDisabled(sib) && (sib.innerText || sib.textContent || '').trim() === targetText) {
                const href = getNavigableHref(sib);
                if (href) return { action: 'navigate', url: href, reason: 'active-sibling-href' };
                const clickTarget = sib.querySelector('a, button') || sib;
                clickTarget.click();
                return { action: 'clicked', url: null, reason: 'active-sibling-click' };
            }
            // Check any link/button in same container matching currentNum + 1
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

    // Priority 3: "跳到頁數" <select> dropdown pagination
    for (const sel of document.querySelectorAll('select')) {
        if (isDisabled(sel)) continue;
        const opts = Array.from(sel.options || []);
        if (opts.length < 2) continue;
        const meta = (
            (sel.name || '') + ' ' + (sel.id || '') + ' ' + (sel.className || '') + ' ' +
            (sel.getAttribute('aria-label') || '') + ' ' +
            (sel.parentElement ? (sel.parentElement.innerText || '').slice(0, 60) : '')
        ).toLowerCase();
        const numericOpts = opts.filter(o => /^\\s*(第?\\s*)?\\d+(\\s*[頁页])?\\s*$/.test((o.text || o.value || '').trim()));
        const isPageSelect = (numericOpts.length >= Math.max(2, opts.length * 0.7)) || /跳到|頁|页|page|goto/.test(meta);
        if (!isPageSelect) continue;

        const nextIdx = sel.selectedIndex + 1;
        if (nextIdx >= 0 && nextIdx < opts.length) {
            const nextVal = (opts[nextIdx].value || '').trim();
            if (/^(https?:\\/\\/|\\/)/i.test(nextVal)) {
                try {
                    const abs = new URL(nextVal, window.location.href).href;
                    if (abs !== window.location.href) {
                        return { action: 'navigate', url: abs, reason: 'select-option-url' };
                    }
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


def guess_next_page_by_url(current_url: str) -> str | None:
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
