package com.example.data

import android.content.Context
import android.media.AudioManager
import kotlin.math.roundToInt

/**
 * Fallback unprivileged stream volume helper used only when Shizuku's privileged
 * per-device volume engine (`setDeviceVolume` / `AudioSystem.setStreamVolumeIndex`) is unavailable.
 *
 * Primary independent Bluetooth vs. Phone Speaker media volume control is executed inside
 * `PrivilegedAudioUserService` via `AudioRoutingManager`.
 */
class VolumeController(context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun readMusicStreamPercent(): Int {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return ((cur.toFloat() / max.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
    }

    fun setExternalStreamVolume(percent: Int) {
        try {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = ((percent.coerceIn(0, 100) / 100f) * max).roundToInt().coerceIn(0, max)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (_: SecurityException) {
            // Do Not Disturb or OEM policy may restrict programmatic volume adjustments
        } catch (_: Throwable) {
        }
    }

    fun setPhoneAlertsVolume(percent: Int, forceAlertsToPhone: Boolean) {
        if (!forceAlertsToPhone) return
        try {
            val clamped = percent.coerceIn(0, 100)
            listOf(
                AudioManager.STREAM_NOTIFICATION,
                AudioManager.STREAM_RING,
                AudioManager.STREAM_ALARM,
            ).forEach { stream ->
                val max = audioManager.getStreamMaxVolume(stream)
                val target = ((clamped / 100f) * max).roundToInt().coerceIn(0, max)
                audioManager.setStreamVolume(stream, target, 0)
            }
        } catch (_: SecurityException) {
            // DND access may be required on some ROMs to adjust ring/notification streams
        } catch (_: Throwable) {
        }
    }

    fun setPhoneSpeakerVolumeFallback(percent: Int, forceAlertsToPhone: Boolean) {
        // Fallback adjusts active STREAM_MUSIC so media slider still responds when Shizuku is disconnected
        setExternalStreamVolume(percent)
        if (forceAlertsToPhone) {
            setPhoneAlertsVolume(percent, true)
        }
    }

    fun applyVolumes(
        externalPercent: Int,
        phonePercent: Int,
        forceAlertsToPhone: Boolean,
        mode: RoutingMode,
    ) {
        if (mode == RoutingMode.PHONE_FIRST) {
            setPhoneAlertsVolume(phonePercent, forceAlertsToPhone)
            setExternalStreamVolume(externalPercent)
        } else {
            setExternalStreamVolume(externalPercent)
            setPhoneAlertsVolume(phonePercent, forceAlertsToPhone)
        }
    }
}
