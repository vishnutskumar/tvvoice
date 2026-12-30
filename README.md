<p align="center">
  <img src="assets/logo-dark.png" alt="TV Voice" width="160" />
</p>

<h1 align="center">TV Voice</h1>

<p align="center">
  Hands-free, privacy-first Android TV voice control with 100% local wake-word detection,
  zero-ADB cross-TV navigation, and pluggable LLM orchestrator backends.
</p>

<p align="center">
  <a href="https://github.com/vishnutskumar/tvvoice/releases"><img alt="Latest release" src="https://img.shields.io/github/v/release/vishnutskumar/tvvoice?sort=semver"></a>
  <a href="https://github.com/vishnutskumar/tvvoice/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/vishnutskumar/tvvoice/actions/workflows/ci.yml/badge.svg?branch=main"></a>
  <a href="#requirements"><img alt="Android TV 11 and later" src="https://img.shields.io/badge/Android_TV-11%2B-16863A"></a>
  <a href="#requirements"><img alt="Python 3.10 and later" src="https://img.shields.io/badge/Python-3.10%2B-306998"></a>
  <a href="#requirements"><img alt="CLI backends: Codex, Claude Code, Antigravity, and Oh My Pi" src="https://img.shields.io/badge/CLI_backends-4-6554C0"></a>
</p>

---

## Architecture

- **`android/`** — 100% Kotlin Android TV client built strictly on standard Android SDK/HAL APIs (`AudioRecord`, `AudioEffects`, `AudioFocus`, `AccessibilityService`, `VoiceInteractionService`, `PackageManager`) with multi-ABI native packaging (`armeabi-v7a`, `arm64-v8a`, `x86_64`).
  - Zero-allocation DSP hot loops (`FloatDecimator`, `AudioFrontend`, `ContinuousHandoffBuffer`) compiled with K2 (`-Xno-param-assertions`, `-Xno-call-assertions`, `-Xno-receiver-assertions`) and release D8/R8 optimization.
  - 100% local on-device wake detection (`microWakeWord` via LiteRT/XNNPACK with Vosk grammar fallback) + 34 KB local neural VAD (`MicroVad`).
  - Dynamic app & capability discovery via `PackageManager` (zero hardcoded app names).
  - Native Android 13+ on-device D-pad actions (`GLOBAL_ACTION_DPAD_*`) with Android TV Remote Protocol v2 fallback for API 30–32 TVs (zero runtime ADB).
