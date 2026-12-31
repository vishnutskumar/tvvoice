# `e2e-kotlin/` — Production-Pipeline JVM Replay Harness

## Scope

Compiles and executes the **actual production Kotlin classes** from `android/` directly on the JVM (SSoT — never mirror DSP or policy logic in test doubles):

- `AudioFrontend.kt` (adaptive -20 dBFS conditioning + 90 Hz HPF + linear fixed-gain mode)
- `AudioTimeline.kt` (circular wrap-around & exact post-wake slicing)
- `FloatDecimator.kt` (48 kHz stereo float -> 16 kHz mono anti-aliasing FIR, sub-LSB preservation)
- `ContinuousHandoffBuffer.kt` (zero-gap 350 ms pre-roll + live handoff + explicit overflow discontinuity + instant barge-in detach)
- `WakeDecisionPolicy.kt` (stale partial clearing, acoustic-gap split phrase, soft-onset acceptance)
- `SmartEndpointDetector.kt` (stale `COMPLETE` cancellation on resume, `speechEpoch` freshness, pause throttling)
- `WavReader.kt` (RIFF chunk walking including 4096-byte `FLLR` chunks)

## Privacy & Fixtures

- Tests run 100% self-contained without personal audio recordings.
- Optional real household WAV fixtures can be replayed locally by setting `TVVOICE_FIXTURES_DIR=/path/to/local/wavs`.

## Run

```bash
mkdir -p /tmp/tvvoice_kt_e2e
kotlinc -jvm-target 1.8 -no-reflect \
  -Xno-param-assertions -Xno-call-assertions -Xno-receiver-assertions \
  -d /tmp/tvvoice_kt_e2e \
  android/AudioFrontend.kt android/AudioTimeline.kt android/FloatDecimator.kt \
  android/ContinuousHandoffBuffer.kt android/WakeDecisionPolicy.kt \
  android/SmartEndpointDetector.kt android/MicroWakeNative.kt \
  e2e-kotlin/WavReader.kt e2e-kotlin/ProductionPipelineReplayTest.kt
java -cp "/tmp/tvvoice_kt_e2e:$(dirname $(dirname $(realpath $(which kotlinc))))/lib/kotlin-stdlib.jar" \
  local.tvvoice.ProductionPipelineReplayTest
```

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Files:** `ProductionPipelineReplayTest.kt`, `WavReader.kt`
<!-- END AUTO-INDEX -->
