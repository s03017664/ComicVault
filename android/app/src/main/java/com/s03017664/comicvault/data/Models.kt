package com.s03017664.comicvault.data

import kotlinx.serialization.Serializable

const val APP_NAME = "ComicVault"
const val APP_VERSION = "v1.0.0"
const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

@Serializable
enum class OutputMode {
    FOLDER,
    PDF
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
    val createSubfolder: Boolean = true,
    val deleteTempAfterPdf: Boolean = false,
    val maxPages: Int = 10,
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
    val pagesCrawled: Int = 0,
    val images: List<ImageItem> = emptyList(),
    val progressCurrent: Int = 0,
    val progressTotal: Int = 0,
    val successCount: Int = 0,
    val failCount: Int = 0,
    val outputSummary: String = "",
    val error: String = ""
)

@Serializable
data class HistoryRecord(
    val url: String,
    val title: String,
    val imageCount: Int,
    val outputSummary: String,
    val outputMode: OutputMode,
    val downloadedAtEpochMs: Long = System.currentTimeMillis()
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
