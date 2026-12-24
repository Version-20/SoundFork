package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.AppTab
import com.example.data.ThemeMode
import com.example.service.RoutingNotificationBuilder
import com.example.ui.MainViewModel
import com.example.ui.components.QuickSwitcherSheet
import com.example.ui.screens.AppsScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.MixerScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.SeparateSoundTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            val darkTheme = when (state.prefs.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
            }

            SeparateSoundTheme(darkTheme = darkTheme) {
                SeparateSoundRoot(
                    viewModel = viewModel,
                    state = state,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshEnvironment()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(RoutingNotificationBuilder.EXTRA_OPEN_SWITCHER, false) == true) {
            viewModel.setQuickSwitcherVisible(true)
        }
    }
}

private data class NavDestination(
    val tab: AppTab,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

private val Destinations = listOf(
    NavDestination(AppTab.HOME, Icons.Rounded.Router, Icons.Outlined.Router),
    NavDestination(AppTab.APPS, Icons.Rounded.Apps, Icons.Outlined.Apps),
    NavDestination(AppTab.MIXER, Icons.Rounded.Tune, Icons.Outlined.Tune),
    NavDestination(AppTab.SETTINGS, Icons.Rounded.Settings, Icons.Outlined.Settings),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SeparateSoundRoot(
    viewModel: MainViewModel,
    state: com.example.ui.MainUiState,
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Routing continues gracefully even if notification permission is declined
    }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.refreshEnvironment()
        }
    }

    val requestBluetoothIfNeeded = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                viewModel.refreshEnvironment()
            }
        } else {
            viewModel.refreshEnvironment()
        }
    }

    // Request POST_NOTIFICATIONS cleanly once on Android 13+ so active routing controls are visible
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(state.userMessage) {
        val message = state.userMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.clearUserMessage()
    }

    // Ensure hardware back returns from secondary tabs to Home before closing
    BackHandler(enabled = state.currentTab != AppTab.HOME) {
        viewModel.selectTab(AppTab.HOME)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = when (state.currentTab) {
                                AppTab.HOME -> "SoundFork"
                                AppTab.APPS -> "Select Apps"
                                AppTab.MIXER -> "Volume & Routing"
                                AppTab.SETTINGS -> "Settings"
                            },
                            style = MaterialTheme.typography.titleLarge,
                        )
                    },
                    actions = {
                        IconButton(
                            onClick = { viewModel.setQuickSwitcherVisible(true) },
                            modifier = Modifier.testTag("topbar_quick_switcher"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Tune,
                                contentDescription = "Open Quick Audio Switcher",
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        actionIconContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
                )
            },
            bottomBar = {
                if (!useNavRail) {
                    NavigationBar(
                        windowInsets = WindowInsets.navigationBars,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Destinations.forEach { dest ->
                            val selected = state.currentTab == dest.tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(dest.tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = dest.tab.label,
                                    )
                                },
                                label = { Text(dest.tab.label) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                ),
                                modifier = Modifier.testTag("nav_${dest.tab.name.lowercase()}"),
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (useNavRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Spacer(modifier = Modifier.weight(0.15f))
                        Destinations.forEach { dest ->
                            val selected = state.currentTab == dest.tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(dest.tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = dest.tab.label,
                                    )
                                },
                                label = { Text(dest.tab.label) },
                                modifier = Modifier.testTag("rail_${dest.tab.name.lowercase()}"),
                            )
                        }
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                }

                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(modifier = Modifier.widthIn(max = 720.dp)) {
                        AnimatedContent(
                            targetState = state.currentTab,
                            transitionSpec = { fadeIn() togetherWith fadeOut() },
                            label = "tab_content",
                        ) { tab ->
                            when (tab) {
                                AppTab.HOME -> HomeScreen(
                                    state = state,
                                    onToggleRouting = viewModel::toggleRouting,
                                    onSelectDevice = viewModel::selectTargetDevice,
                                    onRequestShizukuPermission = viewModel::requestShizukuPermission,
                                    onOpenShizukuApp = viewModel::openShizukuApp,
                                    onRefreshEnvironment = requestBluetoothIfNeeded,
                                    onOpenAppsTab = { viewModel.selectTab(AppTab.APPS) },
                                    onOpenQuickSwitcher = { viewModel.setQuickSwitcherVisible(true) },
                                    onModeSelected = viewModel::setRoutingMode,
                                )

                                AppTab.APPS -> AppsScreen(
                                    state = state,
                                    onSearchQueryChange = viewModel::setSearchQuery,
                                    onFilterSelected = viewModel::setAppFilter,
                                    onToggleApp = viewModel::toggleAppSelection,
                                    onClearAll = viewModel::clearSelectedApps,
                                    onRefreshApps = viewModel::refreshInstalledApps,
                                )

                                AppTab.MIXER -> MixerScreen(
                                    state = state,
                                    onExternalVolumeChange = viewModel::setExternalVolume,
                                    onExternalVolumeStep = viewModel::adjustExternalVolume,
                                    onPhoneVolumeChange = viewModel::setPhoneVolume,
                                    onPhoneVolumeStep = viewModel::adjustPhoneVolume,
                                    onSyncVolumes = viewModel::syncDeviceVolumes,
                                    onModeSelected = viewModel::setRoutingMode,
                                    onForceAlertsChange = viewModel::setForceAlertsToPhone,
                                    onAllowSimultaneousPlaybackChange = viewModel::setAllowSimultaneousPlayback,
                                    onAutoReapplyChange = viewModel::setAutoReapplyRouting,
                                    onSmartAutoResumeChange = viewModel::setSmartAutoResume,
                                    onPreferPhoneMicChange = viewModel::setPreferPhoneMicBeta,
                                    onDisconnectBehaviorChange = viewModel::setDisconnectBehavior,
                                    onCheckFocusDiagnostics = viewModel::checkFocusDiagnostics,
                                    onCopyEngineLog = {
                                        val formatter = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                                        val text = state.routing.logs.joinToString("\n") { entry ->
                                            "[${formatter.format(java.util.Date(entry.timestampMs))}] ${entry.message}"
                                        }
                                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("Engine Log", text))
                                        viewModel.showMessage("Copied Engine Log")
                                    },
                                )

                                AppTab.SETTINGS -> SettingsScreen(
                                    state = state,
                                    onEngineModeChange = viewModel::setEngineMode,
                                    onOpenSoundSettings = viewModel::openSoundSettings,
                                    onNotificationStyleChange = viewModel::setNotificationStyle,
                                    onAutoStartChange = viewModel::setAutoStart,
                                    onRequestBluetoothPermission = requestBluetoothIfNeeded,
                                    onPreferRootFallbackChange = viewModel::setPreferRootFallback,
                                    onRefreshBackend = viewModel::refreshEnvironment,
                                    onOpenShizuku = viewModel::openShizukuApp,
                                    onThemeModeChange = viewModel::setThemeMode,
                                    onUpdateChannelChange = viewModel::setUpdateChannel,
                                    onCheckUpdates = viewModel::checkForUpdates,
                                    onOpenUrl = viewModel::openExternalUrl,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (state.showQuickSwitcher) {
            QuickSwitcherSheet(
                state = state,
                onDismiss = { viewModel.setQuickSwitcherVisible(false) },
                onToggleRouting = viewModel::toggleRouting,
                onModeSelected = viewModel::setRoutingMode,
                onExternalVolumeChange = viewModel::setExternalVolume,
                onExternalVolumeStep = viewModel::adjustExternalVolume,
                onPhoneVolumeChange = viewModel::setPhoneVolume,
                onPhoneVolumeStep = viewModel::adjustPhoneVolume,
                onToggleApp = viewModel::toggleAppSelection,
                onOpenFullAppPicker = { viewModel.selectTab(AppTab.APPS) },
            )
        }
    }
}
