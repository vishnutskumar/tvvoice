#!/usr/bin/env bash
set -euo pipefail
export PATH="$HOME/.local/bin:$PATH"
export TF_FORCE_GPU_ALLOW_GROWTH=true

mkdir -p "$HOME/mww-train"
cd "$HOME/mww-train"

if [ ! -d microWakeWord ]; then
  git clone --depth 1 https://github.com/kahrendt/microWakeWord.git
fi
if [ ! -d piper-sample-generator ]; then
  git clone --depth 1 https://github.com/rhasspy/piper-sample-generator.git
fi
if [ ! -d .venv ]; then
  uv venv --python 3.11 .venv
fi

uv pip install --python .venv/bin/python \
  "tensorflow[and-cuda]>=2.18" \
  ai-edge-litert \
  pymicro-features \
  audiomentations \
  datasets \
  mmap_ninja \
  "numpy>=2.0,<2.3" \
  pyyaml \
  webrtcvad-wheels \
  edge-tts \
  soundfile \
  librosa \
  scipy \
  "git+https://github.com/whatsnowplaying/audio-metadata@d4ebb238e6a401bb1a5aaaac60c9e2b3cb30929f"

uv pip install --python .venv/bin/python --no-deps -e ./microWakeWord

# Also install Piper TTS dependencies (torch CUDA + piper-phonemize-cross) for bulk synthetic voices
uv pip install --python .venv/bin/python torch torchaudio piper-phonemize-cross==1.2.1

mkdir -p piper-sample-generator/models
if [ ! -f piper-sample-generator/models/en_US-libritts_r-medium.pt ]; then
  curl -sSfL -o piper-sample-generator/models/en_US-libritts_r-medium.pt \
    https://github.com/rhasspy/piper-sample-generator/releases/download/v2.0.0/en_US-libritts_r-medium.pt
fi

.venv/bin/python - <<'PY'
import tensorflow as tf
import torch
import pymicro_features
import edge_tts
print("TF:", tf.__version__, "GPUs:", tf.config.list_physical_devices("GPU"))
print("Torch:", torch.__version__, "CUDA:", torch.cuda.is_available())
print("pymicro_features & edge_tts OK")
PY
