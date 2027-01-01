package com.s03017664.comicvault.network

import android.content.Context
import com.s03017664.comicvault.data.ImageItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

data class DownloadBatchResult(
    val downloadedFiles: List<File>,
    val successCount: Int,
    val failCount: Int
)

class ImageDownloader(
    private val context: Context,
    private val okHttpClient: OkHttpClient
) {
    suspend fun downloadToCache(
        taskId: String,
        sourceUrl: String,
        images: List<ImageItem>,
        onProgress: (current: Int, total: Int, success: Int, fail: Int) -> Unit
    ): DownloadBatchResult = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "cv_task_$taskId").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val selected = images.filter { it.selected }
        val total = selected.size
        val downloaded = mutableListOf<File>()
        var failCount = 0

        selected.forEachIndexed { idx, img ->
            val seq = idx + 1
            var saved: File? = null
            val referer = img.referer.ifBlank { sourceUrl }

            repeat(3) { attempt ->
                if (saved != null) return@repeat
                runCatching {
                    val reqBuilder = Request.Builder().url(img.url)
                    if (referer.isNotBlank()) {
                        reqBuilder.header("Referer", referer)
                    }
                    okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        val body = resp.body ?: error("Empty body")
                        val ext = guessExtension(img.url, resp.header("Content-Type"))
                        val outFile = File(workDir, String.format("%03d%s", seq, ext))
                        outFile.outputStream().use { out ->
                            body.byteStream().copyTo(out)
                        }
                        saved = outFile
                    }
                }
            }

            if (saved != null) {
                downloaded.add(saved!!)
            } else {
                failCount++
            }
            onProgress(seq, total, downloaded.size, failCount)
        }

        DownloadBatchResult(
            downloadedFiles = downloaded,
            successCount = downloaded.size,
            failCount = failCount
        )
    }

    private fun guessExtension(url: String, contentType: String?): String {
        val lower = url.substringBefore("?").lowercase()
        return when {
            lower.endsWith(".png") -> ".png"
            lower.endsWith(".webp") -> ".webp"
            lower.endsWith(".gif") -> ".gif"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> ".jpg"
            contentType?.contains("png", ignoreCase = true) == true -> ".png"
            contentType?.contains("webp", ignoreCase = true) == true -> ".webp"
            else -> ".jpg"
        }
    }
}
