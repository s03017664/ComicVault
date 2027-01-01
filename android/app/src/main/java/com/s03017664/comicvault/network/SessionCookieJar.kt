package com.s03017664.comicvault.network

import android.webkit.CookieManager
import com.s03017664.comicvault.data.LocalStore
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

class SessionCookieJar(private val localStore: LocalStore) : CookieJar {

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        runCatching {
            val cm = CookieManager.getInstance()
            val urlStr = url.toString()
            cookies.forEach { cookie ->
                cm.setCookie(urlStr, cookie.toString())
            }
            cm.flush()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val host = url.host.lowercase()
        val merged = linkedMapOf<String, String>()

        // 1. Load from Android WebView CookieManager
        runCatching {
            val cm = CookieManager.getInstance()
            val lookupUrls = mutableListOf(url.toString())
            if (host.contains("pximg.net")) {
                lookupUrls.add("https://www.pixiv.net/")
            } else if (host.contains("dmm.co.jp") || host.contains("dmm.com")) {
                lookupUrls.add("https://www.dmm.co.jp/")
            }
            lookupUrls.forEach { u ->
                val raw = cm.getCookie(u) ?: return@forEach
                parseCookieString(raw, merged)
            }
        }

        // 2. Overlay manual cookies from LocalStore
        localStore.loadManualCookies().forEach { (domain, raw) ->
            if (host == domain || host.endsWith(".$domain") ||
                (host.contains("pximg.net") && domain.contains("pixiv.net"))
            ) {
                parseCookieString(raw, merged)
            }
        }

        return merged.mapNotNull { (name, value) ->
            runCatching {
                Cookie.Builder()
                    .name(name)
                    .value(value)
                    .domain(host)
                    .path("/")
                    .build()
            }.getOrNull()
        }
    }

    private fun parseCookieString(raw: String, out: MutableMap<String, String>) {
        raw.split(";").forEach { part ->
            val idx = part.indexOf('=')
            if (idx > 0) {
                val k = part.substring(0, idx).trim()
                val v = part.substring(idx + 1).trim()
                if (k.isNotEmpty()) out[k] = v
            }
        }
    }
}
