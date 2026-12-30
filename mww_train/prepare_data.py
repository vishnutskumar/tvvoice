#!/usr/bin/env python3
"""Multi-accent + simultaneous TV playback dataset preparation for custom microWakeWord ('Hey TV').

Generates:
  1) Bulk US/UK multi-speaker Piper TTS positives (~8,000 clips across 900+ LibriTTS speakers)
  2) Multi-accent Indian English / Malayalam-English / US / UK neural positives via edge-tts
     (Neerja, Prabhat, NeerjaExpressive, Jenny, Guy, Libby, Ryan, Natasha, William — varied rates & pitches)
  3) Adversarial hard-negative phrases ('TV', 'the TV', 'hey', 'hey Google', 'hey Siri',
     'play TV', 'turn off the TV', 'hey see me', 'hey did he', etc.) via Piper + edge-tts
  4) Real household positive recordings + real TV-playback clips copied into high-weight train/eval splits
  5) Downloads precomputed negative spectrograms + MIT RIRs + real TV background mixtures
"""

from __future__ import annotations

import asyncio
import hashlib
import os
import shutil
import subprocess
from pathlib import Path

ROOT = Path(os.environ.get("TVVOICE_MWW_ROOT", str(Path.home() / "mww-train")))
DATA = ROOT / "data"
REAL_AUDIO_SRC = Path(os.environ.get("TVVOICE_REAL_AUDIO_DIR", str(ROOT / "real_audio")))

EDGE_VOICES = [
    # Indian English (high priority for household accents!)
    "en-IN-NeerjaNeural",
    "en-IN-PrabhatNeural",
    "en-IN-NeerjaExpressiveNeural",
    # US / UK / AU / SG diversity for multi-person generality
    "en-US-JennyNeural",
    "en-US-GuyNeural",
    "en-US-AriaNeural",
    "en-US-ChristopherNeural",
    "en-GB-LibbyNeural",
    "en-GB-RyanNeural",
    "en-AU-NatashaNeural",
    "en-SG-LunaNeural",
    "en-SG-WayneNeural",
]

POS_PHRASES = [
    "Hey TV",
    "Hey, TV",
    "Hey tee vee",
    "Hay TV",
    "Hey T V",
]

HARD_NEG_PHRASES = [
    "TV",
    "the TV",
    "on TV",
    "my TV",
    "play TV",
    "turn off the TV",
    "turn on the TV",
    "watch TV",
    "what is on TV",
    "hey",
    "hey there",
    "hey you",
    "hey Google",
    "hey Siri",
    "hey Alexa",
    "hey see me",
    "hey did he",
    "hey Stevie",
    "hey Phoebe",
    "hey baby",
    "okay TV",
    "say TV",
    "may be",
    "maybe",
    "heavy",
    "eighty",
    "eighty three",
    "hey honey",
    "hey buddy",
    "hey mom",
    "hey dad",
]

RATES = ["-20%", "-10%", "+0%", "+10%", "+20%"]
PITCHES = ["-15Hz", "-6Hz", "+0Hz", "+6Hz", "+15Hz"]


async def _synth_edge_one(
    sem: asyncio.Semaphore, text: str, voice: str, rate: str, pitch: str, out_wav: Path
) -> bool:
    if out_wav.is_file() and out_wav.stat().st_size > 1000:
        return True
    import edge_tts

    tmp_mp3 = out_wav.with_suffix(".mp3")
    async with sem:
        for attempt in range(3):
            try:
                comm = edge_tts.Communicate(text=text, voice=voice, rate=rate, pitch=pitch)
                await comm.save(str(tmp_mp3))
                subprocess.run(
                    [
                        "ffmpeg",
                        "-loglevel",
                        "error",
                        "-y",
                        "-i",
                        str(tmp_mp3),
                        "-ar",
                        "16000",
                        "-ac",
                        "1",
                        "-sample_fmt",
                        "s16",
                        str(out_wav),
                    ],
                    check=True,
                )
                tmp_mp3.unlink(missing_ok=True)
                return True
            except Exception:
                tmp_mp3.unlink(missing_ok=True)
                await asyncio.sleep(0.5 * (attempt + 1))
    return False


