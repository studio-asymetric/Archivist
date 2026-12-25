<img src="docs/icon.png" width="96" alt="Archivist moth">

# Archivist

**Your videos, much smaller. Overnight, on your phone.** Nothing is replaced until you say yes.

[![Download for Android](docs/download.svg)](https://github.com/studio-asymetric/Archivist/releases/latest/download/archivist.apk)

**[All releases](https://github.com/studio-asymetric/Archivist/releases)** · Android 11 or newer (64-bit, which is almost every phone from the last several years)

## Install

1. On your phone, open this page and tap **Download for Android**. On the releases page, the file you want is **archivist.apk**.
2. Open the downloaded file. If Android says your browser may not install apps, tap **Settings**, allow it, and go back.
3. Tap **Install**. Android will ask to scan the app: tap **Scan**, then **Install**. (It asks because the app is not from Google Play.)
4. Open Archivist, allow access to videos and add your camera folder.

**Start with copies of a few videos,** not your whole library. This is early software.

To update, install the newer file over the old one. Do not uninstall first.

## What it looks like

| Home | Your videos | Check the result | Settings |
|---|---|---|---|
| ![Home](docs/screens/home.png) | ![Videos](docs/screens/videos.png) | ![Review](docs/screens/review.png) | ![Settings](docs/screens/settings.png) |

<sub>Sample videos: [YouTube UGC Dataset](https://media.withgoogle.com/ugc-dataset/), CC BY.</sub>

## How it works

```mermaid
flowchart LR
    A[You shoot video] --> B[Evening:<br>one notification]
    B --> C[Night: compresses<br>while charging]
    C --> D[Morning:<br>you compare]
    D -->|Smaller one| E[Replaced,<br>space saved]
    D -->|Original| F[Nothing changes]
```

What happens to the original when you say yes:

```mermaid
flowchart LR
    A[Original] -->|copy and verify| B[Download /<br>Archivist Originals]
    A -->|overwrite and verify| C[Smaller video<br>same name, date, place]
    B -->|you undo| A
    B -->|after the days you chose| D[Deleted,<br>space freed]
```

## Features

- **Automatic.** Watches the folders you choose and picks videos that use more data than they need.
- **Only while charging and left alone**, so your day is not affected. Or tap **Compress now**.
- **You decide.** Play both versions on top of each other, zoom in, then keep either one.
- **Undo.** The original is kept for the days you choose (7 to start with). It stays on the phone even if you uninstall.
- **Looks the same to other apps.** Name, folder, date, location and HDR are kept.
- **Choose the effort.** Software encoding (x265) from Fast to Slower, or the phone's video chip.
- **Private.** Videos never leave the phone. The app goes online only to check for a new version and to send reports.
- **Pause means pause.** The notification stops all compressing and keeps finished parts; resume, or leave it to the night.
- **No pile of old videos.** Automatic compression starts with videos from the day you install. On quiet nights it works back through older ones, newest first; you can switch that off.
- **Set up for the night.** Shows what your phone still has to allow so work is not stopped, and takes you there.
- **Reports.** **Send report** in Settings shows you what goes before you press Send. After a crash, a report is sent by itself; you can switch that off during setup. Neither has videos, file names or places.

## For developers

Tested on a virtual phone and a Pixel 9. Other phones and Android 11 to 15 have not been tried. HDR videos need Android 13 or newer.

### Build

Needs JDK 21 and the Android SDK with NDK 29.0.14206865 and CMake 3.31.6. Put the SDK path in `local.properties` as `sdk.dir`.

    bash native/build-x265.sh               # once: downloads and builds the x265 encoder
    ./gradlew assembleDebug                 # the app: app/build/outputs/apk/debug/

### Publish

    bash publish.sh                         # tests, pushes, and puts the new app file on the Releases page

### Test

    ./gradlew testDebugUnitTest             # rules, on the computer
    ./gradlew connectedDebugAndroidTest     # the whole pipeline, on a virtual phone

The virtual phone must be started with `-feature -HardwareDecoder`, or video decoding fails.

**The phone tests wipe the app's own list and uninstall the app afterwards. Do not run them on a phone you use.**

### Where things are

| File (in `app/src/main/kotlin/app/archivist/`) | What it does |
|---|---|
| `Rules.kt`, `Spec.kt`, `Settings.kt` | Which videos are worth compressing, and how |
| `Media.kt`, `Store.kt` | Finds videos and remembers what happened to them |
| `Scheduler.kt`, `NightWorker.kt`, `Notifications.kt` | Evening notification and overnight work |
| `Encoder.kt`, `Video.kt`, `X265.kt` | Compresses one video in sections and checks the result |
| `Updates.kt`, `Report.kt`, `SendReport.kt` | New-version check and problem reports |
| `NightReady.kt` | What the phone must allow for night work |
| `Replacer.kt` | Swaps, repairs and restores. The part that must never fail |
| `Insight.kt` | Size prediction, speed test, learning your plug-in time |
| `MainActivity.kt`, `ReviewScreen.kt`, `QueueScreens.kt`, `SettingsScreen.kt` | Everything you see |

`app/src/main/cpp/` connects the app to x265. `website/` is the one-page site.

## Licence

GPL version 3, see `LICENSE`. The app includes the [x265](https://www.x265.org/) encoder (GPL) and Google's Android libraries. Headlines use Strichpunkt Sans (SIL Open Font License, see `licenses/`).

Each release carries the complete source of that build, including x265, in `archivist-source.zip`.
