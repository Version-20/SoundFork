package com.example.data

import android.graphics.drawable.Drawable

/**
 * Defines how hardware side volume buttons behave while dual routing is active.
 */
enum class RoutingMode(val label: String, val description: String) {
    STANDARD(
        label = "Standard",
        description = "Hardware volume buttons control the currently active audio stream normally.",
    ),
    PHONE_FIRST(
        label = "Phone First",
        description = "Prioritize the built-in phone speaker stream when pressing hardware volume buttons.",
    ),
}

/**
 * Low-level audio routing strategy used to separate selected apps from phone speaker media.
 */
enum class RoutingEngineMode(val label: String, val shortLabel: String, val description: String) {
    AUTO(
        label = "Auto (Recommended)",
        shortLabel = "Auto",
        description = "Picks Speaker-Mix on HyperOS/POCO/Xiaomi and Bluetooth-Mix on other Android devices.",
    ),
    SPEAKER_MIX(
        label = "Speaker-Mix (HyperOS)",
        shortLabel = "Speaker-Mix",
        description = "Keeps Bluetooth as Android's untouched default and routes all other apps to the phone speaker.",
    ),
    BLUETOOTH_MIX(
        label = "Bluetooth-Mix (Classic)",
        shortLabel = "Bluetooth-Mix",
        description = "Routes selected apps to Bluetooth via UID mix and pins unselected media to the phone speaker.",
    ),
}

/**
 * Persistent notification appearance styles requested for active routing sessions.
 */
enum class NotificationStyle(val label: String, val description: String) {
    AUTO("Auto", "Selects the richest style supported by your Android skin and version."),
    STANDARD("Standard", "Compact ongoing notification with quick toggle and mode buttons."),
    LIVE_MEDIA("Live Media", "Rich media-style card with prominent stream status and controls."),
    HYPER_FOCUS("Dynamic Focus", "Focused pill-friendly layout inspired by Dynamic Island / HyperOS Focus."),
}

/**
 * Elevation backend used to invoke hidden AudioPolicy / AudioSystem APIs.
 */
enum class PrivilegeBackend(val label: String) {
    SHIZUKU("Shizuku"),
    ROOT("Root (su)"),
    UNAVAILABLE("Unavailable"),
}

/**
 * Real-time connection status for Shizuku and optional Root fallback.
 */
enum class ShizukuStatus(val label: String) {
    READY("Shizuku Ready"),
    PERMISSION_REQUIRED("Permission Needed"),
    NOT_RUNNING("Shizuku Not Running"),
    NOT_INSTALLED("Shizuku Not Installed"),
    ROOT_FALLBACK("Root (su) Ready"),
}

/**
 * Categories of external output devices supported for app separation.
 */
enum class ExternalDeviceKind(val label: String) {
    BLUETOOTH_A2DP("Bluetooth A2DP"),
    WIRED_AUX("3.5mm AUX"),
    USB_AUDIO("USB-C Audio"),
    OTHER_EXTERNAL("External Audio"),
}

/**
 * Action taken when the targeted external audio device disconnects mid-session.
 */
enum class DisconnectBehavior(val label: String, val description: String) {
    STOP_ROUTING("Stop routing", "Immediately restore all apps to normal routing and stop the service."),
    FALLBACK_PHONE("Pause on phone", "Keep service standing by and restore apps to the phone speaker until reconnected."),
}

/**
 * App theme preference stored in DataStore.
 */
enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    DARK("Dark"),
    LIGHT("Light"),
}

/**
 * Release update channel for GitHub Releases checking.
 */
enum class UpdateChannel(val label: String) {
    STABLE("Stable"),
    BETA("Beta"),
}

/**
 * Descriptor for a detected audio output device (from AudioManager / AudioDeviceInfo).
 */
data class AudioOutputDevice(
    val id: String,
    val systemDeviceId: Int,
    val name: String,
    val address: String,
    val deviceType: Int,
    val kind: ExternalDeviceKind,
    val isBuiltInSpeaker: Boolean,
    val isConnected: Boolean,
)

/**
 * Represents an installed launchable application on the device.
 */
