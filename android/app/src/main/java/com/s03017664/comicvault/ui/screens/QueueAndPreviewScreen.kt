package com.s03017664.comicvault.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.s03017664.comicvault.data.*
import com.s03017664.comicvault.ui.MainViewModel

@Composable
fun QueueAndPreviewScreen(
    vm: MainViewModel,
    isExpandedScreen: Boolean
) {
    val tasks by vm.tasks.collectAsState()
    val selectedTaskId by vm.selectedTaskId.collectAsState()
    val settings by vm.settings.collectAsState()
    val activeTask = tasks.find { it.id == selectedTaskId }

    var showCompactPreview by remember { mutableStateOf(false) }

    if (isExpandedScreen) {
        Row(
            modifier = Modifier.fillMaxSize().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(modifier = Modifier.weight(0.47f)) {
                QueuePane(
                    tasks = tasks,
                    activeTaskId = selectedTaskId,
                    settings = settings,
                    onEnqueue = { text, skip, outMode, batchMode, combinedName, delTemp ->
                        vm.enqueueUrls(text, skip, outMode, batchMode, combinedName, delTemp)
                    },
                    onEnqueueTemplate = { tpl, startP, endP, skip, outMode ->
                        vm.enqueueTemplateTask(tpl, startP, endP, skip, outMode)
                    },
                    onClear = { vm.clearTasks() },
                    onSelectTask = { vm.selectTask(it) },
                    onRetry = { vm.retryTask(it) },
                    onRetrySingle = { taskId, failed -> vm.retrySingleFailedImage(taskId, failed) },
                    onToggleInclude = { vm.toggleTaskIncludeInMerge(it) },
                    onMoveTask = { from, to -> vm.moveTask(from, to) },
                    onCombineSelected = { name, quality, delTemp ->
                        vm.combineSelectedQueueTasks(name, quality, delTemp)
                    }
                )
            }
            Box(modifier = Modifier.weight(0.53f)) {
                PreviewPane(
                    task = activeTask,
                    settings = settings,
                    showBack = false,
                    onBack = {},
                    onToggleImage = { url -> activeTask?.let { vm.toggleImageSelection(it.id, url) } },
                    onSelectAll = { activeTask?.let { vm.setAllImagesSelected(it.id, true) } },
                    onDeselectAll = { activeTask?.let { vm.setAllImagesSelected(it.id, false) } },
                    onFilterSmall = { activeTask?.let { vm.filterSmallImages(it.id) } },
                    onDownloadFolder = { activeTask?.let { vm.startDownload(it.id, OutputMode.FOLDER) } },
                    onDownloadPdf = { quality -> activeTask?.let { vm.startDownload(it.id, OutputMode.PDF, quality) } }
                )
            }
        }
    } else {
        if (showCompactPreview && activeTask != null) {
            Box(modifier = Modifier.fillMaxSize().padding(12.dp)) {
                PreviewPane(
                    task = activeTask,
                    settings = settings,
                    showBack = true,
                    onBack = { showCompactPreview = false },
                    onToggleImage = { url -> vm.toggleImageSelection(activeTask.id, url) },
                    onSelectAll = { vm.setAllImagesSelected(activeTask.id, true) },
                    onDeselectAll = { vm.setAllImagesSelected(activeTask.id, false) },
                    onFilterSmall = { vm.filterSmallImages(activeTask.id) },
                    onDownloadFolder = { vm.startDownload(activeTask.id, OutputMode.FOLDER) },
                    onDownloadPdf = { quality -> vm.startDownload(activeTask.id, OutputMode.PDF, quality) }
                )
            }
        } else {
            Box(modifier = Modifier.fillMaxSize().padding(12.dp)) {
                QueuePane(
                    tasks = tasks,
                    activeTaskId = selectedTaskId,
                    settings = settings,
                    onEnqueue = { text, skip, outMode, batchMode, combinedName, delTemp ->
                        vm.enqueueUrls(text, skip, outMode, batchMode, combinedName, delTemp)
                    },
                    onEnqueueTemplate = { tpl, startP, endP, skip, outMode ->
                        vm.enqueueTemplateTask(tpl, startP, endP, skip, outMode)
                    },
                    onClear = { vm.clearTasks() },
                    onSelectTask = {
                        vm.selectTask(it)
                        showCompactPreview = true
                    },
                    onRetry = { vm.retryTask(it) },
                    onRetrySingle = { taskId, failed -> vm.retrySingleFailedImage(taskId, failed) },
                    onToggleInclude = { vm.toggleTaskIncludeInMerge(it) },
                    onMoveTask = { from, to -> vm.moveTask(from, to) },
                    onCombineSelected = { name, quality, delTemp ->
                        vm.combineSelectedQueueTasks(name, quality, delTemp)
                    }
                )
            }
        }
    }
}

