package com.s03017664.comicvault

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.LibraryBooks
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.s03017664.comicvault.data.APP_NAME
import com.s03017664.comicvault.data.APP_VERSION
import com.s03017664.comicvault.ui.MainViewModel
import com.s03017664.comicvault.ui.screens.HistoryScreen
import com.s03017664.comicvault.ui.screens.LoginScreen
import com.s03017664.comicvault.ui.screens.PdfToolboxScreen
import com.s03017664.comicvault.ui.screens.QueueAndPreviewScreen
import com.s03017664.comicvault.ui.screens.SettingsScreen
import com.s03017664.comicvault.ui.theme.ComicVaultTheme

private enum class NavTab(val label: String, val icon: ImageVector) {
    QUEUE("下載", Icons.Default.Download),
    TOOLBOX("PDF工具", Icons.Default.Build),
    BOOKSHELF("書架", Icons.Default.LibraryBooks),
    LOGIN("登入", Icons.Default.Login),
    SETTINGS("設定", Icons.Default.Settings)
}

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class, ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        handleIncomingIntent(intent)

        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            val isExpanded = windowSizeClass.widthSizeClass >= WindowWidthSizeClass.Medium
            val settings by vm.settings.collectAsState()
            val banner by vm.statusBanner.collectAsState()
            var currentTab by remember { mutableStateOf(NavTab.QUEUE) }
            val snackbarHostState = remember { SnackbarHostState() }

            LaunchedEffect(banner) {
                if (!banner.isNullOrBlank()) {
                    snackbarHostState.showSnackbar(banner!!)
                    vm.clearBanner()
                }
            }

            ComicVaultTheme(darkModePref = settings.darkMode) {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text("$APP_NAME $APP_VERSION") }
                        )
                    },
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    bottomBar = {
                        if (!isExpanded) {
                            NavigationBar {
                                NavTab.entries.forEach { tab ->
                                    NavigationBarItem(
                                        selected = currentTab == tab,
                                        onClick = { currentTab = tab },
                                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                                        label = { Text(tab.label) }
                                    )
                                }
                            }
                        }
                    }
                ) { innerPadding ->
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        if (isExpanded) {
                            NavigationRail {
                                NavTab.entries.forEach { tab ->
                                    NavigationRailItem(
                                        selected = currentTab == tab,
                                        onClick = { currentTab = tab },
                                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                                        label = { Text(tab.label) }
                                    )
                                }
                            }
                        }
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            when (currentTab) {
                                NavTab.QUEUE -> QueueAndPreviewScreen(vm = vm, isExpandedScreen = isExpanded)
                                NavTab.TOOLBOX -> PdfToolboxScreen(vm = vm)
                                NavTab.BOOKSHELF -> HistoryScreen(
                                    vm = vm,
                                    onNavigateToToolbox = { currentTab = NavTab.TOOLBOX }
                                )
                                NavTab.LOGIN -> LoginScreen(vm = vm)
                                NavTab.SETTINGS -> SettingsScreen(vm = vm)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrBlank()) {
                vm.enqueueSharedText(sharedText)
            }
        }
    }
}
