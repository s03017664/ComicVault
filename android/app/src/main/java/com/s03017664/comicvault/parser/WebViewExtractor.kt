package com.s03017664.comicvault.parser

import android.annotation.SuppressLint
import android.content.Context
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
    val images: List<ImageItem>
)

class WebViewExtractor(
    private val context: Context,
    private val okHttpClient: OkHttpClient
) {
    private val pixivRegex = Regex("""pixiv\.net/(?:[a-z]{2}/)?artworks/(\d+)""", RegexOption.IGNORE_CASE)

    suspend fun extract(
        startUrl: String,
        maxPages: Int,
        requestDelaySec: Float,
        minWidth: Int,
        minHeight: Int
    ): ExtractionResult {
        val pixivMatch = pixivRegex.find(startUrl)
        if (pixivMatch != null) {
            return extractPixivArtwork(pixivMatch.groupValues[1], startUrl, minWidth, minHeight)
        }

        val visited = mutableSetOf<String>()
        val seenImageUrls = linkedSetOf<String>()
        val collected = mutableListOf<ImageItem>()
        var currentUrl: String? = startUrl
        var title = ""
        var pagesCrawled = 0

        while (currentUrl != null && pagesCrawled < maxPages.coerceAtLeast(1)) {
            if (!visited.add(currentUrl)) break
            pagesCrawled++

            val pageData = loadAndExtractSinglePage(currentUrl)
            if (title.isBlank() && pageData.title.isNotBlank()) {
                title = pageData.title
            }

            pageData.images.forEach { raw ->
                if (seenImageUrls.add(raw.url)) {
                    val tooSmall = (raw.width in 1 until minWidth) || (raw.height in 1 until minHeight)
                    collected.add(
                        raw.copy(
                            index = collected.size + 1,
                            referer = currentUrl!!,
                            selected = !tooSmall
                        )
                    )
                }
            }

            if (pagesCrawled >= maxPages.coerceAtLeast(1)) break
            val nextUrl = pageData.nextUrl
            if (nextUrl.isNullOrBlank() || nextUrl in visited) break
            currentUrl = nextUrl
            if (requestDelaySec > 0f) {
                delay((requestDelaySec * 1000).toLong())
            }
        }

        return ExtractionResult(
            title = title.ifBlank { startUrl },
            pagesCrawled = pagesCrawled,
            images = collected
        )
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
                .build()
            okHttpClient.newCall(detailReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val illustTitle = root.optJSONObject("body")?.optString("illustTitle").orEmpty()
                    if (illustTitle.isNotBlank()) title = "${illustId}_$illustTitle"
                }
            }
        }

        val pagesReq = Request.Builder()
            .url("https://www.pixiv.net/ajax/illust/$illustId/pages")
            .header("Referer", sourceUrl)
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

        ExtractionResult(title = title, pagesCrawled = 1, images = images)
    }

    private data class SinglePageResult(
        val title: String,
        val images: List<ImageItem>,
        val nextUrl: String?
    )

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun loadAndExtractSinglePage(url: String): SinglePageResult =
        withContext(Dispatchers.Main) {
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

            try {
                withTimeoutOrNull(25_000L) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        webView.webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                                if (cont.isActive) cont.resume(Unit)
                            }
                        }
                        webView.loadUrl(url)
                    }
                }

                // Trigger lazy-load scrolling and wait briefly for dynamic images
                repeat(4) {
                    webView.evaluateJavascript("window.scrollBy(0, window.innerHeight);", null)
                    delay(450L)
                }

                val rawJson = withTimeoutOrNull(10_000L) {
                    suspendCancellableCoroutine<String> { cont ->
                        webView.evaluateJavascript(DOM_EXTRACT_JS) { value ->
                            if (cont.isActive) cont.resume(value ?: "{}")
                        }
                    }
                } ?: "{}"

                parseJsResult(rawJson)
            } finally {
                webView.stopLoading()
                webView.destroy()
            }
        }

    private fun parseJsResult(rawJsReturn: String): SinglePageResult {
        val unquoted = runCatching { JSONObject("{\"v\":$rawJsReturn}").getString("v") }
            .getOrDefault(rawJsReturn)
        val obj = runCatching { JSONObject(unquoted) }.getOrDefault(JSONObject())
        val title = obj.optString("title", "")
        val nextUrl = obj.optString("nextUrl", "").ifBlank { null }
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
        return SinglePageResult(title = title, images = list, nextUrl = nextUrl)
    }

    companion object {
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
                let nextUrl = null;
                const lr = document.querySelector('link[rel="next"], a[rel="next"]');
                if (lr && lr.href) nextUrl = lr.href;
                if (!nextUrl) {
                    const pats = [/^下一[頁页]$/i, /^次へ$/i, /^next(\s*page)?$/i, /^>$/, /^»$/];
                    for (const a of document.querySelectorAll('a[href]')) {
                        const t = (a.innerText || a.textContent || '').trim();
                        const aria = (a.getAttribute('aria-label') || '').trim();
                        if (pats.some(p => p.test(t) || p.test(aria)) && !a.href.startsWith('javascript:')) {
                            nextUrl = a.href;
                            break;
                        }
                    }
                }
                return JSON.stringify({ title: document.title || '', images, nextUrl });
            })();
        """.trimIndent()
    }
}
