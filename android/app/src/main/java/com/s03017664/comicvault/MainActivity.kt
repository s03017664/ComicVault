package com.s03017664.comicvault

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.viewmodel.compose.viewModel
import com.s03017664.comicvault.data.APP_NAME
import com.s03017664.comicvault.data.APP_VERSION
import com.s03017664.comicvault.ui.MainViewModel
import com.s03017664.comicvault.ui.screens.HistoryScreen
import com.s03017664.comicvault.ui.screens.LoginScreen
import com.s03017664.comicvault.ui.screens.QueueAndPreviewScreen
import com.s03017664.comicvault.ui.screens.SettingsScreen
import com.s03017664.comicvault.ui.theme.ComicVaultTheme

private enum class NavTab(val label: String, val icon: ImageVector) {
    QUEUE("批次下載", Icons.Default.Download),
    LOGIN("登入管理", Icons.Default.Login),
    HISTORY("歷史紀錄", Icons.Default.History),
    SETTINGS("設定備份", Icons.Default.Settings)
}

class MainActivity : ComponentActivity() {

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class, ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            val isExpanded = windowSizeClass.widthSizeClass >= WindowWidthSizeClass.Medium
            val vm: MainViewModel = viewModel()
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
                                NavTab.LOGIN -> LoginScreen(vm = vm)
                                NavTab.HISTORY -> HistoryScreen(vm = vm)
                                NavTab.SETTINGS -> SettingsScreen(vm = vm)
                            }
                        }
                    }
                }
            }
        }
    }
}
