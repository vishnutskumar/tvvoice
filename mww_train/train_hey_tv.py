#!/usr/bin/env python3
"""Generates augmented microWakeWord RaggedMmap features and trains custom 'Hey TV' on RTX 3060."""

from __future__ import annotations

import os
import subprocess
from pathlib import Path

import yaml

os.environ["TF_FORCE_GPU_ALLOW_GROWTH"] = "true"

ROOT = Path.home() / "mww-train"
DATA = ROOT / "data"
FEATURES = ROOT / "features"
MODEL_OUT = ROOT / "trained_models" / "hey_tv"


def build_features() -> None:
    from microwakeword.audio.augmentation import Augmentation
    from microwakeword.audio.clips import Clips
    from microwakeword.audio.spectrograms import SpectrogramGeneration
    from mmap_ninja.ragged import RaggedMmap

    bg_paths = [str(p) for p in [DATA / "tv_bg_real"] if p.is_dir() and any(p.glob("*.wav"))]
    rir_paths = [str(DATA / "mit_rirs")] if (DATA / "mit_rirs").is_dir() else []

    # Heavy far-field + simultaneous TV-playback augmentation (matches real living room!)
    aug = Augmentation(
        augmentation_duration_s=3.2,
        augmentation_probabilities={
            "SevenBandParametricEQ": 0.15,
            "TanhDistortion": 0.10,
            "PitchShift": 0.15,
            "BandStopFilter": 0.10,
            "AddColorNoise": 0.15,
            "AddBackgroundNoise": 0.80 if bg_paths else 0.0,
            "Gain": 1.0,
            "RIR": 0.65 if rir_paths else 0.0,
        },
        impulse_paths=rir_paths,
        background_paths=bg_paths,
        background_min_snr_db=-8,
        background_max_snr_db=12,
        min_jitter_s=0.195,
        max_jitter_s=0.205,
    )

    def _gen_dataset(name: str, src_dir: Path, repeat_train: int, slide_frames: int = 10) -> None:
        out_base = FEATURES / name
        if (out_base / "testing" / "wakeword_mmap" / "data.ninja").is_file():
            print(f"[features] {name} already generated")
            return
        valid_wavs = (
            [p for p in src_dir.rglob("*.wav") if p.stat().st_size > 1000] if src_dir.is_dir() else []
        )
        if not valid_wavs:
            print(f"[features] Skipping empty {name} ({src_dir})")
            return
        print(f"[features] Generating RaggedMmap for {name} ({len(valid_wavs)} valid WAVs) from {src_dir}...")
        clips = Clips(
            input_directory=str(src_dir),
            file_pattern="*.wav",
            max_clip_duration_s=None,
            remove_silence=False,
            random_split_seed=42,
            split_count=0.1,
        )
        for split_name, split_key, rep in (
            ("training", "train", repeat_train),
            ("validation", "validation", 1),
            ("testing", "test", 1),
        ):
            out_dir = out_base / split_name
            out_dir.mkdir(parents=True, exist_ok=True)
            spec = SpectrogramGeneration(
                clips=clips,
                augmenter=aug,
                slide_frames=slide_frames,
                step_ms=10,
            )
            RaggedMmap.from_generator(
                out_dir=str(out_dir / "wakeword_mmap"),
                sample_generator=spec.spectrogram_generator(split=split_key, repeat=rep),
                batch_size=100,
                verbose=True,
            )

    _gen_dataset("pos_piper", DATA / "pos_piper", repeat_train=2)
    _gen_dataset("pos_edge", DATA / "pos_edge", repeat_train=5)
    # Keep real_hey_tv_1.wav strictly held out from training for honest unseen evaluation!
    _gen_dataset("hard_neg_piper", DATA / "hard_neg_piper", repeat_train=2)
    _gen_dataset("hard_neg_edge", DATA / "hard_neg_edge", repeat_train=3)

    # Ambient TV background negative spectrograms (real living-room TV audio)
    tv_bg = DATA / "tv_bg_real"
    tv_out = FEATURES / "neg_tv_ambient"
    if (
        tv_bg.is_dir()
        and any(tv_bg.glob("*.wav"))
        and not (tv_out / "testing" / "wakeword_mmap" / "data.ninja").is_file()
    ):
        print("[features] Generating ambient TV negative RaggedMmap...")
        clips = Clips(
            input_directory=str(tv_bg),
            file_pattern="*.wav",
            max_clip_duration_s=None,
            remove_silence=False,
            random_split_seed=42,
            split_count=0.2,
        )
        no_aug = Augmentation(
            augmentation_duration_s=3.2,
            augmentation_probabilities={"Gain": 1.0},
            impulse_paths=[],
            background_paths=[],
        )
        for split_name, split_key in (
            ("training", "train"),
            ("validation", "validation"),
            ("testing", "test"),
        ):
            out_dir = tv_out / split_name
            out_dir.mkdir(parents=True, exist_ok=True)
            spec = SpectrogramGeneration(clips=clips, augmenter=no_aug, slide_frames=10, step_ms=10)
            RaggedMmap.from_generator(
                out_dir=str(out_dir / "wakeword_mmap"),
                sample_generator=spec.spectrogram_generator(split=split_key, repeat=2),
                batch_size=50,
                verbose=True,
            )


