package com.s03017664.comicvault.parser

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.s03017664.comicvault.data.DEFAULT_USER_AGENT
import com.s03017664.comicvault.data.ImageItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

data class ExtractionResult(
    val title: String,
    val pagesCrawled: Int,
    val pagesTotalHint: Int,
    val images: List<ImageItem>
)

class WebViewExtractor(
    private val context: Context,
    private val okHttpClient: OkHttpClient
) {
    private val pixivRegex = Regex("""pixiv\.net/(?:[a-z]{2}/)?artworks/(\d+)""", RegexOption.IGNORE_CASE)
    private val pathNumRegex = Regex("""^(.*/)(\d+)/?$""")

    suspend fun extract(
        startUrl: String,
        maxPages: Int,
        requestDelaySec: Float,
        minWidth: Int,
        minHeight: Int,
        explicitPageUrls: List<String> = emptyList(),
        onParseProgress: (currentPage: Int, totalPagesHint: Int, accumulatedImages: Int) -> Unit = { _, _, _ -> }
    ): ExtractionResult {
        if (explicitPageUrls.isEmpty()) {
            val pixivMatch = pixivRegex.find(startUrl)
            if (pixivMatch != null) {
                val fast = extractPixivArtwork(pixivMatch.groupValues[1], startUrl, minWidth, minHeight)
                if (fast.images.isNotEmpty()) {
                    onParseProgress(1, 1, fast.images.size)
                    return fast
                }
            }
        }

        return extractMultiPageWithWebView(
            startUrl = startUrl,
            maxPages = maxPages.coerceAtLeast(1),
            requestDelaySec = requestDelaySec,
            minWidth = minWidth,
            minHeight = minHeight,
            explicitPageUrls = explicitPageUrls,
            onParseProgress = onParseProgress
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractMultiPageWithWebView(
        startUrl: String,
        maxPages: Int,
        requestDelaySec: Float,
        minWidth: Int,
        minHeight: Int,
        explicitPageUrls: List<String>,
        onParseProgress: (Int, Int, Int) -> Unit
    ): ExtractionResult = withContext(Dispatchers.Main) {
        val webView = WebView(context)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = DEFAULT_USER_AGENT
            loadsImagesAutomatically = true
            blockNetworkImage = false
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        val seenImgUrls = linkedSetOf<String>()
        val collected = mutableListOf<ImageItem>()
        var title = ""
        var pagesCrawled = 0
        var pagesTotalHint = 0

        suspend fun collectCurrentPage(sourcePageUrl: String): Pair<Int, Set<String>> {
            autoScrollToBottom(webView)
            val rawExtract = evalJs(webView, DOM_EXTRACT_JS)
            val pageData = parseExtractedPage(rawExtract)
            if (title.isBlank() && pageData.title.isNotBlank()) {
                title = pageData.title
            }
            val currentSet = mutableSetOf<String>()
            var newAdded = 0
            pageData.images.forEach { raw ->
                currentSet.add(raw.url)
                if (seenImgUrls.add(raw.url)) {
                    newAdded++
                    val tooSmall = (raw.width in 1 until minWidth) || (raw.height in 1 until minHeight)
                    collected.add(
                        raw.copy(
                            index = collected.size + 1,
                            referer = sourcePageUrl,
                            selected = !tooSmall
                        )
                    )
                }
            }
            return newAdded to currentSet
        }

        try {
            if (explicitPageUrls.isNotEmpty()) {
                val totalTarget = explicitPageUrls.size
                pagesTotalHint = totalTarget
                explicitPageUrls.forEachIndexed { idx, targetUrl ->
                    val pageNum = idx + 1
                    pagesCrawled = pageNum
                    loadUrlAndWait(webView, targetUrl)
                    val (newAdded, _) = collectCurrentPage(targetUrl)
                    Log.d("Pagination", "正在抓取第 $pageNum/$totalTarget 頁: $targetUrl，本頁新增 $newAdded 張，累計 ${collected.size} 張圖")
                    onParseProgress(pageNum, totalTarget, collected.size)
                    if (pageNum < totalTarget && requestDelaySec > 0f) {
                        delay((requestDelaySec * 1000).toLong())
                    }
                }
            } else {
                // Automatic Page 1 -> Total Pages & URL Template Inference -> Direct Full Crawl
                loadUrlAndWait(webView, startUrl)
                val page1Url = webView.url?.takeIf { it.isNotBlank() } ?: startUrl
                val (newP1, prevImgSetInit) = collectCurrentPage(page1Url)
                var prevImgSet = prevImgSetInit

                val planObj = parseJsonObject(evalJs(webView, DETECT_PAGINATION_PLAN_JS))
                pagesTotalHint = planObj.optInt("totalPages", 0)
                val patternPrefix = planObj.optString("patternPrefix", "").ifBlank { null }
                val patternSuffix = planObj.optString("patternSuffix", "")
                val knownPageUrls = mutableMapOf<Int, String>()
                val pageUrlsJson = planObj.optJSONObject("pageUrls")
                if (pageUrlsJson != null) {
                    val keys = pageUrlsJson.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val num = k.toIntOrNull()
                        val u = pageUrlsJson.optString(k, "")
                        if (num != null && u.isNotBlank()) knownPageUrls[num] = u
                    }
                }

                val targetTotal = if (pagesTotalHint > 0) minOf(pagesTotalHint, maxPages) else 0
                pagesCrawled = 1
                Log.d("Pagination", "正在抓取第 1/$targetTotal 頁: $page1Url，本頁新增 $newP1 張，累計 ${collected.size} 張圖")
                onParseProgress(1, targetTotal, collected.size)

                val inferredTemplate = if (pagesTotalHint > 1) {
                    inferPageUrlTemplate(page1Url, knownPageUrls, patternPrefix, patternSuffix)
                } else null

                if (inferredTemplate != null && targetTotal > 1) {
                    Log.d("Pagination", "偵測到總頁數 $pagesTotalHint 頁，自動推算範本: $inferredTemplate（預計抓取 $targetTotal 頁）")
                    var consecutiveNoNew = 0
                    for (pageNum in 2..targetTotal) {
                        val nextUrl = knownPageUrls[pageNum] ?: inferredTemplate.replace("{page}", pageNum.toString())
                        if (requestDelaySec > 0f) delay((requestDelaySec * 1000).toLong())
                        loadUrlAndWait(webView, nextUrl)
                        val (newAdded, _) = collectCurrentPage(webView.url?.takeIf { it.isNotBlank() } ?: nextUrl)
                        pagesCrawled = pageNum
                        Log.d("Pagination", "正在抓取第 $pageNum/$targetTotal 頁: $nextUrl，本頁新增 $newAdded 張，累計 ${collected.size} 張圖")
                        onParseProgress(pageNum, targetTotal, collected.size)

                        if (newAdded == 0) {
                            consecutiveNoNew++
                            if (consecutiveNoNew >= 2) break
                        } else {
                            consecutiveNoNew = 0
                        }
                    }
                } else {
                    val visitedUrls = mutableSetOf(page1Url)
                    var consecutiveNoNew = 0
                    while (pagesCrawled < maxPages) {
                        val currentUrl = webView.url?.takeIf { it.isNotBlank() } ?: page1Url
                        val stepObj = parseJsonObject(evalJs(webView, ADVANCE_PAGINATION_JS))
                        when (stepObj.optString("action", "none")) {
                            "navigate" -> {
                                val nextUrl = stepObj.optString("url", "")
                                if (nextUrl.isBlank() || nextUrl in visitedUrls) break
                                visitedUrls.add(nextUrl)
                                if (requestDelaySec > 0f) delay((requestDelaySec * 1000).toLong())
                                loadUrlAndWait(webView, nextUrl)
                            }
                            "clicked" -> {
                                if (requestDelaySec > 0f) delay((requestDelaySec * 1000).toLong())
                                val changed = waitForSpaDomChange(webView, currentUrl, prevImgSet)
                                if (!changed) break
                            }
                            else -> break
                        }
                        pagesCrawled++
                        val (newAdded, nextSet) = collectCurrentPage(webView.url?.takeIf { it.isNotBlank() } ?: currentUrl)
                        prevImgSet = nextSet
                        onParseProgress(pagesCrawled, targetTotal, collected.size)
                        if (newAdded == 0) {
                            consecutiveNoNew++
                            if (consecutiveNoNew >= 2) break
                        } else {
                            consecutiveNoNew = 0
                        }
                    }
                }
            }
        } finally {
            webView.stopLoading()
            webView.destroy()
        }

        ExtractionResult(
            title = title.ifBlank { startUrl },
            pagesCrawled = pagesCrawled,
            pagesTotalHint = pagesTotalHint.takeIf { it > 0 } ?: pagesCrawled,
            images = collected
        )
    }

    private fun diffTwoPageUrls(numA: Int, urlA: String, numB: Int, urlB: String): String? {
        if (numA == numB || urlA == urlB) return null
        val sa = numA.toString()
        val sb = numB.toString()
        var pLen = 0
        val maxP = minOf(urlA.length, urlB.length)
        while (pLen < maxP && urlA[pLen] == urlB[pLen]) pLen++

        val remA = urlA.length - pLen
        val remB = urlB.length - pLen
        var sLen = 0
        while (sLen < minOf(remA, remB) && urlA[urlA.length - 1 - sLen] == urlB[urlB.length - 1 - sLen]) sLen++

        while (pLen > 0 && urlA[pLen - 1].isDigit()) pLen--
        while (sLen > 0 && urlA[urlA.length - sLen].isDigit()) sLen--

        val midA = urlA.substring(pLen, urlA.length - sLen)
        val midB = urlB.substring(pLen, urlB.length - sLen)
        if (midA == sa && midB == sb) {
            val prefix = urlA.substring(0, pLen)
            val suffix = if (sLen > 0) urlA.substring(urlA.length - sLen) else ""
            return "$prefix{page}$suffix"
        }
        return null
    }

    private fun inferPageUrlTemplate(
        currentUrl: String,
        pageUrls: Map<Int, String>,
        patternPrefix: String?,
        patternSuffix: String?
    ): String? {
        val sorted = pageUrls.entries.filter { it.key >= 2 && it.value.isNotBlank() }.sortedBy { it.key }
        if (sorted.size >= 2) {
            val last = sorted.last()
            for (i in 0 until sorted.size - 1) {
                val tpl = diffTwoPageUrls(sorted[i].key, sorted[i].value, last.key, last.value)
                if (tpl != null) return tpl
            }
        }
        if (sorted.isNotEmpty()) {
            val (k, urlK) = sorted.first()
            val uri = runCatching { Uri.parse(urlK) }.getOrNull()
            val path = uri?.encodedPath
            if (uri != null && path != null) {
                val m = Regex("""^(.*/)$k/?$""").matchEntire(path)
                if (m != null) {
                    return uri.buildUpon().encodedPath("${m.groupValues[1]}{page}").build().toString()
                        .replace("%7Bpage%7D", "{page}")
                }
            }
            val originEnd = urlK.indexOf('/', urlK.indexOf("://").coerceAtLeast(0) + 3)
            if (originEnd > 0) {
                val origin = urlK.substring(0, originEnd)
                val rest = urlK.substring(originEnd)
                val replaced = Regex("""(?<!\d)$k(?!\d)""").replaceFirst(rest, "{page}")
                if (replaced != rest) return origin + replaced
            }
        }
        if (!patternPrefix.isNullOrBlank()) {
            return "$patternPrefix{page}${patternSuffix.orEmpty()}"
        }
        val b2 = buildPathNumberUrl(currentUrl, 2)
        val b3 = buildPathNumberUrl(currentUrl, 3)
        if (b2 != null && b3 != null) return diffTwoPageUrls(2, b2, 3, b3)
        return null
    }

    private fun buildPathNumberUrl(currentUrl: String, nextPageNum: Int): String? {
        val uri = runCatching { Uri.parse(currentUrl) }.getOrNull() ?: return null
        val path = uri.encodedPath ?: return null
        val m = pathNumRegex.matchEntire(path)
        if (m != null) {
            return uri.buildUpon().encodedPath("${m.groupValues[1]}$nextPageNum").build().toString()
        }
        if (path.isNotBlank() && path != "/") {
            return uri.buildUpon().encodedPath("${path.trimEnd('/')}/$nextPageNum").build().toString()
        }
        return null
    }

    private suspend fun loadUrlAndWait(webView: WebView, url: String) {
        withTimeoutOrNull(30_000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
                webView.loadUrl(url)
            }
        }
        delay(500L)
    }

    private suspend fun autoScrollToBottom(webView: WebView) {
        var stagnant = 0
        var lastHeight = -1
        for (step in 0 until 26) {
            val metricsStr = evalJs(
                webView,
                """(function(){
                    var sh = document.body ? document.body.scrollHeight : document.documentElement.scrollHeight;
                    window.scrollBy(0, Math.max(500, Math.floor(window.innerHeight * 0.85)));
                    var atBottom = (window.scrollY + window.innerHeight) >= (sh - 40);
                    return sh + ":" + (atBottom ? "1" : "0");
                })();"""
            ).trim('"')
            delay(360L)
            val parts = metricsStr.split(":")
            val curHeight = parts.getOrNull(0)?.toIntOrNull() ?: 0
            val atBottom = parts.getOrNull(1) == "1"
            if (atBottom && curHeight == lastHeight) {
                stagnant++
                if (stagnant >= 2) break
            } else {
                stagnant = 0
            }
            lastHeight = curHeight
        }
        evalJs(webView, "window.scrollTo(0, 0); 'ok';")
        delay(200L)
    }

    private suspend fun waitForSpaDomChange(
        webView: WebView,
        prevUrl: String,
        prevImgUrls: Set<String>
    ): Boolean {
        for (attempt in 0 until 16) {
            delay(450L)
            val nowUrl = webView.url.orEmpty()
            if (nowUrl.isNotBlank() && nowUrl != prevUrl) {
                delay(600L)
                return true
            }
            val raw = evalJs(
                webView,
                "JSON.stringify(Array.from(document.querySelectorAll('img')).map(i => i.getAttribute('data-original') || i.getAttribute('data-src') || i.currentSrc || i.src || '').filter(Boolean));"
            )
            val arr = runCatching {
                val unquoted = JSONObject("{\"v\":$raw}").getString("v")
                JSONArray(unquoted)
            }.getOrNull() ?: continue
            val currentSet = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                currentSet.add(arr.optString(i))
            }
            if (currentSet.isNotEmpty() && (currentSet - prevImgUrls).isNotEmpty()) {
                return true
            }
        }
        return false
    }

    private suspend fun extractPixivArtwork(
        illustId: String,
        sourceUrl: String,
        minWidth: Int,
        minHeight: Int
    ): ExtractionResult = withContext(Dispatchers.IO) {
        var title = "pixiv_$illustId"
        val images = mutableListOf<ImageItem>()

        runCatching {
            val detailReq = Request.Builder()
                .url("https://www.pixiv.net/ajax/illust/$illustId")
                .header("Referer", sourceUrl)
                .header("Accept", "application/json")
                .build()
            okHttpClient.newCall(detailReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = JSONObject(resp.body?.string().orEmpty()).optJSONObject("body")
                    if (body != null) {
                        val illustTitle = body.optString("illustTitle").trim()
                        val author = body.optString("userName").trim()
                        val parts = listOf(illustId, author, illustTitle).filter { it.isNotBlank() }
                        if (parts.isNotEmpty()) title = parts.joinToString("_")
                    }
                }
            }
        }

        runCatching {
            val pagesReq = Request.Builder()
                .url("https://www.pixiv.net/ajax/illust/$illustId/pages")
                .header("Referer", sourceUrl)
                .header("Accept", "application/json")
                .build()
            okHttpClient.newCall(pagesReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val arr = root.optJSONArray("body") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val urls = item.optJSONObject("urls") ?: continue
                        val orig = urls.optString("original")
                            .ifBlank { urls.optString("regular") }
                            .ifBlank { urls.optString("small") }
                        if (orig.isNotBlank()) {
                            val w = item.optInt("width", 0)
                            val h = item.optInt("height", 0)
                            val tooSmall = (w in 1 until minWidth) || (h in 1 until minHeight)
                            images.add(
                                ImageItem(
                                    index = images.size + 1,
                                    url = orig,
                                    width = w,
                                    height = h,
                                    alt = "${title}_p${i + 1}",
                                    referer = "https://www.pixiv.net/",
                                    selected = !tooSmall
                                )
                            )
                        }
                    }
                }
            }
        }

        ExtractionResult(title = title, pagesCrawled = 1, pagesTotalHint = 1, images = images)
    }

    private data class SinglePageData(
        val title: String,
        val images: List<ImageItem>
    )

    private suspend fun evalJs(webView: WebView, script: String): String {
        return withTimeoutOrNull(8_000L) {
            suspendCancellableCoroutine<String> { cont ->
                webView.evaluateJavascript(script) { value ->
                    if (cont.isActive) cont.resume(value ?: "{}")
                }
            }
        } ?: "{}"
    }

    private fun parseJsonObject(rawJsReturn: String): JSONObject {
        val unquoted = runCatching { JSONObject("{\"v\":$rawJsReturn}").getString("v") }
            .getOrDefault(rawJsReturn)
        return runCatching { JSONObject(unquoted) }.getOrDefault(JSONObject())
    }

    private fun parseExtractedPage(rawJsReturn: String): SinglePageData {
        val obj = parseJsonObject(rawJsReturn)
        val rawTitle = obj.optString("title", "").trim()
        val rawAuthor = obj.optString("author", "").trim()
        val title = if (rawAuthor.isNotBlank() && rawTitle.isNotBlank() &&
            !rawTitle.contains(rawAuthor, ignoreCase = true)
        ) {
            "${rawAuthor}_$rawTitle"
        } else {
            rawTitle
        }
        val arr = obj.optJSONArray("images") ?: JSONArray()
        val list = mutableListOf<ImageItem>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val u = item.optString("url", "")
            if (u.startsWith("http://") || u.startsWith("https://")) {
                list.add(
                    ImageItem(
                        index = list.size + 1,
                        url = u,
                        width = item.optInt("width", 0),
                        height = item.optInt("height", 0),
                        alt = item.optString("alt", "")
                    )
                )
            }
        }
        return SinglePageData(title = title, images = list)
    }

    companion object {
        private val DETECT_PAGINATION_PLAN_JS = """
            (function() {
                var maxPage = 0;
                var pageUrls = {};
                var patternPrefix = '';
                var patternSuffix = '';
                var curObj = new URL(window.location.href);
                var curId = curObj.searchParams.get('id') || '';

                for (var sel of document.querySelectorAll('select')) {
                    var meta = ((sel.name || '') + ' ' + (sel.id || '') + ' ' + (sel.className || '') + ' ' +
                        (sel.getAttribute('aria-label') || '') + ' ' +
                        (sel.parentElement ? (sel.parentElement.innerText || '').slice(0, 80) : '')).toLowerCase();
                    var opts = Array.from(sel.options || []);
                    var numOpts = opts.filter(function(o){ return /^\s*(第?\s*)?\d+(\s*[頁页])?\s*$/.test((o.text || o.value || '').trim()); });
                    if ((opts.length >= 2 && numOpts.length >= Math.max(2, opts.length * 0.7)) || /跳到|頁|页|page|goto/.test(meta)) {
                        if (opts.length > maxPage) maxPage = opts.length;
                        for (var o of opts) {
                            var mt = (o.text || '').trim().match(/(\d+)/);
                            var mv = (o.value || '').trim().match(/^(\d+)$/);
                            var n = mv ? parseInt(mv[1], 10) : (mt ? parseInt(mt[1], 10) : 0);
                            if (n > maxPage && n <= 2000) maxPage = n;
                            if (n > 0 && /^(https?:\/\/|\/)/i.test((o.value || '').trim())) {
                                try { pageUrls[String(n)] = new URL(o.value.trim(), window.location.href).href; } catch(e) {}
                            }
                        }
                    }
                }

                for (var a of document.querySelectorAll('a[href]')) {
                    var rawHref = (a.getAttribute('href') || '').trim();
                    if (!rawHref || rawHref === '#' || rawHref.toLowerCase().indexOf('javascript:') === 0) continue;
                    var absHref = '';
                    try { absHref = new URL(rawHref, window.location.href).href; } catch(e) { continue; }
                    var u = new URL(absHref);
                    if (u.origin !== curObj.origin) continue;
                    var sameId = !curId || u.searchParams.get('id') === curId;
                    var pm = u.pathname.match(/^(.*\/)(\d+)\/?$/);
                    if (pm && sameId) {
                        var pNum = parseInt(pm[2], 10);
                        if (pNum >= 1 && pNum <= 2000) {
                            if (pNum > maxPage) maxPage = pNum;
                            pageUrls[String(pNum)] = absHref;
                            if (!patternPrefix) {
                                patternPrefix = u.origin + pm[1];
                                patternSuffix = u.search || '';
                            }
                        }
                    } else {
                        var txt = (a.innerText || a.textContent || '').trim();
                        if (/^\d{1,4}$/.test(txt) && sameId) {
                            var pn = parseInt(txt, 10);
                            if (pn >= 1 && pn <= 2000) {
                                if (pn > maxPage) maxPage = pn;
                                if (!pageUrls[String(pn)]) pageUrls[String(pn)] = absHref;
                            }
                        }
                    }
                }

                var containers = document.querySelectorAll('nav, .pagination, .pager, .pages, .page-nav, .page-numbers, [class*="paginat"], [class*="pager"], [id*="pag"]');
                for (var c of containers) {
                    for (var el of c.querySelectorAll('a, button, span, li')) {
                        var t = (el.innerText || el.textContent || '').trim();
                        if (/^\d{1,4}$/.test(t)) {
                            var num = parseInt(t, 10);
                            if (num > maxPage && num <= 2000) maxPage = num;
                        }
                    }
                }

                if (!patternPrefix) {
                    var cm = curObj.pathname.match(/^(.*\/)(\d+)\/?$/);
                    if (cm) {
                        patternPrefix = curObj.origin + cm[1];
                        patternSuffix = curObj.search || '';
                    }
                }

                return JSON.stringify({ totalPages: maxPage, pageUrls: pageUrls, patternPrefix: patternPrefix, patternSuffix: patternSuffix });
            })();
        """.trimIndent()

        private val ADVANCE_PAGINATION_JS = """
            (function() {
                var isDisabled = function(el) {
                    if (!el) return true;
                    if (el.disabled) return true;
                    if (el.getAttribute('aria-disabled') === 'true') return true;
                    var cls = (el.className || '').toString().toLowerCase();
                    if (/\b(disabled|inactive|is-disabled)\b/.test(cls)) return true;
                    var pCls = (el.parentElement && el.parentElement.className ? el.parentElement.className.toString().toLowerCase() : '');
                    if (/\b(disabled|is-disabled)\b/.test(pCls)) return true;
                    var st = window.getComputedStyle(el);
                    if (st.display === 'none' || st.visibility === 'hidden' || st.pointerEvents === 'none') return true;
                    return false;
                };
                var getHref = function(el) {
                    if (!el) return null;
                    var a = (el.tagName || '').toUpperCase() === 'A' ? el : (el.querySelector && el.querySelector('a[href]'));
                    if (!a) return null;
                    var raw = (a.getAttribute('href') || '').trim();
                    if (!raw || raw === '#' || raw.toLowerCase().indexOf('javascript:') === 0) return null;
                    try {
                        var abs = new URL(raw, window.location.href).href;
                        return abs === window.location.href ? null : abs;
                    } catch (e) { return null; }
                };

                var lr = document.querySelector('link[rel="next"]');
                if (lr && lr.href && lr.href !== window.location.href) return JSON.stringify({ action: 'navigate', url: lr.href });
                var ar = document.querySelector('a[rel="next"]');
                if (ar && !isDisabled(ar)) {
                    var h = getHref(ar);
                    if (h) return JSON.stringify({ action: 'navigate', url: h });
                    ar.click();
                    return JSON.stringify({ action: 'clicked' });
                }
                var pats = [/^下一[頁页]$/i, /下一[頁页]/i, /^次へ$/, /^next(\s*page)?$/i, /^>$/, /^›$/, /^»$/, /^→$/];
                for (var el of document.querySelectorAll('a, button, [role="button"]')) {
                    if (isDisabled(el)) continue;
                    var t = (el.innerText || el.textContent || '').trim();
                    var aria = (el.getAttribute('aria-label') || '').trim();
                    var title = (el.getAttribute('title') || '').trim();
                    var cls = (el.className || '').toString().toLowerCase();
                    var matched = pats.some(function(p){ return p.test(t) || p.test(aria) || p.test(title); }) ||
                        (/\bnext\b/.test(cls) && !/\bprev\b/.test(cls) && t.length <= 20);
                    if (!matched) continue;
                    var href = getHref(el);
                    if (href) return JSON.stringify({ action: 'navigate', url: href });
                    el.click();
                    return JSON.stringify({ action: 'clicked' });
                }
                for (var sel of document.querySelectorAll('select')) {
                    if (isDisabled(sel)) continue;
                    var opts = Array.from(sel.options || []);
                    if (opts.length < 2) continue;
                    var meta = ((sel.name || '') + ' ' + (sel.id || '') + ' ' + (sel.className || '') + ' ' +
                        (sel.getAttribute('aria-label') || '') + ' ' +
                        (sel.parentElement ? (sel.parentElement.innerText || '').slice(0, 80) : '')).toLowerCase();
                    var numOpts = opts.filter(function(o){ return /^\s*(第?\s*)?\d+(\s*[頁页])?\s*$/.test((o.text || o.value || '').trim()); });
                    if (numOpts.length < Math.max(2, opts.length * 0.7) && !/跳到|頁|页|page|goto/.test(meta)) continue;
                    var nextIdx = sel.selectedIndex + 1;
                    if (nextIdx >= 0 && nextIdx < opts.length) {
                        var nextVal = (opts[nextIdx].value || '').trim();
                        if (/^(https?:\/\/|\/)/i.test(nextVal)) {
                            try {
                                var absUrl = new URL(nextVal, window.location.href).href;
                                if (absUrl !== window.location.href) return JSON.stringify({ action: 'navigate', url: absUrl });
                            } catch (e) {}
                        }
                        sel.selectedIndex = nextIdx;
                        sel.value = opts[nextIdx].value;
                        sel.dispatchEvent(new Event('input', { bubbles: true }));
                        sel.dispatchEvent(new Event('change', { bubbles: true }));
                        return JSON.stringify({ action: 'clicked' });
                    }
                }
                return JSON.stringify({ action: 'none' });
            })();
        """.trimIndent()

        private val DOM_EXTRACT_JS = """
            (function() {
                const parseSrcset = (srcset) => {
                    if (!srcset) return null;
                    let bestUrl = null, bestScore = -1;
                    for (const item of srcset.split(',')) {
                        const parts = item.trim().split(/\s+/);
                        if (!parts[0]) continue;
                        let score = 1;
                        if (parts[1]) {
                            const m = parts[1].match(/^(\d+(?:\.\d+)?)(w|x)$/i);
                            if (m) score = parseFloat(m[1]) * (m[2].toLowerCase() === 'w' ? 1 : 1000);
                        }
                        if (score > bestScore) { bestScore = score; bestUrl = parts[0]; }
                    }
                    return bestUrl;
                };
                const seen = new Set();
                const images = [];
                for (const img of document.querySelectorAll('img')) {
                    const cands = [
                        img.getAttribute('data-original'),
                        img.getAttribute('data-src'),
                        img.getAttribute('data-lazy-src'),
                        img.getAttribute('data-actualsrc'),
                        parseSrcset(img.getAttribute('data-srcset')),
                        parseSrcset(img.getAttribute('srcset')),
                        img.currentSrc,
                        img.getAttribute('src')
                    ];
                    let chosen = cands.find(u => u && !u.startsWith('data:') && !u.startsWith('blob:'));
                    if (!chosen) continue;
                    try { chosen = new URL(chosen, window.location.href).href; } catch(e) { continue; }
                    if (seen.has(chosen)) continue;
                    seen.add(chosen);
                    const rect = img.getBoundingClientRect();
                    images.push({
                        url: chosen,
                        width: img.naturalWidth || Math.round(rect.width) || 0,
                        height: img.naturalHeight || Math.round(rect.height) || 0,
                        alt: img.getAttribute('alt') || ''
                    });
                }
                const author = (document.querySelector('meta[name="author"]')?.getAttribute('content') || '').trim();
                return JSON.stringify({ title: document.title || '', author, images });
            })();
        """.trimIndent()
    }
}
