package com.s03017664.comicvault

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.s03017664.comicvault.data.LocalStore
import com.s03017664.comicvault.network.HeaderInterceptor
import com.s03017664.comicvault.network.SessionCookieJar
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class ComicVaultApp : Application(), ImageLoaderFactory {

    lateinit var localStore: LocalStore
        private set

    lateinit var okHttpClient: OkHttpClient
        private set

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(applicationContext)
        localStore = LocalStore(this)
        okHttpClient = OkHttpClient.Builder()
            .cookieJar(SessionCookieJar(localStore))
            .addInterceptor(HeaderInterceptor())
            .followRedirects(true)
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient(okHttpClient)
            .crossfade(true)
            .build()
    }
}
