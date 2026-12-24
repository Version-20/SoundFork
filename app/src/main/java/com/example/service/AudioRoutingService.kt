package com.example.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.example.SeparateSoundApp
import com.example.data.RoutingMode
import com.example.data.UserPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Battery-conscious foreground service that hosts active dual audio routing controls.
 *
 * It only runs while routing is active or paused waiting for device reconnection, and stops
 * itself cleanly once routing is disabled so no background wakeups persist unnecessarily.
 */
class AudioRoutingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: SeparateSoundApp
    private var notificationManager: NotificationManager? = null
    private var observing = false

    override fun onCreate() {
        super.onCreate()
        app = application as SeparateSoundApp
        notificationManager = getSystemService(NotificationManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_ROUTING

        // Always satisfy startForeground quickly when started with startForegroundService
        val initialNotification = RoutingNotificationBuilder.build(
            context = this,
            state = app.routingManager.state.value,
            prefs = UserPreferences(),
        )
        startInForegroundCompat(initialNotification)
        startObservingState()

        scope.launch {
            when (action) {
                ACTION_START_ROUTING -> {
                    val ok = app.routingManager.startRouting()
                    if (!ok && !app.routingManager.state.value.isPausedForDisconnect) {
                        stopForegroundAndSelf()
                    }
                }
                ACTION_STOP_ROUTING -> {
                    app.routingManager.stopRouting("Routing stopped from notification")
                    stopForegroundAndSelf()
                }
                ACTION_TOGGLE_ROUTING -> {
                    if (app.routingManager.state.value.isRoutingActive) {
                        app.routingManager.stopRouting("Routing paused")
                        stopForegroundAndSelf()
                    } else {
                        val ok = app.routingManager.startRouting()
                        if (!ok) stopForegroundAndSelf()
                    }
                }
                ACTION_TOGGLE_MODE -> {
                    val prefs = app.preferencesRepository.preferencesFlow.first()
                    val next = if (prefs.routingMode == RoutingMode.STANDARD) {
                        RoutingMode.PHONE_FIRST
                    } else {
                        RoutingMode.STANDARD
                    }
                    app.routingManager.setRoutingMode(next)
                }
                ACTION_EXT_VOL_DOWN -> app.routingManager.adjustExternalVolume(-10)
                ACTION_EXT_VOL_UP -> app.routingManager.adjustExternalVolume(+10)
                ACTION_REFRESH_NOTIFICATION -> {
                    val prefs = app.preferencesRepository.preferencesFlow.first()
                    updateNotification(app.routingManager.state.value, prefs)
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun startObservingState() {
        if (observing) return
        observing = true
        scope.launch {
            combine(
                app.routingManager.state,
                app.preferencesRepository.preferencesFlow,
            ) { state, prefs -> state to prefs }
                .collect { (state, prefs) ->
                    updateNotification(state, prefs)
                }
        }
    }

    private fun updateNotification(
        state: com.example.data.RoutingRuntimeState,
        prefs: UserPreferences,
    ) {
        val notification = RoutingNotificationBuilder.build(this, state, prefs)
        notificationManager?.notify(RoutingNotificationBuilder.NOTIFICATION_ID, notification)
    }

    private fun startInForegroundCompat(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                RoutingNotificationBuilder.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(RoutingNotificationBuilder.NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundAndSelf() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    companion object {
        const val ACTION_START_ROUTING = "com.example.action.START_ROUTING"
        const val ACTION_STOP_ROUTING = "com.example.action.STOP_ROUTING"
        const val ACTION_TOGGLE_ROUTING = "com.example.action.TOGGLE_ROUTING"
        const val ACTION_TOGGLE_MODE = "com.example.action.TOGGLE_MODE"
        const val ACTION_EXT_VOL_DOWN = "com.example.action.EXT_VOL_DOWN"
        const val ACTION_EXT_VOL_UP = "com.example.action.EXT_VOL_UP"
        const val ACTION_REFRESH_NOTIFICATION = "com.example.action.REFRESH_NOTIFICATION"

        fun sendAction(context: Context, action: String) {
            val intent = Intent(context, AudioRoutingService::class.java).apply {
                this.action = action
            }
            try {
                if (action == ACTION_STOP_ROUTING) {
                    context.startService(intent)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Throwable) {
                // Guard against background start limits on Android 12+
            }
        }
    }
}
