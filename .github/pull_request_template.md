## Summary

![Risk: unassessed](https://img.shields.io/badge/Risk-Unassessed-5b6571?style=flat)

<!-- Replace the unassessed badge with exactly one risk level. Use the highest applicable level.
![Risk: low](https://img.shields.io/badge/Risk-Low-197942?style=flat)
  Docs, tests, or formatting with no runtime impact.
![Risk: medium](https://img.shields.io/badge/Risk-Medium-735600?style=flat)
  Scoped UI, settings, CI, or host/app behavior with a clear fallback.
![Risk: high](https://img.shields.io/badge/Risk-High-a44904?style=flat)
  Auth, audio/wake, accessibility, Remote v2, shared state, or multi-step agent flows.
![Risk: critical](https://img.shields.io/badge/Risk-Critical-b4232c?style=flat)
  Security boundaries, TLS/Bearer auth, JNI contracts, or breaking protocol/schema changes.
-->

<!-- Explain what changed, why, and what users will notice. Link the issue when applicable. -->

- **Risk and impact** — <!-- Why this level? What could break and who would be affected? -->
- **Review focus** — <!-- Link the highest-risk file or path. -->
- **Rollback** — <!-- Explain how to revert or recover. -->

## Architecture or flow

<!-- For a non-trivial change, replace this Mermaid sketch with the actual changed components and relevant failure or retry paths. A state diagram or sequence diagram may be clearer for some changes. For a trivial change, remove the sketch and state why it is not applicable. -->

```mermaid
flowchart LR
    A["Entry point"] --> B["Changed behavior"]
    B -->|Success| C["User-visible result"]
    B -->|Failure| D["Recovery or retry"]
```

## Author verification

Follow [CONTRIBUTING.md](https://github.com/vishnutskumar/tvvoice/blob/main/CONTRIBUTING.md). Mark inapplicable checks with a reason and record the commands and results.

- [ ] Used a feature branch and kept pre-commit hooks enabled. Ran `prek run --all-files`.
- [ ] Added or ran behavior-focused tests for the changed paths. Bug fixes include regression evidence.
- [ ] Ran applicable server tests, Kotlin replay, APK builds, Docker checks, or benchmarks from the contribution guide.
- [ ] For UI changes, attached before/after TV screenshots and checked remote focus and scrolling.

<!-- Include exact test results and CI links. Distinguish source/model checks, mocked tests, and live-device runs. -->

## Review

Use [REVIEW.md](https://github.com/vishnutskumar/tvvoice/blob/main/REVIEW.md) as the review checklist. Resolve blocker findings before merging.

- [ ] Architecture preserves existing boundaries, one source of truth, and required platform behavior.
- [ ] Privacy, credential handling, and input validation meet the applicable requirements.
- [ ] State changes handle cancellations, retries, concurrent writes, and recovery where applicable.
- [ ] Reviewed impact on TV focus, DSP performance, or CI efficiency where applicable.
- [ ] Risk, rollback, and verification match the diff, and Merge Gate passed.
