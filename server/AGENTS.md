# `server/` — LAN Host Backend, Multi-CLI Orchestrator & Hardware-Accelerated ASR

## What & Why

- **`orchestrators.py` & `host_auth.py`**: Pluggable CLI agent harness supporting 10 subscription/BYOK CLI orchestrators (`codex`, `claude-code`, `antigravity`, `gemini`, `copilot`, `grok`, `cursor`, `opencode`, `omp`, `acp`), live TV-editable `HostConfigStore`, device-code auth, and vendor-neutral hardware accelerator detection (`cuda`, `rocm`, `apple-ane`, `intel-npu`, `hailo-npu`, `rockchip-npu`, `coral-tpu`, `drm-gpu`, `external`).
- **`indic_tv.py`, `dialogue.py`, `planner.py`, `schema.json`**: Local Whisper STT (faster-whisper CUDA/CPU + optional `TVVOICE_ASR_ENDPOINT` for Apple Silicon Metal/ANE, ROCm, OpenVINO, Hailo/RKNN servers), `/voice` + `/voice/step` unified multi-step Observe → Act → Verify loop (`wait_ms`, `done`), and `/partial` live endpoint preview.
- **`capabilities.py` & `catalog.py`**: Dynamic TV app capability registry and Cinemeta IMDb resolver (zero hardcoded app lists).
- **`dpad.py`, `remote_v2.py`, `pair_remote.py`**: Zero-ADB D-pad navigation over official Android TV Remote Protocol v2 with TLS SHA-256 pinning and non-replaying `Delivery.UNKNOWN` safety.
- **`docker_entrypoint.py`**: Container supervisor, first-run TLS/token/pairing bootstrap, and `install-apk` TV enrollment (with Android 10+ Role Manager and Android <10 / Fire OS fallback).

- **`agent_setup.py`**: Installs only the selected agent from `package.json`, saves it in the Docker data volume, and runs vendor sign-in before selecting it.

## Special Commands & Gotchas

- **Host config writes**: Setup and the TV API share a volume. Keep the file lock around read-modify-replace and check the agent and profile before activation.
- **Run all tests**: `cd server && uv run --with numpy --with pytest pytest -q tests/`
- **Lint & format**: `ruff check server/ && ruff format --check server/`
- **Invariants**: Keep Python 3.9+ compatibility (`from __future__ import annotations`). Never introduce ADB fallbacks in `dpad.py`/`remote_v2.py`. Never retry `enter`/`DPAD_CENTER` after `Delivery.UNKNOWN`. Never commit `remote_pairings/`, `lan/certs/`, `host_config.json`, or real tokens.

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Subdirectories:** [`lan/`](lan/AGENTS.md), [`tests/`](tests/AGENTS.md)
- **Files:** `agent_setup.py`, `audio_dsp.py`, `capabilities.py`, `catalog.py`, `dialogue.py`, `docker_entrypoint.py`, `dpad.py`, `host_auth.py`, `indic_tv.py`, `orchestrators.py`, `package.json`, `pair_remote.py`, `planner.py`, `remote_v2.py`, `requirements-cuda.txt`, `requirements.txt`, `router.py`, `schema.json`, `uv-LICENSE-MIT.txt`
<!-- END AUTO-INDEX -->
