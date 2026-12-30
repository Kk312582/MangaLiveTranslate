# MangaLiveTranslate

Offline Japanese → English live manga screen translator for Android (`minSdk 26`, `targetSdk 35`, Kotlin).

## Features
- **Android 14/15 Compliant Screen Capture:** Uses `MediaProjection` + `ImageReader` inside a `mediaProjection` foreground service (`startForeground()` before `getMediaProjection()`, and `registerCallback()` before `createVirtualDisplay()`).
- **100% Offline OCR & Translation:**
  - Bundled **ML Kit Japanese OCR (`16.0.1`)** — works offline with zero runtime download.
  - **ML Kit On-Device Translation (`17.0.3`, `ja -> en`)** — one-time ~30 MB download (same offline model as Google Translate offline mode), then 100% offline with a **300-entry LRU cache**.
  - Clean `TranslationEngine` interface so you can swap `MlKitTranslationEngine` for a Play-Services-free backend (such as ONNX Runtime / Opus-MT) without changing the service or UI.
- **Smooth Auto-Translate While Scrolling:**
  - Masked **36×64 grayscale grid** frame differ (ignores drawn bubbles and the floating pill to prevent feedback loops).
  - Hides stale bubbles the moment scrolling starts, waits for your configured pause (**250–1000 ms**), captures a clean raw frame, and draws updated English bubbles.
- **Manga Formatting & Controls:**
  - Filters to Japanese blocks, sorts vertical columns **right-to-left**, and merges tight adjacent lines inside the same speech bubble.
  - Auto-sizing `StaticLayout` text overlays in **White Manga** and **Dark Translucent** styles.
  - Draggable floating control pill: **Auto ON/OFF**, **Manual Scan**, **Hide/Show**, and **Stop**.

## Build via GitHub Actions (No Local Android Studio Required)
Push this repository to GitHub (`main` or `master`) or manually trigger **Build Debug APK** from the **Actions** tab.
The workflow (`.github/workflows/build-apk.yml`) sets up JDK 17, accepts Android SDK licenses, installs API 35 SDK components, runs unit tests, builds `app/build/outputs/apk/debug/app-debug.apk`, and uploads it as the **MangaLiveTranslate-debug-apk** artifact.

## First-Time Offline Model Setup (and Vivo V29 / Play Services Note)
1. Install `app-debug.apk`.
2. Grant **Display over other apps** (and **Notifications** on Android 13+).
3. Tap **Download** next to **Offline ja→en Pack (~30 MB)**.
   - After this one-time download, translation runs completely offline.
   - If Google Play Services is disabled on your device (e.g., Vivo V29), temporarily enable it once to download the ~30 MB pack, **or** replace `MlKitTranslationEngine` behind `TranslationEngine` with an ONNX/Opus-MT implementation.
4. On FuntouchOS / Vivo devices, allow **Autostart** / set battery optimization to **Unrestricted** if the OS kills the overlay service while switching apps.

## Project Architecture
```
app/src/main/java/com/mangalivetranslate/
├── core/
│   ├── AppPreferences.kt         # SharedPreferences for delay, style, sensitivity
│   ├── BubbleStyle.kt            # BubbleStyle & ScrollSensitivity enums
│   ├── FrameDiffDetector.kt      # Masked 36x64 grayscale frame differ
│   ├── JapaneseOcrEngine.kt      # Bundled ML Kit Japanese OCR (16.0.1)
│   ├── MangaTextProcessor.kt     # Unicode filter, RTL column sort, bubble merging
│   ├── MlKitTranslationEngine.kt # ML Kit ja->en (17.0.3) + 300-entry LruCache
│   └── TranslationEngine.kt      # Swappable offline translator interface
├── overlay/
│   ├── BubbleOverlayView.kt      # StaticLayout auto-sizing English bubble renderer
│   └── FloatingPillView.kt       # Draggable control pill
├── service/
│   └── ScreenTranslateService.kt # MediaProjection foreground service & state machine
└── ui/
    └── MainActivity.kt           # Setup dashboard & live settings
```
