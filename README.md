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

Install Docker with Compose v2 on Linux, macOS, Windows, or Raspberry Pi (`amd64` or `arm64`). [Docker installation guide](https://docs.docker.com/get-docker/)

> [!IMPORTANT]
> Put the host and TV on the same network. Enable network ADB on the TV and find its LAN IP in network settings.

### 1. Run setup

**macOS, Linux, Raspberry Pi, or WSL**

```sh
curl -fsSL \
  https://raw.githubusercontent.com/vishnutskumar/tvvoice/main/scripts/setup.sh \
  | sh
```

**Windows PowerShell**

```powershell
$root = "https://raw.githubusercontent.com/vishnutskumar/tvvoice/main"
irm "$root/scripts/setup.ps1" | iex
```

### 2. Enter the TV IP and sign in

- **TV LAN IP** — Enter the address when prompted. Press Enter for host-only setup.
- **Agent** — Pick an agent, or press Enter to keep your current choice. A fresh host defaults to Codex.
- **Sign-in** — Follow the vendor’s terminal and browser prompts. Setup prepares the agent before starting or replacing the host.

### 3. Approve on the TV

1. Choose **Allow** at the Android debugging prompt. Setup installs and pairs TV Voice.
2. Choose **Yes** to grant microphone and accessibility access and make TV Voice the default assistant. Choose **No** to manage these later in **Bringup & Status**.
3. For hands-free **Hey TV**, run **Privacy & Wake → Calibrate TV Mic & Room**.

> [!WARNING]
> Turn off network ADB and Developer options after setup.

> [!NOTE]
> **Android 11–12** needs separate Remote v2 pairing for LAN-host D-pad control. From the `tvvoice` folder, run `docker compose run --rm tvvoice pair <TV_LAN_IP>` with your TV’s IP and enter the code shown on the TV.

<img src="assets/setup-host-docker.gif" alt="Setup walkthrough showing the TV IP, Docker image pull, agent selection and sign-in, host startup, and TV pairing on the same LAN" width="820" />

> [!IMPORTANT]
> Rerun setup to upgrade an existing host. Keep its Docker data volume to retain installed agents, sign-ins, and TV pairings across reboots and container replacements.

<details>
<summary>Scripted setup and hardware options</summary>

| Option | Shell | PowerShell environment |
| --- | --- | --- |
| TV IP | `--tv <TV_LAN_IP>` | `TVVOICE_TV_IP` |
| Agent | `--agent claude-code` | `TVVOICE_AGENT=claude-code` |
| Host only | `--skip-tv` | `TVVOICE_SKIP_TV=1` |
| Force CPU | `--cpu` | `TVVOICE_FORCE_CPU=1` |

Use `sh -s --` to pass flags to the piped shell command. In Windows PowerShell, set these values with `$env:` before running setup. Setup detects available host accelerators and falls back to CPU.

</details>

<details>
<summary>Find Developer options on your TV</summary>

- **Android TV or Google TV.** Under **Settings → System → About** or **Device Preferences → About**, press OK seven times on **Android TV OS build** or **Build**. Return to **Developer options** and enable network ADB if available. [Android Developer options](https://developer.android.com/studio/debug/dev-options)
- **Fire OS.** Under **Settings → My Fire TV → About**, press Select seven times on the device name if **Developer Options** is hidden. Go back and enable **ADB Debugging**. [Amazon Fire TV guide](https://developer.amazon.com/docs/fire-tv/connecting-adb-to-device)

</details>

<details>
<summary>Choose or change your host agent</summary>

Setup supports `codex`, `claude-code`, `gemini-cli`, `copilot`, `grok`, `opencode`, and `omp`. Run this from the `tvvoice` folder to install, sign in to, and select an agent:

```sh
docker compose run --rm tvvoice setup-agent claude-code
```

Omit the agent ID to reopen the picker. Use `install-agent` to add an agent for later selection in **AI & Host → Host Agent Tool**.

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
