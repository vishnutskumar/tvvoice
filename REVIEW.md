# Code Review Guide (`REVIEW.md`)

Use this checklist when reviewing pull requests in **TV Voice** (for both human reviewers and automated review agents). Review from architecture and correctness down to polish; block merge on any invariant violation.

---

## 1. Architecture & Modularity (Blockers)

- **Clean Interface Boundaries**: Does the change respect the decoupled pipeline contracts rather than adding ad-hoc `if/else` branching across UI or entry points?
  - Android: `VoiceTurnPipeline` (`LanHostVoicePipeline` / `StandaloneVoicePipeline`), `SpeechTranscriber`, `TvAgentOrchestrator`, `LlmProvider`, `AppCapabilityRegistry`, `VoiceSettingsStore`.
  - Host: `OrchestratorAdapter` registry (`server/orchestrators.py`), `HostConfigStore`, `PairingStore`.
- **Single Source of Truth**: Are provider specs, model catalogs, tool schemas, design tokens (`TvDesignTokens`, `TvFonts`, `TvIcons`), and config keys defined once? Reject duplicated hardcoded lists or app-specific special cases.
- **Cross-Platform & Standard Android APIs**:
  - Reject any runtime ADB dependency, root requirement, or device-specific hardware hack.
  - Host code and Dockerfiles must work across `linux/amd64` and `linux/arm64` (Linux, macOS, Windows, Raspberry Pi) with clean CUDA → CPU `int8` fallback.
  - Android Settings intents must guard against `com.google.android.tv.frameworkpackagestubs` stubs and verify `packageManager.resolveActivity(...)`.

## 2. Privacy, Security & Error Clarity (Blockers)

- **Zero PII / Zero Secrets**: Verify `scripts/check_no_pii.py` and confirm no personal usernames, local home directories, private home LAN IPs, tokens, `.pem`/`.key`/`.crt` files, or personal wake recordings are committed.
- **Privacy Gates**: Every capture of Accessibility UI tree, screenshot, or audio must honor `PrivacyPolicy` (`VoiceSettingsStore`). Wake audio must stay 100% local on the TV until wake commits.
- **Secret Storage**: Credentials must use `SecretStore` (Android Keystore AES-256-GCM), never plaintext `SharedPreferences`, logs, or `toString()`. Plaintext secret edit dialogs must set `WindowManager.LayoutParams.FLAG_SECURE` (never on the whole Settings activity, which breaks TV screenshots/casting).
- **Clear API Validation Errors**: Host control-plane endpoints (`POST /config`, `/voice`, `/dpad`) must require HMAC Bearer auth, validate inputs (path traversal, uninstalled CLI binary, unavailable CUDA GPU, unsupported effort level), and return actionable `4xx` JSON errors (`{"error": "..."}`) that the TV UI displays clearly.

## 3. Concurrency, State Machines & Reliability (Blockers)

- **Async & Cancellation Safety**:
  - Every network probe or background load in UI code must use a monotonic generation counter (`gen == currentGen`) and check `!isFinishing && !isDestroyed` before mutating views.
  - Voice sessions must honor Remote Back and hands-free `"Hey TV"` barge-in immediately via `VoiceSessionCoordinator.SessionScope` (cancelling recording, in-flight `HttpURLConnection`, TTS, and `AudioFocus` lease).
  - Multi-step on-TV agent loops (`TvAgentHarness`) must remain strictly step-bounded, compact old screenshots so context doesn't explode, detect stuck states, and never fabricate playback success.
- **Non-Replayable D-Pad Delivery**: Remote v2 D-pad execution must preserve pinned TLS peer fingerprints and never blindly replay destructive keys (`enter`) after an ambiguous socket drop.
- **Hot-Loop DSP Performance**: Changes in `FloatDecimator`, `AudioFrontend`, `WakeDecisionPolicy`, `MicroWakeNative`, or `ContinuousHandoffBuffer` must avoid per-frame allocations, preserve exact JNI signatures, and compile with `0` `Intrinsics` checks.

## 4. 10-Foot Android TV UI & UX (High Priority)

- **4-State Visual Grammar**:
  - Focusable ivory lift cards are reserved strictly for rows where pressing Select performs a real action.
  - Healthy system statuses (`Active`, `Granted`) use passive, non-focusable emerald check pills.
  - Diagnostic readouts (IP, wake engine, pipeline) use passive, non-focusable right-aligned Geist Mono rows.
  - Incomplete setup items are promoted to an amber `Needs Setup` section with `[ Enable → ]` / `[ Grant → ]`.
- **No Vibe-Coded Clutter**: Reject redundant status banners/cards, dead clickable rows, tap-to-cycle selectors (use `TvPickerDialog`), or remote-specific button-label footnotes.
- **Focus & Scroll Integrity**: Rebuilding a category pane on edit/toggle must preserve the focused row index (`findFocusedRowIndex()`). Verify scrolling does not clip or overlap headers on 1080p TV screenshots.

## 5. Testing, CI Performance & Hygiene

- **PR Risk & Architecture Clarity**: Verify the PR includes an accurate **Risk Classification** (`Low`/`Medium`/`High`/`Critical`), blast radius, and a **Mermaid diagram** matching the actual code diff (for any non-trivial change).
- **CI Must Stay Performant**: Any workflow changes must be **path-filtered**, **cached** (dependencies, toolchains, BuildKit GHA layers), **sharded**, and **parallelized** — reject uncached or serial CI bottlenecks.
- **Tests Verify Behavior, Not Mirrors**: New features and bug fixes include adversarial tests targeting public interfaces (named by behavior, never by ticket/AC numbers). Bug fixes must include a regression test that fails before the fix.
- **No Hook Bypasses**: All `prek` hooks (`ruff`, `ruff-format`, `ktlint`, `check-no-pii`, YAML/JSON/secret checks) and CI jobs must pass cleanly.
- **Prompt Caching Discipline**: In both host (`server/planner.py`) and on-TV (`TvAgentHarness.kt`) prompts, static instructions, tool schemas, and installed app tables stay first; dynamic screen state and transcript stay last.
- **Minimal Comments**: Comments explain *why* for non-obvious invariants only; never leak tracking IDs (`AC-`, `OQ-`, ticket numbers) into code comments.
