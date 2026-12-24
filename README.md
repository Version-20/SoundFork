# SoundFork

**Are you tired of having to stop your Bluetooth music just to hear audio from another app?**

You are enjoying music on your Bluetooth speaker, then you want to watch a video, check a voice message, or listen to something else on your phone. Normally, Android sends that sound to the speaker too, so you end up pausing your music or disconnecting Bluetooth.

Meet **SoundFork**, an app that lets one phone play **two different audios at the same time**. The app you select plays on your Bluetooth device, while an app you did not select plays through your phone speaker. Both keep playing, with no pausing on either side and no mixing of the two sounds.

With SoundFork, your music can carry on while you watch, listen, or browse on your phone. Just choose which apps go to your external device, start SoundFork, and leave the rest on your phone speaker. It also works with wired headsets, AUX, and USB-C audio devices.

## Play two different audios at the same time

SoundFork lets both outputs play **simultaneously, without pausing each other**:

- **Bluetooth device:** plays audio from your selected app.
- **Phone speaker:** plays different audio from an app you did not select.

For example, your music can keep playing on a Bluetooth speaker while a video plays with its own sound on your phone.

## Example

1. Connect your Bluetooth speaker.
2. Select your music app in SoundFork.
3. Start SoundFork and play your music.
4. Open a video or another app you did not select. Its sound plays from the phone speaker.

> **Note:** Audio from the phone speaker can be heard by people nearby. Behavior may vary by app and device.
 ![SoundFork app preview](SoundForkAppPreview.jpg)
## Features

- **Simultaneous playback:** hear different audio on Bluetooth and the phone speaker at once.
- **Per-app audio routing:** choose which apps use the external device.
- **Per-device app selection:** configure selected apps for each external device.
- **Independent volume controls:** adjust volumes separately.
- **Quick Settings tile:** access SoundFork from your notification shade.
- **Persistent notification:** see that routing is running.
- **Optional Bluetooth auto-start:** start automatically with Bluetooth.
- **Engine Log:** check diagnostics when routing fails.

## Requirements

| Requirement | Details |
|---|---|
| Android version | Android 12 (API 31) or later for per-app routing |
| Elevated access | Shizuku installed and running, **or** a rooted device with root access enabled in SoundFork |
| Audio device | Bluetooth, wired headset, AUX, or USB-C audio |

The app can be installed on Android 7 (API 24) or later, but full per-app routing requires Android 12 or later.

## Why Shizuku?

Android restricts control over where each app's audio goes. SoundFork uses [Shizuku](https://github.com/rushiranpise/Shizuku-Next) to access these privileged audio-routing APIs without requiring root. Root is an optional alternative on supported devices.

## Setup

### 1. Start Shizuku

Install Shizuku and follow its in-app instructions to start the service, for example with Wireless debugging. Without root, you will usually need to start it again after restarting your phone.

*Rooted users can instead enable root access in SoundFork.*

### 2. Grant access

Open SoundFork and tap through the Shizuku status prompt to grant access.

### 3. Connect your audio device

Connect your Bluetooth device, wired headset, AUX output, or USB-C audio device.

### 4. Select your apps

Open **Apps** and choose the apps whose audio should play on the external device.

### 5. Start routing

Return to the main screen and start SoundFork.

## Troubleshooting

| Problem | What to try |
|---|---|
| SoundFork cannot get access | Check that Shizuku is running and that SoundFork has permission. |
| Audio plays from the wrong output | Check your selected apps for the connected device, then stop and start SoundFork. |
| Routing does not start | Confirm your phone runs Android 12 or later and the audio device is connected. |
| The problem continues | Open **Mixer → Engine Log** for diagnostics. |

## Device compatibility

Audio routing depends on Android system APIs and each manufacturer's audio implementation, so behavior can vary by device and Android version.

| Device | Android / OS | Status |
|---|---|---|
| Tecno Spark 10 Pro | Android 12 | Verified working |
| Poco X7 Pro | HyperOS 4 | May not work |
| Other Android 17 devices | Android 17 | Not currently confirmed |

These are device-specific observations and do not guarantee compatibility across all devices on the same Android version.
