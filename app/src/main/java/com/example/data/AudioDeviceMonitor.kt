package com.example.data

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Observes connected Bluetooth A2DP, 3.5mm AUX, and USB-C audio outputs in real time
 * using [AudioManager.registerAudioDeviceCallback].
 */
class AudioDeviceMonitor(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _externalDevices = MutableStateFlow<List<AudioOutputDevice>>(emptyList())
    val externalDevices: StateFlow<List<AudioOutputDevice>> = _externalDevices.asStateFlow()

    private val _phoneSpeaker = MutableStateFlow<AudioOutputDevice?>(null)
    val phoneSpeaker: StateFlow<AudioOutputDevice?> = _phoneSpeaker.asStateFlow()

    private val _bondedBluetoothDevices = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val bondedBluetoothDevices: StateFlow<List<Pair<String, String>>> = _bondedBluetoothDevices.asStateFlow()

    private var registered = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
        }
    }

    fun startMonitoring() {
        if (!registered) {
            audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
            registered = true
        }
        refreshDevices()
    }

    fun stopMonitoring() {
        if (registered) {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
            registered = false
        }
    }

    fun refreshDevices() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

        val speakerInfo = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        _phoneSpeaker.value = speakerInfo?.let { info ->
            AudioOutputDevice(
                id = "builtin_speaker",
                systemDeviceId = info.id,
                name = "Phone Speaker",
                address = info.address.orEmpty(),
                deviceType = info.type,
                kind = ExternalDeviceKind.OTHER_EXTERNAL,
                isBuiltInSpeaker = true,
                isConnected = true,
            )
        }

        val externals = outputs
            .mapNotNull { info -> mapExternalDevice(info) }
            .distinctBy { it.id }
            .sortedBy { it.kind.ordinal }

        _externalDevices.value = externals
        refreshBondedBluetoothDevices()
    }

    private fun refreshBondedBluetoothDevices() {
        val hasBtPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        if (!hasBtPerm) {
            _bondedBluetoothDevices.value = emptyList()
            return
        }

        try {
            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter: BluetoothAdapter? = btManager?.adapter
            val bonded = adapter?.bondedDevices
                ?.mapNotNull { device ->
                    val addr = device.address ?: return@mapNotNull null
                    val label = device.name?.takeIf { it.isNotBlank() } ?: addr
                    addr to label
                }
                ?.sortedBy { it.second.lowercase() }
                ?: emptyList()
            _bondedBluetoothDevices.value = bonded
        } catch (_: SecurityException) {
            _bondedBluetoothDevices.value = emptyList()
        } catch (_: Throwable) {
            _bondedBluetoothDevices.value = emptyList()
        }
    }

    private fun mapExternalDevice(info: AudioDeviceInfo): AudioOutputDevice? {
        val kind = when (info.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            -> ExternalDeviceKind.BLUETOOTH_A2DP

            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_AUX_LINE,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            -> ExternalDeviceKind.WIRED_AUX

            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
            -> ExternalDeviceKind.USB_AUDIO

            else -> return null
        }

        val product = info.productName?.toString()?.trim().orEmpty()
        val displayName = when {
            product.isNotBlank() && product != Build.MODEL -> product
            kind == ExternalDeviceKind.BLUETOOTH_A2DP -> "Bluetooth Audio"
            kind == ExternalDeviceKind.WIRED_AUX -> "3.5mm AUX Output"
            kind == ExternalDeviceKind.USB_AUDIO -> "USB-C Audio Output"
            else -> "External Output"
        }

        val stableAddress = info.address?.takeIf { it.isNotBlank() }.orEmpty()
        val stableId = if (stableAddress.isNotBlank()) {
            "${kind.name}:$stableAddress"
        } else {
            "${kind.name}:${displayName.lowercase()}"
        }

        return AudioOutputDevice(
            id = stableId,
            systemDeviceId = info.id,
            name = displayName,
            address = stableAddress,
            deviceType = info.type,
            kind = kind,
            isBuiltInSpeaker = false,
            isConnected = true,
        )
    }
}
