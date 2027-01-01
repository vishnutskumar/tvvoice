# syntax=docker/dockerfile:1.7
# Cross-platform TV Voice Host Container (linux/amd64, linux/arm64 — Linux, macOS, Windows, Raspberry Pi).
# Automatically uses NVIDIA CUDA when a GPU is passed (docker-compose.gpu.yml), and falls back to CPU int8 otherwise.

FROM node:26-slim AS node-runtime

FROM python:3.12-slim AS runtime

ARG TARGETARCH
# Pre-baked offline Whisper models. Defaults to both GPU (large-v3-turbo) and CPU (small.en) on amd64,
# and CPU-optimized small.en on arm64. Override with --build-arg PRELOAD_ASR_MODELS="tiny.en" for fast CI checks.
ARG PRELOAD_ASR_MODELS=""

LABEL org.opencontainers.image.title="TV Voice Host" \
      org.opencontainers.image.description="Privacy-first cross-platform LAN speech & agent relay for TV Voice" \
      org.opencontainers.image.licenses="MIT"

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    TVVOICE_DATA_DIR=/data \
    TVVOICE_BUNDLED_MODELS_DIR=/opt/tvvoice/models \
    CODEX_HOME=/data/auth/codex \
    TVVOICE_RELAY_HOST=0.0.0.0 \
    TVVOICE_RELAY_PORT=8766 \
    TVVOICE_ASR_HOST=127.0.0.1 \
    TVVOICE_ASR_PORT=8765 \
    TVVOICE_ASR_DEVICE=auto \
    TVVOICE_LANG=en

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates openssl git android-tools-adb libatomic1 \
    && rm -rf /var/lib/apt/lists/*

# Bundle Node.js 22 + all major subscription agent CLIs inside the image so users can pick
# and sign into any tool directly from TV Voice Settings without rebuilding the container.
COPY --from=node-runtime /usr/local/bin/node /usr/local/bin/node
COPY --from=node-runtime /usr/local/lib/node_modules /usr/local/lib/node_modules
RUN ln -sf /usr/local/lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
    && ln -sf /usr/local/lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx \
    && npm install -g --no-audit --no-fund \
      @openai/codex \
      @anthropic-ai/claude-code \
      @google/gemini-cli \
      @github/copilot \
      opencode-ai \
      @xai-official/grok \
      @oh-my-pi/pi-coding-agent \
    && npm cache clean --force

# Install uv for fast, reproducible multi-arch Python dependency installs
COPY --from=ghcr.io/astral-sh/uv:0.6.14 /uv /usr/local/bin/uv

WORKDIR /app

RUN uv pip install --system --no-cache \
    "faster-whisper>=1.1.0" \
    "numpy>=1.26.0" \
    "androidtvremote2>=0.2.0"

# On x86_64 (amd64), include CUDA 12 cuBLAS/cuDNN runtime libs so GPU acceleration works automatically
# when launched with docker-compose.gpu.yml, while still running cleanly on CPU when no GPU is attached.
RUN if [ "$TARGETARCH" = "amd64" ]; then \
      uv pip install --system --no-cache "nvidia-cublas-cu12" "nvidia-cudnn-cu12"; \
    fi

# Pre-download Whisper CTranslate2 models into /opt/tvvoice/models so the container works offline on first start.
RUN mkdir -p /opt/tvvoice/models && python3 -c "import os; from faster_whisper.utils import download_model; \
    raw = os.environ.get('PRELOAD_ASR_MODELS', '').strip(); \
    models = raw.split() if raw else (['small.en', 'large-v3-turbo'] if os.environ.get('TARGETARCH') == 'amd64' else ['small.en']); \
    [print('Preloading', m, '->', download_model(m, output_dir=f'/opt/tvvoice/models/{m}'), flush=True) for m in models]"

COPY targets.json /app/targets.json
COPY server/ /app/server/

RUN groupadd --gid 10001 tvvoice \
    && useradd --uid 10001 --gid 10001 --create-home --shell /usr/sbin/nologin tvvoice \
    && mkdir -p /data/auth/codex /data/models /data/remote_pairings /data/certs \
    && chown -R tvvoice:tvvoice /app /data

USER tvvoice
VOLUME ["/data"]
EXPOSE 8766

HEALTHCHECK --interval=30s --timeout=5s --start-period=120s --retries=3 \
    CMD python3 -c "import ssl, urllib.request; ctx = ssl._create_unverified_context(); urllib.request.urlopen('https://127.0.0.1:8766/health', context=ctx, timeout=3)"

ENTRYPOINT ["python3", "/app/server/docker_entrypoint.py"]
