# `android/` — Android TV Kotlin & Compose Client

## What & Why

- **100% Kotlin (`package local.tvvoice`)** targeting Android TV & Fire OS API 30+ (`minSdk = 30`, `targetSdk = 30`, `compileSdk = 37` for `com.composables:ui:0.2.0` + `com.composables:icons-lucide:1.0.0`, built via Gradle 9.6.0 / AGP 9.5.3).
- **Pure-Kotlin DSP & Policy Core** (zero Android framework imports so `e2e-kotlin/` executes the exact production files directly on JVM):
  - `FloatDecimator.kt`, `AudioFrontend.kt`, `AudioTimeline.kt`, `ContinuousHandoffBuffer.kt`, `WakeDecisionPolicy.kt`, `SmartEndpointDetector.kt`.
- **10-Foot Composables UI**: `SettingsActivity.kt`, `SettingsUi.kt`, `HostSetupActivity.kt` built on `ComposablesTheme` dark mode (`ButtonStyle.Outlined`/`Secondary` for dark resting/focused cards—avoid `ButtonStyle.Ghost` in `0.2.0` which paints a gray background).
- **Unified Autonomous Loop & Pipelines**: `VoicePipelineContracts.kt`, `VoiceClient.kt`, `VoiceSettings.kt` share the bounded Observe → Act → Verify loop (`1` / `4` / `6` steps) across both **Local LAN Host** (`/voice` + `/voice/step`) and **Standalone On-TV** modes.
- **Sideload & Reboot Wake Persistence**: `WakeService.ensureStarted()` is invoked from `Shortcut.onServiceConnected()`, `Assistant.onReady()`, `SettingsActivity.onResume()`, and `WakeBootReceiver` (`MY_PACKAGE_REPLACED` / `BOOT_COMPLETED`).

## Special Commands & Gotchas

- Keep vendored asset licenses in `assets/licenses/`. Gradle adds the project's license and notice index to the APK and merges dependency license resources.

- **Build APK**: `JAVA_HOME=<jdk21> ANDROID_HOME=<sdk> TARGET_ABIS="armeabi-v7a" ./build.sh` (outputs `android/voice.apk`; build dir is `../build/android`).
- **Lint Kotlin**: `ktlint "android/*.kt" "android/*.kts"` (uses `.editorconfig` with `ktlint_function_naming_ignore_when_annotated_with = Composable`).
- **Android SDK CLI**: Use `android sdk install platforms/android-37.0` (modern replacement for `sdkmanager`).
- **Never `am force-stop local.tvvoice`** on a real TV during testing—Android clears `enabled_accessibility_services` on `force-stop`; use `adb install -r` + `am start -W -n local.tvvoice/.SettingsActivity --activity-clear-top`.
- **DSP Bytecode Invariant**: Keep `FloatDecimator` and `AudioFrontend` at **0** Kotlin `Intrinsics` references and zero per-frame allocations. Keep `MicroWakeNative` `@JvmStatic external` JNI signatures intact.
- **Config Hygiene**: Never commit `local.p12`, `res/raw/endpoint.txt`, `res/raw/token.txt`, `res/raw/tvca.crt`, `assets/model.zip`, or `lib/*.so`.

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Files:** `AccessibilityDpadExecutor.kt`, `AndroidManifest.xml`, `AppCapabilityRegistry.kt`, `AppExitController.kt`, `Assistant.kt`, `AudioFrame.kt`, `AudioFrontend.kt`, `AudioTimeline.kt`, `CaptureProfileSelector.kt`, `ContinuousHandoffBuffer.kt`, `FloatDecimator.kt`, `HostConfigClient.kt`, `HostSetupActivity.kt`, `LanTlsTrust.kt`, `LlmProvider.kt`, `MicCalibrationManager.kt`, `MicCoordinator.kt`, `MicroVad.kt`, `MicroWakeNative.kt`, `MicroWakeWordDetector.kt`, `PipelineMetrics.kt`, `PlaybackFocusController.kt`, `Recognizer.kt`, `ScreenController.kt`, `SecretStore.kt`, … (+28 more)
<!-- END AUTO-INDEX -->
