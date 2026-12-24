package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.SeparateSoundApp
import com.example.data.AppTab
import com.example.data.AudioOutputDevice
import com.example.data.DisconnectBehavior
import com.example.data.InstalledAppInfo
import com.example.data.NotificationStyle
import com.example.data.RoutingEngineMode
import com.example.data.RoutingMode
import com.example.data.RoutingRuntimeState
import com.example.data.ThemeMode
import com.example.data.UpdateChannel
import com.example.data.UpdateCheckState
import com.example.data.UserPreferences
import com.example.service.AudioRoutingService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class AppFilter(val label: String) {
    ALL("All"),
    MEDIA("Media"),
    SELECTED("Selected"),
    RECENT("Recent"),
}

data class MainUiState(
    val routing: RoutingRuntimeState = RoutingRuntimeState(),
    val prefs: UserPreferences = UserPreferences(),
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val isLoadingApps: Boolean = true,
    val bondedBluetoothDevices: List<Pair<String, String>> = emptyList(),
    val rootAvailable: Boolean = false,
    val currentTab: AppTab = AppTab.HOME,
    val searchQuery: String = "",
    val appFilter: AppFilter = AppFilter.ALL,
    val showQuickSwitcher: Boolean = false,
    val updateState: UpdateCheckState = UpdateCheckState.Idle,
    val userMessage: String? = null,
)

