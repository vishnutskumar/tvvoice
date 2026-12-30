# `android/` — Android TV Kotlin Client

## Scope & Architecture

- **100% Kotlin (`package local.tvvoice`)** targeting Android TV API 30+ (compiled against Android 35 SDK for API 33+ `GLOBAL_ACTION_DPAD_*` constants).
- **Pure-Kotlin DSP & Policy Core** (zero Android framework imports so `e2e-kotlin/` tests the exact production files directly):
  - `FloatDecimator.kt` — 15-tap linear-phase FIR 48 kHz float -> 16 kHz mono decimator.
  - `AudioFrontend.kt` — 90 Hz Butterworth HPF + adaptive -20 dBFS speech conditioning + linear fixed-gain mode.
  - `AudioTimeline.kt` — absolute sample-indexed circular buffer (zero cumulative timestamp drift).
  - `ContinuousHandoffBuffer.kt` — single-owner zero-gap wake-to-command audio handoff with 350 ms pre-roll and explicit overflow discontinuity.
  - `WakeDecisionPolicy.kt` — SSoT wake confirmation & acoustic-gap split-phrase policy.
  - `SmartEndpointDetector.kt` — thoughtful-speaker endpointing with epoch-based stale preview cancellation and pause throttling.
- **Hardware & OS Integration** (100% standard Android SDK/HAL APIs):
  - `WakeService.kt`, `Voice.kt`, `VoiceOverlayViews.kt`, `MicCoordinator.kt`, `CaptureProfileSelector.kt`, `PlaybackFocusController.kt`.
  - `WakeDetector.kt`, `WakeDetectorFactory.kt`, `MicroWakeNative.kt`, `MicroWakeWordDetector.kt`, `VoskWakeDetector.kt`, `SpeechActivityDetector.kt`, `MicroVad.kt`.
  - `Assistant.kt`, `Sessions.kt`, `Recognizer.kt`, `Shortcut.kt`, `ScreenController.kt`, `AccessibilityDpadExecutor.kt`, `AppCapabilityRegistry.kt`, `VoiceClient.kt`.

## Performance & Binary-Contract Invariants

- **DSP Hot Loops**: Use primitive arrays ONLY (`FloatArray`, `DoubleArray`, `ByteArray`, `IntArray`), hoist fields into local variables, and never allocate objects/lambdas/boxed collections inside per-frame audio callbacks.
- **Kotlin Compiler Flags**: `build.sh` compiles with `-jvm-target 1.8 -no-reflect -Xno-param-assertions -Xno-call-assertions -Xno-receiver-assertions` and `d8 --release` (or optional R8 full mode via `proguard-rules.pro`). Keep `FloatDecimator` and `AudioFrontend` at **0** `Intrinsics` references in bytecode.
- **JNI Compatibility**: Keep `MicroWakeNative` methods `@JvmStatic external` with exact signatures matching `mww_android/mww_jni.cpp`.
- **Multi-ABI**: `build.sh` dynamically packages all ABIs present under `lib/` (`armeabi-v7a`, `arm64-v8a`, `x86_64`).
- **Config Hygiene**: `VoiceClient.kt` reads relay URL from `res/raw/endpoint.txt` and bearer token from `res/raw/token.txt`. Never hardcode IPs or secrets in `.kt` files.

## Build & Lint

```bash
ktlint "android/*.kt"
ANDROID_BUILD_TOOLS=/path/to/build-tools ANDROID_SDK_JAR=/path/to/android-35/android.jar ./build.sh
```
