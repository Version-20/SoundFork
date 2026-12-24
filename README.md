# SoundFork

SoundFork routes audio from selected apps to an external audio device while other audio continues to use the phone speaker. It uses Shizuku for the elevated audio-routing access required by Android; root is an optional alternative on supported devices.

## Requirements

- Android 12 or later for per-app audio routing.
- Shizuku installed and running, or a rooted device with root access enabled in SoundFork.
- A connected Bluetooth audio device, wired headset, AUX output, or USB-C audio device.

The app's minimum install version is Android 7 (API 24), but the full per-app routing feature requires Android 12 (API 31) or later.

## Set up

1. Install and start Shizuku. Follow its in-app instructions to start the service, for example with Wireless debugging.
2. Open SoundFork and grant it access through the Shizuku status prompt.
3. Connect the audio device you want to use.
4. Open **Apps** and select the apps whose audio should use that device.
5. Return to the main screen and start SoundFork.

Selected apps can be configured per external device. SoundFork also includes independent volume controls, a Quick Settings tile, a persistent routing notification, and optional Bluetooth auto-start.

## Shizuku

SoundFork uses Shizuku to access privileged audio-routing APIs. The Shizuku app repository is [rushiranpise/Shizuku-Next](https://github.com/rushiranpise/Shizuku-Next).

## Device compatibility

Audio routing depends on Android system APIs and each device manufacturer's audio implementation, so behavior can vary by Android version and device.

- **Verified working:** Tecno Spark 10 Pro running Android 12.
- **Not currently confirmed:** Android 17. It may not work on a Poco X7 Pro running HyperOS 4.

These are device-specific observations, not a guarantee of compatibility across all devices on the same Android version. If routing fails, check **Mixer → Engine Log** for diagnostics.
