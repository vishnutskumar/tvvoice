# `benchmarks/` — Deterministic TV Agent Harness Benchmarks

## What & Why

- **`tv_harness_benchmark.py`**: Fast, deterministic benchmark suite (30 scenarios + dispatch checks) validating intent routing, capability resolution, and safety invariants without live network or LLM API calls.

## Special Commands & Gotchas

- **Run benchmark**: `uv run --with numpy python benchmarks/tv_harness_benchmark.py`
- Executed automatically across all 5 OS runners in CI (`python-tests`).

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Files:** `tv_harness_benchmark.py`
<!-- END AUTO-INDEX -->
