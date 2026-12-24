package com.example.routing

import android.os.Build
import com.example.data.RoutingEngineMode

/**
 * Snapshot describing the current device/ROM audio routing profile.
 */
data class DeviceProfile(
    val isHyperOsOrMiui: Boolean,
    val romLabel: String,
    val deviceSummary: String,
    val recommendedEngine: RoutingEngineMode,
    val reason: String,
)

/**
 * Detects Xiaomi / POCO / Redmi HyperOS & MIUI builds so SoundFork automatically selects
 * the SplitAudio-inspired **Speaker-Mix** engine on HyperOS devices (where `FORCE_SPEAKER`
 * collides with Bluetooth A2DP) while preserving the classic **Bluetooth-Mix** engine on
 * non-HyperOS devices where it already works cleanly.
 */
object DeviceProfileDetector {

    fun detect(): DeviceProfile {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        val model = Build.MODEL.orEmpty()
        val hyperOsVersion = readSystemProperty("ro.mi.os.version.name")
        val miuiVersion = readSystemProperty("ro.miui.ui.version.name")
        val marketName = readSystemProperty("ro.product.marketname")

        val isXiaomiFamily = listOf(manufacturer, brand).any { raw ->
            val lower = raw.lowercase()
            lower.contains("xiaomi") || lower.contains("poco") || lower.contains("redmi")
        }
        val isHyperOsOrMiui = isXiaomiFamily ||
            hyperOsVersion.isNotBlank() ||
            miuiVersion.isNotBlank()

        val romLabel = when {
            hyperOsVersion.isNotBlank() -> "HyperOS $hyperOsVersion"
            miuiVersion.isNotBlank() -> "MIUI $miuiVersion"
            isXiaomiFamily -> "HyperOS / MIUI"
            else -> "Android ${Build.VERSION.RELEASE}"
        }

        val displayModel = marketName.ifBlank { model }.ifBlank { manufacturer }
        val deviceSummary = "$displayModel ($romLabel)"

        return if (isHyperOsOrMiui) {
            DeviceProfile(
                isHyperOsOrMiui = true,
                romLabel = romLabel,
                deviceSummary = deviceSummary,
                recommendedEngine = RoutingEngineMode.SPEAKER_MIX,
                reason = "$romLabel detected — auto-selected Speaker-Mix so Bluetooth stays default",
            )
        } else {
            DeviceProfile(
                isHyperOsOrMiui = false,
                romLabel = romLabel,
                deviceSummary = deviceSummary,
                recommendedEngine = RoutingEngineMode.BLUETOOTH_MIX,
                reason = "Standard Android audio policy detected — using Bluetooth-Mix",
            )
        }
    }

    fun resolveEngine(
        selectedMode: RoutingEngineMode,
        profile: DeviceProfile = detect(),
    ): RoutingEngineMode {
        return when (selectedMode) {
            RoutingEngineMode.AUTO -> profile.recommendedEngine
            RoutingEngineMode.SPEAKER_MIX -> RoutingEngineMode.SPEAKER_MIX
            RoutingEngineMode.BLUETOOTH_MIX -> RoutingEngineMode.BLUETOOTH_MIX
        }
    }

    private fun readSystemProperty(key: String): String {
        return runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val getMethod = clazz.getMethod("get", String::class.java, String::class.java)
            (getMethod.invoke(null, key, "") as? String).orEmpty().trim()
        }.getOrDefault("")
    }
}
