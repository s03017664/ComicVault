package com.s03017664.comicvault.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.s03017664.comicvault.ComicVaultApp
import com.s03017664.comicvault.data.AppSettings
import com.s03017664.comicvault.data.DownloadTask
import com.s03017664.comicvault.data.HistoryRecord
import com.s03017664.comicvault.data.OutputMode
import com.s03017664.comicvault.data.TaskStatus
import com.s03017664.comicvault.network.ImageDownloader
import com.s03017664.comicvault.output.PdfMerger
import com.s03017664.comicvault.output.SafStorageManager
import com.s03017664.comicvault.parser.WebViewExtractor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as ComicVaultApp
    private val store = app.localStore
    private val extractor = WebViewExtractor(application, app.okHttpClient)
    private val downloader = ImageDownloader(application, app.okHttpClient)
    private val storage = SafStorageManager(application)
    private val pdfMerger = PdfMerger()

    private val _settings = MutableStateFlow(store.loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val _selectedTaskId = MutableStateFlow<String?>(null)
    val selectedTaskId: StateFlow<String?> = _selectedTaskId.asStateFlow()

    private val _history = MutableStateFlow(store.loadHistory())
    val history: StateFlow<List<HistoryRecord>> = _history.asStateFlow()

    private val _manualCookies = MutableStateFlow(store.loadManualCookies())
    val manualCookies: StateFlow<Map<String, String>> = _manualCookies.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    fun updateSettings(newSettings: AppSettings) {
        store.saveSettings(newSettings)
        _settings.value = newSettings
    }

    fun selectTask(taskId: String?) {
        _selectedTaskId.value = taskId
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    fun enqueueUrls(rawText: String, skipPreviewOverride: Boolean) {
        val urls = rawText.lines()
            .map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
        if (urls.isEmpty()) return

        val historyUrls = _history.value.map { it.url }.toSet()
        val created = urls.map { url ->
            DownloadTask(
                id = UUID.randomUUID().toString().take(8),
                url = url,
                title = url,
                status = TaskStatus.QUEUED,
                alreadyDownloaded = url in historyUrls,
                skipPreview = skipPreviewOverride
            )
        }
        _tasks.update { it + created }
        if (_selectedTaskId.value == null && created.isNotEmpty()) {
            _selectedTaskId.value = created.first().id
        }

        viewModelScope.launch {
            for (t in created) {
                parseTask(t.id)
                val parsed = _tasks.value.find { it.id == t.id }
                if (parsed != null && parsed.status == TaskStatus.READY_PREVIEW && parsed.skipPreview) {
                    downloadTask(t.id, _settings.value.outputMode)
                }
            }
        }
    }

    fun clearTasks() {
        _tasks.value = emptyList()
        _selectedTaskId.value = null
    }

    fun retryTask(taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        viewModelScope.launch {
            if (task.images.isNotEmpty()) {
                downloadTask(taskId, _settings.value.outputMode)
            } else {
                parseTask(taskId)
            }
        }
    }

    fun toggleImageSelection(taskId: String, imageUrl: String) {
        updateTask(taskId) { task ->
            task.copy(
                images = task.images.map { img ->
                    if (img.url == imageUrl) img.copy(selected = !img.selected) else img
                }
            )
        }
    }

    fun setAllImagesSelected(taskId: String, selected: Boolean) {
        updateTask(taskId) { task ->
            task.copy(images = task.images.map { it.copy(selected = selected) })
        }
    }

    fun filterSmallImages(taskId: String) {
        val s = _settings.value
        updateTask(taskId) { task ->
            task.copy(
                images = task.images.map { img ->
                    val tooSmall = (img.width in 1 until s.minImageWidth) ||
                        (img.height in 1 until s.minImageHeight)
                    if (tooSmall) img.copy(selected = false) else img
                }
            )
        }
    }

    fun startDownload(taskId: String, mode: OutputMode) {
        viewModelScope.launch {
            downloadTask(taskId, mode)
        }
    }

    private suspend fun parseTask(taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        val s = _settings.value
        updateTask(taskId) { it.copy(status = TaskStatus.PARSING, error = "") }
        runCatching {
            extractor.extract(
                startUrl = task.url,
                maxPages = s.maxPages,
                requestDelaySec = s.requestDelaySec,
                minWidth = s.minImageWidth,
                minHeight = s.minImageHeight
            )
        }.onSuccess { res ->
            updateTask(taskId) {
                it.copy(
                    title = res.title,
                    pagesCrawled = res.pagesCrawled,
                    images = res.images,
                    progressTotal = res.images.count { img -> img.selected },
                    status = if (res.images.isNotEmpty()) TaskStatus.READY_PREVIEW else TaskStatus.ERROR,
                    error = if (res.images.isEmpty()) "未偵測到圖片（若需登入，請先至「登入管理」完成登入）" else ""
                )
            }
        }.onFailure { err ->
            updateTask(taskId) {
                it.copy(status = TaskStatus.ERROR, error = err.message ?: "解析失敗")
            }
        }
    }

    private suspend fun downloadTask(taskId: String, mode: OutputMode) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        val s = _settings.value
        val selected = task.images.filter { it.selected }
        if (selected.isEmpty()) {
            _statusBanner.value = "請至少勾選一張圖片"
            return
        }

        updateTask(taskId) {
            it.copy(
                status = TaskStatus.DOWNLOADING,
                progressCurrent = 0,
                progressTotal = selected.size,
                successCount = 0,
                failCount = 0,
                error = ""
            )
        }

        runCatching {
            val batch = downloader.downloadToCache(
                taskId = taskId,
                sourceUrl = task.url,
                images = task.images
            ) { cur, total, ok, fail ->
                updateTask(taskId) {
                    it.copy(
                        progressCurrent = cur,
                        progressTotal = total,
                        successCount = ok,
                        failCount = fail
                    )
                }
            }

            if (batch.downloadedFiles.isEmpty()) {
                error("所有圖片下載失敗，請檢查網路或登入狀態")
            }

            val outputSummary = if (mode == OutputMode.PDF) {
                updateTask(taskId) { it.copy(status = TaskStatus.MERGING) }
                val tempPdf = File(app.cacheDir, "cv_pdf_${taskId}.pdf")
                pdfMerger.mergeImagesToPdf(
                    imageFiles = batch.downloadedFiles,
                    outputPdfFile = tempPdf,
                    deleteTempImages = s.deleteTempAfterPdf
                )
                val savedPdf = storage.savePdfToDestination(tempPdf, task.title, s.safTreeUri)
                if (!s.deleteTempAfterPdf) {
                    storage.saveImagesToDestination(
                        files = batch.downloadedFiles,
                        title = task.title,
                        safTreeUri = s.safTreeUri,
                        createSubfolder = s.createSubfolder
                    )
                }
                tempPdf.delete()
                savedPdf
            } else {
                storage.saveImagesToDestination(
                    files = batch.downloadedFiles,
                    title = task.title,
                    safTreeUri = s.safTreeUri,
                    createSubfolder = s.createSubfolder
                )
            }

            val updatedHistory = store.addHistory(
                HistoryRecord(
                    url = task.url,
                    title = task.title,
                    imageCount = batch.successCount,
                    outputSummary = outputSummary,
                    outputMode = mode
                )
            )
            _history.value = updatedHistory

            updateTask(taskId) {
                it.copy(
                    status = TaskStatus.DONE,
                    alreadyDownloaded = true,
                    outputSummary = outputSummary
                )
            }
        }.onFailure { err ->
            updateTask(taskId) {
                it.copy(status = TaskStatus.ERROR, error = err.message ?: "下載失敗")
            }
        }
    }

    fun saveManualCookie(domain: String, cookieStr: String) {
        if (domain.isBlank()) return
        _manualCookies.value = store.saveManualCookie(domain, cookieStr)
        _statusBanner.value = "已儲存 $domain 的 Cookie"
    }

    fun deleteManualCookie(domain: String) {
        _manualCookies.value = store.deleteManualCookie(domain)
    }

    fun clearHistory() {
        store.saveHistory(emptyList())
        _history.value = emptyList()
    }

    fun exportBackupJson(includeCookies: Boolean): String {
        return store.exportBackupJson(includeCookies)
    }

    fun importBackupJson(rawJson: String) {
        runCatching {
            val (_, histCount, cookieCount) = store.importBackupJson(rawJson)
            _settings.value = store.loadSettings()
            _history.value = store.loadHistory()
            _manualCookies.value = store.loadManualCookies()
            _statusBanner.value = "匯入成功：歷史 +$histCount 筆、Cookie +$cookieCount 筆"
        }.onFailure {
            _statusBanner.value = "匯入失敗：${it.message}"
        }
    }

    private fun updateTask(taskId: String, transform: (DownloadTask) -> DownloadTask) {
        _tasks.update { list ->
            list.map { if (it.id == taskId) transform(it) else it }
        }
    }
}
