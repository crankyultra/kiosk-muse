# Kiosk Muse

[日本語](README.md)

Kiosk Muse turns a spare Android phone into a Muse standby terminal you can leave in a room and talk to by voice.

It is based on [echo-muse by nuitsjp](https://github.com/nuitsjp/echo-muse) and [Kurenai-Taka's fork](https://github.com/Kurenai-Taka/echo-muse), which added a portrait layout and more, adjusted here for a phone that stays plugged in and in place. Thanks to the original authors. Licensed under the original MIT license.

## Screenshots

| Portrait standby | Landscape standby | Settings |
| --- | --- | --- |
| <img src="images/kiosk-portrait-standby.png" alt="Portrait standby screen" width="260"> | <img src="images/kiosk-landscape-standby.png" alt="Landscape standby screen" width="420"> | <img src="images/kiosk-settings.png" alt="Settings screen" width="260"> |

## Features

- Portrait and landscape standby screens with clock, weather, weekly forecast, schedule, and "on this day" anniversaries
- Voice calls via "Hey Muse" or a tap, with slider controls for subtitle size and silence timeout
- Schedule from an ICS URL, the device calendar, or both
- Wallpaper slideshow (inside the top card in portrait, full screen in landscape)
- Hideable button cluster in landscape for a clean standby screen
- Two-step front-camera capture ("look" / "take a photo"), with Muse's reply read aloud
- Security / watch mode: motion triggers a burst of photos sent to the main chat, with an alarm on/off switch
- Remote capture and remote control of camera, security mode, microphone, and night mode
- Japanese / English UI switching

Security / watch mode sends detected images to your main chat. Check what the camera sees and where images go before enabling it.

## Tested device

- Rakuten Hand 5G (P780) / Android 11 / 720×1520

On devices with a different resolution or aspect ratio, the layout may shift slightly. Free-form widget placement may come later.

## Build and setup

No prebuilt APK is distributed, but you do not have to build it on a local computer. There are three ways:

### Option 1: Build with GitHub Actions (no JDK or Android SDK install needed)

1. Fork this repository to your own GitHub account
2. Open the **Actions** tab in your fork, select **Build debug APK**, and click **Run workflow**
3. Open the completed run and download `kiosk-muse-debug-apk` from **Artifacts** to get the APK
4. Install the APK on the device (for example, `adb install -r app-debug.apk`)

An APK built by GitHub Actions may have a different signing key from one built locally. In that case it cannot update over the old version, and you may need to uninstall the old version first.

### Option 2: Build on your own computer

Prerequisites:

- JDK 17
- Android SDK (Platform 35, Build-Tools, and `adb` from platform-tools). Installing Android Studio sets these up together
- A device running Android 11 (API 30) or later, with USB debugging enabled
- Internet access for the first build, to download Gradle and dependencies

Open this folder in Android Studio, or build from the command line. If the SDK location is not found, open the project in Android Studio once, or put `sdk.dir=<path to Android SDK>` in `local.properties` (do not commit that file).

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Option 3: Ask your Muse to build it

You can also give your Muse this repository's URL and ask it to build the APK and hand it to you. The author actually did this: Muse cloned the repository in its VM, set up JDK 17 and the Android SDK, and built the APK with `assembleDebug`.

Depending on the Muse environment, setting up the toolchain or working around network restrictions may be necessary. An APK built by Muse may also have a different signing key from one built another way, in which case it cannot update over the old version. Do not give your SDK token to Muse; enter it directly on the device screen.

### Setup

1. Issue your own SDK token under Settings > SDK tokens at gadgets.muse.ai
2. Enter the token on the device screen (never embed it in code or an APK)
3. Allow community devices in the Muse iPhone app, then pair and set up Wi-Fi
4. Keep the app in the foreground (wake-word detection stops in the background)

If you keep an old device plugged in around the clock, check regularly for battery swelling or heat, and treat it as a dedicated device without personal accounts or payment information.

## Known issues and common pitfalls

- `testDebugUnitTest` currently fails to compile because the old test code has not caught up with the current SDK types. Use `assembleDebug` above to build the APK.
- An update install may show "App not installed" even though the new version was actually installed. Open the app first and check the version shown at the bottom of the settings screen. If it is still the old version, quit the app with "Quit app" at the bottom of the settings screen, then install again.
- The app may crash once or twice on the first launch after installation or an update. Launching it again usually stabilizes it. If it keeps crashing, restart the device and try again.
- You cannot update over an APK signed with a different key. Uninstall the old version first, then install again. Settings and the SDK token will be erased and must be entered again.

## Always full screen (app pinning)

"Always full screen" is on by default. In landscape, the app may automatically enter Android app pinning when it starts. It does not pin in portrait.

To turn it off, disable "Always full screen" in the in-app settings. To stop the app itself, for example before an update, use "Quit app" at the bottom of the settings screen.

If you cannot open the settings or otherwise get stuck in pinning, you can also usually leave it as follows, depending on the device:

- Gesture navigation: swipe up from the bottom and hold
- Button navigation: hold Back and Recents (□) together
- If that fails, look for the app/screen pinning entry near Security in Settings
