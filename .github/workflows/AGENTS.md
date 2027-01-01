# `.github/workflows/` — Hardened CI, Merge Gate & Automated Releases

## What & Why

- **`ci.yml`**: Path-filtered CI with workflow linting (`yamlfmt`, `yamllint`, `actionlint`, `zizmor`), `prek`, 5-OS Python + benchmark suite, Kotlin DSP replay E2E, Gradle Android APK builds, Android TV emulator smokes, multi-arch Docker checks, release-only version-bump skip detection, and the single required **`Merge Gate`** aggregator job.
- **`release.yml`**: Triggered via `workflow_run` when `CI` succeeds on `main`; opens `release/v*` PRs via Release Please, publishes GitHub Releases, attaches Gradle-built signed APKs + SHA-256 checksums, and pushes multi-arch Docker images to GHCR.

## Special Commands & Gotchas

- The Docker CI smoke test checks that the agent setup command is available and the shipped image has no agent binaries.

- **Validate workflows locally**:
  ```bash
  yamlfmt -conf .yamlfmt.yml .github/workflows/
  yamllint -c .yamllint.yml .github/workflows/
  actionlint
  zizmor --no-progress .github/workflows
  ```
- **Security invariants**: Pin every third-party action to a full 40-char commit SHA (prefer Node 24 releases), pass `persist-credentials: false` to `actions/checkout`, and pass untrusted expressions through `env:` instead of inline `${{ ... }}` in `run:` scripts.
- **Android SDK CLI**: Prefer `android sdk install` with fallback to `sdkmanager` when provisioning SDK platforms on runners.

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Files:** `ci.yml`, `release.yml`
<!-- END AUTO-INDEX -->
