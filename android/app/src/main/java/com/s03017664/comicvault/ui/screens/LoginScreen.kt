package com.s03017664.comicvault.ui.screens

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.s03017664.comicvault.data.DEFAULT_USER_AGENT
import com.s03017664.comicvault.data.PRESET_LOGIN_SITES
import com.s03017664.comicvault.ui.MainViewModel

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LoginScreen(vm: MainViewModel) {
    val cookies by vm.manualCookies.collectAsState()
    var activeWebUrl by remember { mutableStateOf<String?>(null) }
    var customUrl by remember { mutableStateOf("https://") }
    var cookieDomain by remember { mutableStateOf("") }
    var cookieValue by remember { mutableStateOf("") }

    if (activeWebUrl != null) {
        Column(modifier = Modifier.fillMaxSize()) {
            Surface(tonalElevation = 4.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "登入後請點「完成並同步 Cookie」",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            CookieManager.getInstance().flush()
                            activeWebUrl = null
                        }
                    ) {
                        Text("完成並同步")
                    }
                    IconButton(onClick = { activeWebUrl = null }) {
                        Icon(Icons.Default.Close, contentDescription = "關閉")
                    }
                }
            }
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.userAgentString = DEFAULT_USER_AGENT
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                CookieManager.getInstance().flush()
                            }
                        }
                        loadUrl(activeWebUrl!!)
                    }
                }
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("內建瀏覽器登入（支援 2FA 與人機驗證）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "登入完成後系統會自動透過 CookieManager 持久化並同步至 OkHttp 下載器。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PRESET_LOGIN_SITES.forEach { site ->
                            Button(
                                onClick = { activeWebUrl = site.url },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("登入 ${site.name}")
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = customUrl,
                            onValueChange = { customUrl = it },
                            label = { Text("自訂登入網址") },
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                        Button(onClick = {
                            if (customUrl.startsWith("http")) activeWebUrl = customUrl.trim()
                        }) {
                            Text("開啟")
                        }
                    }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("手動匯入 Cookie（備用）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = cookieDomain,
                        onValueChange = { cookieDomain = it },
                        label = { Text("網域（例：pixiv.net）") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = cookieValue,
                        onValueChange = { cookieValue = it },
                        label = { Text("Cookie 字串（key=value; ...）") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2
                    )
                    Button(onClick = {
                        if (cookieDomain.isNotBlank() && cookieValue.isNotBlank()) {
                            vm.saveManualCookie(cookieDomain, cookieValue)
                            cookieDomain = ""
                            cookieValue = ""
                        }
                    }) {
                        Text("儲存並同步 Cookie")
                    }
                }
            }
        }

        items(cookies.entries.toList(), key = { it.key }) { (domain, value) ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(domain, fontWeight = FontWeight.Bold)
                        Text("已儲存（長度 ${value.length} 字元）", style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton(onClick = { vm.deleteManualCookie(domain) }) {
                        Icon(Icons.Default.Delete, contentDescription = "刪除")
                    }
                }
            }
        }
    }
}
