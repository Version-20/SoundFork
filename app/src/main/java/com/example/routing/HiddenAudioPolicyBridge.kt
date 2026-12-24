package com.example.routing

import android.content.Context
import android.media.AudioDeviceInfo
import com.example.data.AudioOutputDevice
import com.example.data.PrivilegeBackend

/**
 * Result returned after attempting to apply or clear per-UID audio routing rules.
 */
data class EngineApplyResult(
    val success: Boolean,
    val appliedUids: Set<Int>,
    val failedUids: Set<Int>,
    val mechanismUsed: String,
    val detailMessage: String,
)

/**
 * Coordinates privileged per-UID audio routing across two backends:
 *
 * 1. **Primary (Shizuku UserService):** Executes [PrivilegedAudioUserService] natively inside
 *    UID 2000 (`com.android.shell`), eliminating Android 16/17 `AttributionSource` UID mismatches
 *    (`Calling uid: 2000 doesn't match source uid: <app>`) and OEM-specific AIDL signature errors.
 * 2. **Optional Fallback (Root `su`):** Uses `cmd media.audio_policy` shell commands on rooted devices.
 */
class HiddenAudioPolicyBridge(
    context: Context,
    private val shizukuBridge: ShizukuBridge,
) {
    private val userServiceClient = ShizukuAudioServiceClient(context.applicationContext)

    private val rootAppOpsPackages = mutableSetOf<String>()

    suspend fun applyRouting(
        backend: PrivilegeBackend,
        targetUids: Map<String, Int>,
        externalDevice: AudioOutputDevice,
        phoneSpeaker: AudioOutputDevice?,
        forceAlertsToPhone: Boolean,
        preferPhoneMicBeta: Boolean,
        allowSimultaneousPlayback: Boolean = true,
        useSpeakerMix: Boolean = false,
        otherAppUids: IntArray = IntArray(0),
        selfAppUid: Int = android.os.Process.myUid(),
    ): EngineApplyResult {
        if (targetUids.isEmpty()) {
            clearRouting(backend, emptySet())
            return EngineApplyResult(
                success = true,
                appliedUids = emptySet(),
                failedUids = emptySet(),
                mechanismUsed = "Idle",
                detailMessage = "No apps selected; all audio uses default output.",
            )
        }

        if (backend == PrivilegeBackend.UNAVAILABLE) {
            return EngineApplyResult(
                success = false,
                appliedUids = emptySet(),
                failedUids = targetUids.values.toSet(),
                mechanismUsed = "None",
                detailMessage = "Shizuku permission is required to split app audio routing.",
            )
        }

        if (backend == PrivilegeBackend.ROOT) {
            return applyViaRootFallback(
                targetUids = targetUids,
                externalDevice = externalDevice,
                forceAlertsToPhone = forceAlertsToPhone,
                allowSimultaneousPlayback = allowSimultaneousPlayback,
            )
        }

        return userServiceClient.applyRouting(
            uids = targetUids.values.toIntArray(),
            externalType = externalDevice.deviceType,
            externalAddress = externalDevice.address,
            externalSystemDeviceId = externalDevice.systemDeviceId,
            phoneAddress = phoneSpeaker?.address.orEmpty(),
            forceAlertsToPhone = forceAlertsToPhone,
            preferPhoneMicBeta = preferPhoneMicBeta,
            allowSimultaneousPlayback = allowSimultaneousPlayback,
            useSpeakerMix = useSpeakerMix,
            otherAppUids = otherAppUids,
            selfAppUid = selfAppUid,
        )
    }

    suspend fun updateSingleUidAffinity(
        backend: PrivilegeBackend,
        uid: Int,
        add: Boolean,
        externalDevice: AudioOutputDevice,
        otherAppUids: IntArray = IntArray(0),
    ): Boolean {
        if (backend == PrivilegeBackend.UNAVAILABLE) return false
        if (backend == PrivilegeBackend.ROOT) {
            val internalType = mapDeviceTypeFallback(externalDevice.deviceType)
            val cmd = if (add) {
                "cmd media.audio_policy set-uid-device-affinity $uid $internalType"
            } else {
                "cmd media.audio_policy remove-uid-device-affinity $uid"
            }
            return shizukuBridge.runRootCommand(cmd).first == 0
        }

        return userServiceClient.updateSingleUid(
            uid = uid,
            add = add,
            externalType = externalDevice.deviceType,
            externalAddress = externalDevice.address,
            externalSystemDeviceId = externalDevice.systemDeviceId,
            otherAppUids = otherAppUids,
        )
    }

    suspend fun clearRouting(
        backend: PrivilegeBackend,
        routedUids: Set<Int>,
    ) {
        if (backend == PrivilegeBackend.ROOT) {
            routedUids.forEach { uid ->
                shizukuBridge.runRootCommand("cmd media.audio_policy remove-uid-device-affinity $uid")
            }
            rootAppOpsPackages.toList().forEach { pkg ->
                shizukuBridge.runRootCommand("cmd appops set $pkg TAKE_AUDIO_FOCUS default")
            }
            rootAppOpsPackages.clear()
            shizukuBridge.runRootCommand("cmd media.audio_policy reset-preferred-device")
            return
        }

        userServiceClient.clearRouting(routedUids.toIntArray())
    }

    suspend fun setDeviceVolume(
        backend: PrivilegeBackend,
        deviceType: Int,
        deviceAddress: String,
        percent: Int,
    ): DeviceVolumeResult {
        return when (backend) {
            PrivilegeBackend.SHIZUKU -> userServiceClient.setDeviceVolume(deviceType, deviceAddress, percent)
            PrivilegeBackend.ROOT -> {
                val (code, out) = shizukuBridge.runRootCommand(
                    "cmd media_session volume --stream 3 --set ${((percent.coerceIn(0, 100) / 100f) * 15).toInt()}",
                )
                DeviceVolumeResult(code == 0, percent.coerceIn(0, 100), if (code == 0) "root media_session" else out)
            }
            PrivilegeBackend.UNAVAILABLE -> DeviceVolumeResult(false, -1, "Shizuku not ready")
        }
    }

    suspend fun getDeviceVolumes(
        backend: PrivilegeBackend,
        externalType: Int,
        externalAddress: String,
        phoneAddress: String,
    ): DualVolumeSnapshot {
        return when (backend) {
            PrivilegeBackend.SHIZUKU -> userServiceClient.getDeviceVolumes(externalType, externalAddress, phoneAddress)
            else -> DualVolumeSnapshot(false, -1, -1, "Per-device read requires Shizuku")
        }
    }

    suspend fun checkHealth(
        backend: PrivilegeBackend,
        expectSpeakerMix: Boolean,
    ): RoutingHealthResult {
        return when (backend) {
            PrivilegeBackend.SHIZUKU -> userServiceClient.checkHealth(expectSpeakerMix)
            PrivilegeBackend.ROOT -> RoutingHealthResult(true, "Root fallback active")
            PrivilegeBackend.UNAVAILABLE -> RoutingHealthResult(false, "Backend unavailable")
        }
    }

    suspend fun sendMediaPlay(
        backend: PrivilegeBackend,
        targetPackages: Set<String>,
    ): Boolean {
        return when (backend) {
            PrivilegeBackend.SHIZUKU -> userServiceClient.sendMediaPlay(targetPackages.toTypedArray())
            PrivilegeBackend.ROOT -> shizukuBridge.runRootCommand("cmd media_session dispatch play").first == 0
            PrivilegeBackend.UNAVAILABLE -> false
        }
    }

    suspend fun getFocusDiagnostics(backend: PrivilegeBackend): String {
        return when (backend) {
            PrivilegeBackend.SHIZUKU -> userServiceClient.getFocusDiagnostics()
            PrivilegeBackend.ROOT -> "Root fallback active (AppOps: ${
                if (rootAppOpsPackages.isEmpty()) "none" else rootAppOpsPackages.joinToString(",")
            })"
            PrivilegeBackend.UNAVAILABLE -> "Shizuku not ready"
        }
    }

    private suspend fun applyViaRootFallback(
        targetUids: Map<String, Int>,
        externalDevice: AudioOutputDevice,
        forceAlertsToPhone: Boolean,
        allowSimultaneousPlayback: Boolean,
    ): EngineApplyResult {
        val internalType = mapDeviceTypeFallback(externalDevice.deviceType)
        val applied = mutableSetOf<Int>()
        val failed = mutableSetOf<Int>()
        var lastErr = ""

        for ((pkg, uid) in targetUids) {
            val addr = externalDevice.address.ifBlank { "00:00:00:00:00:00" }
            val (code, output) = shizukuBridge.runRootCommand(
                "cmd media.audio_policy set-uid-device-affinity $uid $internalType \"$addr\"",
            )
            if (code == 0) {
                applied += uid
                if (allowSimultaneousPlayback && pkg.matches(Regex("[A-Za-z0-9._]+"))) {
                    val (opCode, _) = shizukuBridge.runRootCommand(
                        "cmd appops set $pkg TAKE_AUDIO_FOCUS ignore",
                    )
                    if (opCode == 0) rootAppOpsPackages += pkg
                }
            } else {
                failed += uid
                lastErr = "$pkg: $output (exit $code)"
            }
        }

        if (forceAlertsToPhone) {
            shizukuBridge.runRootCommand("cmd audio set-force-use FOR_COMMUNICATION FORCE_NONE")
        }

        return EngineApplyResult(
            success = applied.isNotEmpty(),
            appliedUids = applied,
            failedUids = failed,
            mechanismUsed = "Root (su) media.audio_policy",
            detailMessage = if (applied.isNotEmpty()) {
                "Applied root audio policy rules for ${applied.size} UID(s) to ${externalDevice.name}."
            } else {
                "Root command failed: $lastErr"
            },
        )
    }

    private fun mapDeviceTypeFallback(publicType: Int): Int {
        return when (publicType) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 0x2
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> 0x4
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> 0x8
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> 0x10
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> 0x80
            AudioDeviceInfo.TYPE_USB_DEVICE -> 0x4000
            AudioDeviceInfo.TYPE_USB_HEADSET -> 0x4000000
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            -> 0x20000000
            AudioDeviceInfo.TYPE_AUX_LINE -> 0x200000
            else -> 0x80
        }
    }
}
