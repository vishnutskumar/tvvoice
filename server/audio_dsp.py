"""Utterance-level audio normalization and pre-normalization speech activity gating."""

from __future__ import annotations

import numpy as np

SAMPLE_RATE = 16000
FRAME_SAMPLES = 320  # 20ms at 16 kHz
MIN_ACTIVE_FRAMES = 3  # 60ms of speech above noise floor
NOISE_FLOOR_MIN = 0.004
TARGET_RMS = 0.10
MAX_GAIN = 8.0
MIN_GAIN = 0.25
SOFT_KNEE = 0.85
VAD_RETRY_MIN_PRE_NORM_RMS = 0.012


def normalize_utterance(pcm_bytes: bytes) -> tuple[np.ndarray, float]:
    """Decode PCM16 LE, normalize active speech frames to -20 dBFS, and return pre-norm active RMS."""
    if not pcm_bytes:
        return np.zeros(0, dtype=np.float32), 0.0
    audio = np.frombuffer(pcm_bytes, dtype="<i2").astype(np.float32) / 32768.0
    if audio.size == 0:
        return audio, 0.0

    audio = audio - float(np.mean(audio))
    n_frames = audio.size // FRAME_SAMPLES
    if n_frames >= MIN_ACTIVE_FRAMES:
        framed = audio[: n_frames * FRAME_SAMPLES].reshape(n_frames, FRAME_SAMPLES)
        frame_rms = np.sqrt(np.mean(framed * framed, axis=1))
        noise_floor = float(np.percentile(frame_rms, 20))
        active_thresh = max(NOISE_FLOOR_MIN, noise_floor * 2.5)
        active = frame_rms[frame_rms >= active_thresh]
        if active.size >= MIN_ACTIVE_FRAMES:
            pre_norm_active_rms = float(np.percentile(active, 75))
        else:
            pre_norm_active_rms = 0.0
    else:
        overall = float(np.sqrt(np.mean(audio * audio)))
        pre_norm_active_rms = overall if overall >= NOISE_FLOOR_MIN else 0.0

    if pre_norm_active_rms > NOISE_FLOOR_MIN:
        gain = min(MAX_GAIN, max(MIN_GAIN, TARGET_RMS / pre_norm_active_rms))
        audio = audio * gain

    headroom = 1.0 - SOFT_KNEE
    over = np.abs(audio) > SOFT_KNEE
    if np.any(over):
        mag = np.abs(audio[over])
        audio[over] = np.sign(audio[over]) * (SOFT_KNEE + headroom * np.tanh((mag - SOFT_KNEE) / headroom))
    return audio.astype(np.float32, copy=False), pre_norm_active_rms


def should_retry_without_vad(pre_norm_active_rms: float) -> bool:
    """Gate no-VAD Whisper retries on pre-normalization active speech energy, never amplified noise."""
    return pre_norm_active_rms >= VAD_RETRY_MIN_PRE_NORM_RMS
