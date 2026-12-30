#!/usr/bin/env bash
set -euo pipefail
export PATH="$HOME/.local/bin:$PATH"
export TF_FORCE_GPU_ALLOW_GROWTH=true
export TORCH_FORCE_NO_WEIGHTS_ONLY_LOAD=1
export PYTHONUNBUFFERED=1

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
MWW_ROOT="${TVVOICE_MWW_ROOT:-$HOME/mww-train}"

cd "$MWW_ROOT"
.venv/bin/python "$SCRIPT_DIR/prepare_data.py"
.venv/bin/python "$SCRIPT_DIR/train_hey_tv.py"
