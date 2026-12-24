package com.example.service

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.example.SeparateSoundApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Listens for Bluetooth device connection events to optionally auto-start routing when
 * a user-selected speaker or headset connects.
 */
class BluetoothAutoStartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? SeparateSoundApp ?: return
        val action = intent.action ?: return

        if (action == android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
            app.deviceMonitor.refreshDevices()
            return
        }

        if (action == BluetoothDevice.ACTION_ACL_CONNECTED) {
            val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            val address = try {
                device?.address
            } catch (_: SecurityException) {
                null
            } ?: return

            val pendingResult = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    val prefs = app.preferencesRepository.preferencesFlow.first()
                    if (prefs.autoStartEnabled &&
                        prefs.autoStartBluetoothAddress.equals(address, ignoreCase = true) &&
                        prefs.selectedPackages.isNotEmpty()
                    ) {
                        app.deviceMonitor.refreshDevices()
                        AudioRoutingService.sendAction(context, AudioRoutingService.ACTION_START_ROUTING)
                    }
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }
}
