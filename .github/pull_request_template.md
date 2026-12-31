## Summary

<!-- Concise explanation of what changed, why, and the user-visible impact. -->

## Risk Classification

<!-- Check ONE overall risk level so reviewers can triage and focus immediately. -->

- [ ] **Low** — Docs, tests, comments, or isolated formatting with zero runtime blast radius.
- [ ] **Medium** — Scoped UI, settings, CI, or non-critical host/app feature with clean fallback.
- [ ] **High** — Audio/wake DSP, Accessibility control, Remote v2 navigation, auth/Keystore, or multi-step agent loop.
- [ ] **Critical** — Security boundary, TLS/Bearer auth, JNI binary contract, or breaking protocol/schema change.

**Blast Radius & Reviewer Focus:**
- **What could break:** <!-- e.g., Wake detection latency, TV focus navigation, Docker GPU fallback -->
- **Key files to scrutinize first:** <!-- link top 1–3 highest-risk files -->
- **Rollback plan:** <!-- e.g., revert commit / re-pin previous GHCR tag or APK -->

## Architecture & Flow Diagram

<!-- Required for any non-trivial code change: visualize affected components, state transitions, or data flow. -->

```mermaid
flowchart LR
  A["Input / Trigger"] --> B["Changed Component"] --> C["Verified Outcome"]
```

## Affected Surfaces

- [ ] Android TV App (`android/` — Kotlin, UI, audio/wake, Accessibility, Standalone Harness)
- [ ] Cross-Platform Host Server (`server/` — ASR, planner, orchestrators, LAN relay, `/config`, `/auth`)
- [ ] Docker / Multi-Arch Container (`Dockerfile`, `docker-compose*.yml`)
- [ ] Benchmarks / Replay E2E (`benchmarks/`, `e2e-kotlin/`)
- [ ] CI / Release Automation (`.github/workflows/`)
- [ ] Docs (`README.md`, `AGENTS.md`, `CONTRIBUTING.md`, `REVIEW.md`)

## Architecture & Quality Checklist

- [ ] **SOLID & SSoT**: Respects modular interfaces (`VoiceTurnPipeline`, `SpeechTranscriber`, `TvAgentOrchestrator`, `LlmProvider`, `OrchestratorAdapter`) with no duplicated constants, schemas, or hardcoded TV app names.
- [ ] **Zero Runtime ADB / Standard Android APIs**: No runtime ADB dependencies, root calls, or phone-only settings intents without `resolveActivity` + `frameworkpackagestubs` filtering.
- [ ] **Privacy & Security**: Respects `PrivacyPolicy` gates; secrets stored in Android Keystore (`SecretStore`) with `FLAG_SECURE` on plaintext credential dialogs; host endpoints validate Bearer auth and return clear `422` errors on unsupported runtime configs.
- [ ] **Zero PII**: No personal home paths (`/Users/...`, `/home/...`), private home LAN IPs, tokens, certificates, or personal audio recordings.
- [ ] **CI Performance**: Any CI/workflow changes are path-filtered, cached, sharded, and parallelized.
- [ ] **Performance (if touching Kotlin DSP/Audio)**: Zero per-frame allocations and zero `Intrinsics` in hot loops; JNI signatures unchanged or updated in lockstep.
- [ ] **10-Foot TV UI (if touching Settings/Overlay)**: Uses Geist/Geist Mono + Lucide icons, adheres to the 4-state visual grammar (every focusable row performs a real action), uses `TvPickerDialog` for option selection, and verified via live TV screenshot (`adb screencap`) with no scroll clipping.

## Verification

<!-- Paste the exact commands run and their outcomes (keep source checks, formal/state checks, and live TV tests distinct). -->

- [ ] `prek run --all-files`
- [ ] `cd server && uv run --with numpy python3 -m unittest discover -s tests -v`
- [ ] `python3 benchmarks/tv_harness_benchmark.py`
- [ ] Android APK build (`cd android && ./build.sh`) / Kotlin replay E2E (if applicable)
- [ ] Live Android TV / Docker verification (if applicable)

### Screenshots (Required for UI Changes)

<!-- Attach before/after TV screenshots (`adb exec-out screencap -p`) if UI changed. -->
