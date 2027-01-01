package com.s03017664.comicvault.network

import android.content.Context
import com.s03017664.comicvault.data.FailedImageItem
import com.s03017664.comicvault.data.ImageItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

data class DownloadBatchResult(
    val downloadedFiles: List<File>,
    val failedItems: List<FailedImageItem>,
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
        concurrency: Int = 3,
        requestDelaySec: Float = 0f,
        onProgress: (current: Int, total: Int, success: Int, fail: Int) -> Unit
    ): DownloadBatchResult = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "cv_task_$taskId").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }

        val selected = images.filter { it.selected }
        val total = selected.size
        val semaphore = Semaphore(concurrency.coerceIn(1, 6))
        val mutex = Mutex()

        val orderedFiles = arrayOfNulls<File>(total)
        val failedList = mutableListOf<FailedImageItem>()
        var completedCount = 0
        var successCount = 0

        coroutineScope {
            selected.mapIndexed { pos, img ->
                async(Dispatchers.IO) {
                    val seq = pos + 1
                    val referer = img.referer.ifBlank { sourceUrl }
                    val (file, err) = semaphore.withPermit {
                        val res = fetchWithExponentialBackoff(img.url, referer, workDir, seq)
                        if (requestDelaySec > 0f) {
                            delay((requestDelaySec.coerceAtMost(5f) * 250f).toLong())
                        }
                        res
                    }
                    mutex.withLock {
                        completedCount++
                        if (file != null) {
                            orderedFiles[pos] = file
                            successCount++
                        } else {
                            failedList.add(
                                FailedImageItem(
                                    index = seq,
                                    url = img.url,
                                    referer = referer,
                                    error = err.ifBlank { "下載失敗" }
                                )
                            )
                        }
                        onProgress(completedCount, total, successCount, failedList.size)
                    }
                }
            }.awaitAll()
        }

        DownloadBatchResult(
            downloadedFiles = orderedFiles.filterNotNull(),
            failedItems = failedList.sortedBy { it.index },
            successCount = successCount,
            failCount = failedList.size
        )
    }

    suspend fun retrySingleImage(
        taskId: String,
        sourceUrl: String,
        failedItem: FailedImageItem
    ): Pair<File?, String> = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "cv_task_$taskId").apply { mkdirs() }
        fetchWithExponentialBackoff(
            url = failedItem.url,
            referer = failedItem.referer.ifBlank { sourceUrl },
            workDir = workDir,
            seq = failedItem.index
        )
    }

    private suspend fun fetchWithExponentialBackoff(
        url: String,
        referer: String,
        workDir: File,
        seq: Int,
        maxRetries: Int = 3
    ): Pair<File?, String> {
        var lastError = ""
        for (attempt in 0..maxRetries) {
            try {
                val reqBuilder = Request.Builder().url(url)
                if (referer.isNotBlank()) {
                    reqBuilder.header("Referer", referer)
                }
                okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 429 || resp.code >= 500) {
                        val retryAfterSec = resp.header("Retry-After")?.toLongOrNull()
                        val backoffMs = (retryAfterSec?.times(1000L))
                            ?: (1500L * (1L shl attempt))
                        lastError = "HTTP ${resp.code}"
                        if (attempt < maxRetries) {
                            delay(backoffMs.coerceAtMost(20_000L))
                            return@use
                        }
                        return null to lastError
                    }
                    if (!resp.isSuccessful) {
                        return null to "HTTP ${resp.code}"
                    }
                    val body = resp.body ?: return null to "Empty body"
                    val ext = guessExtension(url, resp.header("Content-Type"))
                    val outFile = File(workDir, String.format("%03d%s", seq, ext))
                    outFile.outputStream().use { out ->
                        body.byteStream().copyTo(out)
                    }
                    return outFile to ""
                }
            } catch (e: Exception) {
                lastError = e.message ?: "網路錯誤"
                if (attempt < maxRetries) {
                    delay((1000L * (1L shl attempt)).coerceAtMost(12_000L))
                }
            }
        }
        return null to lastError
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
