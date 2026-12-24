# Archivist

An Android app that shrinks your videos overnight while the phone charges. Nothing is replaced until you say yes.

The product description is the Archivist Spec Sheet. This is the first version of its stage 1.

## Where things are

| File (in `app/src/main/kotlin/app/archivist/`) | What it does |
|---|---|
| `Rules.kt` | Which videos are worth compressing, and by how much |
| `Media.kt` | Finds videos in the chosen folders |
| `Scheduler.kt`, `NightWorker.kt` | Evening notification and overnight work |
| `Encoder.kt` | Compresses one video and checks the result |
| `Replacer.kt` | Swaps, repairs and restores. The part that must never fail |
| `Notifications.kt`, `MainActivity.kt` | Everything you see |

Only Google's libraries are used (plus JUnit for tests).

## Build and test

Needs JDK 21 and the Android SDK; put the SDK path in `local.properties` as `sdk.dir`.

    ./gradlew assembleDebug                 # the app: app/build/outputs/apk/debug/
    ./gradlew testDebugUnitTest             # rules, on the computer
    ./gradlew connectedDebugAndroidTest     # compress, replace, restore on a phone or virtual phone

The virtual phone must be started with `-feature -HardwareDecoder`, or video decoding fails.

**The phone tests wipe the app's own list and uninstall the app afterwards. Run them on a virtual phone, not one you use.**

## Not done yet

- A long video that is interrupted starts again from the beginning.
- The quality scale, effort slider and software encoding.
- Learning the plug-in time, size prediction, benchmark, library, queue.
- A final design.
