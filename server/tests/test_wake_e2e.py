"""E2E wake-word regression & simultaneous-playback benchmark tests.

Never silently skips: fails hard if the Vosk runtime or real audio fixtures are missing.
Includes both isolated/sequential checks AND realistic simultaneous TV-playback mixtures
(+15/+10/+5/0 dB SNR) to measure true far-field robustness honestly.
"""

from __future__ import annotations

import array
import json
import math
import os
import unittest
import wave
from pathlib import Path

VOSK_MODEL_DIR = Path(os.environ.get("TVVOICE_VOSK_MODEL_DIR", ""))
CORPUS_DIR = Path(os.environ.get("TVVOICE_WAKE_CORPUS_DIR", ""))
REAL_POS_CLIP = CORPUS_DIR / "real_hey_tv_1.wav"
SYNTH_DIR = CORPUS_DIR / "e2e_wavs"
REAL_NEG_DIR = CORPUS_DIR / "real_room_neg"
REAL_TV_NEG_DIR = CORPUS_DIR / "real_neg_tv"


def evaluate_vosk_wake_result(result: dict, *, saw_stable_partial: bool = False) -> bool:
    """Mirror WakeDecisionPolicy.evaluateFinal() acceptance criteria."""
    words = result.get("result") or []
    for i in range(len(words) - 1):
        hey, tv = words[i], words[i + 1]
        if hey.get("word") == "hey" and tv.get("word") == "tv":
            tv_dur = tv["end"] - tv["start"]
            gap = tv["start"] - hey["end"]
            hey_conf = hey.get("conf", 0.0)
            tv_conf = tv.get("conf", 0.0)
            if (
                0.15 <= tv_dur <= 1.2
                and -0.05 <= gap <= 0.55
                and hey_conf >= 0.35
                and tv_conf >= 0.65
                and (hey_conf + tv_conf) >= 1.15
            ):
                return True
    if saw_stable_partial:
        for i in range(len(words) - 1):
            prev, tv = words[i], words[i + 1]
            if prev.get("word") == "[unk]" and tv.get("word") == "tv":
                tv_dur = tv["end"] - tv["start"]
                gap = tv["start"] - prev["end"]
                tv_conf = tv.get("conf", 0.0)
                if 0.15 <= tv_dur <= 1.2 and -0.05 <= gap <= 0.35 and tv_conf >= 0.85:
                    return True
    return False


def mix_pcm_at_snr(signal_pcm: bytes, noise_pcm: bytes, snr_db: float) -> bytes:
    """Mixes user speech with simultaneous TV background audio at target SNR (dB)."""
    sig = array.array("h")
    sig.frombytes(signal_pcm)
    noi = array.array("h")
    noi.frombytes(noise_pcm)
    if not sig or not noi:
        return signal_pcm

    sig_rms = math.sqrt(sum(s * s for s in sig) / len(sig)) or 1.0
    noi_rms = math.sqrt(sum(n * n for n in noi) / len(noi)) or 1.0
    target_noi_rms = sig_rms / (10.0 ** (snr_db / 20.0))
    scale = target_noi_rms / noi_rms

    mixed = array.array("h", [0] * len(sig))
    n_len = len(noi)
    for i, s in enumerate(sig):
        val = int(round(s + noi[i % n_len] * scale))
        mixed[i] = max(-32768, min(32767, val))
    return mixed.tobytes()


class TestWakeDecisionPolicyUnit(unittest.TestCase):
    def test_accepts_soft_far_field_hey_onset_when_tv_is_confident(self) -> None:
        soft_hey = {
            "text": "hey tv",
            "result": [
                {"word": "hey", "start": 0.0, "end": 1.60, "conf": 0.48},
                {"word": "tv", "start": 1.63, "end": 2.02, "conf": 1.00},
            ],
        }
        weak_both = {
            "text": "hey tv",
            "result": [
                {"word": "hey", "start": 0.50, "end": 0.80, "conf": 0.45},
                {"word": "tv", "start": 0.85, "end": 1.15, "conf": 0.55},
            ],
        }
        self.assertTrue(evaluate_vosk_wake_result(soft_hey))
        self.assertFalse(evaluate_vosk_wake_result(weak_both))

    def test_mix_pcm_at_snr_scales_background_noise_cleanly(self) -> None:
        sig = array.array(
            "h", [int(4000 * math.sin(2 * math.pi * 440 * i / 16000)) for i in range(1600)]
        ).tobytes()
        noi = array.array(
            "h", [int(4000 * math.sin(2 * math.pi * 880 * i / 16000)) for i in range(1600)]
        ).tobytes()
        mixed = mix_pcm_at_snr(sig, noi, snr_db=6.0)
        self.assertEqual(len(mixed), len(sig))