- **`server/`** — Local LAN HTTPS relay, faster-whisper transcription and streaming endpointing, Cinemeta catalog resolution, Android TV Remote v2, and a [pluggable CLI planner](#requirements).
- **`e2e-kotlin/`** — JVM production-pipeline replay harness compiling and executing the exact production Kotlin DSP, timeline, handoff, wake-policy, and endpointing classes.
- **`mww_android/`** — Native C++/JNI bridge (`libmww_jni.so`) wrapping `pymicro-features` + LiteRT C API for ARMv7 and ARMv8 TVs.
- **`mww_train/`** — Multi-accent, far-field simultaneous-playback training pipeline for custom `hey_tv.tflite` wake-word models.

---

## Requirements

- An Android TV running Android 11 (API 30) or later. TVs on Android 11–12 need [Remote v2 pairing](#2-pair-the-tv-for-android-1112-d-pad-control) for D-pad control.
- A LAN host reachable from the TV. The included speech backend needs Python 3.10+, an NVIDIA GPU with CUDA support for faster-whisper, and a locally cached `large-v3-turbo` model. A CUDA-capable laptop can run the backend and CLI together. A Raspberry Pi or other CPU-only host can run a compatible CLI, but the included speech backend still runs on a CUDA host.
- One installed, authenticated CLI that can run in headless mode under the account used by the speech backend. Install and sign in to the CLI from that account, or configure the credentials its headless mode requires.

  | CLI | Executable | `TVVOICE_ORCHESTRATOR` | Authenticate before starting the backend |
  | --- | --- | --- | --- |
  | OpenAI Codex | `codex` | `codex` (default) | Run `codex` and complete sign-in. [Codex setup](https://help.openai.com/en/articles/11369540-using-codex-with-your-chatgpt-plan) |
  | Claude Code | `claude` | `claude-code` | Set `ANTHROPIC_API_KEY` in the backend environment when using the Anthropic API. The adapter uses `--bare`, which requires API or cloud-provider credentials. [Claude Code headless setup](https://code.claude.com/docs/en/headless#run-in-bare-mode) |
  | Antigravity | `agy` | `antigravity` | Run `agy login` on the CLI host. [Antigravity CLI reference](https://antigravity.google/docs/cli/reference/#command-line-subcommands) |
  | Oh My Pi | `omp` | `omp` | Open `omp` and run `/login` for your model provider, or set that provider's API key. [Oh My Pi provider setup](https://github.com/can1357/oh-my-pi/blob/main/docs/providers.md) |

- If you build the TV APK, install a JDK, Kotlin compiler, Android SDK Build Tools, and the Android 35 SDK.

## Releases

[GitHub Releases](https://github.com/vishnutskumar/tvvoice/releases) provides source archives. Tags use the `vMAJOR.MINOR.PATCH` version from [`pyproject.toml`](pyproject.toml). To install TV Voice, [build the APK](#3-configure-and-build-the-android-tv-app) with your relay settings and signing key.

## Quick Start

### 1. Connect the CLI and start the backend

TV Voice launches the selected CLI as a subprocess for each planning request. Configure the following in the same shell or service environment that starts `indic_tv.py`.

```bash
export TVVOICE_ORCHESTRATOR=codex
# export TVVOICE_CLI_BIN=/absolute/path/to/codex
# export TVVOICE_MODEL=your-model-id
# export TVVOICE_REASONING_EFFORT=medium
```

Choose the value from the Requirements table. Confirm the corresponding executable is on that account's `PATH` (for example, `command -v codex`), or set `TVVOICE_CLI_BIN` to its executable path. Start with the adapter's default model and set `TVVOICE_MODEL` if your account uses a different model ID. Restart the backend after changing these settings.

On Windows, if the CLI is installed inside WSL, authenticate inside that distribution and set `TVVOICE_USE_WSL=1` and `TVVOICE_WSL_DISTRO=Ubuntu` (or your distribution name). If you use `TVVOICE_CLI_BIN` with WSL, specify the path inside WSL.

For a CLI on a separate laptop or Raspberry Pi, `TVVOICE_CLI_BIN` can point to a custom executable on the CUDA host that forwards the selected CLI's arguments, stdin, stdout, and exit status. The wrapper also needs to make any schema or screenshot file arguments available at readable paths on the remote host. The repository ships adapters for the four CLIs above and supports direct execution and WSL out of the box. Other CLIs need an adapter registered in [`server/orchestrators.py`](server/orchestrators.py).

From `server/`, install the backend dependencies and populate the local Whisper cache once.

```bash
python -m pip install faster-whisper numpy androidtvremote2
python -c 'from faster_whisper.utils import download_model; download_model("large-v3-turbo", cache_dir="models")'
python indic_tv.py
```

Wait for `Ready`. In a second terminal, also from `server/`, place the relay certificate and private key at `lan/server.crt` and `lan/server.key`, and write a bearer token to `lan/token`. The certificate must match the hostname or IP the TV will use. Start the relay with `python lan/relay.py`. The TV connects to the relay over HTTPS on port 8766 by default.

### 2. Pair the TV for Android 11–12 D-pad control

From `server/`, run the pairing utility and enter the code shown on the TV.

```bash
python pair_remote.py YOUR_TV_LAN_IP living_room_tv
```

### 3. Configure and build the Android TV app

From the repository root, copy the local config templates.

```bash
cp android/res/raw/endpoint.example.txt android/res/raw/endpoint.txt
cp android/res/raw/token.example.txt android/res/raw/token.txt
```

Set the URL in `android/res/raw/endpoint.txt` to `https://YOUR_LAN_HOST:8766`, replace the example token in `android/res/raw/token.txt` with the value from `server/lan/token`, and copy the relay's signing CA certificate to `android/res/raw/tvca.crt`. For a self-signed relay, copy its certificate there.

With the Android build dependencies staged, compile and sign the APK.

```bash
cd android
ANDROID_BUILD_TOOLS=/path/to/android/build-tools \
ANDROID_SDK_JAR=/path/to/android-35/android.jar \
./build.sh
```

### 4. Tests & Pre-commit (`prek`)

```bash
# Install and run all linters & no-PII guards
prek install
prek run --all-files

# Run Python backend, Remote v2, and multi-orchestrator tests
cd server && uv run --with numpy python3 -m unittest discover -s tests -v

# Run Kotlin production-pipeline replay tests
mkdir -p /tmp/tvvoice_kt_e2e && kotlinc -jvm-target 1.8 -no-reflect \
  -Xno-param-assertions -Xno-call-assertions -Xno-receiver-assertions \
  -d /tmp/tvvoice_kt_e2e \
  android/AudioFrontend.kt android/AudioTimeline.kt android/FloatDecimator.kt \
  android/ContinuousHandoffBuffer.kt android/WakeDecisionPolicy.kt \
  android/SmartEndpointDetector.kt android/MicroWakeNative.kt \
  e2e-kotlin/WavReader.kt e2e-kotlin/ProductionPipelineReplayTest.kt
java -cp "/tmp/tvvoice_kt_e2e:$(dirname $(dirname $(realpath $(which kotlinc))))/lib/kotlin-stdlib.jar" \
  local.tvvoice.ProductionPipelineReplayTest
```
