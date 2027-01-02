# Kiosk Muse

[日本語](README.md)

Turn a spare phone or tablet into a Muse you can talk to, sitting in your room.

Built on [nuitsjp's echo-muse](https://github.com/nuitsjp/echo-muse) and [Kurenai-Taka's fork](https://github.com/Kurenai-Taka/echo-muse), grown into an always-on standby device. Thanks to the original authors. MIT license, as upstream.

| <img src="images/kiosk-tablet-standby.jpg" alt="Tablet standby, fully loaded" width="420"> | <img src="images/kiosk-tablet-layout.jpg" alt="Layout mode: drag, resize, recolour" width="420"> | <img src="images/kiosk-phone-simple.jpg" alt="Simple standby on a phone" width="420"> |
|---|---|---|
| Tablet standby, fully loaded | Layout mode (drag / size / colour) | Simple on a phone |

## Two ways to use it

1. **Install it as-is** — build this repository and put it on your device.
2. **Ask your own Muse to change it** — no programming needed: tell your Muse "fix this, change that" and shape it to your Muse and your taste.

## Features

This app itself was developed almost entirely by voice: talk to Muse, check on a real device, talk again.

- Portrait and landscape standby that fits one screen: clock, weather, weekly forecast, next 2 hours, schedule, "on this day", sticky note
- Free widget layout: double-tap for the layout panel, drag to move, size 50-200%, background colour and opacity, per-widget on/off. Portrait reorders by dragging
- Row counts for schedule / on-this-day / sticky notes. Sticky notes hold multiple items, each deletable on its own (just ask in your main chat: "write ○○ on the sticky note", "delete ○○ from the sticky notes"). Notes survive app restarts. Text colour is adjustable, with smooth looping auto-scroll when there are many
- News ticker, stock ticker, and three stock chart windows (all off by default). Symbols are comma-separated and editable; each chart picks its timeframe (1h to monthly) and line / Japanese candlesticks (red up, blue down)
- Categorised settings (Manual / Settings / Call / Standby / Stocks / Camera & Security), language switch first
- A built-in manual in settings with a linked table of contents in large text: how to talk to it, rearranging, asking for sticky notes, security settings, loop prevention and echo cancel, and more
- Voice calls via "Hey Muse" or the "Tap to talk" button (the only call-start button). Caption size, silence timeout, and mic sensitivity are adjustable
- Loop prevention (no barge-in, off by default) for tablets that pick up Muse's own voice and loop; while on, you cannot interrupt Muse mid-sentence. To interrupt, turn it off and try the echo-cancel experiment (call only) below it; with both on, loop prevention wins
- Calls are audio-only; the video path was removed, so captions always show
- The destination chat can be switched from your main chat or a side chat, without touching the device
- Screen pinning from startup in both orientations; turn off "Always fullscreen" in settings to release
- Front-camera "look / shoot" two-step photos, with Muse's reply read aloud
- Security/watch mode (motion triggers a burst sent to your main chat, alarm on/off)
- Remote capture and remote control of camera / security / mic / night mode
- Wallpaper slideshow, Japanese/English UI

Security mode sends detected images to your main chat. Check what it can see and where it sends before enabling.

## Versions

- The first release (layout37) had fewer features but was comparatively well-behaved and stable. Pick it if you prefer simple.
- The latest version is packed with features, so bugs may remain. Please let us know if you find one.

## First setup

1. On a phone or PC, open `gadgets.muse.ai/settings/sdk-tokens`, issue a token (starts with `mgst_…`) and copy it
2. Paste it on the device screen. The token is the passphrase that connects this device to your Muse. Treat it like a password: never show it or paste it into SNS or chats
3. In the Muse app, open Settings -> Devices, scroll to the very bottom, and turn on "Allow community devices"
4. Tap "+" at the top right and pair this device

If you get stuck, ask your Muse.

## Building (three ways)

Prerequisites: JDK 17 and the Android SDK (Platform 35, Build-Tools). Device: Android 11 (API 30) or later.

1. **GitHub Actions** — run the "Build debug APK" workflow; the APK appears as an artifact
2. **Local PC** — open in Android Studio, or `./gradlew assembleDebug`; APK at `app/build/outputs/apk/debug/app-debug.apk`
3. **Your Muse's VM** — ask your Muse to build it; with JDK 17 and the Android SDK set up, it can hand you the APK

### Downloading the APK from Actions (no build needed)

You can download a ready-made APK and try it right away. The steps are the same on a phone browser.

1. Log in to GitHub (downloads require a login)
2. Open the **Actions** tab at the top of this repository
3. Tap/click the newest **"Build debug APK"** run at the top of the list, the one with a green check (not "Slack Notify" — that one is just a notification and contains no APK)
4. Scroll down the page you opened to the **Artifacts** section
5. Download **`kiosk-muse-debug-apk`** from there
6. Unzip the downloaded file; the APK is inside
7. Install that APK on your Android device (allow "install from unknown sources" if asked)

Artifacts expire after a while, so if you cannot find one, open the newest green-check run. If there is still none, asking your Muse to build it is the surest way.

## Known issues

- Unit tests do not compile against the current SDK types yet (`assembleDebug` succeeds)
- The app may crash once or twice right after an update. Even if install shows "failed", check the version at the bottom of settings
- Different resolutions/aspect ratios may shift the layout a little; adjust with the double-tap layout panel

If you run an old device plugged in around the clock, watch for battery swelling and heat, and keep personal accounts and payment info off it.