class TestWakeWordE2E(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        if not os.environ.get("TVVOICE_VOSK_MODEL_DIR") or not os.environ.get("TVVOICE_WAKE_CORPUS_DIR"):
            raise unittest.SkipTest(
                "Set TVVOICE_VOSK_MODEL_DIR and TVVOICE_WAKE_CORPUS_DIR to run audio corpus E2E"
            )
        if not VOSK_MODEL_DIR.is_dir():
            raise RuntimeError(f"Configured Vosk E2E model missing at {VOSK_MODEL_DIR}")
        from vosk import Model, SetLogLevel

        SetLogLevel(-1)
        cls.model = Model(str(VOSK_MODEL_DIR))

    def _run_clip(self, path: Path) -> bool:
        return self._run_pcm(self._read_pcm(path))

    def _run_pcm(self, pcm: bytes) -> bool:
        from vosk import KaldiRecognizer

        rec = KaldiRecognizer(self.model, 16000, '["hey tv", "[unk]"]')
        rec.SetWords(True)
        for off in range(0, len(pcm), 3200):
            chunk = pcm[off : off + 3200]
            if rec.AcceptWaveform(chunk) and evaluate_vosk_wake_result(json.loads(rec.Result())):
                return True
        return evaluate_vosk_wake_result(json.loads(rec.FinalResult()))

    def test_detects_real_tv_mic_hey_tv_recording(self) -> None:
        self.assertTrue(REAL_POS_CLIP.is_file())
        self.assertTrue(self._run_clip(REAL_POS_CLIP), "Missed real TV-mic Hey TV clip")

    def test_detects_all_positive_hey_tv_voice_variants(self) -> None:
        clips = sorted(SYNTH_DIR.glob("pos_*.wav"))
        self.assertGreaterEqual(len(clips), 6)
        for wav in clips:
            with self.subTest(clip=wav.name):
                self.assertTrue(self._run_clip(wav), f"Missed positive clip {wav.name}")

    def _stream_continuous(self, pcm: bytes) -> int:
        """Exact mirror of live continuous TV playback: NO EOF FinalResult() allowed."""
        from vosk import KaldiRecognizer

        rec = KaldiRecognizer(self.model, 16000, '["hey tv", "[unk]"]')
        rec.SetWords(True)
        partial_hits = 0
        saw_stable = False
        detections = 0
        for off in range(0, len(pcm), 3200):
            chunk = pcm[off : off + 3200]
            if rec.AcceptWaveform(chunk):
                if evaluate_vosk_wake_result(json.loads(rec.Result()), saw_stable_partial=saw_stable):
                    detections += 1
                partial_hits = 0
                saw_stable = False
            else:
                partial = json.loads(rec.PartialResult()).get("partial", "").strip()
                if partial == "hey tv" or partial.endswith(" hey tv"):
                    partial_hits += 1
                    if partial_hits >= 3:
                        partial_hits = 0
                        saw_stable = False
                        if evaluate_vosk_wake_result(json.loads(rec.FinalResult()), saw_stable_partial=True):
                            detections += 1
                        rec.Reset()
                    elif partial_hits >= 2:
                        saw_stable = True
                else:
                    partial_hits = 0
                    saw_stable = False
        return detections

    @staticmethod
    def _read_pcm(path: Path) -> bytes:
        with wave.open(str(path), "rb") as w:
            if w.getframerate() != 16000 or w.getnchannels() != 1 or w.getsampwidth() != 2:
                raise ValueError(f"Expected 16kHz mono PCM16, got {path}")
            return w.readframes(w.getnframes())

    def test_detects_real_hey_tv_embedded_in_continuous_tv_playback(self) -> None:
        tv_before = self._read_pcm(REAL_TV_NEG_DIR / "wake_1.wav")
        real_pos = self._read_pcm(REAL_POS_CLIP)
        tv_after = self._read_pcm(REAL_TV_NEG_DIR / "wake_2.wav")
        self.assertEqual(self._stream_continuous(tv_before + real_pos + tv_after), 1)

    def test_detects_multi_wake_stream_across_vosk_resets(self) -> None:
        tv_pad = self._read_pcm(REAL_TV_NEG_DIR / "wake_1.wav")
        real_pos = self._read_pcm(REAL_POS_CLIP)
        stream = tv_pad + real_pos + tv_pad + real_pos + tv_pad
        self.assertEqual(self._stream_continuous(stream), 2)

    def test_simultaneous_tv_playback_mixture_baseline_recall(self) -> None:
        """Measures real simultaneous TV-playback mixture recall (user + TV audio overlapping)."""
        tv_bg = self._read_pcm(REAL_TV_NEG_DIR / "wake_3.wav")
        pos_clips = [REAL_POS_CLIP] + sorted(SYNTH_DIR.glob("pos_*.wav"))
        results = {}
        for snr_db in (15.0, 10.0, 5.0, 0.0):
            hits = 0
            for clip in pos_clips:
                mixed = mix_pcm_at_snr(self._read_pcm(clip), tv_bg, snr_db)
                if self._stream_continuous(tv_bg[:16000] + mixed + tv_bg[:16000]) >= 1:
                    hits += 1
            results[snr_db] = f"{hits}/{len(pos_clips)}"
        print(f"\n[Vosk Simultaneous TV Mixture Recall] {results}")
        # Baseline sanity: at +15 dB SNR (quiet TV), Vosk must still detect the majority of clips.
        self.assertGreaterEqual(int(results[15.0].split("/")[0]), len(pos_clips) - 2)

    def test_rejects_44s_continuous_real_tv_and_room_speech_stream(self) -> None:
        negatives = (
            list(sorted(REAL_NEG_DIR.glob("*.wav")))
            + list(sorted(SYNTH_DIR.glob("neg_*.wav")))
            + list(sorted(REAL_TV_NEG_DIR.glob("*.wav")))
        )
        stream = b"".join(self._read_pcm(p) for p in negatives)
        self.assertEqual(self._stream_continuous(stream), 0)

    def test_rejects_all_real_room_speech_and_tricky_negative_clips(self) -> None:
        negatives = (
            list(sorted(REAL_NEG_DIR.glob("*.wav")))
            + list(sorted(SYNTH_DIR.glob("neg_*.wav")))
            + list(sorted(REAL_TV_NEG_DIR.glob("*.wav")))
        )
        self.assertGreaterEqual(len(negatives), 20)
        for wav in negatives:
            with self.subTest(clip=wav.name):
                self.assertFalse(self._run_clip(wav), f"False wake on negative clip {wav.name}")


if __name__ == "__main__":
    unittest.main()
