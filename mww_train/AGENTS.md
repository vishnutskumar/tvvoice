# `mww_train/` — Custom `hey_tv.tflite` Wake-Word Training Pipeline

## Scope

- **`prepare_data.py`**: Generates multi-accent neural positives (`edge-tts`), 900+ speaker Piper positives/hard-negatives, MIT environmental RIRs, and precomputed negative spectrograms.
- **`train_hey_tv.py`**: Configures streaming `microWakeWord` MixConv training and quantized INT8 `.tflite` export.
- **`run_mww_pipeline.sh` & `setup_wsl.sh`**: Environment bootstrap and pipeline runners parameterized via `TVVOICE_MWW_ROOT` and `TVVOICE_REAL_AUDIO_DIR`.

## Invariants

- Never commit personal voice recordings (`real_audio/`), generated datasets (`data/`, `features/`), or trained model checkpoints (`trained_models/`, `*.tflite`).
- Never hardcode user home paths (`/Users/...`, `/mnt/c/Users/...`) — always read from environment variables with portable `$HOME` defaults.

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Files:** `prepare_data.py`, `run_mww_pipeline.sh`, `setup_wsl.sh`, `train_hey_tv.py`
<!-- END AUTO-INDEX -->
