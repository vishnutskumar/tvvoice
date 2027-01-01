# `server/tests/` — Server Unit & End-to-End Test Suite

## What & Why

- Adversarial tests covering the LAN relay + `/voice` + `/voice/step` autonomous loop (`test_host_api_e2e.py`), multi-CLI orchestrators & accelerator validation (`test_orchestrators.py`), Docker host bootstrap & TV enrollment (`test_docker_host.py`), Android TV Remote v2 (`test_remote_v2.py`), backend planner/dialogue (`test_tvvoice_backend.py`), and wake audio DSP (`test_wake_e2e.py`).

## Special Commands & Gotchas

- The installer tests use fake npm and vendor login to exercise persistent agent reuse, incomplete authentication, overlapping TV settings writes, and upgrade failure before host replacement.

- **Run suite**: `cd server && uv run --with numpy --with pytest pytest -q tests/`
- **Sandbox note**: Loopback HTTP E2E tests (`test_host_api_e2e.py`) bind local TCP sockets (`127.0.0.1`); run with local network/loopback access enabled if a sandbox restricts socket bind.
- **Test naming**: Name tests after the behavior they verify, never after ticket or numbered AC IDs.

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Files:** `test_docker_host.py`, `test_host_api_e2e.py`, `test_orchestrators.py`, `test_remote_v2.py`, `test_sync_agents_md.py`, `test_tvvoice_backend.py`, `test_wake_e2e.py`
<!-- END AUTO-INDEX -->
