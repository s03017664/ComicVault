package com.s03017664.comicvault.network

import com.s03017664.comicvault.data.DEFAULT_USER_AGENT
import okhttp3.Interceptor
import okhttp3.Response

class HeaderInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val host = original.url.host.lowercase()
        val builder = original.newBuilder()

        if (original.header("User-Agent").isNullOrBlank()) {
            builder.header("User-Agent", DEFAULT_USER_AGENT)
        }

        if (original.header("Referer").isNullOrBlank()) {
            when {
                host.contains("pximg.net") || host.contains("pixiv.net") -> {
                    builder.header("Referer", "https://www.pixiv.net/")
                }
                host.contains("dmm.co.jp") || host.contains("dmm.com") -> {
                    builder.header("Referer", "https://www.dmm.co.jp/")
                }
            }
        }

        return chain.proceed(builder.build())
    }
}
