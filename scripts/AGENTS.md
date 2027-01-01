# `scripts/` — Host Launchers, CI Smoke & Guard Scripts

## What & Why

- **`start-host.sh`**: Zero-dependency Docker Compose launcher that auto-detects NVIDIA CUDA (`docker-compose.gpu.yml`) and Linux GPU/NPU/TPU devices (`/dev/kfd`, `/dev/dri`, `/dev/accel`, `/dev/rknpu`, `/dev/hailo0`, `/dev/apex_0`) with automatic CPU fallback.
- **`android-apk-smoke.sh`**: Emulator smoke script invoked by CI to push, install (`pm install -r --abi`), launch `SettingsActivity`, verify zero crashes, and confirm top-resumed activity.
- **`check_no_pii.py`**: Pre-commit guard rejecting personal paths, real home LAN IPs, and sensitive literals.
- **`sync_agents_md.py`**: Pre-commit hook (`sync-agents-md`) that creates missing folder `AGENTS.md` files, probes installed coding-agent CLIs (`codex`, `claude`, `gemini`, `agy`, `copilot`, `opencode`, `omp`) using cheap/fast models to refresh `What & Why` / `Special Commands` locally on commit (with deterministic fallback in CI/offline), and keeps auto-indexes + root routing tables synchronized.

## Special Commands & Gotchas

- Keep the hook’s Python formatting aligned with the Ruff version in `.pre-commit-config.yaml`.
- The setup scripts ask for the TV IP and provision the selected agent in a one-off container before replacing the running host. Explicit flags or environment variables supply preselected values.

- **Shell syntax check**: `bash -n scripts/*.sh` (enforced by `prek` `shell-syntax` hook).
- **Regenerate `AGENTS.md` indexes**: `python3 scripts/sync_agents_md.py` (`--no-llm` / `TVVOICE_AGENTS_LLM=0` for deterministic-only, `TVVOICE_AGENTS_CLI=claude` to prefer a specific CLI, `--check` for read-only verification).
- **Use `TVVOICE_FORCE_CPU=1 ./scripts/start-host.sh`** to force CPU-only Docker startup.

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Files:** `android-apk-smoke.sh`, `check_no_pii.py`, `setup.ps1`, `setup.sh`, `start-host.sh`, `sync_agents_md.py`
<!-- END AUTO-INDEX -->