private data class UiLocalState(
    val currentTab: AppTab = AppTab.HOME,
    val searchQuery: String = "",
    val appFilter: AppFilter = AppFilter.ALL,
    val showQuickSwitcher: Boolean = false,
    val isLoadingApps: Boolean = true,
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val updateState: UpdateCheckState = UpdateCheckState.Idle,
    val userMessage: String? = null,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as SeparateSoundApp
    private val localState = MutableStateFlow(UiLocalState())

    val uiState: StateFlow<MainUiState> = combine(
        app.routingManager.state,
        app.preferencesRepository.preferencesFlow,
        app.deviceMonitor.bondedBluetoothDevices,
        app.shizukuBridge.rootAvailable,
        localState,
    ) { routing, prefs, bondedBt, rootAvail, local ->
        MainUiState(
            routing = routing,
            prefs = prefs,
            installedApps = local.installedApps,
            isLoadingApps = local.isLoadingApps,
            bondedBluetoothDevices = bondedBt,
            rootAvailable = rootAvail,
            currentTab = local.currentTab,
            searchQuery = local.searchQuery,
            appFilter = local.appFilter,
            showQuickSwitcher = local.showQuickSwitcher,
            updateState = local.updateState,
            userMessage = local.userMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(),
    )

    init {
        refreshInstalledApps()
    }

    fun selectTab(tab: AppTab) {
        localState.value = localState.value.copy(currentTab = tab)
        if (tab == AppTab.MIXER) {
            syncDeviceVolumes()
        }
    }

    fun setSearchQuery(query: String) {
        localState.value = localState.value.copy(searchQuery = query)
    }

    fun setAppFilter(filter: AppFilter) {
        localState.value = localState.value.copy(appFilter = filter)
    }

    fun setQuickSwitcherVisible(visible: Boolean) {
        localState.value = localState.value.copy(showQuickSwitcher = visible)
        if (visible) {
            syncDeviceVolumes()
        }
    }

    fun clearUserMessage() {
        localState.value = localState.value.copy(userMessage = null)
    }

    fun refreshInstalledApps() {
        viewModelScope.launch {
            localState.value = localState.value.copy(isLoadingApps = true)
            val timestamps = uiState.value.prefs.recentAppTimestamps
            val apps = app.appRepository.loadInstalledApps(timestamps)
            localState.value = localState.value.copy(
                installedApps = apps,
                isLoadingApps = false,
            )
        }
    }

    fun refreshEnvironment() {
        app.routingManager.refreshDiagnostics()
        viewModelScope.launch {
            app.shizukuBridge.checkRootAvailable()
        }
    }

    fun checkFocusDiagnostics() {
        viewModelScope.launch {
            app.routingManager.inspectFocusDiagnostics()
            localState.value = localState.value.copy(userMessage = "Focus diagnostics updated in Engine Log")
        }
    }

    fun showMessage(message: String) {
        localState.value = localState.value.copy(userMessage = message)
    }

    fun toggleRouting() {
        viewModelScope.launch {
            val isActive = app.routingManager.state.value.isRoutingActive
            if (isActive) {
                app.routingManager.stopRouting("Routing disabled")
                AudioRoutingService.sendAction(app, AudioRoutingService.ACTION_STOP_ROUTING)
            } else {
                val started = app.routingManager.startRouting()
                if (started) {
                    AudioRoutingService.sendAction(app, AudioRoutingService.ACTION_REFRESH_NOTIFICATION)
                } else {
                    val err = app.routingManager.state.value.lastError
                    if (!err.isNullOrBlank()) {
                        localState.value = localState.value.copy(userMessage = err)
                    }
                }
            }
        }
    }

    fun selectTargetDevice(device: AudioOutputDevice) {
        viewModelScope.launch {
            app.routingManager.selectTargetDevice(device)
        }
    }

    fun toggleAppSelection(packageName: String) {
        viewModelScope.launch {
            app.routingManager.toggleAppSelection(packageName)
        }
    }

    fun clearSelectedApps() {
        viewModelScope.launch {
            val deviceId = uiState.value.routing.targetDevice?.id ?: uiState.value.prefs.lastDeviceId
            app.preferencesRepository.clearSelectedPackages(deviceId)
            if (uiState.value.routing.isRoutingActive) {
                app.routingManager.stopRouting("Cleared selected apps")
                AudioRoutingService.sendAction(app, AudioRoutingService.ACTION_STOP_ROUTING)
            }
        }
    }

    fun setRoutingMode(mode: RoutingMode) {
        viewModelScope.launch {
            app.routingManager.setRoutingMode(mode)
        }
    }

    fun setExternalVolume(percent: Int) {
        viewModelScope.launch {
            app.routingManager.setExternalVolume(percent)
        }
    }

    fun setPhoneVolume(percent: Int) {
        viewModelScope.launch {
            app.routingManager.setPhoneVolume(percent)
        }
    }

    fun adjustExternalVolume(delta: Int) {
        app.routingManager.adjustExternalVolume(delta)
    }

    fun adjustPhoneVolume(delta: Int) {
        app.routingManager.adjustPhoneVolume(delta)
    }

    fun setForceAlertsToPhone(enabled: Boolean) {
        viewModelScope.launch {
            app.preferencesRepository.setForceAlertsToPhone(enabled)
            if (uiState.value.routing.isRoutingActive) {
                app.routingManager.startRouting()
            }
        }
    }

    fun setAllowSimultaneousPlayback(enabled: Boolean) {
        viewModelScope.launch {
            app.preferencesRepository.setAllowSimultaneousPlayback(enabled)
            if (uiState.value.routing.isRoutingActive) {
                app.routingManager.startRouting()
            }
        }
    }

    fun setPreferPhoneMicBeta(enabled: Boolean) {
        viewModelScope.launch {
            app.preferencesRepository.setPreferPhoneMicBeta(enabled)
            if (uiState.value.routing.isRoutingActive) {
                app.routingManager.startRouting()
            }
        }
    }

    fun setEngineMode(mode: RoutingEngineMode) {
        viewModelScope.launch {
            app.routingManager.setEngineMode(mode)
        }
    }

    fun setAutoReapplyRouting(enabled: Boolean) {
        viewModelScope.launch {
            app.routingManager.setAutoReapplyRouting(enabled)
        }
    }

    fun setSmartAutoResume(enabled: Boolean) {
        viewModelScope.launch {
            app.routingManager.setSmartAutoResume(enabled)
        }
    }

    fun syncDeviceVolumes() {
        viewModelScope.launch {
            app.routingManager.syncDeviceVolumes()
        }
    }

    fun openSoundSettings() {
        try {
            val intent = Intent(android.provider.Settings.ACTION_SOUND_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(intent)
        } catch (_: Throwable) {
            localState.value = localState.value.copy(
                userMessage = "Could not open system sound settings.",
            )
        }
    }

    fun setDisconnectBehavior(behavior: DisconnectBehavior) {
        viewModelScope.launch {
            app.preferencesRepository.setDisconnectBehavior(behavior)
        }
    }

    fun setNotificationStyle(style: NotificationStyle) {
        viewModelScope.launch {
            app.preferencesRepository.setNotificationStyle(style)
            if (uiState.value.routing.isRoutingActive) {
                AudioRoutingService.sendAction(app, AudioRoutingService.ACTION_REFRESH_NOTIFICATION)
            }
        }
    }

    fun setAutoStart(enabled: Boolean, address: String) {
        viewModelScope.launch {
            app.preferencesRepository.setAutoStart(enabled, address)
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            app.preferencesRepository.setThemeMode(mode)
        }
    }

    fun setPreferRootFallback(enabled: Boolean) {
        viewModelScope.launch {
            app.preferencesRepository.setPreferRootFallback(enabled)
            app.routingManager.refreshDiagnostics()
        }
    }

    fun setUpdateChannel(channel: UpdateChannel) {
        viewModelScope.launch {
            app.preferencesRepository.setUpdateChannel(channel)
            localState.value = localState.value.copy(updateState = UpdateCheckState.Idle)
        }
    }

    fun requestShizukuPermission() {
        val started = app.shizukuBridge.requestPermission()
        if (!started) {
            openShizukuApp()
        }
    }

    fun openShizukuApp() {
        try {
            app.startActivity(app.shizukuBridge.createShizukuLaunchIntent())
        } catch (_: Throwable) {
            localState.value = localState.value.copy(
                userMessage = "Could not open Shizuku. Install it from GitHub or Play Store.",
            )
        }
    }

    fun checkForUpdates() {
        val channel = uiState.value.prefs.updateChannel
        localState.value = localState.value.copy(updateState = UpdateCheckState.Checking)
        viewModelScope.launch {
            val result = app.updateChecker.checkForUpdates(channel)
            localState.value = localState.value.copy(updateState = result)
        }
    }

    fun openExternalUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(intent)
        } catch (_: Throwable) {
            localState.value = localState.value.copy(userMessage = "No browser app found to open link.")
        }
    }

    override fun onCleared() {
        app.shizukuBridge.stopObserving()
        super.onCleared()
    }
}
