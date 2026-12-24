package com.example.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import com.example.MainActivity
import com.example.R
import com.example.SeparateSoundApp
import com.example.data.NotificationStyle
import com.example.data.RoutingMode
import com.example.data.RoutingRuntimeState
import com.example.data.UserPreferences

/**
 * Builds persistent routing notifications in four styles:
 * Standard, Live Media, Dynamic Focus (HyperOS / Dynamic Island inspired), and Auto.
 */
object RoutingNotificationBuilder {

    const val NOTIFICATION_ID = 1024
    const val EXTRA_OPEN_SWITCHER = "extra_open_switcher"

    fun build(
        context: Context,
        state: RoutingRuntimeState,
        prefs: UserPreferences,
    ): Notification {
        val resolvedStyle = if (prefs.notificationStyle == NotificationStyle.AUTO) {
            resolveAutoStyle()
        } else {
            prefs.notificationStyle
        }

        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_SWITCHER, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val toggleActionIntent = serviceActionIntent(context, AudioRoutingService.ACTION_TOGGLE_ROUTING, 1)
        val stopActionIntent = serviceActionIntent(context, AudioRoutingService.ACTION_STOP_ROUTING, 2)
        val modeActionIntent = serviceActionIntent(context, AudioRoutingService.ACTION_TOGGLE_MODE, 3)
        val volDownIntent = serviceActionIntent(context, AudioRoutingService.ACTION_EXT_VOL_DOWN, 4)
        val volUpIntent = serviceActionIntent(context, AudioRoutingService.ACTION_EXT_VOL_UP, 5)

        val deviceName = state.targetDevice?.name ?: "External Audio"
        val appCount = state.routedPackages.size
        val title = when {
            state.isRoutingActive -> "$appCount app${if (appCount == 1) "" else "s"} → $deviceName"
            state.isPausedForDisconnect -> "Paused — Waiting for $deviceName"
            else -> "SoundFork Ready"
        }
        val subtitle = "Mode: ${prefs.routingMode.label}  •  Ext ${prefs.externalVolumePercent}% / Phone ${prefs.phoneVolumePercent}%"

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, SeparateSoundApp.CHANNEL_ROUTING)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        builder
            .setSmallIcon(R.drawable.ic_stat_separate_sound)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(contentIntent)
            .setOngoing(state.isRoutingActive || state.isPausedForDisconnect)
            .setOnlyAlertOnce(true)
            .setColor(Color.parseColor("#00D1B2"))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        val toggleLabel = if (state.isRoutingActive) {
            context.getString(R.string.action_pause_routing)
        } else {
            context.getString(R.string.action_resume_routing)
        }

        when (resolvedStyle) {
            NotificationStyle.LIVE_MEDIA -> {
                builder
                    .setSubText("Dual Audio")
                    .addAction(action(R.drawable.ic_stat_separate_sound, context.getString(R.string.action_vol_down), volDownIntent))
                    .addAction(action(R.drawable.ic_stat_separate_sound, toggleLabel, toggleActionIntent))
                    .addAction(action(R.drawable.ic_stat_separate_sound, context.getString(R.string.action_vol_up), volUpIntent))
                    .addAction(action(R.drawable.ic_stat_separate_sound, context.getString(R.string.action_stop_routing), stopActionIntent))
                    .setStyle(
                        Notification.MediaStyle()
                            .setShowActionsInCompactView(0, 1, 2),
                    )
            }

            NotificationStyle.HYPER_FOCUS -> {
                // Attach HyperOS Focus / Live pill hints safely as notification extras.
                // Unsupported ROMs gracefully ignore unknown extras and render the rich BigText view.
                val focusExtras = Bundle().apply {
                    putBoolean("android.requestPromotedOngoing", true)
                    putString("android.shortCriticalText", if (state.isRoutingActive) "$appCount→Ext" else "Paused")
                    putString(
                        "miui.focus.ticker",
                        if (state.isRoutingActive) "$appCount routed to $deviceName" else "Routing paused",
                    )
                    putInt("miui.focus.param.titleColor", Color.parseColor("#00D1B2"))
                }
                builder
                    .setSubText(if (prefs.routingMode == RoutingMode.PHONE_FIRST) "Phone First" else "Focus Live")
                    .setUsesChronometer(state.isRoutingActive)
                    .addExtras(focusExtras)
                    .addAction(action(R.drawable.ic_stat_separate_sound, toggleLabel, toggleActionIntent))
                    .addAction(action(R.drawable.ic_stat_separate_sound, context.getString(R.string.action_mode_toggle), modeActionIntent))
                    .addAction(action(R.drawable.ic_stat_separate_sound, context.getString(R.string.action_stop_routing), stopActionIntent))
                    .setStyle(
                        Notification.BigTextStyle()
                            .bigText("$subtitle\n${state.policyEngineNote.ifBlank { "Phone speaker remains active for other apps & alerts." }}"),
                    )
            }

            else -> {
                builder
                    .addAction(action(R.drawable.ic_stat_separate_sound, toggleLabel, toggleActionIntent))
                    .addAction(action(R.drawable.ic_stat_separate_sound, context.getString(R.string.action_mode_toggle), modeActionIntent))
                    .addAction(action(R.drawable.ic_stat_separate_sound, context.getString(R.string.action_stop_routing), stopActionIntent))
            }
        }

        return builder.build()
    }

    private fun resolveAutoStyle(): NotificationStyle {
        val manufacturer = Build.MANUFACTURER.lowercase()
        return when {
            manufacturer.contains("xiaomi") || manufacturer.contains("poco") || manufacturer.contains("redmi") ->
                NotificationStyle.HYPER_FOCUS
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                NotificationStyle.LIVE_MEDIA
            else -> NotificationStyle.STANDARD
        }
    }

    private fun action(iconRes: Int, title: String, intent: PendingIntent): Notification.Action {
        return Notification.Action.Builder(iconRes, title, intent).build()
    }

    private fun serviceActionIntent(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, AudioRoutingService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