def write_config() -> Path:
    neg = DATA / "negative_datasets"
    features_cfg = []

    def _add(
        dir_path: Path, sampling_weight: float, penalty_weight: float, truth: bool, trunc: str, name: str
    ) -> None:
        if dir_path.is_dir():
            features_cfg.append(
                {
                    "features_dir": str(dir_path),
                    "sampling_weight": sampling_weight,
                    "penalty_weight": penalty_weight,
                    "truth": truth,
                    "truncation_strategy": trunc,
                    "type": "mmap",
                }
            )
            print(f"[cfg] Added {name}: {dir_path}")

    # Positives (multi-accent weighted strongly toward Indian English + 904 LibriTTS speakers)
    _add(FEATURES / "pos_piper", 2.0, 1.0, True, "truncate_start", "pos_piper")
    _add(FEATURES / "pos_edge", 3.0, 1.0, True, "truncate_start", "pos_edge")

    # Adversarial hard negatives (short 'Hey TV' confusables!)
    _add(FEATURES / "hard_neg_piper", 4.0, 3.0, False, "truncate_start", "hard_neg_piper")
    _add(FEATURES / "hard_neg_edge", 4.0, 3.0, False, "truncate_start", "hard_neg_edge")
    _add(FEATURES / "neg_tv_ambient", 3.0, 3.0, False, "random", "neg_tv_ambient")

    # Ambient negative corpora sized cleanly for the 6 GB WSL2 VM (avoids OOMing WSL2/Codex!)
    _add(neg / "dinner_party", 12.0, 1.0, False, "random", "neg_dinner_party")
    _add(neg / "dinner_party_eval", 0.0, 1.0, False, "split", "neg_dinner_party_eval")

    cfg = {
        "window_step_ms": 10,
        "train_dir": str(MODEL_OUT),
        "features": features_cfg,
        "training_steps": [10000, 6000, 4000],
        "positive_class_weight": [1, 1, 1],
        "negative_class_weight": [20, 25, 30],
        "learning_rates": [0.001, 0.0005, 0.0002],
        "batch_size": 64,
        "time_mask_max_size": [5, 5, 0],
        "time_mask_count": [2, 2, 0],
        "freq_mask_max_size": [5, 5, 0],
        "freq_mask_count": [2, 2, 0],
        "eval_step_interval": 2000,
        "clip_duration_ms": 1500,
        "target_minimization": 0.3,
        "minimization_metric": "ambient_false_positives_per_hour",
        "maximization_metric": "average_viable_recall",
    }
    cfg_path = ROOT / "hey_tv_training_parameters.yaml"
    cfg_path.write_text(yaml.safe_dump(cfg, sort_keys=False))
    return cfg_path


def run_training(cfg_path: Path) -> None:
    py = str(ROOT / ".venv" / "bin" / "python")
    cmd = [
        py,
        "-m",
        "microwakeword.model_train_eval",
        f"--training_config={cfg_path}",
        "--train",
        "1",
        "--restore_checkpoint",
        "0",
        "--test_tf_nonstreaming",
        "0",
        "--test_tflite_nonstreaming",
        "0",
        "--test_tflite_nonstreaming_quantized",
        "0",
        "--test_tflite_streaming",
        "0",
        "--test_tflite_streaming_quantized",
        "1",
        "--use_weights",
        "best_weights",
        "mixednet",
        "--pointwise_filters",
        "64,64,64,64",
        "--repeat_in_block",
        "1,1,1,1",
        "--mixconv_kernel_sizes",
        "[5],[7,11],[9,15],[23]",
        "--residual_connection",
        "0,0,0,0",
        "--first_conv_filters",
        "32",
        "--first_conv_kernel_size",
        "5",
        "--stride",
        "3",
    ]
    print("[train] Launching:", " ".join(cmd))
    subprocess.run(cmd, check=True)


def main() -> None:
    build_features()
    cfg_path = write_config()
    run_training(cfg_path)
    out_tflite = MODEL_OUT / "tflite_stream_state_internal_quant" / "stream_state_internal_quant.tflite"
    print("[train] DONE! Quantized streaming model:", out_tflite, "exists=", out_tflite.is_file())


if __name__ == "__main__":
    main()