@Composable
private fun QueuePane(
    tasks: List<DownloadTask>,
    activeTaskId: String?,
    settings: AppSettings,
    onEnqueue: (String, Boolean, OutputMode, PdfBatchMode, String, Boolean) -> Unit,
    onEnqueueTemplate: (String, Int, Int, Boolean, OutputMode) -> Unit,
    onClear: () -> Unit,
    onSelectTask: (String) -> Unit,
    onRetry: (String) -> Unit,
    onRetrySingle: (String, FailedImageItem) -> Unit,
    onToggleInclude: (String) -> Unit,
    onMoveTask: (Int, Int) -> Unit,
    onCombineSelected: (String, PdfQualityMode, Boolean) -> Unit
) {
    var urlInput by remember { mutableStateOf("") }
    var skipPreview by remember(settings.skipPreviewForBatch) { mutableStateOf(settings.skipPreviewForBatch) }
    var outputMode by remember(settings.outputMode) { mutableStateOf(settings.outputMode) }
    var pdfBatchMode by remember(settings.pdfBatchMode) { mutableStateOf(settings.pdfBatchMode) }
    var combinedPdfName by remember { mutableStateOf("ComicVault_Batch_Combined") }
    var deleteTemp by remember(settings.deleteTempAfterPdf) { mutableStateOf(settings.deleteTempAfterPdf) }
    var showTemplateExpander by remember { mutableStateOf(false) }
    var templateUrl by remember { mutableStateOf(TextFieldValue("")) }
    var templateStart by remember { mutableStateOf("1") }
    var templateEnd by remember { mutableStateOf("13") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("批次網址輸入（每行一條，亦支援系統分享）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                        placeholder = { Text("貼上多條網頁或 Pixiv / DMM 連結...") },
                        maxLines = 6
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = outputMode == OutputMode.FOLDER,
                            onClick = { outputMode = OutputMode.FOLDER },
                            label = { Text("輸出：資料夾") }
                        )
                        FilterChip(
                            selected = outputMode == OutputMode.PDF,
                            onClick = { outputMode = OutputMode.PDF },
                            label = { Text("輸出：PDF") }
                        )
                    }

                    if (outputMode == OutputMode.PDF) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = pdfBatchMode == PdfBatchMode.INDIVIDUAL,
                                onClick = { pdfBatchMode = PdfBatchMode.INDIVIDUAL },
                                label = { Text("各自獨立 PDF", style = MaterialTheme.typography.labelSmall) }
                            )
                            FilterChip(
                                selected = pdfBatchMode == PdfBatchMode.COMBINED,
                                onClick = { pdfBatchMode = PdfBatchMode.COMBINED },
                                label = { Text("全部合併單一 PDF", style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                        if (pdfBatchMode == PdfBatchMode.COMBINED) {
                            OutlinedTextField(
                                value = combinedPdfName,
                                onValueChange = { combinedPdfName = it },
                                label = { Text("合訂本自訂檔名") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = deleteTemp, onCheckedChange = { deleteTemp = it })
                                Text("合併後自動刪除暫存圖片／個別分檔", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = skipPreview, onCheckedChange = { skipPreview = it })
                        Text("批次任務免預覽直接下載", style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (urlInput.isNotBlank()) {
                                    onEnqueue(urlInput, skipPreview, outputMode, pdfBatchMode, combinedPdfName, deleteTemp)
                                    urlInput = ""
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("開始解析／加入佇列")
                        }
                        OutlinedButton(onClick = onClear) { Text("清空") }
                    }

                    // Collapsible Manual Page-Range Template Expander
                    TextButton(
                        onClick = { showTemplateExpander = !showTemplateExpander },
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Text(
                            if (showTemplateExpander) "▼ 收合：頁數範本展開（手動保底）" else "▶ 展開：頁數範本展開（手動指定頁數範圍）",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    if (showTemplateExpander) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "反白頁碼後點擊右側按鈕替換：",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                            )
                            FilledTonalButton(
                                onClick = {
                                    val txt = templateUrl.text
                                    val minIdx = minOf(templateUrl.selection.start, templateUrl.selection.end).coerceIn(0, txt.length)
                                    val maxIdx = maxOf(templateUrl.selection.start, templateUrl.selection.end).coerceIn(minIdx, txt.length)
                                    val placeholder = "{page}"
                                    val newText = txt.replaceRange(minIdx, maxIdx, placeholder)
                                    val newCursor = minIdx + placeholder.length
                                    templateUrl = TextFieldValue(text = newText, selection = TextRange(newCursor))
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text("選取處 → {page}", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        OutlinedTextField(
                            value = templateUrl,
                            onValueChange = { templateUrl = it },
                            label = { Text("含 {page} 網址範本") },
                            placeholder = { Text("https://example.com/D/{page}?id=709944") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = templateStart,
                                onValueChange = { templateStart = it.filter { ch -> ch.isDigit() } },
                                label = { Text("起始頁") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = templateEnd,
                                onValueChange = { templateEnd = it.filter { ch -> ch.isDigit() } },
                                label = { Text("結束頁") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                        }
                        Button(
                            onClick = {
                                val s = templateStart.toIntOrNull() ?: 1
                                val e = templateEnd.toIntOrNull() ?: s
                                onEnqueueTemplate(templateUrl.text, s, e, skipPreview, outputMode)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
                        ) {
                            Text("依頁數範圍建立單一漫畫任務")
                        }
                    }
                }
            }
        }

        if (tasks.isNotEmpty()) {
            item {
                Button(
                    onClick = { onCombineSelected(combinedPdfName, settings.pdfQualityMode, deleteTemp) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
                ) {
                    Text("將已勾選連結合併為單一 PDF（含章節書籤）")
                }
            }
        }

        if (tasks.isEmpty()) {
            item {
                Text(
                    "尚未加入下載任務。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            itemsIndexed(tasks, key = { _, t -> t.id }) { idx, task ->
                val isSelected = task.id == activeTaskId
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { onSelectTask(task.id) },
                    border = if (isSelected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = task.includeInMerge,
                                onCheckedChange = { onToggleInclude(task.id) }
                            )
                            Text(
                                "${idx + 1}. ${task.title}",
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = { onMoveTask(idx, idx - 1) },
                                enabled = idx > 0,
                                modifier = Modifier.size(30.dp)
                            ) {
                                Icon(Icons.Default.ArrowUpward, contentDescription = "上移", modifier = Modifier.size(16.dp))
                            }
                            IconButton(
                                onClick = { onMoveTask(idx, idx + 1) },
                                enabled = idx < tasks.lastIndex,
                                modifier = Modifier.size(30.dp)
                            ) {
                                Icon(Icons.Default.ArrowDownward, contentDescription = "下移", modifier = Modifier.size(16.dp))
                            }
                        }
                        Text(
                            task.url,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            AssistChip(onClick = { onSelectTask(task.id) }, label = { Text(statusLabel(task.status)) })
                            Text("${task.images.size} 張 / ${task.pagesCrawled} 頁", style = MaterialTheme.typography.bodySmall)
                            if (task.alreadyDownloaded) {
                                Text("曾下載過", color = Color(0xFFF59E0B), style = MaterialTheme.typography.labelSmall)
                            }
                            Spacer(modifier = Modifier.weight(1f))
                            if (task.status == TaskStatus.ERROR) {
                                IconButton(onClick = { onRetry(task.id) }) {
                                    Icon(Icons.Default.Refresh, contentDescription = "重試")
                                }
                            }
                        }
                        if (task.status == TaskStatus.PARSING && task.parseStatus.isNotBlank()) {
                            Text(
                                task.parseStatus,
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (task.pagesTotalHint > 0) {
                                LinearProgressIndicator(
                                    progress = { (task.pagesCrawled.toFloat() / task.pagesTotalHint.coerceAtLeast(1)).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                        if (task.progressTotal > 0 && task.status == TaskStatus.DOWNLOADING) {
                            LinearProgressIndicator(
                                progress = { task.progressCurrent.toFloat() / task.progressTotal.coerceAtLeast(1) },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                "進度 ${task.progressCurrent}/${task.progressTotal}（成功 ${task.successCount}，失敗 ${task.failCount}）",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        if (task.outputSummary.isNotBlank()) {
                            Text("輸出：${task.outputSummary}", color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.labelSmall)
                        }
                        if (task.error.isNotBlank()) {
                            Text(task.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                        }
                        if (task.failedItems.isNotEmpty()) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                            Text(
                                "失敗圖片（${task.failedItems.size} 張，可單張補抓）：",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold
                            )
                            task.failedItems.take(6).forEach { fi ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "#${String.format("%03d", fi.index)} · ${fi.error}",
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    TextButton(
                                        onClick = { onRetrySingle(task.id, fi) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) {
                                        Text("單張補抓", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewPane(
    task: DownloadTask?,
    settings: AppSettings,
    showBack: Boolean,
    onBack: () -> Unit,
    onToggleImage: (String) -> Unit,
    onSelectAll: () -> Unit,
    onDeselectAll: () -> Unit,
    onFilterSmall: () -> Unit,
    onDownloadFolder: () -> Unit,
    onDownloadPdf: (PdfQualityMode) -> Unit
) {
    var selectedQuality by remember(settings.pdfQualityMode) { mutableStateOf(settings.pdfQualityMode) }

    Card(
        modifier = Modifier.fillMaxSize(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showBack) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
                Text(
                    text = task?.title ?: "圖片預覽與篩選",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }

            if (task == null || task.images.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (task?.status == TaskStatus.PARSING) "正在自動捲動並解析圖片..." else "點擊已解析的任務即可預覽與勾選圖片",
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
                return@Column
            }

            val selectedCount = task.images.count { it.selected }
            Text(
                "共 ${task.images.size} 張（已勾選 $selectedCount 張）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
            Spacer(modifier = Modifier.height(6.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = onSelectAll, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                    Text("全選", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(onClick = onDeselectAll, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                    Text("全不選", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(onClick = onFilterSmall, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                    Text("過濾小圖", style = MaterialTheme.typography.labelMedium)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = selectedQuality == PdfQualityMode.LOSSLESS,
                    onClick = { selectedQuality = PdfQualityMode.LOSSLESS },
                    label = { Text("原圖無損", style = MaterialTheme.typography.labelSmall) }
                )
                FilterChip(
                    selected = selectedQuality == PdfQualityMode.OPTIMIZED,
                    onClick = { selectedQuality = PdfQualityMode.OPTIMIZED },
                    label = { Text("閱讀最佳化 85%", style = MaterialTheme.typography.labelSmall) }
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = onDownloadFolder, modifier = Modifier.weight(1f)) {
                    Text("下載至資料夾")
                }
                Button(
                    onClick = { onDownloadPdf(selectedQuality) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
                ) {
                    Text("一鍵合併 PDF")
                }
            }
            Spacer(modifier = Modifier.height(8.dp))

            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 115.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(task.images, key = { it.url }) { img ->
                    Box(
                        modifier = Modifier
                            .aspectRatio(0.75f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { onToggleImage(img.url) }
                    ) {
                        AsyncImage(
                            model = img.url,
                            contentDescription = img.alt,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        if (img.selected) {
                            Icon(
                                Icons.Default.CheckCircle,
                                contentDescription = "已選取",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp)
                            )
                        }
                        Text(
                            text = String.format("#%03d", img.index),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .background(Color.Black.copy(alpha = 0.6f))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun statusLabel(status: TaskStatus): String = when (status) {
    TaskStatus.QUEUED -> "排隊中"
    TaskStatus.PARSING -> "解析中"
    TaskStatus.READY_PREVIEW -> "待預覽"
    TaskStatus.DOWNLOADING -> "下載中"
    TaskStatus.MERGING -> "合併 PDF"
    TaskStatus.DONE -> "已完成"
    TaskStatus.ERROR -> "失敗"
}
