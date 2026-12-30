# TV Voice — Repository Agent Guide

Hands-free Android TV voice control with 100% local wake detection, standard Android HAL/SDK hardware access across ARM architectures, zero-ADB navigation, and a pluggable multi-orchestrator backend.

## Folder Routing

Read the folder-specific `AGENTS.md` before modifying code in that directory:

| Directory | Owns | Guide |
| --- | --- | --- |
| `android/` | 100% Kotlin Android TV app, DSP frontend, local wake/VAD, Accessibility & VoiceInteraction services, multi-ABI APK build | [android/AGENTS.md](android/AGENTS.md) |
| `server/` | Python LAN HTTPS relay, faster-whisper STT, Cinemeta catalog, Android TV Remote v2 client, multi-orchestrator planner (`codex`, `claude-code`, `antigravity`, `omp`) | [server/AGENTS.md](server/AGENTS.md) |
| `e2e-kotlin/` | JVM production-pipeline replay test harness executing the exact Kotlin DSP, timeline, handoff, wake-policy, and endpointing classes | [e2e-kotlin/AGENTS.md](e2e-kotlin/AGENTS.md) |
| `mww_android/` | Native C++/JNI bridge (`libmww_jni.so`) for `pymicro-features` + LiteRT C API across ARMv7/ARMv8 | [mww_android/AGENTS.md](mww_android/AGENTS.md) |
| `mww_train/` | Multi-accent + simultaneous TV-playback dataset prep and `microWakeWord` (`hey_tv.tflite`) training scripts | [mww_train/AGENTS.md](mww_train/AGENTS.md) |

## Engineering Invariants

- **SOLID & Single Source of Truth (SSoT)**: Keep contracts behind lean interfaces (`WakeDetector`, `SpeechActivityDetector`, `DpadDispatcher`, `Orchestrator`, `DpadExecutor`). Never duplicate policy logic or hardcoded app lists across Android and Python.
- **Standard Android Hardware Access**: Access microphones, audio effects, audio focus, screenshots, and D-pad primitives strictly through standard Android SDK/HAL APIs and multi-ABI native libraries — never SoC/device-specific hacks or runtime ADB.
- **Zero Personal Details (Enforced by `prek`)**: Never commit usernames, home paths (`/Users/...`, `/home/...`, `C:\Users\...`), home LAN IPs (`10.0.0.x`), bearer tokens, TLS certs/keys, `.p12` keystores, pairings, or voice recordings.
- **Pre-commit & CI**: Run `prek run --all-files` (ruff, ruff-format, ktlint, check-no-pii, secret/YAML/JSON guards) before committing. Never bypass hooks with `--no-verify`.

## Verification Commands

- Linters & guards: `prek run --all-files`
- Python tests: `cd server && uv run --with numpy python3 -m unittest discover -s tests -v`
- Kotlin replay E2E: see [e2e-kotlin/AGENTS.md](e2e-kotlin/AGENTS.md)
- Android Kotlin APK build: see [android/AGENTS.md](android/AGENTS.md)
