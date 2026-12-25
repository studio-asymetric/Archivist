# Archivist

An Android app that shrinks your videos overnight while the phone charges. Nothing is replaced until you say yes.

[![Download for Android](docs/download.svg)](https://github.com/studio-asymetric/Archivist/releases/latest/download/archivist.apk)

**Android 11 or newer.** It works on almost every phone from the last several years (64-bit ARM).

## Install

1. On your phone, open this page and tap **Download for Android**.
2. Open the downloaded file. If Android says your browser may not install apps, tap **Settings**, allow it, and go back.
3. Tap **Install**. If Google Play Protect warns about an unknown app, choose to install anyway.
4. Open Archivist, allow access to videos and add your camera folder.

**Start with copies of a few videos,** not your whole library. This is early software.

To update, download the newest file and install it over the old one. Do not uninstall first: that can delete originals Archivist is still keeping for you.

## What it does

- Checks the folders you choose and picks videos that use more data than they need.
- Sends one notification in the evening and compresses while the phone charges and is left alone.
- In the morning you compare each video and say yes or no.
- Keeps the original for one day (0 to 30, your choice) so you can restore it.
- Library with sorting and filters, a queue, compress now or tonight, size prediction, a speed test.
- Software encoding (x265) with effort and quality controls, or the phone's video chip.
- Everything stays on the phone. The app has no permission to use the internet.

It is early software, tested on a virtual phone and a Pixel 9. Other phones and Android 11 to 15 have not been tried. HDR videos need Android 13 or newer.

## Build

Needs JDK 21 and the Android SDK with NDK 29.0.14206865 and CMake 3.31.6. Put the SDK path in `local.properties` as `sdk.dir`.

    bash native/build-x265.sh               # once: downloads and builds the x265 encoder
    ./gradlew assembleDebug                 # the app: app/build/outputs/apk/debug/

## Publish

    bash publish.sh                         # tests, pushes, and puts the new app file on the Releases page

## Test

    ./gradlew testDebugUnitTest             # rules, on the computer
    ./gradlew connectedDebugAndroidTest     # the whole pipeline, on a virtual phone

The virtual phone must be started with `-feature -HardwareDecoder`, or video decoding fails.

**The phone tests wipe the app's own list and uninstall the app afterwards. Do not run them on a phone you use.**

## Where things are

| File (in `app/src/main/kotlin/app/archivist/`) | What it does |
|---|---|
| `Rules.kt`, `Spec.kt`, `Settings.kt` | Which videos are worth compressing, and how |
| `Media.kt`, `Store.kt` | Finds videos and remembers what happened to them |
| `Scheduler.kt`, `NightWorker.kt`, `Notifications.kt` | Evening notification and overnight work |
| `Encoder.kt`, `Video.kt`, `X265.kt` | Compresses one video in sections and checks the result |
| `Replacer.kt` | Swaps, repairs and restores. The part that must never fail |
| `Insight.kt` | Size prediction, speed test, learning your plug-in time |
| `MainActivity.kt`, `ReviewScreen.kt`, `QueueScreens.kt`, `SettingsScreen.kt` | Everything you see |

`app/src/main/cpp/` connects the app to x265. `website/` is the one-page site.

## Licence

GPL version 3, see `LICENSE`. The app includes the [x265](https://www.x265.org/) encoder (GPL) and Google's Android libraries. Headlines use Strichpunkt Sans (SIL Open Font License, see `licenses/`).

Each release carries the complete source of that build, including x265, in `archivist-source.zip`.
