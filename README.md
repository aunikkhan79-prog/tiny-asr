# BanglaScribe

100% offline, real-time Live Bangla Transcriber Android app (Kotlin + Jetpack Compose, Dark Mode) powered by Telegram's **TinyASR** (`bn` quantized INT4 checkpoint, CPU-only) with built-in in-app model downloading and SHA-256 verification.

## Features
- **Zero-Cloud Offline Transcription**: Embedded Rust/JNI TinyASR v10 runtime (`libtinyasr_jni.so`) compiled for `arm64-v8a` (NEON), `armeabi-v7a` (NEON), and `x86_64`, plus bundled `silero_vad.onnx` (2.2 MB).
- **In-App Model Manager**: Streams `bn.tzf.gz` directly from Hugging Face (`TelegramMessenger/TinyASR`) using OkHttp with Range pause/resume, 150 MB free-disk check, metered-data warning, optional notification progress, SHA-256 integrity verification, atomic directory swap, update check, and deletion.
- **Live Audio + Offline `.wav` Support**: Captures 16 kHz mono PCM via `AudioRecord` into a zero-allocation `FloatRingBuffer`, streams 320 ms contiguous chunks into TinyASR's built-in Silero VAD, displays live `dBFS` level + waveform, and lets you import `.wav` files directly for offline testing.
- **Export & Controls**: Dark-mode Studio Acoustic Obsidian UI with Copy, Clear, Export `.txt`, and Export `.srt` via Storage Access Framework.

## Build APK via GitHub Actions
Push this repository to GitHub (to `main` or `master`) and open the **Actions** tab:
1. Wait for **Build BanglaScribe APK** to finish.
2. Download the **`BanglaScribe-debug-apk`** artifact, unzip it, and install the APK on your Android phone.
3. Creating a tag like `v1.0.0` automatically attaches the APK to a GitHub Release.

## Local Build
```bash
./gradlew :app:assembleDebug
```
Prebuilt `libtinyasr_jni.so` libraries are already included in `app/src/main/jniLibs/` for `arm64-v8a`, `armeabi-v7a`, and `x86_64`.

### Optional: Rebuild Rust/JNI Bridge
If you modify `rust-tinyasr/src/lib.rs`, run:
```bash
ANDROID_NDK_HOME=/path/to/android-ndk-r27c ./rust-tinyasr/build-android.sh
```
The vendored zero-dependency `tinyasr` Rust source lives in `rust-tinyasr/vendor-tinyasr/`.
