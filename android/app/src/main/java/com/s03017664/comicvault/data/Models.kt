package com.s03017664.comicvault.data

import kotlinx.serialization.Serializable

const val APP_NAME = "ComicVault"
const val APP_VERSION = "v1.2.2"
const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

@Serializable
enum class OutputMode {
    FOLDER,
    PDF
}

@Serializable
enum class PdfBatchMode {
    INDIVIDUAL,
    COMBINED
}

@Serializable
enum class PdfQualityMode {
    LOSSLESS,
    OPTIMIZED
}

@Serializable
enum class DarkModePref {
    SYSTEM,
    DARK,
    LIGHT
}

@Serializable
data class AppSettings(
    val safTreeUri: String = "",
    val outputMode: OutputMode = OutputMode.FOLDER,
    val pdfBatchMode: PdfBatchMode = PdfBatchMode.INDIVIDUAL,
    val pdfQualityMode: PdfQualityMode = PdfQualityMode.LOSSLESS,
    val concurrency: Int = 3,
    val createSubfolder: Boolean = true,
    val deleteTempAfterPdf: Boolean = false,
    val maxPages: Int = 30,
    val requestDelaySec: Float = 1.5f,
    val minImageWidth: Int = 300,
    val minImageHeight: Int = 300,
    val skipPreviewForBatch: Boolean = false,
    val darkMode: DarkModePref = DarkModePref.DARK
)

@Serializable
data class ImageItem(
    val index: Int,
    val url: String,
    val width: Int = 0,
    val height: Int = 0,
    val alt: String = "",
    val referer: String = "",
    val selected: Boolean = true
)

data class FailedImageItem(
    val index: Int,
    val url: String,
    val referer: String,
    val error: String
)

enum class TaskStatus {
    QUEUED,
    PARSING,
    READY_PREVIEW,
    DOWNLOADING,
    MERGING,
    DONE,
    ERROR
}

data class DownloadTask(
    val id: String,
    val url: String,
    val title: String = url,
    val status: TaskStatus = TaskStatus.QUEUED,
    val alreadyDownloaded: Boolean = false,
    val skipPreview: Boolean = false,
    val includeInMerge: Boolean = true,
    val explicitPageUrls: List<String> = emptyList(),
    val pagesCrawled: Int = 0,
    val pagesTotalHint: Int = 0,
    val parseStatus: String = "",
    val images: List<ImageItem> = emptyList(),
    val cachedImagePaths: List<String> = emptyList(),
    val failedItems: List<FailedImageItem> = emptyList(),
    val progressCurrent: Int = 0,
    val progressTotal: Int = 0,
    val successCount: Int = 0,
    val failCount: Int = 0,
    val outputSummary: String = "",
    val outputUri: String = "",
    val error: String = ""
)

@Serializable
data class HistoryRecord(
    val url: String,
    val title: String,
    val imageCount: Int,
    val pageCount: Int = 0,
    val fileSizeBytes: Long = 0L,
    val outputSummary: String,
    val outputUri: String = "",
    val outputMode: OutputMode,
    val downloadedAtEpochMs: Long = System.currentTimeMillis()
)

data class PdfToolboxItem(
    val id: String,
    val name: String,
    val uriOrPath: String,
    val pageCount: Int = 0,
    val fileSizeBytes: Long = 0L
)

@Serializable
data class BackupPayload(
    val app: String = APP_NAME,
    val version: String = APP_VERSION,
    val exportedAtEpochMs: Long = System.currentTimeMillis(),
    val settings: AppSettings,
    val history: List<HistoryRecord>,
    val manualCookies: Map<String, String>? = null
)

data class PresetLoginSite(
    val name: String,
    val domain: String,
    val url: String
)

val PRESET_LOGIN_SITES = listOf(
    PresetLoginSite("Pixiv", "pixiv.net", "https://accounts.pixiv.net/login"),
    PresetLoginSite("DMM / FANZA", "dmm.co.jp", "https://accounts.dmm.co.jp/service/login/password")
)
