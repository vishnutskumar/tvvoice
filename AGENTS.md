# TV Voice — Repository Agent Guide

Hands-free Android TV voice control with 100% local wake detection, standard Android HAL/SDK hardware access across ARM architectures, zero-ADB navigation, a pluggable multi-orchestrator LAN host, and a standalone on-TV agent mode.

## Folder Routing

Read the folder-specific `AGENTS.md` before modifying code in that directory:

<!-- BEGIN FOLDER-ROUTING -->
| Directory | Owns | Guide |
| --- | --- | --- |
| `.github/workflows/` | Hardened CI, Merge Gate & Automated Releases | [.github/workflows/AGENTS.md](.github/workflows/AGENTS.md) |
| `android/` | Android TV Kotlin & Compose Client | [android/AGENTS.md](android/AGENTS.md) |
| `assets/` | README Branding & PII-Free Setup Walkthrough GIFs | [assets/AGENTS.md](assets/AGENTS.md) |
| `benchmarks/` | Deterministic TV Agent Harness Benchmarks | [benchmarks/AGENTS.md](benchmarks/AGENTS.md) |
| `e2e-kotlin/` | Production-Pipeline JVM Replay Harness | [e2e-kotlin/AGENTS.md](e2e-kotlin/AGENTS.md) |
| `mww_android/` | Native microWakeWord & Neural VAD JNI Engine | [mww_android/AGENTS.md](mww_android/AGENTS.md) |
| `mww_train/` | Custom `hey_tv.tflite` Wake-Word Training Pipeline | [mww_train/AGENTS.md](mww_train/AGENTS.md) |
| `scripts/` | Host Launchers, CI Smoke & Guard Scripts | [scripts/AGENTS.md](scripts/AGENTS.md) |
| `server/` | LAN Host Backend, Multi-CLI Orchestrator & Hardware-Accelerated ASR | [server/AGENTS.md](server/AGENTS.md) |
| `server/lan/` | Authenticated LAN TLS Relay | [server/lan/AGENTS.md](server/lan/AGENTS.md) |
| `server/tests/` | Server Unit & End-to-End Test Suite | [server/tests/AGENTS.md](server/tests/AGENTS.md) |
<!-- END FOLDER-ROUTING -->

## Engineering Invariants

- **SOLID & Single Source of Truth (SSoT)**: Keep contracts behind lean interfaces (`WakeDetector`, `SpeechActivityDetector`, `DpadDispatcher`, `Orchestrator`, `DpadExecutor`, `VoicePipeline`). Never duplicate policy logic or hardcoded app lists across Android and Python.
- **Standard Android Hardware Access**: Access microphones, audio effects, audio focus, screenshots, and D-pad primitives strictly through standard Android SDK/HAL APIs and multi-ABI native libraries — never SoC/device-specific hacks or runtime ADB.
- **Vendor-Neutral Host Hardware**: Auto-detect NVIDIA CUDA, AMD ROCm, Intel/Hailo/Rockchip NPUs, Apple Silicon ANE/Metal (`TVVOICE_ASR_ENDPOINT`), and fall back cleanly to CPU.
- **Zero Personal Details (Enforced by `prek`)**: Never commit usernames, home paths (`/Users/...`, `/home/...`, `C:\Users\...`), private home LAN IPs (`10.0.0.x`), bearer tokens, TLS certs/keys, `.p12` keystores, pairings, or voice recordings.
- **Pre-commit & CI**: Run `prek run --all-files` before committing. Never bypass hooks with `--no-verify`. `sync-agents-md` automatically keeps folder `AGENTS.md` indexes and the routing table above in sync on commit.

## Special Commands

- Linters, guards & `AGENTS.md` sync: `prek run --all-files`
- Python unit + E2E tests: `cd server && uv run --with numpy --with pytest pytest -q tests/`
- Harness benchmark: `uv run --with numpy python benchmarks/tv_harness_benchmark.py`
- Kotlin replay E2E: see [e2e-kotlin/AGENTS.md](e2e-kotlin/AGENTS.md)
- Android Gradle APK build: see [android/AGENTS.md](android/AGENTS.md)
- Host Docker auto-GPU/NPU start: `./scripts/start-host.sh up -d`
