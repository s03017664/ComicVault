package com.s03017664.comicvault.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.s03017664.comicvault.data.DarkModePref
import com.s03017664.comicvault.data.OutputMode
import com.s03017664.comicvault.ui.MainViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(vm: MainViewModel) {
    val history by vm.history.collectAsState()
    val formatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("下載歷史紀錄（${history.size}）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { vm.clearHistory() }) { Text("清空") }
            }
        }
        if (history.isEmpty()) {
            item {
                Text("尚無下載紀錄。", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }
        } else {
            items(history, key = { it.url + it.downloadedAtEpochMs }) { rec ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(rec.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(rec.url, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${if (rec.outputMode == OutputMode.PDF) "PDF" else "資料夾"} · ${rec.imageCount} 張 · ${formatter.format(Date(rec.downloadedAtEpochMs))}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Text(rec.outputSummary, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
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
                    Text("輸出與解析設定", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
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
                            onClick = { exportBackupLauncher.launch("ComicVault-backup.json") },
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
