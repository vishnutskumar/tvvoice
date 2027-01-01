<p align="center">
  <img src="assets/logo-dark.png" alt="TV Voice" width="144" />
</p>

<h1 align="center">TV Voice</h1>

<p align="center">
  <a href="https://github.com/vishnutskumar/tvvoice/releases"><img alt="Latest release" src="https://img.shields.io/github/v/release/vishnutskumar/tvvoice?sort=semver"></a>
  <a href="https://github.com/vishnutskumar/tvvoice/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/vishnutskumar/tvvoice/actions/workflows/ci.yml/badge.svg?branch=main"></a>
  <a href="#quick-setup-with-docker"><img alt="Android TV & Fire TV 11+" src="https://img.shields.io/badge/Android_TV_%2F_Fire_TV-11%2B-16863A"></a>
  <a href="#quick-setup-with-docker"><img alt="Docker amd64 and arm64" src="https://img.shields.io/badge/Docker-amd64_%7C_arm64-2496ED"></a>
  <a href="#ai-agent-and-transcription"><img alt="CLI backends: 10 supported" src="https://img.shields.io/badge/CLI_backends-10-6554C0"></a>
</p>

Control your Android TV with your voice. Wake detection runs on the TV. Choose a Docker host for local transcription and agent processing, or run the voice pipeline on the TV. Screen sharing is optional.

TV Voice supports ARM devices with Android API 30 or later, including Android TV, Google TV, and Fire OS models that run Android APKs.

## Quick setup with Docker

