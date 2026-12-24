# Separate Sound — Dual Audio Router for Android 12+

Route audio from selected apps (Spotify, YouTube Music, etc.) to a **Bluetooth A2DP speaker/headset**, **3.5mm AUX**, or **USB-C audio device** while keeping all other media (TikTok, Reels, Shorts), calls, alarms, and notifications on the **phone's built-in speaker** simultaneously.

Inspired by Samsung's *Separate App Sound* and [Ziadzero0/SeparateAppSound](https://github.com/Ziadzero0/SeparateAppSound). No root required — powered by **Shizuku** (with optional Root `su` fallback).

---

## Requirements

- **Android 12 or newer (API 31+)** for full per-UID `AudioPolicy.setUidDeviceAffinity` routing.
- **Shizuku** installed and running (`moe.shizuku.privileged.api`) — or a rooted device with `su` enabled in Settings.
- An external audio output connected: Bluetooth A2DP, 3.5mm AUX / wired headset, or USB-C audio device.

---

## Setup Guide (No Root)

1. **Install Shizuku** from Google Play or [GitHub Releases](https://github.com/RikkaApps/Shizuku/releases).
2. **Start Shizuku** using **Wireless Debugging** (Android 11+):
   - Open *Settings → Developer Options → Wireless Debugging*.
   - In Shizuku, tap **Pairing**, enter the pairing code, then tap **Start**.
   - *(Alternatively, start via ADB from a computer.)*
3. **Open Separate Sound** and tap **Grant** on the Shizuku status card.
4. **Connect your external audio device** (Bluetooth speaker, headset, AUX, or USB-C DAC).
5. Go to the **Apps** tab and select the apps you want isolated to the external device (e.g. Spotify or YouTube Music).
   - App selections are automatically remembered **per external device**.
   - Adding or removing apps while routing is active updates UID affinities live without interrupting playback.
6. Return to **Router** and tap **Start Separate Sound**.

---

## Key Features

- **Real-time Audio Routing Engine (`HiddenAudioPolicyBridge`)**
  - Acquires a privileged `IAudioService` binder via `ShizukuBinderWrapper`.
  - Applies `AudioPolicy.setUidDeviceAffinity` (with `IAudioService.setUidDeviceAffinity` binder fallback) for selected personal & work-profile UIDs.
  - Pins default media (and optionally notifications, ringtones & alarms) toward the built-in phone speaker to avoid ducking Bluetooth streams.
- **Two Volume Modes**
  - **Standard** — hardware volume buttons control the active stream normally.
  - **Phone First** — prioritizes the phone speaker stream for side volume button adjustments.
- **Independent Mixer & Quick Switcher**
  - Separate sliders with `±10%` step buttons for the external stream and phone speaker stream.
  - Access the **Quick Switcher** from the top bar, Home hero card, or persistent notification.
- **Quick Settings Tile**
  - Pull down your notification shade and add the **Separate Sound** tile for one-tap toggling.
- **Persistent Notification Styles**
  - Choose between **Auto**, **Standard**, **Live Media**, and **Dynamic Focus** (HyperOS / Dynamic Island style extras).
- **Bluetooth Auto-Start & Graceful Disconnect**
  - Optionally auto-start routing when a chosen paired Bluetooth device connects.
  - Choose whether disconnecting stops routing immediately or pauses on the phone speaker until reconnected.
- **Beta: Phone Microphone Preference**
  - Requests the built-in phone mic for capture while preserving Bluetooth A2DP output.
- **GitHub Releases Update Checker**
  - Check **Stable** or **Beta** channels directly from *Settings → Updates*.

---

## Architecture

```text
app/src/main/java/com/example/
├── SeparateSoundApp.kt              # Lightweight DI & notification channels
├── MainActivity.kt                  # Single-activity adaptive Compose shell
├── data/
│   ├── AudioModels.kt               # Domain models, enums & runtime state
│   ├── PreferencesRepository.kt     # Jetpack DataStore persistence & per-device lists
│   ├── AudioDeviceMonitor.kt        # AudioDeviceCallback + BluetoothManager observer
│   ├── VolumeController.kt          # Independent stream volume adjustments
│   ├── AppRepository.kt             # Installed apps (personal + work profile UIDs)
│   └── UpdateChecker.kt             # OkHttp GitHub Releases API client
├── routing/
│   ├── ShizukuBridge.kt             # Shizuku binder IPC, permissions & optional su fallback
│   ├── HiddenAudioPolicyBridge.kt   # AudioPolicy / IAudioService setUidDeviceAffinity reflection
│   └── AudioRoutingManager.kt       # Central coordinator & live StateFlow
├── service/
│   ├── AudioRoutingService.kt       # Battery-friendly Foreground Service (mediaPlayback)
│   ├── RoutingNotificationBuilder.kt# Standard / Live Media / Dynamic Focus / Auto
│   ├── RoutingTileService.kt        # Quick Settings TileService
│   └── BluetoothAutoStartReceiver.kt# Optional BT ACL auto-start receiver
└── ui/
    ├── MainViewModel.kt             # Unidirectional StateFlow VM
    ├── components/                  # Signal pathway Canvas, faders, Quick Switcher sheet
    ├── screens/                     # Home, Apps, Mixer, Settings
    └── theme/                       # Precision Audio Studio dark/light M3 theme
```

---

## Important Testing Notes

Because `AudioPolicy.setUidDeviceAffinity` depends on OEM audio HALs and Android 12–16 system signatures, test on physical hardware with:
- **Spotify / YouTube Music** (routed to Bluetooth) + **TikTok / Reels** (phone speaker)
- **YouTube** + **Instagram** simultaneous playback
- **Incoming calls & notifications** while external music is playing
- **Bluetooth disconnect / reconnect** under both *Stop routing* and *Pause on phone* modes

If an OEM ROM restricts `AudioPolicy` registration, open **Mixer → Engine Log** to inspect exact diagnostic messages.

---

## Permissions Explained

- `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MEDIA_PLAYBACK` — Keeps active audio routing alive only while enabled.
- `POST_NOTIFICATIONS` — Displays the persistent quick-control notification.
- `BLUETOOTH_CONNECT` — Detects paired Bluetooth devices for optional auto-start and device labels.
- `MODIFY_AUDIO_SETTINGS` — Adjusts independent audio stream volumes.
- `INTERNET` / `ACCESS_NETWORK_STATE` — Powers the GitHub Releases update checker.
- `<queries>` intent filters — Lists launchable and media apps without requiring broad `QUERY_ALL_PACKAGES`.
