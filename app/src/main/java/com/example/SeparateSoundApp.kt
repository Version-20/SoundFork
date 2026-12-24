package com.example

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.example.data.AppRepository
import com.example.data.AudioDeviceMonitor
import com.example.data.PreferencesRepository
import com.example.data.UpdateChecker
import com.example.data.VolumeController
import com.example.routing.AudioRoutingManager
import com.example.routing.ShizukuBridge
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Application subclass hosting lightweight constructor-injected singletons shared across
 * the Compose UI, Foreground Service, Quick Settings Tile, and Bluetooth auto-start receiver.
 */
class SeparateSoundApp : Application() {

    lateinit var preferencesRepository: PreferencesRepository
        private set
    lateinit var shizukuBridge: ShizukuBridge
        private set
    lateinit var deviceMonitor: AudioDeviceMonitor
        private set
    lateinit var volumeController: VolumeController
        private set
    lateinit var appRepository: AppRepository
        private set
    lateinit var routingManager: AudioRoutingManager
        private set
    lateinit var updateChecker: UpdateChecker
        private set

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("L")
            } catch (_: Throwable) {
                // Safe guard for unit-test / Robolectric environments
            }
        }
        preferencesRepository = PreferencesRepository(this)
        shizukuBridge = ShizukuBridge(this)
        deviceMonitor = AudioDeviceMonitor(this)
        volumeController = VolumeController(this)
        appRepository = AppRepository(this)
        updateChecker = UpdateChecker()
        routingManager = AudioRoutingManager(
            context = this,
            shizukuBridge = shizukuBridge,
            deviceMonitor = deviceMonitor,
            volumeController = volumeController,
            preferencesRepository = preferencesRepository,
            appRepository = appRepository,
        )
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return

        val routingChannel = NotificationChannel(
            CHANNEL_ROUTING,
            getString(R.string.channel_routing_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.channel_routing_desc)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }

        val alertsChannel = NotificationChannel(
            CHANNEL_ALERTS,
            getString(R.string.channel_alerts_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = getString(R.string.channel_alerts_desc)
        }

        manager.createNotificationChannel(routingChannel)
        manager.createNotificationChannel(alertsChannel)
    }

    companion object {
        const val CHANNEL_ROUTING = "separate_sound_routing"
        const val CHANNEL_ALERTS = "separate_sound_alerts"
    }
}
