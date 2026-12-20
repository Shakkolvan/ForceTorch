# ForceTorch

A flashlight app for Android phones whose camera hardware is half-broken, for when the built-in flashlight just says **"camera app is in use"**.

## The story

I've dropped my Moto G Stylus 5G a few times, and one of those drops broke a contact on the camera board. After that, the flashlight and camera 1 quit working. The phone still half-sees the camera board. Third-party camera apps can still force the cameras open and use them, and even use the flash. But the stock camera app would barely open, would only let me use the front camera, and crashed whenever I tried to switch. The built-in flashlight wouldn't turn on at all and just told me the camera app was in use.

I tried to fix it the proper way. I took the phone apart and resoldered the connection, many times. It's a very weak, very thin connection, and every repair would fail sooner or later. Then it was back to opening the phone and doing it all again. I got tired of it.

So I looked at it from the other side. If third-party camera apps can still turn the flash on, an app can do the same thing without the stock flashlight. This is that app. It also brings back the part I missed most: Motorola's chop-twice gesture to turn on the flashlight. Motorola's version is tied to camera 1's flash, so it no longer works on my phone.

## What it does

- **Forces the flash on** even when the system flashlight refuses. It tries three methods in order:
  1. **System torch**: the normal flashlight call, used when it still works.
  2. **Camera method**: opens the camera the way a camera app does, runs an invisible preview, and asks for torch mode. It asks even if the camera claims to have no flash, because a damaged board can report the wrong thing.
  3. **Legacy method**: Android's older camera API, which many third-party camera apps still use.
- **Camera picker**: choose which camera's flash to use. On my phone, camera 1 reports "no flash" but cameras 2 and 3 can drive the LED.
- **Chop gesture**: chop the phone twice to toggle the light, even with the screen off. Sensitivity is adjustable.
- **One-tap toggle**: a second home-screen icon ("Torch Toggle") and a Quick Settings tile.
- **Fix-it tools**: a button that briefly opens every camera to kick out anything stuck holding one, and a shortcut to force-stop the stock camera app.
- **Diagnostics**: lists every camera, whether it reports a flash, whether the system torch is blocked, and what the older camera API sees.

## Install

Download `ForceTorch.apk` from the [latest release](../../releases/latest) and open it on your phone. You'll need to allow installing from unknown sources. Grant the camera permission when asked, and notifications if you want the "turn off" button.

## Usage

1. Open **Force Torch** and tap **TURN ON**.
2. If the status says "On" but the LED stays dark, change the **Method** and then the **Camera** until it lights. Pressing **Deep scan** shows what each camera reports.
3. For the gesture, turn on **Chop twice to toggle the flashlight** and tap **Let it run in the background**. If your phone has its own chop or shake flashlight gesture, turn that off so the two don't clash.

Notes:
- The chop gesture keeps the motion sensor running with the screen off, so it costs some battery.
- After a restart, Android won't let an app start using the camera on its own. Tap the "Tap to turn the chop gesture back on" notification, or open the app, once.
- A low-priority notification stays up while the gesture is on, because Android requires one. You can collapse or hide it in notification settings.

## Building

No Gradle needed, just the Android SDK (build-tools 35, platform 35) and JDK 17:

```bash
./build.sh
```

The script compiles, packages and signs `ForceTorch.apk`. The first time, it creates a local `signing.keystore`; that file is not part of the repo. An APK signed with a different key can't be installed over one from the releases page, so uninstall the old one first.

Requires Android 8.0 or newer.