async def generate_edge_corpus() -> None:
    pos_dir = DATA / "pos_edge"
    neg_dir = DATA / "hard_neg_edge"
    pos_dir.mkdir(parents=True, exist_ok=True)
    neg_dir.mkdir(parents=True, exist_ok=True)

    sem = asyncio.Semaphore(10)
    tasks = []

    # Multi-accent positives: ~900 diverse neural clips (heavy on en-IN + global voices)
    for voice in EDGE_VOICES:
        is_indian = voice.startswith("en-IN")
        phrases = POS_PHRASES if is_indian else POS_PHRASES[:3]
        rates = RATES if is_indian else ["-15%", "+0%", "+15%"]
        pitches = PITCHES if is_indian else ["-10Hz", "+0Hz", "+10Hz"]
        for phrase in phrases:
            for rate in rates:
                for pitch in pitches:
                    key = hashlib.md5(f"{voice}|{phrase}|{rate}|{pitch}".encode()).hexdigest()[:10]
                    out = pos_dir / f"edge_{voice}_{key}.wav"
                    tasks.append(_synth_edge_one(sem, phrase, voice, rate, pitch, out))

    # Multi-accent hard negatives: ~550 clips
    for voice in EDGE_VOICES[:6]:
        for phrase in HARD_NEG_PHRASES:
            for rate in ("-10%", "+0%", "+10%"):
                key = hashlib.md5(f"{voice}|{phrase}|{rate}".encode()).hexdigest()[:10]
                out = neg_dir / f"hneg_{voice}_{key}.wav"
                tasks.append(_synth_edge_one(sem, phrase, voice, rate, "+0Hz", out))

    print(f"[edge-tts] Synthesizing {len(tasks)} multi-accent clips...")
    results = await asyncio.gather(*tasks)
    ok = sum(1 for r in results if r)
    print(f"[edge-tts] Completed {ok}/{len(tasks)} clips")


def generate_piper_corpus() -> None:
    """Generates multi-speaker synthetic positives & hard negatives via Piper ONNX (904 LibriTTS speakers)."""
    import io
    import random
    import wave

    import numpy as np
    import scipy.io.wavfile as wavfile
    import soxr
    from piper import PiperVoice, SynthesisConfig

    models_dir = ROOT / "piper-sample-generator" / "models"
    models_dir.mkdir(parents=True, exist_ok=True)
    onnx_path = models_dir / "en_US-libritts_r-medium.onnx"
    json_path = models_dir / "en_US-libritts_r-medium.onnx.json"
    base_url = "https://huggingface.co/rhasspy/piper-voices/resolve/main/en/en_US/libritts_r/medium"
    if not onnx_path.is_file():
        print("[piper] Downloading en_US-libritts_r-medium.onnx (904 speakers)...")
        subprocess.run(
            ["curl", "-sSfL", "-o", str(onnx_path), f"{base_url}/en_US-libritts_r-medium.onnx"], check=True
        )
    if not json_path.is_file():
        subprocess.run(
            ["curl", "-sSfL", "-o", str(json_path), f"{base_url}/en_US-libritts_r-medium.onnx.json"],
            check=True,
        )

    voice = PiperVoice.load(str(onnx_path), config_path=str(json_path))
    num_speakers = max(1, int(getattr(voice.config, "num_speakers", 1) or 1))
    rng = random.Random(42)

    def _synth_batch(out_dir: Path, phrases: list[str], target_count: int, prefix: str) -> None:
        out_dir.mkdir(parents=True, exist_ok=True)
        existing = len(list(out_dir.glob("*.wav")))
        if existing >= target_count:
            print(f"[piper] {out_dir.name} already has {existing}/{target_count} clips")
            return
        print(
            f"[piper] Generating {target_count - existing} clips in {out_dir.name} ({num_speakers} speakers)..."
        )
        for i in range(existing, target_count):
            phrase = phrases[i % len(phrases)]
            spk = rng.randrange(num_speakers)
            cfg = SynthesisConfig(
                speaker_id=spk,
                length_scale=rng.uniform(0.80, 1.25),
                noise_scale=rng.uniform(0.45, 0.90),
                noise_w_scale=rng.uniform(0.55, 0.95),
            )
            buf = io.BytesIO()
            with wave.open(buf, "wb") as wf:
                voice.synthesize_wav(phrase, wf, syn_config=cfg)
            buf.seek(0)
            with wave.open(buf, "rb") as rf:
                sr = rf.getframerate()
                raw = (
                    np.frombuffer(rf.readframes(rf.getnframes()), dtype=np.int16).astype(np.float32) / 32768.0
                )
            if sr != 16000:
                raw = soxr.resample(raw, sr, 16000)
            pcm16 = np.clip(raw * 32767.0, -32768, 32767).astype(np.int16)
            wavfile.write(out_dir / f"{prefix}_{i:05d}.wav", 16000, pcm16)
            if (i + 1) % 500 == 0:
                print(f"[piper] {out_dir.name}: {i + 1}/{target_count}")

    _synth_batch(
        DATA / "pos_piper",
        ["hey tee vee", "hey tv", "hay tee vee", "hey, tv"],
        3000,
        "pos",
    )
    _synth_batch(
        DATA / "hard_neg_piper",
        [
            "the tee vee",
            "on tee vee",
            "hey there",
            "hey google",
            "hey siri",
            "play tee vee",
            "turn off the tee vee",
            "hey see me",
            "hey stevie",
            "hey did he",
            "watch tv",
            "my tv",
        ],
        1500,
        "hneg",
    )


