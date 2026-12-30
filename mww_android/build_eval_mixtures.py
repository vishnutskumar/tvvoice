#!/usr/bin/env python3
"""Builds realistic simultaneous TV-playback mixture WAVs for honest microWakeWord evaluation.

Creates unseen +15/+10/+5/0/-5 dB mixtures of real_hey_tv_1.wav & multi-voice positives
overlapping real TV playback audio, plus continuous negative streams, so we can run the
exact ARMv7 C++ mww_runner binary on the TCL TV to calibrate probability_cutoff empirically.
"""

from __future__ import annotations

import array
import math
import os
import wave
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
CORPUS_DIR = Path(os.environ.get("TVVOICE_WAKE_CORPUS_DIR", str(SCRIPT_DIR / "corpus")))
OUT_DIR = Path(os.environ.get("TVVOICE_EVAL_OUT_DIR", str(SCRIPT_DIR / "eval_wavs")))
REAL_POS = CORPUS_DIR / "real_hey_tv_1.wav"
SYNTH_DIR = CORPUS_DIR / "e2e_wavs"
REAL_TV_NEG = CORPUS_DIR / "real_neg_tv"
REAL_ROOM_NEG = CORPUS_DIR / "real_room_neg"


def read_pcm16(path: Path) -> bytes:
    with wave.open(str(path), "rb") as w:
        assert w.getframerate() == 16000 and w.getnchannels() == 1 and w.getsampwidth() == 2
        return w.readframes(w.getnframes())


def write_pcm16(path: Path, pcm: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(pcm)


def active_rms(samples: array.array) -> float:
    # Compute RMS on top 30% energy frames so leading/trailing silence doesn't skew SNR!
    frame = 320  # 20ms
    energies = []
    for off in range(0, len(samples) - frame + 1, frame):
        seg = samples[off : off + frame]
        energies.append(sum(s * s for s in seg) / frame)
    if not energies:
        return 1.0
    energies.sort(reverse=True)
    top = energies[: max(1, len(energies) // 3)]
    return math.sqrt(sum(top) / len(top)) or 1.0


def mix_at_active_snr(sig_pcm: bytes, noise_pcm: bytes, snr_db: float) -> bytes:
    sig = array.array("h")
    sig.frombytes(sig_pcm)
    noi = array.array("h")
    noi.frombytes(noise_pcm)
    s_rms = active_rms(sig)
    n_rms = active_rms(noi)
    target_n = s_rms / (10.0 ** (snr_db / 20.0))
    scale = target_n / n_rms
    out = array.array("h", [0] * len(sig))
    n_len = len(noi)
    for i, s in enumerate(sig):
        v = int(round(s + noi[i % n_len] * scale))
        out[i] = max(-32768, min(32767, v))
    return out.tobytes()


def main() -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    tv_bg = read_pcm16(REAL_TV_NEG / "wake_3.wav")
    real_pos = read_pcm16(REAL_POS)

    # 1) Held-out unseen real TV-mic clip clean + simultaneous TV mixtures
    write_pcm16(OUT_DIR / "pos_real_clean.wav", real_pos)
    for snr in (15, 10, 5, 0, -5):
        mixed = mix_at_active_snr(real_pos, tv_bg, float(snr))
        write_pcm16(OUT_DIR / f"pos_real_snr{snr:+d}.wav", tv_bg[:16000] + mixed + tv_bg[:16000])

    # 2) Multi-voice synthetic positives at +5 dB and 0 dB simultaneous TV playback
    for wav in sorted(SYNTH_DIR.glob("pos_*.wav")):
        pcm = read_pcm16(wav)
        write_pcm16(OUT_DIR / f"{wav.stem}_clean.wav", pcm)
        write_pcm16(
            OUT_DIR / f"{wav.stem}_snr+0.wav",
            tv_bg[:16000] + mix_at_active_snr(pcm, tv_bg, 0.0) + tv_bg[:16000],
        )

    # 3) Continuous 44s negative stream (real TV playback + real room speech + tricky negatives)
    neg_parts = []
    for p in sorted(REAL_TV_NEG.glob("*.wav")):
        neg_parts.append(read_pcm16(p))
    for p in sorted(REAL_ROOM_NEG.glob("*.wav")):
        neg_parts.append(read_pcm16(p))
    for p in sorted(SYNTH_DIR.glob("neg_*.wav")):
        neg_parts.append(read_pcm16(p))
    write_pcm16(OUT_DIR / "neg_continuous_44s.wav", b"".join(neg_parts))

    files = sorted(OUT_DIR.glob("*.wav"))
    print(f"Prepared {len(files)} evaluation WAVs in {OUT_DIR}")


if __name__ == "__main__":
    main()
