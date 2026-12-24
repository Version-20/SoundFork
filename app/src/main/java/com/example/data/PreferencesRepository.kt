package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.separateSoundDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "separate_sound_prefs",
)

/**
 * Persistent preferences repository backed by Jetpack DataStore.
 * Stores selected app package names, per-device profiles, volume levels, routing modes,
 * notification preferences, and Bluetooth auto-start configuration.
 */
class PreferencesRepository(private val context: Context) {

    private object Keys {
        val SELECTED_PACKAGES = stringSetPreferencesKey("selected_packages")
        val LAST_DEVICE_ID = stringPreferencesKey("last_device_id")
        val PER_DEVICE_SELECTIONS_JSON = stringPreferencesKey("per_device_selections_json")
        val RECENT_APP_TIMESTAMPS_JSON = stringPreferencesKey("recent_app_timestamps_json")
        val ROUTING_MODE = stringPreferencesKey("routing_mode")
        val EXTERNAL_VOLUME = intPreferencesKey("external_volume_percent")
        val PHONE_VOLUME = intPreferencesKey("phone_volume_percent")
        val FORCE_ALERTS_TO_PHONE = booleanPreferencesKey("force_alerts_to_phone")
        val ALLOW_SIMULTANEOUS_PLAYBACK = booleanPreferencesKey("allow_simultaneous_playback")
        val ENGINE_MODE = stringPreferencesKey("engine_mode")
        val AUTO_REAPPLY_ROUTING = booleanPreferencesKey("auto_reapply_routing")
        val SMART_AUTO_RESUME = booleanPreferencesKey("smart_auto_resume")
        val PREFER_PHONE_MIC_BETA = booleanPreferencesKey("prefer_phone_mic_beta")
        val AUTO_START_ENABLED = booleanPreferencesKey("auto_start_enabled")
        val AUTO_START_BT_ADDRESS = stringPreferencesKey("auto_start_bt_address")
        val DISCONNECT_BEHAVIOR = stringPreferencesKey("disconnect_behavior")
        val NOTIFICATION_STYLE = stringPreferencesKey("notification_style")
        val UPDATE_CHANNEL = stringPreferencesKey("update_channel")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val PREFER_ROOT_FALLBACK = booleanPreferencesKey("prefer_root_fallback")
    }

    val preferencesFlow: Flow<UserPreferences> = context.separateSoundDataStore.data.map { prefs ->
        UserPreferences(
            selectedPackages = prefs[Keys.SELECTED_PACKAGES] ?: emptySet(),
            lastDeviceId = prefs[Keys.LAST_DEVICE_ID] ?: "",
            perDeviceSelections = decodeDeviceSelections(prefs[Keys.PER_DEVICE_SELECTIONS_JSON]),
            recentAppTimestamps = decodeTimestamps(prefs[Keys.RECENT_APP_TIMESTAMPS_JSON]),
            routingMode = parseEnum(prefs[Keys.ROUTING_MODE], RoutingMode.STANDARD),
            externalVolumePercent = (prefs[Keys.EXTERNAL_VOLUME] ?: 75).coerceIn(0, 100),
            phoneVolumePercent = (prefs[Keys.PHONE_VOLUME] ?: 55).coerceIn(0, 100),
            forceAlertsToPhone = prefs[Keys.FORCE_ALERTS_TO_PHONE] ?: true,
            allowSimultaneousPlayback = prefs[Keys.ALLOW_SIMULTANEOUS_PLAYBACK] ?: true,
            engineMode = parseEnum(prefs[Keys.ENGINE_MODE], RoutingEngineMode.AUTO),
            autoReapplyRouting = prefs[Keys.AUTO_REAPPLY_ROUTING] ?: true,
            smartAutoResume = prefs[Keys.SMART_AUTO_RESUME] ?: true,
            preferPhoneMicBeta = prefs[Keys.PREFER_PHONE_MIC_BETA] ?: false,
            autoStartEnabled = prefs[Keys.AUTO_START_ENABLED] ?: false,
            autoStartBluetoothAddress = prefs[Keys.AUTO_START_BT_ADDRESS] ?: "",
            disconnectBehavior = parseEnum(prefs[Keys.DISCONNECT_BEHAVIOR], DisconnectBehavior.STOP_ROUTING),
            notificationStyle = parseEnum(prefs[Keys.NOTIFICATION_STYLE], NotificationStyle.AUTO),
            updateChannel = parseEnum(prefs[Keys.UPDATE_CHANNEL], UpdateChannel.STABLE),
            themeMode = parseEnum(prefs[Keys.THEME_MODE], ThemeMode.DARK),
            preferRootFallback = prefs[Keys.PREFER_ROOT_FALLBACK] ?: false,
        )
    }

    suspend fun setSelectedPackages(packages: Set<String>) {
        context.separateSoundDataStore.edit { prefs ->
            prefs[Keys.SELECTED_PACKAGES] = packages
        }
    }

