# MathPilot

An offline-first, ultra-lightweight Android screen math scanner, floating overlay assistant, and step-by-step arithmetic and linear equation solver engineered for entry-level devices (2 GB–4 GB RAM) running Android 10 through Android 16.

## Architecture Decision: Native Kotlin

MathPilot is built 100% in **Kotlin** (Jetpack Compose for the main UI, native Android `View` widgets for the floating overlay, Android `SQLiteOpenHelper` for history, DataStore Preferences for settings, and bundled ML Kit Text Recognition for offline OCR).

- **Why Kotlin over Rust/JNI**: Real-world profiling places >99% of latency and memory pressure in `MediaProjection` image acquisition and ML Kit OCR inference (~40–120 ms), whereas parsing and solving arithmetic or linear equations takes <0.5 ms in ART Kotlin. Avoiding JNI eliminates multi-ABI `.so` binary bloat, `dlopen` cold-start overhead, duplicated allocations across the JNI boundary, and 16 KB ELF page-size alignment complexity on Android 15+.
- **2 GB RAM Optimizations**:
  - Zero unused networking, DI, or ORM dependencies (no Room/KSP, Retrofit, OkHttp, Hilt, or Firebase).
  - Pure Android `View` floating overlay instead of hosting a second `ComposeView` + `Recomposer` inside `WindowManager` (~15–25 MB RAM saved while backgrounded).
  - Pre-OCR 64-point luma frame deduplication skips ML Kit entirely when the screen hasn't changed.
  - Bounded `ImageReader` (`maxImages = 2`), max 1280px capture scaling, immediate `Image.close()` and `Bitmap.recycle()`, and `TextRecognizer.close()` when paused or stopped.

## Features

- **Offline Math & Linear Equation Engine**:
  - Arithmetic & PEMDAS/BODMAS order of operations (`(5 + 3) × 4`, chained expressions, decimals, negative numbers).
  - Exact fractions (`3/4 + 1/2` → `5/4 (1.25)`), percentages (`25% of 200`, `150 + 20%`), exponents (`2^10`), and Unicode superscripts (`5³`).
  - Word-based arithmetic (`Sum of 12 and 14`, `Difference between 20 and 8`, `Product of 5 and 6`, `Divide 48 by 6`, `Subtract 14 from 20`).
  - Single-variable linear equations (`2x + 3 = 7`, `3(x - 2) = 9`, `2x + 5 = x + 9`) with step-by-step derivations.
- **User-Consented Screen Scanner (`MediaProjection`)**:
  - Bundled offline ML Kit OCR (`com.google.mlkit:text-recognition:16.0.1`) — zero internet permission declared.
  - Configurable scan interval (default `5s`), explicit foreground service notification, and full `MediaProjection.Callback` lifecycle support for Android 14–16.
- **Compact Draggable Floating Overlay**:
  - Horizontal dark translucent control bar with status indicator, Scan Now, Pause/Resume, Open App, and Close controls, plus an attached compact answer pill with Copy.

## Compatibility & Known Limitations

- **Supported Android Versions**: Android 10 (API 29) through Android 16 (API 36).
- **CPU Architectures**: Universal ART bytecode + bundled ML Kit native libraries (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`).
- **Genuine Hardware/OS Limitations**:
  - Apps marked `FLAG_SECURE` (banking apps, DRM video, incognito windows) appear black to `MediaProjection` by Android OS security design.
  - Some Android Go editions restrict `SYSTEM_ALERT_WINDOW` floating overlays; MathPilot falls back cleanly to in-app scanning and manual entry.
  - Android 14+ allows users to select single-app capture; if the user picks only MathPilot's own window, external app text will not be visible until entire-screen capture is chosen.

## Building & GitHub Actions

Run unit and Robolectric tests plus debug APK build locally:

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

The generated APK is output to:

```text
app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions workflow `.github/workflows/android-apk.yml` automatically sets up Java 17 and the Android SDK, runs all unit/Robolectric tests, builds `app-debug.apk`, and uploads it as a downloadable workflow artifact.