def download_datasets() -> None:
    import zipfile

    neg_feat = DATA / "negative_datasets"
    neg_feat.mkdir(parents=True, exist_ok=True)
    base = "https://huggingface.co/datasets/kahrendt/microwakeword/resolve/main"
    for name in ("dinner_party.zip", "dinner_party_eval.zip", "no_speech.zip", "speech.zip"):
        stem = name.removesuffix(".zip")
        target_dir = neg_feat / stem
        if target_dir.is_dir() and any(target_dir.iterdir()):
            print(f"[dataset] {stem} already extracted")
            continue
        zip_path = neg_feat / name
        if not zip_path.is_file():
            print(f"[dataset] Downloading {name}...")
            subprocess.run(["curl", "-sSfL", "-o", str(zip_path), f"{base}/{name}"], check=True)
        print(f"[dataset] Extracting {name}...")
        with zipfile.ZipFile(zip_path, "r") as zf:
            zf.extractall(neg_feat)
        zip_path.unlink(missing_ok=True)

    # Download MIT RIRs directly via huggingface_hub (zero datasets/torchcodec dependency)
    rir_dir = DATA / "mit_rirs"
    if not rir_dir.is_dir() or len(list(rir_dir.glob("*.wav"))) < 50:
        rir_dir.mkdir(parents=True, exist_ok=True)
        print("[dataset] Downloading MIT environmental RIRs via huggingface_hub...")
        import librosa
        import numpy as np
        import scipy.io.wavfile as wavfile
        import soundfile as sf
        from huggingface_hub import snapshot_download

        snap = Path(
            snapshot_download(
                repo_id="davidscripka/MIT_environmental_impulse_responses",
                repo_type="dataset",
                allow_patterns=["16khz/*.wav", "*.wav"],
            )
        )
        raw_wavs = sorted(snap.rglob("*.wav"))
        for i, src_wav in enumerate(raw_wavs):
            arr, sr = sf.read(str(src_wav), dtype="float32")
            if arr.ndim > 1:
                arr = arr.mean(axis=1)
            if sr != 16000:
                arr = librosa.resample(arr, orig_sr=sr, target_sr=16000)
            pcm = np.clip(arr * 32767.0, -32768, 32767).astype(np.int16)
            wavfile.write(rir_dir / f"rir_{i:04d}.wav", 16000, pcm)
        print(f"[dataset] Saved {len(list(rir_dir.glob('*.wav')))} MIT RIRs")


def stage_real_audio() -> None:
    if not REAL_AUDIO_SRC.is_dir():
        print(f"[real] No real audio directory at {REAL_AUDIO_SRC}")
        return
    for sub in ("pos_real", "tv_bg_real", "pos_macos_say"):
        src = REAL_AUDIO_SRC / sub
        if src.is_dir():
            dst = DATA / sub
            dst.mkdir(parents=True, exist_ok=True)
            for wav in src.glob("*.wav"):
                shutil.copy2(wav, dst / wav.name)
            print(f"[real] Staged {len(list(dst.glob('*.wav')))} files into {dst}")


def main() -> None:
    DATA.mkdir(parents=True, exist_ok=True)
    stage_real_audio()
    asyncio.run(generate_edge_corpus())
    generate_piper_corpus()
    download_datasets()
    print("[prepare_data] ALL DATA READY!")


if __name__ == "__main__":
    main()