Install Docker with Compose v2 on the host. TV Voice supports Linux, macOS, Windows, and Raspberry Pi hosts (`amd64` and `arm64`). [Docker installation guide](https://docs.docker.com/get-docker/)

Connect the host and TV to the same network. Enable network ADB on the TV and find its LAN IP in the TV's network settings. Setup prompts for that address.

**1. Run the setup script.** Downloads the Compose files, auto-enables host GPUs/NPUs (NVIDIA CUDA, `/dev/dri`, `/dev/kfd`, `/dev/accel`, `/dev/rknpu`, `/dev/hailo0`) with automatic CPU fallback, pulls the prebuilt multi-arch Docker image and starts the host, and installs + pairs the right TV Voice APK on your TV.

**macOS, Linux, Raspberry Pi, or WSL:**

```sh
curl -fsSL https://raw.githubusercontent.com/vishnutskumar/tvvoice/main/scripts/setup.sh | sh
```

**Windows (PowerShell):**

```powershell
irm https://raw.githubusercontent.com/vishnutskumar/tvvoice/main/scripts/setup.ps1 | iex
```

Enter the TV's LAN IP when prompted. For a scripted setup, supply it with `--tv <TV_LAN_IP>` (use `sh -s --` to pass shell options) or set `$env:TVVOICE_TV_IP` in PowerShell.

**2. Sign in to your host agent.** Choose an agent from the setup menu. Press Enter to keep your current agent or use OpenAI Codex on a new host. Setup installs the selected agent and opens its vendor sign-in. Follow the terminal prompts in your browser. To choose Claude Code, pass `--agent claude-code` after `sh -s --`, or set `$env:TVVOICE_AGENT="claude-code"` before running the PowerShell command. Agent tools and credentials are stored in the Docker data volume.

**3. Approve on the TV.** Choose **Allow** when Android asks about debugging. Docker keeps a compatible APK if it is already installed. Otherwise it selects, verifies, and installs the right APK. It then discovers the host and pairs TV Voice in **Local LAN Host** mode. Choose **Yes** to grant microphone and accessibility access and make TV Voice the default assistant for the remote’s Voice button. Choose **No** to review these settings later in **Bringup & Status**.

**4. Finish setup.** Turn off ADB debugging and Developer options when the installer finishes. The saved host connection and approved Android settings survive a reboot. Open **AI & Host** to choose your transcription model and agent (use **Sign In / Account** if that agent requires an account), and run **Privacy & Wake → Calibrate TV Mic & Room** for hands-free **"Hey TV"** tuning. On Android 11–12, LAN-host D-pad navigation also needs Android TV Remote v2 pairing: run `docker compose run --rm tvvoice pair <TV_LAN_IP>` inside the `tvvoice` folder and enter the code displayed on the TV.

<img src="assets/setup-host-docker.gif" alt="Setup walkthrough showing the Docker image pull, host startup, agent install and sign-in, and TV Voice installation and pairing on the same LAN" width="820" />

<details>
<summary>Find Developer options on your TV</summary>

- **Android TV or Google TV.** Under **Settings → System → About** or **Device Preferences → About**, press OK seven times on **Android TV OS build** or **Build**. Return to **Developer options** and enable network ADB if available. [Android Developer options](https://developer.android.com/studio/debug/dev-options)
- **Fire OS.** Under **Settings → My Fire TV → About**, press Select seven times on the device name if **Developer Options** is hidden. Go back and enable **ADB Debugging**. [Amazon Fire TV guide](https://developer.amazon.com/docs/fire-tv/connecting-adb-to-device)

</details>

<details>
<summary>Choose or change your host agent</summary>

Setup supports `codex`, `claude-code`, `gemini-cli`, `copilot`, `grok`, `opencode`, and `omp`. From the `tvvoice` folder, install an agent and complete its sign-in to make it the active agent:

```sh
docker compose run --rm tvvoice setup-agent claude-code
```

Use `install-agent` in place of `setup-agent` to add another agent for later selection in **AI & Host**.

</details>

<details>
<summary>Other install paths and manual host pairing</summary>

Download the universal APK from [GitHub Releases](https://github.com/vishnutskumar/tvvoice/releases). Replace `./tvvoice.apk` in the examples with the downloaded filename.

| Your TV supports | What to do |
| --- | --- |
| Wireless debugging with a pairing code | Install [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools). Run `adb pair <TV_IP>:<PAIRING_PORT>` with the popup’s pairing port. Then run `adb connect <TV_IP>:<CONNECTION_PORT>` with the port from the main Wireless debugging screen, followed by `adb -s <TV_IP>:<CONNECTION_PORT> install -r ./tvvoice.apk`. [Android wireless ADB guide](https://developer.android.com/tools/adb#wireless-android) |
| USB debugging | Install Platform-Tools and the TV manufacturer’s driver if Windows requires it. Enable **USB debugging**, connect a data cable to the TV’s debugging port, and approve the prompt. Once `adb devices` lists the TV as `device`, run `adb -d install -r ./tvvoice.apk`. [Android USB ADB guide](https://developer.android.com/tools/adb#Enabling) |
| Local APK installation | Copy the APK to the TV or to a USB flash drive. Open it in the TV’s file manager. Allow that file manager to install unknown apps if prompted. |

For a manual install, set **Host Server URL** under **AI & Host → Local LAN Host** to your Docker host’s HTTPS address, usually port 8766. Run `docker compose run --rm tvvoice pair-code`, then enter the code under **Pair With Host** and select **Test Host Connection**. Grant microphone and accessibility access in **Bringup & Status**. If Docker can reach the TV but cannot discover the host, rerun the installer with `--host-url` followed by the host’s HTTPS URL.

TVs that provide neither local APK installation nor a supported ADB connection need a different device to run TV Voice.

</details>

<details>
<summary>Build the host from source or force CPU mode</summary>

```sh
git clone https://github.com/vishnutskumar/tvvoice.git
cd tvvoice
./scripts/setup.sh --build --skip-tv
```

`./scripts/start-host.sh` auto-detects NVIDIA CUDA (`docker-compose.gpu.yml`) and Linux GPU/NPU device nodes (`/dev/dri`, `/dev/kfd`, `/dev/accel`, `/dev/rknpu`, `/dev/hailo0`, `/dev/apex_0`), falling back to CPU when none are present. Set `TVVOICE_FORCE_CPU=1` (or run `docker compose up -d` directly) to stay on CPU.

</details>

## Standalone on the TV

Install the APK using one of the manual install paths. In **AI & Host**, choose **Standalone On-TV** and select a speech recognizer and language-model provider. Local Vosk works offline for transcription. Other providers can use your own credentials.

<img src="assets/setup-standalone-tv.gif" alt="Choosing transcription and agent providers in Standalone On-TV mode" width="680" />

## TV settings

Use **Bringup & Status** to check permissions and setup, **AI & Host** to switch pipelines, and **Privacy & Wake** to manage wake detection and screen sharing. Setting TV Voice as the default digital assistant is optional for the remote Voice button.

<img src="assets/setup-tv-settings.gif" alt="TV Voice settings walkthrough with permissions, connection status, agent configuration, and privacy controls" width="680" />

## Development

The Kotlin app handles wake detection and TV controls in [android/](android/). The Python [server/](server/) hosts Whisper transcription, agent orchestration, and Android TV Remote v2. See [CONTRIBUTING.md](CONTRIBUTING.md) for build and CI details.

```sh
prek run --all-files
uv run --with numpy python -m unittest discover -s server/tests -v
uv run --with numpy python benchmarks/tv_harness_benchmark.py
```

## License

TV Voice's original code is licensed under [MIT](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md) for dependencies, models, and assets.