    suspend fun togglePackageForDevice(packageName: String, deviceId: String) {
        context.separateSoundDataStore.edit { prefs ->
            val current = prefs[Keys.SELECTED_PACKAGES]?.toMutableSet() ?: mutableSetOf()
            if (!current.add(packageName)) {
                current.remove(packageName)
            }
            prefs[Keys.SELECTED_PACKAGES] = current

            if (deviceId.isNotBlank()) {
                val map = decodeDeviceSelections(prefs[Keys.PER_DEVICE_SELECTIONS_JSON]).toMutableMap()
                map[deviceId] = current.toSet()
                prefs[Keys.PER_DEVICE_SELECTIONS_JSON] = encodeDeviceSelections(map)
            }

            // Record recency timestamp when selecting an app
            val timestamps = decodeTimestamps(prefs[Keys.RECENT_APP_TIMESTAMPS_JSON]).toMutableMap()
            timestamps[packageName] = System.currentTimeMillis()
            prefs[Keys.RECENT_APP_TIMESTAMPS_JSON] = encodeTimestamps(timestamps)
        }
    }

    suspend fun clearSelectedPackages(deviceId: String) {
        context.separateSoundDataStore.edit { prefs ->
            prefs[Keys.SELECTED_PACKAGES] = emptySet()
            if (deviceId.isNotBlank()) {
                val map = decodeDeviceSelections(prefs[Keys.PER_DEVICE_SELECTIONS_JSON]).toMutableMap()
                map[deviceId] = emptySet()
                prefs[Keys.PER_DEVICE_SELECTIONS_JSON] = encodeDeviceSelections(map)
            }
        }
    }

    suspend fun setLastDeviceId(deviceId: String) {
        context.separateSoundDataStore.edit { it[Keys.LAST_DEVICE_ID] = deviceId }
    }

    suspend fun setRoutingMode(mode: RoutingMode) {
        context.separateSoundDataStore.edit { it[Keys.ROUTING_MODE] = mode.name }
    }

    suspend fun setExternalVolume(percent: Int) {
        context.separateSoundDataStore.edit { it[Keys.EXTERNAL_VOLUME] = percent.coerceIn(0, 100) }
    }

    suspend fun setPhoneVolume(percent: Int) {
        context.separateSoundDataStore.edit { it[Keys.PHONE_VOLUME] = percent.coerceIn(0, 100) }
    }

    suspend fun setForceAlertsToPhone(enabled: Boolean) {
        context.separateSoundDataStore.edit { it[Keys.FORCE_ALERTS_TO_PHONE] = enabled }
    }

    suspend fun setAllowSimultaneousPlayback(enabled: Boolean) {
        context.separateSoundDataStore.edit { it[Keys.ALLOW_SIMULTANEOUS_PLAYBACK] = enabled }
    }

    suspend fun setEngineMode(mode: RoutingEngineMode) {
        context.separateSoundDataStore.edit { it[Keys.ENGINE_MODE] = mode.name }
    }

    suspend fun setAutoReapplyRouting(enabled: Boolean) {
        context.separateSoundDataStore.edit { it[Keys.AUTO_REAPPLY_ROUTING] = enabled }
    }

    suspend fun setSmartAutoResume(enabled: Boolean) {
        context.separateSoundDataStore.edit { it[Keys.SMART_AUTO_RESUME] = enabled }
    }

    suspend fun setPreferPhoneMicBeta(enabled: Boolean) {
        context.separateSoundDataStore.edit { it[Keys.PREFER_PHONE_MIC_BETA] = enabled }
    }

    suspend fun setAutoStart(enabled: Boolean, bluetoothAddress: String) {
        context.separateSoundDataStore.edit {
            it[Keys.AUTO_START_ENABLED] = enabled
            it[Keys.AUTO_START_BT_ADDRESS] = bluetoothAddress
        }
    }

    suspend fun setDisconnectBehavior(behavior: DisconnectBehavior) {
        context.separateSoundDataStore.edit { it[Keys.DISCONNECT_BEHAVIOR] = behavior.name }
    }

    suspend fun setNotificationStyle(style: NotificationStyle) {
        context.separateSoundDataStore.edit { it[Keys.NOTIFICATION_STYLE] = style.name }
    }

    suspend fun setUpdateChannel(channel: UpdateChannel) {
        context.separateSoundDataStore.edit { it[Keys.UPDATE_CHANNEL] = channel.name }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.separateSoundDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setPreferRootFallback(enabled: Boolean) {
        context.separateSoundDataStore.edit { it[Keys.PREFER_ROOT_FALLBACK] = enabled }
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, default: T): T {
        if (raw.isNullOrBlank()) return default
        return try {
            enumValueOf<T>(raw)
        } catch (_: IllegalArgumentException) {
            default
        }
    }

    private fun decodeDeviceSelections(json: String?): Map<String, Set<String>> {
        if (json.isNullOrBlank()) return emptyMap()
        return try {
            val obj = JSONObject(json)
            buildMap {
                obj.keys().forEach { key ->
                    val arr = obj.optJSONArray(key) ?: return@forEach
                    val set = mutableSetOf<String>()
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let(set::add)
                    }
                    put(key, set)
                }
            }
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun encodeDeviceSelections(map: Map<String, Set<String>>): String {
        val root = JSONObject()
        map.forEach { (deviceId, packages) ->
            val arr = JSONArray()
            packages.forEach(arr::put)
            root.put(deviceId, arr)
        }
        return root.toString()
    }

    private fun decodeTimestamps(json: String?): Map<String, Long> {
        if (json.isNullOrBlank()) return emptyMap()
        return try {
            val obj = JSONObject(json)
            buildMap {
                obj.keys().forEach { key ->
                    put(key, obj.optLong(key, 0L))
                }
            }
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun encodeTimestamps(map: Map<String, Long>): String {
        val root = JSONObject()
        map.forEach { (pkg, ts) -> root.put(pkg, ts) }
        return root.toString()
    }
}
