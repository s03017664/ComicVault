package com.s03017664.comicvault.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.s03017664.comicvault.ComicVaultApp
import com.s03017664.comicvault.data.*
import com.s03017664.comicvault.network.ImageDownloader
import com.s03017664.comicvault.output.ChapterMergeGroup
import com.s03017664.comicvault.output.PdfMerger
import com.s03017664.comicvault.output.SafStorageManager
import com.s03017664.comicvault.parser.WebViewExtractor
import com.s03017664.comicvault.service.DownloadForegroundService
import com.s03017664.comicvault.service.DownloadServiceBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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

    private val _toolboxItems = MutableStateFlow<List<PdfToolboxItem>>(emptyList())
    val toolboxItems: StateFlow<List<PdfToolboxItem>> = _toolboxItems.asStateFlow()

    private val _toolboxBusy = MutableStateFlow(false)
    val toolboxBusy: StateFlow<Boolean> = _toolboxBusy.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private var activeDownloadJob: Job? = null
    private val urlRegex = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

    init {
        DownloadServiceBridge.onCancelCallback = {
            activeDownloadJob?.cancel()
            _statusBanner.value = "已從通知欄取消目前下載任務"
        }
    }

    fun updateSettings(newSettings: AppSettings) {
        val clamped = newSettings.copy(concurrency = newSettings.concurrency.coerceIn(1, 6))
        store.saveSettings(clamped)
        _settings.value = clamped
    }

    fun selectTask(taskId: String?) {
        _selectedTaskId.value = taskId
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    fun toggleTaskIncludeInMerge(taskId: String) {
        updateTask(taskId) { it.copy(includeInMerge = !it.includeInMerge) }
    }

    fun moveTask(fromIndex: Int, toIndex: Int) {
        _tasks.update { list ->
            if (fromIndex !in list.indices || toIndex !in list.indices) return@update list
            list.toMutableList().apply {
                val moved = removeAt(fromIndex)
                add(toIndex, moved)
            }
        }
    }

    fun enqueueSharedText(sharedText: String) {
        val extracted = urlRegex.findAll(sharedText).map { it.value.trimEnd('.', ',', ')', ']') }.distinct().toList()
        if (extracted.isEmpty()) {
            _statusBanner.value = "分享內容中未偵測到有效網址"
            return
        }
        _statusBanner.value = "已從系統分享加入 ${extracted.size} 條連結"
        val s = _settings.value
        enqueueUrls(
            rawText = extracted.joinToString("\n"),
            skipPreviewOverride = s.skipPreviewForBatch,
            outputModeOverride = s.outputMode,
            pdfBatchModeOverride = s.pdfBatchMode,
            combinedPdfName = "ComicVault_Batch_Combined",
            deleteTempOverride = s.deleteTempAfterPdf
        )
    }

    fun enqueueUrls(
        rawText: String,
        skipPreviewOverride: Boolean,
        outputModeOverride: OutputMode = _settings.value.outputMode,
        pdfBatchModeOverride: PdfBatchMode = _settings.value.pdfBatchMode,
        combinedPdfName: String = "ComicVault_Batch_Combined",
        deleteTempOverride: Boolean = _settings.value.deleteTempAfterPdf
    ) {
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
                skipPreview = skipPreviewOverride,
                includeInMerge = true
            )
        }
        _tasks.update { it + created }
        if (_selectedTaskId.value == null && created.isNotEmpty()) {
            _selectedTaskId.value = created.first().id
        }

        val combineAfter = outputModeOverride == OutputMode.PDF && pdfBatchModeOverride == PdfBatchMode.COMBINED

        viewModelScope.launch {
            for (t in created) {
                parseTask(t.id)
                val parsed = _tasks.value.find { it.id == t.id }
                if (parsed != null && parsed.status == TaskStatus.READY_PREVIEW && parsed.skipPreview) {
                    val dlMode = if (combineAfter) OutputMode.FOLDER else outputModeOverride
                    downloadTask(t.id, dlMode, _settings.value.pdfQualityMode)
                }
            }
            if (combineAfter && skipPreviewOverride) {
                val createdIds = created.map { it.id }.toSet()
                val ready = _tasks.value.filter { it.id in createdIds && it.includeInMerge && it.status == TaskStatus.DONE }
                val expectedCount = _tasks.value.count { it.id in createdIds && it.includeInMerge }
                if (ready.isNotEmpty() && ready.size == expectedCount) {
                    combineTasksInternal(
                        tasksToCombine = ready,
                        outputName = combinedPdfName,
                        qualityMode = _settings.value.pdfQualityMode,
                        deleteTempFiles = deleteTempOverride
                    )
                }
            }
        }
    }

    fun combineSelectedQueueTasks(
        outputName: String,
        qualityMode: PdfQualityMode,
        deleteTempFiles: Boolean
    ) {
        val selected = _tasks.value.filter {
            it.includeInMerge && (it.cachedImagePaths.isNotEmpty() || it.outputUri.isNotBlank())
        }
        if (selected.isEmpty()) {
            _statusBanner.value = "沒有已完成下載且被勾選的連結可合併"
            return
        }
        viewModelScope.launch {
            combineTasksInternal(selected, outputName, qualityMode, deleteTempFiles)
        }
    }

    private suspend fun combineTasksInternal(
        tasksToCombine: List<DownloadTask>,
        outputName: String,
        qualityMode: PdfQualityMode,
        deleteTempFiles: Boolean
    ) {
        val cleanName = outputName.trim().ifBlank { "ComicVault_Batch_Combined" }
        DownloadForegroundService.updateProgress(app, "ComicVault 合併合訂本 PDF", cleanName, 0, 0)
        runCatching {
            val chapters = tasksToCombine.map { t ->
                ChapterMergeGroup(
                    title = t.title,
                    imageFiles = t.cachedImagePaths.map { File(it) }.filter { it.exists() },
                    pdfUriOrPath = if (t.outputSummary.endsWith(".pdf", true)) t.outputUri else ""
                )
            }
            val tempOut = File(app.cacheDir, "cv_batch_${System.currentTimeMillis()}.pdf")
            val stats = pdfMerger.mergeChapterGroupsToSinglePdf(
                context = app,
                chapters = chapters,
                outputPdfFile = tempOut,
                qualityMode = qualityMode,
                deleteTempFiles = deleteTempFiles
            )
            val saved = storage.savePdfToDestination(tempOut, cleanName, _settings.value.safTreeUri)
            tempOut.delete()

            val updatedHistory = store.addHistory(
                HistoryRecord(
                    url = "local://batch-combined/${storage.sanitizeName(cleanName)}",
                    title = cleanName.removeSuffix(".pdf"),
                    imageCount = stats.pageCount,
                    pageCount = stats.pageCount,
                    fileSizeBytes = saved.fileSizeBytes,
                    outputSummary = saved.displaySummary,
                    outputUri = saved.openableUriOrPath,
                    outputMode = OutputMode.PDF
                )
            )
            _history.value = updatedHistory
            _statusBanner.value = "合訂本合併成功！共 ${stats.pageCount} 頁（${stats.bookmarkCount} 章節書籤）→ ${saved.displaySummary}"
        }.onFailure { err ->
            _statusBanner.value = "合訂本合併失敗：${err.message}"
        }
        DownloadForegroundService.stop(app)
    }

    fun enqueueTemplateTask(
        templateUrl: String,
        startPage: Int,
        endPage: Int,
        skipPreviewOverride: Boolean,
        outputModeOverride: OutputMode
    ) {
        val tpl = templateUrl.trim()
        if (!tpl.contains("{page}")) {
            _statusBanner.value = "範本網址必須包含 {page} 佔位符"
            return
        }
        val s = startPage.coerceAtLeast(1)
        val e = endPage.coerceAtLeast(s).coerceAtMost(s + 499)
        val expanded = (s..e).map { p -> tpl.replace("{page}", p.toString()) }

        val task = DownloadTask(
            id = UUID.randomUUID().toString().take(8),
            url = expanded.first(),
            title = "$tpl ($s-$e 頁)",
            status = TaskStatus.QUEUED,
            skipPreview = skipPreviewOverride,
            includeInMerge = true,
            explicitPageUrls = expanded,
            pagesTotalHint = expanded.size
        )
        _tasks.update { it + task }
        if (_selectedTaskId.value == null) _selectedTaskId.value = task.id

        viewModelScope.launch {
            parseTask(task.id)
            val parsed = _tasks.value.find { it.id == task.id }
            if (parsed != null && parsed.status == TaskStatus.READY_PREVIEW && parsed.skipPreview) {
                downloadTask(task.id, outputModeOverride, _settings.value.pdfQualityMode)
            }
        }
    }

    fun clearTasks() {
        _tasks.value = emptyList()
        _selectedTaskId.value = null
    }

    fun retryTask(taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        val s = _settings.value
        val dlMode = if (s.outputMode == OutputMode.PDF && s.pdfBatchMode == PdfBatchMode.COMBINED) {
            OutputMode.FOLDER
        } else {
            s.outputMode
        }
        if (task.images.isNotEmpty()) {
            startDownload(taskId, dlMode, s.pdfQualityMode)
        } else {
            viewModelScope.launch { parseTask(taskId) }
        }
    }

    fun retrySingleFailedImage(taskId: String, failedItem: FailedImageItem) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        viewModelScope.launch {
            _statusBanner.value = "正在補抓第 #${failedItem.index} 張圖片..."
            val (file, err) = downloader.retrySingleImage(taskId, task.url, failedItem)
            if (file != null) {
                storage.saveImagesToDestination(
                    files = listOf(file),
                    title = task.title,
                    safTreeUri = _settings.value.safTreeUri,
                    createSubfolder = _settings.value.createSubfolder
                )
                updateTask(taskId) { t ->
                    val remaining = t.failedItems.filterNot { it.index == failedItem.index }
                    val updatedPaths = (t.cachedImagePaths + file.absolutePath).distinct().sorted()
                    t.copy(
                        cachedImagePaths = updatedPaths,
                        failedItems = remaining,
                        successCount = updatedPaths.size,
                        failCount = remaining.size
                    )
                }
                _statusBanner.value = "第 #${failedItem.index} 張補抓成功！"
            } else {
                _statusBanner.value = "第 #${failedItem.index} 張補抓失敗：$err"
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

    fun startDownload(
        taskId: String,
        mode: OutputMode,
        qualityMode: PdfQualityMode = _settings.value.pdfQualityMode
    ) {
        activeDownloadJob = viewModelScope.launch {
            downloadTask(taskId, mode, qualityMode)
        }
    }

    private suspend fun parseTask(taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        val s = _settings.value
        updateTask(taskId) { it.copy(status = TaskStatus.PARSING, parseStatus = "正在載入第 1 頁...", error = "") }
        runCatching {
            extractor.extract(
                startUrl = task.url,
                maxPages = s.maxPages,
                requestDelaySec = s.requestDelaySec,
                minWidth = s.minImageWidth,
                minHeight = s.minImageHeight,
                explicitPageUrls = task.explicitPageUrls
            ) { curPage, totalHint, imgCount ->
                val statusText = if (totalHint > 0) {
                    "正在解析第 $curPage / $totalHint 頁，已累計 $imgCount 張圖片"
                } else {
                    "正在解析第 $curPage 頁，已累計 $imgCount 張圖片"
                }
                updateTask(taskId) {
                    it.copy(
                        pagesCrawled = curPage,
                        pagesTotalHint = totalHint,
                        parseStatus = statusText
                    )
                }
            }
        }.onSuccess { res ->
            updateTask(taskId) {
                it.copy(
                    title = res.title,
                    pagesCrawled = res.pagesCrawled,
                    pagesTotalHint = res.pagesTotalHint,
                    parseStatus = "解析完成（共 ${res.pagesCrawled} 頁，${res.images.size} 張圖片）",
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

    private suspend fun downloadTask(taskId: String, mode: OutputMode, qualityMode: PdfQualityMode) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        val s = _settings.value
        val selected = task.images.filter { it.selected }
        if (selected.isEmpty()) {
            _statusBanner.value = "請至少勾選一張圖片"
            return
        }

        DownloadServiceBridge.resetCancel()
        DownloadForegroundService.updateProgress(app, "ComicVault 下載中", task.title, 0, selected.size)

        updateTask(taskId) {
            it.copy(
                status = TaskStatus.DOWNLOADING,
                progressCurrent = 0,
                progressTotal = selected.size,
                successCount = 0,
                failCount = 0,
                failedItems = emptyList(),
                error = ""
            )
        }

        try {
            val batch = downloader.downloadToCache(
                taskId = taskId,
                sourceUrl = task.url,
                images = task.images,
                concurrency = s.concurrency,
                requestDelaySec = s.requestDelaySec
            ) { cur, total, ok, fail ->
                DownloadForegroundService.updateProgress(
                    app, "ComicVault 下載中 ($cur/$total)", task.title, cur, total
                )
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

            val cachedPaths = batch.downloadedFiles.map { it.absolutePath }
            var pageCount = batch.successCount
            val savedOutput = if (mode == OutputMode.PDF) {
                updateTask(taskId) { it.copy(status = TaskStatus.MERGING) }
                DownloadForegroundService.updateProgress(app, "ComicVault 合併 PDF 中", task.title, 0, 0)
                val tempPdf = File(app.cacheDir, "cv_pdf_${taskId}.pdf")
                val stats = pdfMerger.mergeImagesToPdf(
                    imageFiles = batch.downloadedFiles,
                    outputPdfFile = tempPdf,
                    deleteTempImages = s.deleteTempAfterPdf,
                    qualityMode = qualityMode
                )
                pageCount = stats.pageCount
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
                    pageCount = pageCount,
                    fileSizeBytes = savedOutput.fileSizeBytes,
                    outputSummary = savedOutput.displaySummary,
                    outputUri = savedOutput.openableUriOrPath,
                    outputMode = mode
                )
            )
            _history.value = updatedHistory

            updateTask(taskId) {
                it.copy(
                    status = TaskStatus.DONE,
                    alreadyDownloaded = true,
                    cachedImagePaths = cachedPaths,
                    failedItems = batch.failedItems,
                    outputSummary = savedOutput.displaySummary,
                    outputUri = savedOutput.openableUriOrPath
                )
            }
        } catch (ce: CancellationException) {
            updateTask(taskId) { it.copy(status = TaskStatus.ERROR, error = "已取消下載") }
        } catch (err: Exception) {
            updateTask(taskId) {
                it.copy(status = TaskStatus.ERROR, error = err.message ?: "下載失敗")
            }
        } finally {
            DownloadForegroundService.stop(app)
        }
    }

    // --- PDF Toolbox ---
    fun addPdfUrisToToolbox(uris: List<Uri>) {
        viewModelScope.launch {
            val existing = _toolboxItems.value.map { it.uriOrPath }.toMutableSet()
            val added = mutableListOf<PdfToolboxItem>()
            for (uri in uris) {
                val key = uri.toString()
                if (!existing.add(key)) continue
                val name = resolveDisplayName(uri)
                val (pages, size) = pdfMerger.inspectPdfInfo(app, key)
                added.add(
                    PdfToolboxItem(
                        id = UUID.randomUUID().toString().take(8),
                        name = name,
                        uriOrPath = key,
                        pageCount = pages,
                        fileSizeBytes = size
                    )
                )
            }
            if (added.isNotEmpty()) {
                _toolboxItems.update { it + added }
            }
        }
    }

    fun addHistoryPdfsToToolbox(records: List<HistoryRecord>) {
        viewModelScope.launch {
            val existing = _toolboxItems.value.map { it.uriOrPath }.toMutableSet()
            val added = mutableListOf<PdfToolboxItem>()
            for (rec in records) {
                val target = rec.outputUri
                if (target.isBlank() || !existing.add(target)) continue
                val (pages, size) = pdfMerger.inspectPdfInfo(app, target)
                added.add(
                    PdfToolboxItem(
                        id = UUID.randomUUID().toString().take(8),
                        name = if (rec.title.endsWith(".pdf", true)) rec.title else "${rec.title}.pdf",
                        uriOrPath = target,
                        pageCount = if (pages > 0) pages else rec.pageCount,
                        fileSizeBytes = if (size > 0) size else rec.fileSizeBytes
                    )
                )
            }
            if (added.isNotEmpty()) {
                _toolboxItems.update { it + added }
                _statusBanner.value = "已送入 ${added.size} 個 PDF 至 PDF 工具箱"
            }
        }
    }

    fun moveToolboxItem(fromIndex: Int, toIndex: Int) {
        _toolboxItems.update { list ->
            if (fromIndex !in list.indices || toIndex !in list.indices) return@update list
            list.toMutableList().apply {
                val item = removeAt(fromIndex)
                add(toIndex, item)
            }
        }
    }

    fun removeToolboxItem(id: String) {
        _toolboxItems.update { it.filterNot { item -> item.id == id } }
    }

    fun clearToolbox() {
        _toolboxItems.value = emptyList()
    }

    fun mergeToolboxPdfs(outputName: String, deleteOriginals: Boolean) {
        val items = _toolboxItems.value
        if (items.size < 2) {
            _statusBanner.value = "請至少選取兩個 PDF 檔案進行合併"
            return
        }
        viewModelScope.launch {
            _toolboxBusy.value = true
            DownloadForegroundService.updateProgress(app, "ComicVault PDF 合併中", outputName, 0, 0)
            runCatching {
                val tempOut = File(app.cacheDir, "cv_merged_${System.currentTimeMillis()}.pdf")
                val stats = pdfMerger.mergePdfsWithBookmarks(app, items, tempOut, deleteOriginals)
                val saved = storage.savePdfToDestination(tempOut, outputName, _settings.value.safTreeUri)
                tempOut.delete()

                val updatedHistory = store.addHistory(
                    HistoryRecord(
                        url = "local://merged/${storage.sanitizeName(outputName)}",
                        title = outputName.removeSuffix(".pdf"),
                        imageCount = stats.pageCount,
                        pageCount = stats.pageCount,
                        fileSizeBytes = saved.fileSizeBytes,
                        outputSummary = saved.displaySummary,
                        outputUri = saved.openableUriOrPath,
                        outputMode = OutputMode.PDF
                    )
                )
                _history.value = updatedHistory
                if (deleteOriginals) _toolboxItems.value = emptyList()
                _statusBanner.value = "合併完成！共 ${stats.pageCount} 頁（${stats.bookmarkCount} 個章節書籤）→ ${saved.displaySummary}"
            }.onFailure { err ->
                _statusBanner.value = "合併失敗：${err.message}"
            }
            _toolboxBusy.value = false
            DownloadForegroundService.stop(app)
        }
    }

    suspend fun loadPdfCover(uriOrPath: String, targetWidth: Int = 240): Bitmap? {
        return pdfMerger.renderPdfCoverBitmap(app, uriOrPath, targetWidth)
    }

    private fun resolveDisplayName(uri: Uri): String {
        runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx) ?: "document.pdf"
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast("/") ?: "document.pdf"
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
