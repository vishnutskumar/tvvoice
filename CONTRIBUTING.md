# Contributing to TV Voice

Thank you for helping build **TV Voice** — a privacy-first, open-source Voice TV Harness for Android TV and Fire TV.

## Product Direction & Architectural Principles

TV Voice is built as a **modular, privacy-first voice-driven TV harness** rather than a closed cloud assistant:

1. **Zero Runtime ADB & Zero Root**: All runtime TV control, audio capture, app discovery, UI inspection, and navigation must use standard Android SDK/HAL APIs (`AudioRecord`, `AccessibilityService`, `VoiceInteractionService`, `PackageManager`, `AudioFocus`, Android 13+ `GLOBAL_ACTION_DPAD_*`, and TLS-pinned Android TV Remote v2 on API 30–32). ADB is strictly for developer deployment and log inspection.
2. **Privacy by Architecture**: Wake detection runs 100% locally on the TV. No audio leaves the device until wake commits. Screen context sharing (Accessibility UI tree, screenshots, future video frames) must remain individually toggleable in TV Settings (`PrivacyPolicy`). Secrets live strictly in Android Keystore AES-256-GCM (`SecretStore`), and `FLAG_SECURE` is scoped to plaintext credential dialogs.
3. **Well-Defined Modular Interfaces (SOLID & Single Source of Truth)**:
   - Keep boundaries clean and independently swappable:
     - `VoiceTurnPipeline` (`LanHostVoicePipeline` vs. `StandaloneVoicePipeline`)
     - `SpeechTranscriber` (`VoskOnDeviceTranscriber`, `Speaches / Custom STT`, `GeminiAudioTranscriber`, `OpenAiCompatibleWhisperTranscriber`)
     - `TvAgentOrchestrator` & `LlmProvider` (`AnthropicMessagesProvider`, `GeminiGenerateContentProvider`, `OpenAiCompatibleProvider` covering OpenAI, OpenRouter, Groq, xAI, DeepSeek, Mistral, Ollama/Custom)
     - Host `OrchestratorAdapter` registry (`server/orchestrators.py`, Tern / Herdr / ACP pattern supporting Codex, Claude Code, Antigravity, Gemini CLI, Copilot, Grok, Cursor, OpenCode, OMP, and generic ACP)
   - Never hardcode TV app names, personal paths, private home IPs, or duplicate constants/schemas across files.
4. **Cross-Platform Host & Standalone Parity**:
   - The host container (`Dockerfile` + `docker-compose.yml` + `docker-compose.gpu.yml`) must work across Linux, macOS, Windows, and Raspberry Pi (`linux/amd64` + `linux/arm64`), auto-detecting NVIDIA CUDA vs. CPU `int8` and exposing clear, actionable HTTP `422` validation errors for unsupported runtime choices.
   - The Standalone On-TV mode must work with zero LAN host required.
5. **10-Foot Android TV UI Standards**:
   - Use bundled **Geist / Geist Mono** (`TvFonts`) and **Lucide VectorDrawables** (`TvIcons`).
   - Preserve the 4-state visual grammar:
     - **Ivory floating lift** = actionable controls only (every D-pad stop must do something real on Select).
     - **Amber CTA pill** = setup required (`Needs Setup`).
     - **Emerald check pill** = passive verified status (`isFocusable = false`).
     - **Right-aligned Geist Mono** = passive diagnostic telemetry (`isFocusable = false`).
   - Use `TvPickerDialog` for multi-option choices (never blind tap-to-cycle). Do not add remote-specific button-label footnotes (remotes vary across Android TV / Google TV / Fire TV / Shield).
   - Never assume phone settings intents exist on Android TV (e.g., skip `com.google.android.tv.frameworkpackagestubs` and check `resolveActivity`).

## Local Setup & Workflow

1. **Create a feature branch** — never push directly to `main`:
   ```bash
   git checkout -b feat/your-change
   ```
2. **Install pre-commit hooks (`prek`)**:
   ```bash
   uv tool install prek
   prek install
   ```
   Keep hooks enabled; fix root causes rather than bypassing with `--no-verify` or `SKIP=`.
3. **Directory guides**: Before editing any module, read the root [`AGENTS.md`](AGENTS.md) and the folder-local `AGENTS.md` (`android/`, `server/`, `e2e-kotlin/`, `mww_android/`, `mww_train/`).

## Verification & CI Performance Standards

### CI Performance Standards (Required)
All CI and release workflows (`.github/workflows/`) must stay fast and resource-efficient:
- **Path-filtered**: Run jobs only when relevant files changed (PRs diff against base branch; releases diff against the previous tag).
- **Cached**: Cache package managers, compilers, pre-commit environments (`prek`), Android SDK dependencies, and Docker BuildKit layers (`type=gha`).
- **Sharded & Parallelized**: Run independent lint, unit test, replay E2E, multi-ABI APK builds, and multi-arch container jobs concurrently rather than sequentially.

### Local Verification Before Opening a PR

Run all relevant checks locally before pushing:

```bash
# 1. All linters, formatters, and PII/secret guards
prek run --all-files

# 2. Python backend, orchestrator, Remote v2, and Docker bootstrap tests
cd server && uv run --with numpy python3 -m unittest discover -s tests -v

# 3. 30-task TV Harness benchmark
python3 benchmarks/tv_harness_benchmark.py

# 4. Kotlin DSP replay E2E & zero-Intrinsics bytecode check (see .github/workflows/ci.yml)
# 5. Android APK build (requires ANDROID_BUILD_TOOLS & ANDROID_SDK_JAR)
cd android && ./build.sh
```

### Writing Tests

- Write adversarial tests against **public interfaces and specs**, not internal implementation mirrors.
- Name tests for the behavior they verify (e.g., `test_rejects_uninstalled_host_tool_with_422`), never after ticket or numbered IDs.
- For Android DSP/audio hot loops (`FloatDecimator`, `AudioFrontend`), preserve zero `kotlin.jvm.internal.Intrinsics` calls and zero per-frame allocations.
- For multi-step or async UI/protocol lifecycles, verify state invariants (no stale overwrites, dead ends, or leaked focus/mic handles).

## Releases

- Release Please prepares the version bump and changelog from a green `main` commit. The release workflow opens the mergeable PR from `release/v<version>`.
- After the release PR merges, CI runs on `main`. The release workflow checks that green commit’s merged PR and publishes the version recorded in `.release-please-manifest.json`. The tag points to the approved merge commit.
- If the release PR checks require approval, approve them from the PR page. A repository-scoped `RELEASE_PLEASE_TOKEN` can run those checks automatically.
- Use [Conventional Commits](https://www.conventionalcommits.org/) (`feat:`, `fix:`, `refactor:`, `docs:`, `ci:`, `test:`).
- Tag-diff gating builds and publishes multi-ABI Android/Fire TV APKs and multi-arch (`amd64`/`arm64`) GHCR host images only when their relevant files changed since the previous tag.
