package com.s03017664.comicvault.ui.screens

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.s03017664.comicvault.data.*
import com.s03017664.comicvault.ui.MainViewModel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(
    vm: MainViewModel,
    onNavigateToToolbox: () -> Unit
) {
    val context = LocalContext.current
    val history by vm.history.collectAsState()
    val formatter = remember { SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()) }
    var selectedUris by remember { mutableStateOf(setOf<String>()) }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                "書架與歷史（${history.size}）",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            if (selectedUris.isNotEmpty()) {
                Button(
                    onClick = {
                        val chosen = history.filter { it.outputUri in selectedUris }
                        vm.addHistoryPdfsToToolbox(chosen)
                        selectedUris = emptySet()
                        onNavigateToToolbox()
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text("送入工具箱 (${selectedUris.size})", style = MaterialTheme.typography.labelMedium)
                }
            }
            OutlinedButton(
                onClick = { vm.clearHistory() },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text("清空", style = MaterialTheme.typography.labelMedium)
            }
        }

        if (history.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("尚無已下載作品。", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 156.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(history, key = { it.url + it.downloadedAtEpochMs }) { rec ->
                    val isPdf = rec.outputMode == OutputMode.PDF && rec.outputUri.isNotBlank()
                    val isSelected = isPdf && rec.outputUri in selectedUris
                    var coverBitmap by remember(rec.outputUri) { mutableStateOf<Bitmap?>(null) }

                    LaunchedEffect(rec.outputUri) {
                        if (isPdf) {
                            coverBitmap = vm.loadPdfCover(rec.outputUri)
                        }
                    }

                    Card(
                        border = if (isSelected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(175.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable {
                                        if (isPdf) {
                                            selectedUris = if (isSelected) selectedUris - rec.outputUri else selectedUris + rec.outputUri
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                if (coverBitmap != null) {
                                    Image(
                                        bitmap = coverBitmap!!.asImageBitmap(),
                                        contentDescription = rec.title,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Icon(
                                        Icons.Default.PictureAsPdf,
                                        contentDescription = null,
                                        modifier = Modifier.size(40.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    )
                                }
                                if (isSelected) {
                                    Icon(
                                        Icons.Default.CheckCircle,
                                        contentDescription = "已選取",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(24.dp)
                                    )
                                }
                            }
                            Text(rec.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                            Text(
                                "${if (isPdf) "PDF" else "資料夾"} · ${rec.pageCount.takeIf { it > 0 } ?: rec.imageCount} 頁 · ${formatFileSize(rec.fileSizeBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Text(
                                formatter.format(Date(rec.downloadedAtEpochMs)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                            )
                            if (isPdf) {
                                Button(
                                    onClick = { openPdfExternally(context, rec.outputUri) },
                                    modifier = Modifier.fillMaxWidth(),
                                    contentPadding = PaddingValues(vertical = 4.dp)
                                ) {
                                    Text("開啟閱讀", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun openPdfExternally(context: Context, uriOrPath: String) {
    runCatching {
        val uri = if (uriOrPath.startsWith("content://")) {
            Uri.parse(uriOrPath)
        } else {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(uriOrPath))
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

@Composable
fun SettingsScreen(vm: MainViewModel) {
    val context = LocalContext.current
    val settings by vm.settings.collectAsState()
    var includeCookiesOnExport by remember { mutableStateOf(false) }

    val safFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            vm.updateSettings(settings.copy(safTreeUri = uri.toString()))
        }
    }

    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            val content = vm.exportBackupJson(includeCookiesOnExport)
            context.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
        }
    }

    val importBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (!raw.isNullOrBlank()) vm.importBackupJson(raw)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("下載、併發與輸出設定", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "目前輸出資料夾：${settings.safTreeUri.ifBlank { "預設 App 下載目錄（建議使用 SAF 選取）" }}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Button(onClick = { safFolderLauncher.launch(null) }) {
                        Text("透過 SAF 選取輸出資料夾")
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.outputMode == OutputMode.FOLDER,
                            onClick = { vm.updateSettings(settings.copy(outputMode = OutputMode.FOLDER)) },
                            label = { Text("預設：資料夾") }
                        )
                        FilterChip(
                            selected = settings.outputMode == OutputMode.PDF,
                            onClick = { vm.updateSettings(settings.copy(outputMode = OutputMode.PDF)) },
                            label = { Text("預設：合併 PDF") }
                        )
                    }

                    Text("PDF 輸出畫質模式", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.pdfQualityMode == PdfQualityMode.LOSSLESS,
                            onClick = { vm.updateSettings(settings.copy(pdfQualityMode = PdfQualityMode.LOSSLESS)) },
                            label = { Text("原圖無損模式") }
                        )
                        FilterChip(
                            selected = settings.pdfQualityMode == PdfQualityMode.OPTIMIZED,
                            onClick = { vm.updateSettings(settings.copy(pdfQualityMode = PdfQualityMode.OPTIMIZED)) },
                            label = { Text("閱讀最佳化 (85%)") }
                        )
                    }

                    Text("同時下載數（併發）：${settings.concurrency} 線程", style = MaterialTheme.typography.bodySmall)
                    Slider(
                        value = settings.concurrency.toFloat(),
                        onValueChange = { vm.updateSettings(settings.copy(concurrency = it.toInt().coerceIn(1, 6))) },
                        valueRange = 1f..6f,
                        steps = 4
                    )

                    SwitchRow("每條連結自動建立子資料夾", settings.createSubfolder) {
                        vm.updateSettings(settings.copy(createSubfolder = it))
                    }
                    SwitchRow("合併 PDF 後自動刪除暫存圖片", settings.deleteTempAfterPdf) {
                        vm.updateSettings(settings.copy(deleteTempAfterPdf = it))
                    }
                    SwitchRow("批次任務預設免預覽直接下載", settings.skipPreviewForBatch) {
                        vm.updateSettings(settings.copy(skipPreviewForBatch = it))
                    }

                    Text("最大自動翻頁數：${settings.maxPages} 頁", style = MaterialTheme.typography.bodySmall)
                    Slider(
                        value = settings.maxPages.toFloat(),
                        onValueChange = { vm.updateSettings(settings.copy(maxPages = it.toInt().coerceAtLeast(1))) },
                        valueRange = 1f..50f
                    )

                    Text("翻頁請求間隔：${String.format("%.1f", settings.requestDelaySec)} 秒", style = MaterialTheme.typography.bodySmall)
                    Slider(
                        value = settings.requestDelaySec,
                        onValueChange = { vm.updateSettings(settings.copy(requestDelaySec = it)) },
                        valueRange = 0f..10f
                    )
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("外觀模式", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DarkModePref.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.darkMode == mode,
                                onClick = { vm.updateSettings(settings.copy(darkMode = mode)) },
                                label = {
                                    Text(
                                        when (mode) {
                                            DarkModePref.DARK -> "深色"
                                            DarkModePref.LIGHT -> "淺色"
                                            DarkModePref.SYSTEM -> "跟隨系統"
                                        }
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("本機 JSON 備份與還原", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    SwitchRow("匯出時包含手動 Cookie（預設關閉）", includeCookiesOnExport) {
                        includeCookiesOnExport = it
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { exportBackupLauncher.launch("ComicVault-v1.1.0-backup.json") },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("匯出備份")
                        }
                        OutlinedButton(
                            onClick = { importBackupLauncher.launch(arrayOf("application/json")) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("匯入備份")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
