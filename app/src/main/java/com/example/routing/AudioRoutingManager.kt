package com.example.routing

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.example.data.AppRepository
import com.example.data.AudioDeviceMonitor
import com.example.data.AudioOutputDevice
import com.example.data.DisconnectBehavior
import com.example.data.PreferencesRepository
import com.example.data.PrivilegeBackend
import com.example.data.RoutingEngineMode
import com.example.data.RoutingLogEntry
import com.example.data.RoutingLogEntry.LogLevel
import com.example.data.RoutingMode
import com.example.data.RoutingRuntimeState
import com.example.data.UserPreferences
import com.example.data.VolumeController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Central coordinator for SoundFork's dual audio routing engine.
 *
 * Keeps a single authoritative [RoutingRuntimeState] shared across the Compose UI,
 * Foreground Service, persistent Notification actions, and Quick Settings Tile.
 */
class AudioRoutingManager(
    private val context: Context,
    val shizukuBridge: ShizukuBridge,
    val deviceMonitor: AudioDeviceMonitor,
    val volumeController: VolumeController,
    val preferencesRepository: PreferencesRepository,
    val appRepository: AppRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val policyBridge = HiddenAudioPolicyBridge(context, shizukuBridge)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val deviceProfile = DeviceProfileDetector.detect()

    private val _state = MutableStateFlow(
        RoutingRuntimeState(
            apiLevelSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
            isHyperOsDevice = deviceProfile.isHyperOsOrMiui,
            resolvedEngineMode = deviceProfile.recommendedEngine,
            resolvedEngineLabel = deviceProfile.recommendedEngine.shortLabel,
            deviceDetectionNote = deviceProfile.reason,
        ),
    )
    val state: StateFlow<RoutingRuntimeState> = _state.asStateFlow()

    private var currentPrefs = UserPreferences()
    private var lastExternalDeviceId: String? = null
    private var watchdogJob: Job? = null
    private var extVolJob: Job? = null
    private var phoneVolJob: Job? = null
    private var resumeJob: Job? = null

    // Smart auto-resume tracking (no Accessibility Service required)
    private var musicWasPlaying = false
    private var lastOtherAppActiveMs = 0L
    private var lastMusicResumeSentMs = 0L
    private var playbackCallbackRegistered = false

    private val playbackCallback: AudioManager.AudioPlaybackCallback? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
                    handlePlaybackConfigsChanged(configs)
                }
            }
        } else {
            null
        }

    init {
        shizukuBridge.startObserving { status ->
            _state.update { it.copy(shizukuStatus = status) }
        }

        scope.launch {
            preferencesRepository.preferencesFlow.collect { prefs ->
                currentPrefs = prefs
                val resolvedEngine = DeviceProfileDetector.resolveEngine(prefs.engineMode, deviceProfile)
                _state.update { current ->
                    val matched = resolveTargetDevice(prefs, deviceMonitor.externalDevices.value)
                    current.copy(
                        activeMode = prefs.routingMode,
                        targetDevice = matched,
                        activeBackend = shizukuBridge.resolveBackend(prefs.preferRootFallback),
                        resolvedEngineMode = resolvedEngine,
                        resolvedEngineLabel = if (prefs.engineMode == RoutingEngineMode.AUTO) {
                            "Auto · ${resolvedEngine.shortLabel}"
                        } else {
                            resolvedEngine.shortLabel
                        },
                    )
                }
            }
        }

        scope.launch {
            deviceMonitor.externalDevices.collect { devices ->
                handleConnectedDevicesChanged(devices)
            }
        }

        scope.launch {
            deviceMonitor.phoneSpeaker.collect { speaker ->
                _state.update { it.copy(phoneSpeakerDevice = speaker) }
            }
        }

        scope.launch {
            if (shizukuBridge.checkRootAvailable()) {
                addLog(LogLevel.INFO, "Optional root (su) fallback detected")
                shizukuBridge.refreshStatus(currentPrefs.preferRootFallback)
            }
        }

        deviceMonitor.startMonitoring()
        addLog(
            LogLevel.INFO,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                "SoundFork ready · ${deviceProfile.deviceSummary} → ${deviceProfile.recommendedEngine.shortLabel}"
            } else {
                "Android 12+ (API 31+) is required for full per-app audio splitting"
            },
        )
    }

    /**
     * Enables dual routing using the current saved app selection, preferred external device,
     * and auto-detected (or manually overridden) routing engine.
     */
    suspend fun startRouting(overrideDevice: AudioOutputDevice? = null): Boolean {
        val prefs = preferencesRepository.preferencesFlow.first()
        currentPrefs = prefs

        val target = overrideDevice
            ?: resolveTargetDevice(prefs, deviceMonitor.externalDevices.value)
        if (target == null) {
            val msg = "Connect a Bluetooth, AUX, or USB-C audio device first."
            _state.update { it.copy(lastError = msg, statusSummary = "No external device") }
            addLog(LogLevel.WARNING, msg)
            return false
        }

        if (prefs.selectedPackages.isEmpty()) {
            val msg = "Select at least one app to keep on ${target.name}."
            _state.update { it.copy(lastError = msg, statusSummary = "Select apps first") }
            addLog(LogLevel.WARNING, msg)
            return false
        }

        val backend = shizukuBridge.resolveBackend(prefs.preferRootFallback)
        val resolvedUids = appRepository.resolveUidsForPackages(prefs.selectedPackages)
        val resolvedEngine = DeviceProfileDetector.resolveEngine(prefs.engineMode, deviceProfile)
        val useSpeakerMix = resolvedEngine == RoutingEngineMode.SPEAKER_MIX
        val otherAppUids = if (useSpeakerMix) {
            appRepository.resolveOtherAppUids(prefs.selectedPackages)
        } else {
            IntArray(0)
        }

        val engineLabel = if (prefs.engineMode == RoutingEngineMode.AUTO) {
            "Auto · ${resolvedEngine.shortLabel}"
        } else {
            resolvedEngine.shortLabel
        }

        _state.update {
            it.copy(
                isApplying = true,
                lastError = null,
                activeBackend = backend,
                targetDevice = target,
                resolvedEngineMode = resolvedEngine,
                resolvedEngineLabel = engineLabel,
                statusSummary = "Applying $engineLabel…",
            )
        }

        val result = policyBridge.applyRouting(
            backend = backend,
            targetUids = resolvedUids,
            externalDevice = target,
            phoneSpeaker = deviceMonitor.phoneSpeaker.value,
            forceAlertsToPhone = prefs.forceAlertsToPhone,
            preferPhoneMicBeta = prefs.preferPhoneMicBeta,
            allowSimultaneousPlayback = prefs.allowSimultaneousPlayback,
            useSpeakerMix = useSpeakerMix,
            otherAppUids = otherAppUids,
            selfAppUid = android.os.Process.myUid(),
        )

        lastExternalDeviceId = target.id
        preferencesRepository.setLastDeviceId(target.id)

        if (result.success) {
            _state.update {
                it.copy(
                    isRoutingActive = true,
                    isPausedForDisconnect = false,
                    isApplying = false,
                    routedPackages = resolvedUids.keys,
                    routedUids = resolvedUids,
                    targetDevice = target,
                    activeMode = prefs.routingMode,
                    resolvedEngineMode = resolvedEngine,
                    resolvedEngineLabel = engineLabel,
                    lastError = null,
                    statusSummary = "${resolvedUids.size} app${if (resolvedUids.size == 1) "" else "s"} → ${target.name}",
                    policyEngineNote = result.mechanismUsed,
                )
            }
            addLog(LogLevel.SUCCESS, result.detailMessage)
            syncDeviceVolumes()
            startWatchdogIfEnabled(prefs)
            registerPlaybackCallbackIfNeeded()
            return true
        } else {
            stopWatchdog()
            unregisterPlaybackCallback()
            _state.update {
                it.copy(
                    isRoutingActive = false,
                    isPausedForDisconnect = false,
                    isApplying = false,
                    lastError = result.detailMessage,
                    statusSummary = "Routing unavailable",
                    policyEngineNote = result.mechanismUsed,
                )
            }
            addLog(LogLevel.ERROR, result.detailMessage)
            return false
        }
    }

    /**
     * Disables routing and immediately restores all UIDs and strategies back to normal Android output.
     */
    suspend fun stopRouting(reason: String = "Routing stopped") {
        stopWatchdog()
        unregisterPlaybackCallback()
        resumeJob?.cancel()
        resumeJob = null
        musicWasPlaying = false

        val current = _state.value
        policyBridge.clearRouting(
            backend = current.activeBackend,
            routedUids = current.routedUids.values.toSet(),
        )
        _state.update {
            it.copy(
                isRoutingActive = false,
                isPausedForDisconnect = false,
                isApplying = false,
                routedPackages = emptySet(),
                routedUids = emptyMap(),
                statusSummary = reason,
                lastError = null,
            )
        }
        addLog(LogLevel.INFO, reason)
    }

    /**
     * Adds or removes an app from the active selection — hot-updating the active mix immediately.
     */
    suspend fun toggleAppSelection(packageName: String) {
        val prefs = preferencesRepository.preferencesFlow.first()
        val isAdding = !prefs.selectedPackages.contains(packageName)
        val deviceId = _state.value.targetDevice?.id ?: prefs.lastDeviceId
        preferencesRepository.togglePackageForDevice(packageName, deviceId)

        if (_state.value.isRoutingActive) {
            val target = _state.value.targetDevice ?: return
            val uidMap = appRepository.resolveUidsForPackages(setOf(packageName))
            val uid = uidMap[packageName] ?: return
            val nextSelectedPkgs = if (isAdding) {
                prefs.selectedPackages + packageName
            } else {
                prefs.selectedPackages - packageName
            }
            val otherUids = if (_state.value.resolvedEngineMode == RoutingEngineMode.SPEAKER_MIX) {
                appRepository.resolveOtherAppUids(nextSelectedPkgs)
            } else {
                IntArray(0)
            }
            val ok = policyBridge.updateSingleUidAffinity(
                backend = _state.value.activeBackend,
                uid = uid,
                add = isAdding,
                externalDevice = target,
                otherAppUids = otherUids,
            )
            _state.update { current ->
                val nextPkgs = if (isAdding) current.routedPackages + packageName else current.routedPackages - packageName
                val nextUids = if (isAdding) current.routedUids + (packageName to uid) else current.routedUids - packageName
                current.copy(
                    routedPackages = nextPkgs,
                    routedUids = nextUids,
                    statusSummary = if (nextPkgs.isEmpty()) {
                        "No apps routed"
                    } else {
                        "${nextPkgs.size} app${if (nextPkgs.size == 1) "" else "s"} → ${target.name}"
                    },
                )
            }
            addLog(
                if (ok) LogLevel.SUCCESS else LogLevel.WARNING,
                "${if (isAdding) "Added" else "Removed"} $packageName (UID $uid) live",
            )
        }
    }

    /**
     * Switches between Standard and Phone First hardware volume modes.
     */
    suspend fun setRoutingMode(mode: RoutingMode) {
        preferencesRepository.setRoutingMode(mode)
        _state.update { it.copy(activeMode = mode) }
        addLog(LogLevel.INFO, "Volume mode set to ${mode.label}")
    }

    /**
     * Switches the engine preference (`AUTO`, `SPEAKER_MIX`, or `BLUETOOTH_MIX`) and applies live if active.
     */
    suspend fun setEngineMode(mode: RoutingEngineMode) {
        preferencesRepository.setEngineMode(mode)
        val resolved = DeviceProfileDetector.resolveEngine(mode, deviceProfile)
        val label = if (mode == RoutingEngineMode.AUTO) "Auto · ${resolved.shortLabel}" else resolved.shortLabel
        _state.update {
            it.copy(
                resolvedEngineMode = resolved,
                resolvedEngineLabel = label,
            )
        }
        addLog(LogLevel.INFO, "Routing engine set to ${mode.label} (active: ${resolved.shortLabel})")
        if (_state.value.isRoutingActive) {
            startRouting()
        }
    }

    /**
     * Updates auto-reapply watchdog toggle and starts/stops monitoring immediately.
     */
    suspend fun setAutoReapplyRouting(enabled: Boolean) {
        preferencesRepository.setAutoReapplyRouting(enabled)
        if (_state.value.isRoutingActive) {
            if (enabled) {
                startWatchdogIfEnabled(currentPrefs.copy(autoReapplyRouting = true))
            } else {
                stopWatchdog()
            }
        }
        addLog(LogLevel.INFO, "Auto-reapply routing ${if (enabled) "enabled" else "disabled"}")
    }

    /**
     * Updates smart auto-resume toggle.
     */
    suspend fun setSmartAutoResume(enabled: Boolean) {
        preferencesRepository.setSmartAutoResume(enabled)
        if (!enabled) {
            resumeJob?.cancel()
            resumeJob = null
        }
        addLog(LogLevel.INFO, "Smart auto-resume ${if (enabled) "enabled" else "disabled"}")
    }

    /**
     * Selects a specific external audio device and remembers the last per-device app list if available.
     */
    suspend fun selectTargetDevice(device: AudioOutputDevice) {
        val currentState = _state.value
        if (currentState.targetDevice?.id == device.id && currentState.isRoutingActive) {
            return
        }
        preferencesRepository.setLastDeviceId(device.id)
        val remembered = currentPrefs.perDeviceSelections[device.id]
        if (!remembered.isNullOrEmpty() && currentState.targetDevice?.id != device.id) {
            preferencesRepository.setSelectedPackages(remembered)
            addLog(LogLevel.INFO, "Restored ${remembered.size} remembered app(s) for ${device.name}")
        }
        _state.update { it.copy(targetDevice = device, lastError = null) }
        if (currentState.isRoutingActive) {
            startRouting(device)
        } else {
            syncDeviceVolumes()
        }
    }

    /**
     * Queries real per-device media volumes for both the external output and built-in speaker.
     */
    suspend fun syncDeviceVolumes() {
        val target = _state.value.targetDevice ?: return
        val backend = _state.value.activeBackend
        if (backend != PrivilegeBackend.SHIZUKU) {
            val fallbackPct = volumeController.readMusicStreamPercent()
            _state.update {
                it.copy(
                    externalVolumeStatus = "Global stream ($fallbackPct%)",
                    phoneVolumeStatus = "Requires Shizuku for split control",
                )
            }
            return
        }

        val snap = policyBridge.getDeviceVolumes(
            backend = backend,
            externalType = target.deviceType,
            externalAddress = target.address,
            phoneAddress = deviceMonitor.phoneSpeaker.value?.address.orEmpty(),
        )
        if (snap.success) {
            if (snap.externalPercent in 0..100) {
                preferencesRepository.setExternalVolume(snap.externalPercent)
            }
            if (snap.phonePercent in 0..100) {
                preferencesRepository.setPhoneVolume(snap.phonePercent)
            }
            _state.update {
                it.copy(
                    externalVolumeStatus = if (snap.externalPercent >= 0) "Synced ${snap.externalPercent}%" else "Unavailable",
                    phoneVolumeStatus = if (snap.phonePercent >= 0) "Synced ${snap.phonePercent}%" else "Unavailable",
                )
            }
        }
    }

    suspend fun setExternalVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        preferencesRepository.setExternalVolume(clamped)
        extVolJob?.cancel()
        extVolJob = scope.launch {
            delay(40L)
            val target = _state.value.targetDevice
            val backend = _state.value.activeBackend
            if (backend == PrivilegeBackend.SHIZUKU && target != null) {
                val res = policyBridge.setDeviceVolume(
                    backend = backend,
                    deviceType = target.deviceType,
                    deviceAddress = target.address,
                    percent = clamped,
                )
                _state.update {
                    it.copy(
                        externalVolumeStatus = if (res.success) {
                            "Device ${res.actualPercent}%"
                        } else {
                            "Blocked: ${res.note.take(40)}"
                        },
                    )
                }
            } else {
                volumeController.setExternalStreamVolume(clamped)
                _state.update { it.copy(externalVolumeStatus = "Global stream") }
            }
        }
    }

    suspend fun setPhoneVolume(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        preferencesRepository.setPhoneVolume(clamped)
        phoneVolJob?.cancel()
        phoneVolJob = scope.launch {
            delay(40L)
            val backend = _state.value.activeBackend
            val phoneAddr = deviceMonitor.phoneSpeaker.value?.address.orEmpty()
            if (backend == PrivilegeBackend.SHIZUKU) {
                val res = policyBridge.setDeviceVolume(
                    backend = backend,
                    deviceType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                    deviceAddress = phoneAddr,
                    percent = clamped,
                )
                if (currentPrefs.forceAlertsToPhone) {
                    volumeController.setPhoneAlertsVolume(clamped, true)
                }
                _state.update {
                    it.copy(
                        phoneVolumeStatus = if (res.success) {
                            "Speaker ${res.actualPercent}%"
                        } else {
                            "Blocked: ${res.note.take(40)}"
                        },
                    )
                }
            } else {
                volumeController.setPhoneSpeakerVolumeFallback(clamped, currentPrefs.forceAlertsToPhone)
                _state.update { it.copy(phoneVolumeStatus = "Global stream fallback") }
            }
        }
    }

    fun adjustExternalVolume(deltaPercent: Int) {
        scope.launch {
            setExternalVolume(currentPrefs.externalVolumePercent + deltaPercent)
        }
    }

    fun adjustPhoneVolume(deltaPercent: Int) {
        scope.launch {
            setPhoneVolume(currentPrefs.phoneVolumePercent + deltaPercent)
        }
    }

    fun refreshDiagnostics() {
        deviceMonitor.refreshDevices()
        val backend = shizukuBridge.resolveBackend(currentPrefs.preferRootFallback)
        _state.update {
            it.copy(
                activeBackend = backend,
                shizukuStatus = shizukuBridge.status.value,
            )
        }
        if (backend == PrivilegeBackend.SHIZUKU && _state.value.targetDevice != null) {
            scope.launch { syncDeviceVolumes() }
        }
    }

    suspend fun inspectFocusDiagnostics(): String {
        val snapshot = policyBridge.getFocusDiagnostics(_state.value.activeBackend)
        addLog(LogLevel.INFO, snapshot)
        return snapshot
    }

    private fun startWatchdogIfEnabled(prefs: UserPreferences) {
        stopWatchdog()
        if (!prefs.autoReapplyRouting) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(12_000L)
                val current = _state.value
                if (!current.isRoutingActive || current.isApplying) continue
                val expectSpeakerMix = current.resolvedEngineMode == RoutingEngineMode.SPEAKER_MIX
                val health = policyBridge.checkHealth(current.activeBackend, expectSpeakerMix)
                if (!health.healthy) {
                    addLog(LogLevel.WARNING, "Auto-reapplying routing (${health.reason})")
                    startRouting(current.targetDevice)
                } else if (health.reason.startsWith("Re-applied") || health.reason.startsWith("Cleared")) {
                    addLog(LogLevel.INFO, "Watchdog: ${health.reason}")
                }
            }
        }
    }

    private fun stopWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    private fun registerPlaybackCallbackIfNeeded() {
        val cb = playbackCallback ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !playbackCallbackRegistered) {
            runCatching {
                audioManager.registerAudioPlaybackCallback(cb, Handler(Looper.getMainLooper()))
                playbackCallbackRegistered = true
            }
        }
    }

    private fun unregisterPlaybackCallback() {
        val cb = playbackCallback ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && playbackCallbackRegistered) {
            runCatching {
                audioManager.unregisterAudioPlaybackCallback(cb)
            }
            playbackCallbackRegistered = false
        }
    }

    private fun handlePlaybackConfigsChanged(configs: List<AudioPlaybackConfiguration>) {
        if (!_state.value.isRoutingActive || !currentPrefs.smartAutoResume) return
        val musicUids = _state.value.routedUids.values.toSet()
        if (musicUids.isEmpty()) return

        var musicActiveNow = false
        var otherActiveNow = false
        for (cfg in configs) {
            val uid = runCatching {
                cfg.javaClass.getMethod("getClientUid").invoke(cfg) as? Int ?: -1
            }.getOrDefault(-1)
            val isActive = runCatching {
                cfg.javaClass.getMethod("isActive").invoke(cfg) as? Boolean ?: false
            }.getOrDefault(false)
            if (!isActive || uid <= 0) continue
            if (uid in musicUids) {
                musicActiveNow = true
            } else if (uid >= 10000 && uid != android.os.Process.myUid()) {
                otherActiveNow = true
            }
        }

        val now = System.currentTimeMillis()
        if (otherActiveNow) {
            lastOtherAppActiveMs = now
        }
        if (musicActiveNow) {
            musicWasPlaying = true
            resumeJob?.cancel()
            resumeJob = null
            return
        }

        // Only auto-resume if music was actively playing and stopped right around another app's activity
        val interruptedRecently = (now - lastOtherAppActiveMs) in 0..5_000L
        val cooldownCleared = (now - lastMusicResumeSentMs) > 6_000L
        if (musicWasPlaying && interruptedRecently && cooldownCleared && resumeJob == null) {
            resumeJob = scope.launch {
                delay(1_400L)
                if (_state.value.isRoutingActive && currentPrefs.smartAutoResume) {
                    val sent = policyBridge.sendMediaPlay(_state.value.activeBackend, _state.value.routedPackages)
                    if (sent) {
                        lastMusicResumeSentMs = System.currentTimeMillis()
                        addLog(LogLevel.INFO, "Smart auto-resume sent play signal")
                    }
                }
                musicWasPlaying = false
                resumeJob = null
            }
        }
    }

    private suspend fun handleConnectedDevicesChanged(devices: List<AudioOutputDevice>) {
        val currentState = _state.value
        val activeTargetId = currentState.targetDevice?.id ?: lastExternalDeviceId
        val targetStillConnected = activeTargetId != null && devices.any { it.id == activeTargetId }
        val resolved = resolveTargetDevice(currentPrefs, devices)

        _state.update {
            it.copy(
                connectedExternalDevices = devices,
                targetDevice = resolved,
            )
        }

        // Graceful handling when the external device disconnects mid-session
        if (currentState.isRoutingActive && !targetStillConnected) {
            when (currentPrefs.disconnectBehavior) {
                DisconnectBehavior.STOP_ROUTING -> {
                    stopRouting("External device disconnected — restored normal audio")
                }
                DisconnectBehavior.FALLBACK_PHONE -> {
                    stopWatchdog()
                    unregisterPlaybackCallback()
                    policyBridge.clearRouting(
                        backend = currentState.activeBackend,
                        routedUids = currentState.routedUids.values.toSet(),
                    )
                    _state.update {
                        it.copy(
                            isRoutingActive = false,
                            isPausedForDisconnect = true,
                            statusSummary = "Paused — waiting for device",
                        )
                    }
                    addLog(LogLevel.WARNING, "External device lost; paused routing on phone speaker")
                }
            }
        } else if (currentState.isPausedForDisconnect && targetStillConnected && resolved != null) {
            addLog(LogLevel.INFO, "${resolved.name} reconnected — resuming routing")
            startRouting(resolved)
        }
    }

    private fun resolveTargetDevice(
        prefs: UserPreferences,
        connected: List<AudioOutputDevice>,
    ): AudioOutputDevice? {
        if (connected.isEmpty()) return null
        return connected.firstOrNull { it.id == prefs.lastDeviceId }
            ?: connected.firstOrNull { it.kind == com.example.data.ExternalDeviceKind.BLUETOOTH_A2DP }
            ?: connected.first()
    }

    private fun addLog(level: LogLevel, message: String) {
        val entry = RoutingLogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            message = message,
        )
        _state.update { state ->
            state.copy(logs = (listOf(entry) + state.logs).take(30))
        }
    }
}
