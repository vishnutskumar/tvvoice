# `server/` — TV Voice Backend, Remote v2 & Multi-Orchestrator Planner

## Scope & Architecture

- **`orchestrators.py`**: SOLID Strategy + Factory supporting 4 LLM CLI orchestrators with verified CLI invocations, schema enforcement, optional screenshot attachment, and WSL wrapper support:
  - `codex` (default model: `gpt-6-luna`, effort: `medium`)
  - `claude-code` (`claude -p --bare --output-format json`)
  - `antigravity` (`agy --print --output-format json --mode plan`)
  - `omp` (`omp --print --no-session --no-tools --mode=json`)
- **`planner.py`**: High-level action planner delegating to `orchestrators.py`, validating dynamic `CapabilityRegistry` actions, screen coordinates, and D-pad selection keys.
- **`capabilities.py` & `catalog.py`**: Dynamic app capability registry and Cinemeta IMDb resolver (zero hardcoded app lists).
- **`dpad.py` & `remote_v2.py` & `pair_remote.py`**: Canonical zero-ADB D-pad navigation over official Android TV Remote Protocol v2 with TLS SHA-256 certificate fingerprint pinning and non-replaying `Delivery.UNKNOWN` safety.
- **`indic_tv.py`, `lan/relay.py`, `startup.py`**: Local HTTPS LAN relay, faster-whisper transcription + `/partial` endpoint state estimation, and service supervisor.

## Invariants

- Maintain Python 3.9+ compatibility (`from __future__ import annotations`).
- Never introduce ADB fallbacks in `dpad.py` or `remote_v2.py`.
- Never retry `enter`/`DPAD_CENTER` after `Delivery.UNKNOWN` mid-sequence connection drops.
- Never commit pairings (`remote_pairings/`), TLS keys/certs (`lan/certs/`), or real tokens.

## Test & Lint

```bash
ruff check server/ && ruff format --check server/
cd server && uv run --with numpy python3 -m unittest discover -s tests -v
```
