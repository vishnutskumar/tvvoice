# `mww_android/` — Native microWakeWord & Neural VAD JNI Engine

## Scope

- **`mww_jni.cpp`**: JNI bridge (`libmww_jni.so`) binding `local.tvvoice.MicroWakeNative` to `pymicro-features` (C++ 40-mel PCAN frontend) and the LiteRT C API (`libtensorflowlite_jni.so` with XNNPACK ARM NEON acceleration).
- **`mww_runner.cpp`**: Standalone native CLI evaluator for offline/on-device/QEMU RTF & accuracy benchmarking.
- **`build_eval_mixtures.py`**: Builds simultaneous TV-playback SNR mixtures (`+15` to `-5 dB`) from local corpus paths configured via `TVVOICE_WAKE_CORPUS_DIR` and `TVVOICE_EVAL_OUT_DIR`.

## Invariants

- Keep JNI function names strictly synced with `android/MicroWakeNative.kt`:
  - `Java_local_tvvoice_MicroWakeNative_nativeCreate`
  - `Java_local_tvvoice_MicroWakeNative_nativeFeed`
  - `Java_local_tvvoice_MicroWakeNative_nativeReset`
  - `Java_local_tvvoice_MicroWakeNative_nativeResetModelOnly`
  - `Java_local_tvvoice_MicroWakeNative_nativeClose`
- Target standard Android NDK ABIs (`armeabi-v7a` and `arm64-v8a`); never hardcode SoC-private instructions or paths.
- Never commit `.so`, `.tflite`, `.wav`, or downloaded third-party checkouts (`litert/`, `pymicro-features/`).

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Files:** `build_eval_mixtures.py`, `mww_jni.cpp`, `mww_runner.cpp`
<!-- END AUTO-INDEX -->