data class InstalledAppInfo(
    val packageName: String,
    val label: String,
    val uid: Int,
    val userId: Int,
    val isMediaApp: Boolean,
    val lastUsedTimestampMs: Long,
    val icon: Drawable? = null,
)

/**
 * Status snapshot returned by the GitHub Releases update checker.
 */
sealed class UpdateCheckState {
    data object Idle : UpdateCheckState()
    data object Checking : UpdateCheckState()
    data class UpToDate(val currentVersion: String, val latestTag: String, val channel: UpdateChannel) : UpdateCheckState()
    data class UpdateAvailable(
        val currentVersion: String,
        val latestTag: String,
        val releaseNotes: String,
        val releaseUrl: String,
        val isPrerelease: Boolean,
    ) : UpdateCheckState()
    data class Error(val message: String) : UpdateCheckState()
}

/**
 * App-wide user preferences persisted via Jetpack DataStore.
 */
data class UserPreferences(
    val selectedPackages: Set<String> = emptySet(),
    val lastDeviceId: String = "",
    val perDeviceSelections: Map<String, Set<String>> = emptyMap(),
    val routingMode: RoutingMode = RoutingMode.STANDARD,
    val externalVolumePercent: Int = 75,
    val phoneVolumePercent: Int = 55,
    val forceAlertsToPhone: Boolean = true,
    val allowSimultaneousPlayback: Boolean = true,
    val engineMode: RoutingEngineMode = RoutingEngineMode.AUTO,
    val autoReapplyRouting: Boolean = true,
    val smartAutoResume: Boolean = true,
    val preferPhoneMicBeta: Boolean = false,
    val autoStartBluetoothAddress: String = "",
    val autoStartEnabled: Boolean = false,
    val disconnectBehavior: DisconnectBehavior = DisconnectBehavior.STOP_ROUTING,
    val notificationStyle: NotificationStyle = NotificationStyle.AUTO,
    val updateChannel: UpdateChannel = UpdateChannel.STABLE,
    val themeMode: ThemeMode = ThemeMode.DARK,
    val preferRootFallback: Boolean = false,
    val recentAppTimestamps: Map<String, Long> = emptyMap(),
)

/**
 * Live diagnostic entry surfaced in the Engine Status card.
 */
data class RoutingLogEntry(
    val timestampMs: Long,
    val level: LogLevel,
    val message: String,
) {
    enum class LogLevel { INFO, SUCCESS, WARNING, ERROR }
}

/**
 * Immutable live runtime state published by [com.example.routing.AudioRoutingManager]
 * and observed by both Compose UI and [com.example.service.AudioRoutingService].
 */
data class RoutingRuntimeState(
    val isRoutingActive: Boolean = false,
    val isPausedForDisconnect: Boolean = false,
    val isApplying: Boolean = false,
    val activeBackend: PrivilegeBackend = PrivilegeBackend.UNAVAILABLE,
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_INSTALLED,
    val routedPackages: Set<String> = emptySet(),
    val routedUids: Map<String, Int> = emptyMap(),
    val targetDevice: AudioOutputDevice? = null,
    val phoneSpeakerDevice: AudioOutputDevice? = null,
    val connectedExternalDevices: List<AudioOutputDevice> = emptyList(),
    val activeMode: RoutingMode = RoutingMode.STANDARD,
    val lastError: String? = null,
    val statusSummary: String = "Ready to route",
    val policyEngineNote: String = "",
    val resolvedEngineMode: RoutingEngineMode = RoutingEngineMode.BLUETOOTH_MIX,
    val resolvedEngineLabel: String = "",
    val isHyperOsDevice: Boolean = false,
    val deviceDetectionNote: String = "",
    val externalVolumeStatus: String = "",
    val phoneVolumeStatus: String = "",
    val apiLevelSupported: Boolean = true,
    val logs: List<RoutingLogEntry> = emptyList(),
)

/**
 * Primary top-level destinations inside the single-activity Compose shell.
 */
enum class AppTab(val label: String) {
    HOME("Router"),
    APPS("Apps"),
    MIXER("Mixer"),
    SETTINGS("Settings"),
}
