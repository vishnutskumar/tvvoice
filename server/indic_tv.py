"""Local GPU speech-to-text and TV Voice planning server."""

from __future__ import annotations

import base64
import json
import logging
import os
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from logging.handlers import RotatingFileHandler
from pathlib import Path
from typing import Any

from faster_whisper import WhisperModel

from audio_dsp import normalize_utterance, should_retry_without_vad
from capabilities import CapabilityRegistry
from catalog import CatalogError
from dialogue import DialogueManager, evaluate_turn_state
from dpad import Delivery, DpadError, validate_keys
from host_auth import HOST_AUTH_MANAGER, save_profile_api_key
from orchestrators import (
    HOST_API_VERSION,
    HOST_CONFIG_STORE,
    MIN_SUPPORTED_CLIENT_API_VERSION,
    check_client_api_version,
    describe_host_capabilities,
)
from planner import PlanningError, ScreenContext
from remote_v2 import RemoteV2DpadExecutor

MAX_JSON_BODY_BYTES = 2_500_000
MIN_PCM_BYTES = 6400
MAX_PCM_BYTES = 384_000
ASR_WATCHDOG_S = 15.0
SOCKET_TIMEOUT_S = 12.0


def _default_log_path() -> str:
    explicit = os.environ.get("TVVOICE_LOG_PATH", "").strip()
    if explicit:
        return explicit
    data_dir = os.environ.get("TVVOICE_DATA_DIR", "").strip()
    if data_dir:
        Path(data_dir).mkdir(parents=True, exist_ok=True)
        return str(Path(data_dir) / "transcripts.jsonl")
    return "transcripts.jsonl"


log = logging.getLogger("tvvoice")
log.setLevel(logging.INFO)
if not log.handlers:
    log.addHandler(
        RotatingFileHandler(_default_log_path(), maxBytes=1_000_000, backupCount=2, encoding="utf-8")
    )

asr_lock = threading.Lock()
_asr_reload_lock = threading.Lock()
_asr_reload_gen = 0
_asr_reload_worker_running = False
_asr_reload_pending: tuple[int, str, str | None] | None = None
dialogue_manager = DialogueManager()
dpad_executor = RemoteV2DpadExecutor()
model: WhisperModel | None = None
active_asr_device: str = "unknown"
active_asr_model: str = ""
active_asr_status: str = "ready"
active_asr_error: str = ""


def expire_stuck_asr() -> None:
    """Only triggered if native CUDA Whisper inference deadlocks; supervisor restarts process."""
    logging.error("Whisper GPU inference hung past %.1fs; exiting for supervisor restart", ASR_WATCHDOG_S)
    os._exit(1)


def _whisper_language() -> str | None:
    raw = os.environ.get("TVVOICE_LANG", "en").strip().lower()
    if raw in ("", "auto", "none"):
        return None
    return raw


def build_asr_hotwords(registry: CapabilityRegistry | None, max_apps: int = 40) -> str | None:
    """Build dynamic Whisper hotwords from installed TV app labels (zero hardcoded app names)."""
    if registry is None:
        return None
    seen: set[str] = set()
    labels: list[str] = []
    for app in registry.all_apps():
        label = app.label.strip()
        if not label or len(label) > 40:
            continue
        folded = label.casefold()
        if folded in seen:
            continue
        seen.add(folded)
        labels.append(label)
        if len(labels) >= max_apps:
            break
    return ", ".join(labels) if labels else None


def _pcm_to_wav_bytes(pcm_bytes: bytes, sample_rate: int = 16000) -> bytes:
    """Wrap 16-bit mono PCM bytes in a minimal WAV header for OpenAI-compatible STT endpoints."""
    import struct

    data_len = len(pcm_bytes)
    header = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        36 + data_len,
        b"WAVE",
        b"fmt ",
        16,
        1,
        1,
        sample_rate,
        sample_rate * 2,
        2,
        16,
        b"data",
        data_len,
    )
    return header + pcm_bytes


def _transcribe_external_accelerator(pcm_bytes: bytes, hotwords: str | None = None) -> str | None:
    """Delegate transcription to an optional host-side GPU/NPU OpenAI-compatible STT endpoint
    (e.g. mlx-whisper on Apple Silicon ANE/Metal, whisper.cpp on ROCm/Vulkan/CoreML/OpenVINO,
    Hailo/RKNN NPU server, or speaches). Returns None on failure so caller falls back locally."""
    endpoint = os.environ.get("TVVOICE_ASR_ENDPOINT", "").strip()
    if not endpoint:
        return None
    import urllib.request

    boundary = "----TVVoiceAsrBoundary9f3a"
    model_name = active_asr_model or os.environ.get("TVVOICE_ASR_MODEL", "").strip() or "whisper-1"
    lang = _whisper_language()
    wav = _pcm_to_wav_bytes(pcm_bytes)
    parts: list[bytes] = []

    def _add_field(name: str, value: str) -> None:
        parts.append(
            f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n'.encode()
        )

    _add_field("model", model_name)
    if lang:
        _add_field("language", lang)
    if hotwords:
        _add_field("prompt", hotwords)
    parts.append(
        f"--{boundary}\r\n"
        'Content-Disposition: form-data; name="file"; filename="audio.wav"\r\n'
        "Content-Type: audio/wav\r\n\r\n".encode()
        + wav
        + b"\r\n"
    )
    parts.append(f"--{boundary}--\r\n".encode())
    body = b"".join(parts)

    headers = {"Content-Type": f"multipart/form-data; boundary={boundary}"}
    api_key = os.environ.get("TVVOICE_ASR_API_KEY", "").strip()
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"
    req = urllib.request.Request(endpoint, data=body, headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            raw = resp.read().decode("utf-8", errors="replace").strip()
        if not raw:
            return ""
        try:
            parsed = json.loads(raw)
            if isinstance(parsed, dict) and isinstance(parsed.get("text"), str):
                return parsed["text"].strip()
        except ValueError:
            pass
        return raw
    except Exception as exc:
        logging.warning(
            "External accelerator ASR endpoint (%s) failed (%s); falling back locally", endpoint, exc
        )
        return None


def transcribe(pcm_bytes: bytes, hotwords: str | None = None) -> str:
    """Run normalized Whisper inference via host accelerator (or local WhisperModel fallback)."""
    if (
        active_asr_device != "cpu"
        and os.environ.get("TVVOICE_ASR_ENDPOINT", "").strip()
        and len(pcm_bytes) >= MIN_PCM_BYTES
    ):
        ext = _transcribe_external_accelerator(pcm_bytes, hotwords=hotwords)
        if ext is not None:
            return ext

    assert model is not None
    audio, pre_norm_active_rms = normalize_utterance(pcm_bytes)
    if audio.size == 0:
        return ""
    lang = _whisper_language()

    def _run(use_vad: bool) -> list[Any]:
        kwargs: dict[str, Any] = {
            "language": lang,
            "beam_size": 3,
            "temperature": (0.0, 0.2),
            "condition_on_previous_text": False,
            "vad_filter": use_vad,
        }
        if use_vad:
            kwargs["vad_parameters"] = {
                "threshold": 0.35,
                "min_speech_duration_ms": 120,
                "min_silence_duration_ms": 350,
                "speech_pad_ms": 250,
            }
        if hotwords:
            kwargs["hotwords"] = hotwords
        try:
            segs, _ = model.transcribe(audio, **kwargs)
        except TypeError:
            kwargs.pop("hotwords", None)
            segs, _ = model.transcribe(audio, **kwargs)
        return list(segs)

    with asr_lock:
        watchdog = threading.Timer(ASR_WATCHDOG_S, expire_stuck_asr)
        watchdog.daemon = True
        watchdog.start()
        try:
            segments = _run(use_vad=True)
            text = " ".join(s.text.strip() for s in segments if s.no_speech_prob < 0.70 and s.text.strip())
            if not text and should_retry_without_vad(pre_norm_active_rms):
                segments = _run(use_vad=False)
                text = " ".join(
                    s.text.strip() for s in segments if s.no_speech_prob < 0.75 and s.text.strip()
                )
            return text
        finally:
            watchdog.cancel()


def transcribe_partial(pcm_bytes: bytes) -> str:
    """Best-effort greedy GPU preview for live captions & EOU; never blocks final /voice requests."""
    if model is None or len(pcm_bytes) < MIN_PCM_BYTES:
        return ""
    audio, pre_norm_active_rms = normalize_utterance(pcm_bytes)
    if audio.size == 0 or pre_norm_active_rms < 0.004:
        return ""
    if not asr_lock.acquire(blocking=False):
        return ""
    try:
        segments, _ = model.transcribe(
            audio,
            language=_whisper_language(),
            beam_size=1,
            temperature=0.0,
            condition_on_previous_text=False,
            vad_filter=True,
            vad_parameters=dict(threshold=0.35, min_speech_duration_ms=100, min_silence_duration_ms=300),
        )
        return " ".join(s.text.strip() for s in segments if s.no_speech_prob < 0.70 and s.text.strip())
    finally:
        asr_lock.release()


def _clamp_steps(raw: Any, default: int = 1) -> int:
    try:
        if isinstance(raw, bool):
            return default
        val = int(raw)
    except (TypeError, ValueError):
        return default
    return max(1, min(8, val))


def parse_request_envelope(
    content_type: str,
    body: bytes,
    headers: Any,
) -> tuple[bytes, CapabilityRegistry, str, ScreenContext | None, int]:
    """Parse either JSON envelope or legacy raw PCM16 body."""
    ct = (content_type or "").split(";", 1)[0].strip().lower()
    if ct == "application/json":
        try:
            payload = json.loads(body.decode("utf-8"))
        except (UnicodeDecodeError, ValueError) as exc:
            raise ValueError("Invalid JSON request") from exc
        if not isinstance(payload, dict):
            raise ValueError("JSON body must be an object")
        audio_b64 = payload.get("audio_b64", "")
        if not isinstance(audio_b64, str) or not audio_b64:
            raise ValueError("Missing audio_b64")
        try:
            pcm = base64.b64decode(audio_b64, validate=True)
        except (ValueError, TypeError) as exc:
            raise ValueError("Invalid base64 audio") from exc
        if len(pcm) < MIN_PCM_BYTES or len(pcm) > MAX_PCM_BYTES or len(pcm) % 2:
            raise ValueError("Audio size out of bounds")
        registry = CapabilityRegistry.from_payload(payload.get("apps", []))
        session_raw = payload.get("session") or headers.get("X-Session", "")
        session = str(session_raw)[:48] if isinstance(session_raw, str) else ""
        screen = ScreenContext.from_payload(payload.get("screen"))
        max_steps = _clamp_steps(payload.get("max_steps"), default=1)
        return pcm, registry, session, screen, max_steps

    if len(body) < MIN_PCM_BYTES or len(body) > MAX_PCM_BYTES or len(body) % 2:
        raise ValueError("Audio size out of bounds")
    try:
        raw_apps = json.loads(base64.b64decode(headers.get("X-TV-Apps", "W10=")))
    except (ValueError, TypeError):
        raw_apps = []
    registry = CapabilityRegistry.from_payload(raw_apps)
    session = str(headers.get("X-Session", ""))[:48]
    return body, registry, session, None, 1


class SpeechHandler(BaseHTTPRequestHandler):
    timeout = SOCKET_TIMEOUT_S

    def setup(self) -> None:
        # Install socket timeout BEFORE BaseHTTPRequestHandler parses request headers.
        self.request.settimeout(SOCKET_TIMEOUT_S)
        super().setup()

    def _send_json_error(self, status: int, message: str) -> None:
        payload = json.dumps(
            {"text": "", "action": "", "action_data": {}, "error": message, "question": ""}
        ).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("X-TVVoice-API-Version", str(HOST_API_VERSION))
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def _reject_if_incompatible_api(self) -> bool:
        err = check_client_api_version(self.headers.get("X-TVVoice-API-Version"))
        if err is None:
            return False
        payload = json.dumps(
            {
                "text": "",
                "action": "",
                "action_data": {},
                "error": err,
                "question": "",
                "api_version": HOST_API_VERSION,
                "upgrade_required": True,
            }
        ).encode("utf-8")
        self.send_response(426)
        self.send_header("Content-Type", "application/json")
        self.send_header("X-TVVoice-API-Version", str(HOST_API_VERSION))
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
        return True

    def do_GET(self) -> None:
        if self.path == "/health":
            is_authed = self.headers.get("X-TVVoice-Authenticated") == "1"
            health_body: dict[str, Any] = {
                "status": "ready",
                "api_version": HOST_API_VERSION,
                "min_client_api_version": MIN_SUPPORTED_CLIENT_API_VERSION,
            }
            if is_authed:
                cfg = HOST_CONFIG_STORE.resolve_config()
                health_body.update(
                    {
                        "platform": sys.platform,
                        "orchestrator": cfg.name,
                        "model": cfg.model or "",
                        "reasoning_effort": cfg.reasoning_effort,
                        "subscription_profile": cfg.subscription_profile,
                        "asr_device": active_asr_device,
                        "asr_model": active_asr_model,
                    }
                )
            payload = json.dumps(health_body).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("X-TVVoice-API-Version", str(HOST_API_VERSION))
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return
        if self._reject_if_incompatible_api():
            return
        if self.path == "/config":
            payload = json.dumps(
                describe_host_capabilities(
                    asr_device=active_asr_device,
                    asr_model=active_asr_model,
                    asr_status=active_asr_status,
                    asr_error=active_asr_error,
                ),
                ensure_ascii=False,
            ).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return
        if self.path.startswith("/auth/status"):
            from urllib.parse import parse_qs, urlparse

            qs = parse_qs(urlparse(self.path).query)
            cfg = HOST_CONFIG_STORE.resolve_config()
            orch = (qs.get("orchestrator") or [cfg.name])[0]
            prof = (qs.get("profile") or [cfg.subscription_profile])[0]
            try:
                payload = json.dumps(HOST_AUTH_MANAGER.get_status(orch, prof), ensure_ascii=False).encode(
                    "utf-8"
                )
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
            except ValueError as err:
                return self._send_json_error(422, str(err))
            return
        self._send_json_error(404, "Not found")

    def do_POST(self) -> None:
        if self._reject_if_incompatible_api():
            return
        if self.path == "/config":
            return self._handle_config_update()
        if self.path == "/auth/start":
            return self._handle_auth_start()
        if self.path == "/auth/key":
            return self._handle_auth_key()
        if self.path == "/dpad":
            return self._handle_dpad()
        if self.path == "/partial":
            return self._handle_partial()
        if self.path == "/voice/step":
            return self._handle_voice_step()
        if self.path != "/voice":
            return self._send_json_error(404, "Not found")
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            return self._send_json_error(400, "Invalid Content-Length")

        content_type = self.headers.get("Content-Type", "application/octet-stream")
        ct = content_type.split(";", 1)[0].strip().lower()
        max_len = MAX_JSON_BODY_BYTES if ct == "application/json" else MAX_PCM_BYTES
        min_len = 2 if ct == "application/json" else MIN_PCM_BYTES
        if length < min_len or length > max_len:
            return self._send_json_error(400, "Payload size out of bounds")

        try:
            body = self.rfile.read(length)
        except TimeoutError:
            return self._send_json_error(408, "Request body timed out")
        if len(body) != length:
            return self._send_json_error(400, "Incomplete request body")

        try:
            pcm, registry, session, screen, max_steps = parse_request_envelope(
                content_type, body, self.headers
            )
        except ValueError as err:
            return self._send_json_error(400, str(err))

        self._process_request(pcm, registry, session, screen, max_steps=max_steps)

    def _handle_auth_start(self) -> None:
        try:
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
            cfg = HOST_CONFIG_STORE.resolve_config()
            orch = body.get("orchestrator") or cfg.name
            prof = body.get("subscription_profile") or cfg.subscription_profile
            status = HOST_AUTH_MANAGER.start_device_login(orch, prof)
            payload = json.dumps(status, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        except ValueError as err:
            return self._send_json_error(422, str(err))
        except Exception:
            return self._send_json_error(500, "Failed to start host login")

    def _handle_auth_key(self) -> None:
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not (2 <= length <= 8192):
                return self._send_json_error(400, "Invalid payload size")
            body = json.loads(self.rfile.read(length).decode("utf-8"))
            cfg = HOST_CONFIG_STORE.resolve_config()
            orch = body.get("orchestrator") or cfg.name
            prof = body.get("subscription_profile") or cfg.subscription_profile
            api_key = str(body.get("api_key", ""))
            env_name = save_profile_api_key(orch, prof, api_key)
            status = HOST_AUTH_MANAGER.get_status(orch, prof)
            status["saved_env_var"] = env_name
            payload = json.dumps(status, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        except ValueError as err:
            return self._send_json_error(422, str(err))
        except Exception:
            return self._send_json_error(500, "Failed to save host API key")

    def _handle_config_update(self) -> None:
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            return self._send_json_error(400, "Invalid Content-Length")
        if not (2 <= length <= 16384):
            return self._send_json_error(400, "Config payload out of bounds")
        try:
            raw = self.rfile.read(length)
            body = json.loads(raw.decode("utf-8"))
            if not isinstance(body, dict):
                return self._send_json_error(400, "Invalid config payload")
            requested_asr = body.get("asr_model")
            requested_dev = body.get("asr_device")
            wants_asr_reload = (isinstance(requested_asr, str) and requested_asr.strip()) or (
                isinstance(requested_dev, str) and requested_dev.strip()
            )
            # Validate asr_model/asr_device against runtime constraints, but only persist
            # non-ASR fields immediately; ASR fields persist once load_whisper_model succeeds.
            if wants_asr_reload:
                HOST_CONFIG_STORE.validate_asr_update(
                    asr_model=requested_asr,
                    asr_device=requested_dev,
                    verify_runtime=True,
                )
            HOST_CONFIG_STORE.update(
                orchestrator=body.get("orchestrator"),
                model=body.get("model"),
                reasoning_effort=body.get("reasoning_effort"),
                subscription_profile=body.get("subscription_profile"),
                verify_runtime=True,
            )
            if wants_asr_reload:
                schedule_asr_reload(
                    requested_asr.strip()
                    if isinstance(requested_asr, str) and requested_asr.strip()
                    else active_asr_model,
                    requested_dev.strip().lower()
                    if isinstance(requested_dev, str) and requested_dev.strip()
                    else None,
                )
            payload = json.dumps(
                describe_host_capabilities(
                    asr_device=active_asr_device,
                    asr_model=active_asr_model,
                    asr_status=active_asr_status,
                    asr_error=active_asr_error,
                ),
                ensure_ascii=False,
            ).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        except ValueError as err:
            return self._send_json_error(422, str(err))
        except Exception:
            return self._send_json_error(500, "Failed to update host config")

    def _handle_dpad(self) -> None:
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            return self._send_json_error(400, "Invalid Content-Length")
        if not (2 <= length <= 8192):
            return self._send_json_error(400, "Payload size out of bounds")
        try:
            raw = self.rfile.read(length)
            payload = json.loads(raw.decode("utf-8"))
        except (TimeoutError, UnicodeDecodeError, ValueError):
            return self._send_json_error(400, "Invalid JSON request")
        if not isinstance(payload, dict):
            return self._send_json_error(400, "JSON body must be an object")
        client_ip = self.headers.get("X-Client-IP", "")
        try:
            keys = validate_keys(payload.get("keys"))
            receipt = dpad_executor.send(client_ip, keys)
        except DpadError as err:
            return self._send_json_error(
                400 if "Invalid" in str(err) or "Unsupported" in str(err) else 503, str(err)
            )
        print(
            f"dpad_keys={keys} target={client_ip} delivery={receipt.delivery.value} transport={receipt.transport}",
            flush=True,
        )
        ok = receipt.delivery == Delivery.SUBMITTED
        resp = json.dumps(
            {
                "ok": ok,
                "keys": keys,
                "delivery": receipt.delivery.value,
                "transport": receipt.transport,
                "keys_sent": receipt.keys_sent,
                "reason": receipt.reason,
            }
        ).encode("utf-8")
        self.send_response(200 if ok else 503)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(resp)))
        self.end_headers()
        self.wfile.write(resp)

    def _handle_partial(self) -> None:
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            return self._send_json_error(400, "Invalid Content-Length")
        if not (2 <= length <= MAX_JSON_BODY_BYTES):
            return self._send_json_error(400, "Payload size out of bounds")
        try:
            raw = self.rfile.read(length)
            payload = json.loads(raw.decode("utf-8"))
            audio_b64 = payload.get("audio_b64", "") if isinstance(payload, dict) else ""
            pcm = (
                base64.b64decode(audio_b64, validate=True)
                if isinstance(audio_b64, str) and audio_b64
                else b""
            )
        except (TimeoutError, UnicodeDecodeError, ValueError, TypeError):
            return self._send_json_error(400, "Invalid partial payload")
        if len(pcm) > MAX_PCM_BYTES or len(pcm) % 2:
            return self._send_json_error(400, "Audio size out of bounds")
        try:
            text = transcribe_partial(pcm)
        except Exception:
            text = ""
        state = evaluate_turn_state(text)
        resp = json.dumps({"text": text, "state": state}, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(resp)))
        self.end_headers()
        self.wfile.write(resp)

    def _handle_voice_step(self) -> None:
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            return self._send_json_error(400, "Invalid Content-Length")
        if not (2 <= length <= MAX_JSON_BODY_BYTES):
            return self._send_json_error(400, "Payload size out of bounds")
        try:
            raw = self.rfile.read(length)
            payload = json.loads(raw.decode("utf-8"))
        except (TimeoutError, UnicodeDecodeError, ValueError):
            return self._send_json_error(400, "Invalid JSON request")
        if not isinstance(payload, dict):
            return self._send_json_error(400, "JSON body must be an object")

        transcript = payload.get("transcript", "")
        if not isinstance(transcript, str) or not transcript.strip() or len(transcript) > 500:
            return self._send_json_error(400, "Invalid transcript")
        transcript = transcript.strip()

        max_steps = _clamp_steps(payload.get("max_steps"), default=4)
        step = _clamp_steps(payload.get("step"), default=2)
        if step > max_steps:
            return self._send_json_error(400, "Step exceeds max_steps")

        registry = CapabilityRegistry.from_payload(payload.get("apps", []))
        session_raw = payload.get("session") or self.headers.get("X-Session", "")
        session = str(session_raw)[:48] if isinstance(session_raw, str) else ""
        screen = ScreenContext.from_payload(payload.get("screen"))

        raw_history = payload.get("history", [])
        clean_history: list[dict[str, Any]] = []
        if isinstance(raw_history, list):
            for entry in raw_history[-12:]:
                if not isinstance(entry, dict):
                    continue
                clean_history.append(
                    {
                        "step": _clamp_steps(entry.get("step"), default=1),
                        "action": str(entry.get("action", ""))[:120],
                        "ok": bool(entry.get("ok", True)),
                        "error": str(entry.get("error", ""))[:160],
                    }
                )

        media_playing = bool(payload.get("media_playing", False))
        stuck_hint = bool(payload.get("stuck_hint", False))

        action = ""
        action_data: dict[str, Any] = {}
        question = ""
        problem = ""
        done = True
        wait_ms = 0
        summary = ""
        start = time.perf_counter()
        try:
            reply = dialogue_manager.step(
                transcript,
                registry,
                session,
                screen,
                step=step,
                max_steps=max_steps,
                history=clean_history,
                media_playing=media_playing,
                stuck_hint=stuck_hint,
            )
            action = reply.action
            action_data = reply.action_data
            question = reply.question
            problem = reply.error
            done = reply.done
            wait_ms = reply.wait_ms
            summary = reply.summary
        except PlanningError as error:
            problem = str(error)
        except CatalogError:
            problem = "Catalog unavailable"
        except Exception:
            logging.exception("Agent step routing failed")
            problem = "TV service error"

        step_ms = int((time.perf_counter() - start) * 1000)
        print(
            f"step={step}/{max_steps} step_ms={step_ms} apps={len(registry)} screen={bool(screen)} done={done}",
            flush=True,
        )
        response = {
            "text": transcript,
            "action": action,
            "action_data": action_data,
            "error": problem,
            "question": question,
            "done": done,
            "wait_ms": wait_ms,
            "summary": summary,
        }
        log.info(json.dumps(dict(response, time=time.strftime("%Y-%m-%dT%H:%M:%S")), ensure_ascii=False))
        encoded = json.dumps(response, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("X-TVVoice-API-Version", str(HOST_API_VERSION))
        self.send_header("Content-Length", str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)

    def _process_request(
        self,
        pcm: bytes,
        registry: CapabilityRegistry,
        session: str,
        screen: ScreenContext | None,
        *,
        max_steps: int = 1,
    ) -> None:
        try:
            Path("last_capture.pcm").write_bytes(pcm)
        except OSError:
            pass

        start = time.perf_counter()
        hotwords = build_asr_hotwords(registry)
        try:
            text = transcribe(pcm, hotwords=hotwords)
        except Exception:
            logging.exception("Transcription failed")
            return self._send_json_error(503, "Speech recognition unavailable")
        decoded = time.perf_counter()

        # Stream X-Transcript header immediately so the TV displays heard text while routing runs.
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("X-Transcript", base64.b64encode(text.encode("utf-8")).decode("ascii"))
        self.end_headers()
        self.wfile.flush()

        action = ""
        action_data: dict[str, Any] = {}
        question = ""
        problem = ""
        done = True
        wait_ms = 0
        summary = ""
        try:
            reply = dialogue_manager.respond(text, registry, session, screen=screen, max_steps=max_steps)
            action = reply.action
            action_data = reply.action_data
            question = reply.question
            problem = reply.error
            done = reply.done
            wait_ms = reply.wait_ms
            summary = reply.summary
        except PlanningError as error:
            problem = str(error)
        except CatalogError:
            problem = "Catalog unavailable"
        except Exception:
            logging.exception("Routing failed")
            problem = "TV service error"

        speech_ms = int((decoded - start) * 1000)
        route_ms = int((time.perf_counter() - decoded) * 1000)
        print(
            f"speech_ms={speech_ms} route_ms={route_ms} apps={len(registry)} screen={bool(screen)} max_steps={max_steps} done={done}",
            flush=True,
        )
        response = {
            "text": text,
            "action": action,
            "action_data": action_data,
            "error": problem,
            "question": question,
            "done": done,
            "wait_ms": wait_ms,
            "summary": summary,
        }
        log.info(json.dumps(dict(response, time=time.strftime("%Y-%m-%dT%H:%M:%S")), ensure_ascii=False))
        self.wfile.write(json.dumps(response, ensure_ascii=False).encode("utf-8"))


def resolve_asr_config(device_override: str | None = None) -> dict[str, Any]:
    """Resolve cross-platform Whisper device, compute type, model, and cache directory."""
    saved_dev = HOST_CONFIG_STORE.saved_asr_device()
    raw_device = (
        (device_override or saved_dev or os.environ.get("TVVOICE_ASR_DEVICE", "auto")).strip().lower()
    )
    if raw_device in ("auto", "gpu"):
        try:
            import ctranslate2

            device = "cuda" if ctranslate2.get_cuda_device_count() > 0 else "cpu"
        except Exception:
            device = "cpu"
    else:
        device = raw_device

    default_compute = "float16" if device == "cuda" else "int8"
    compute_type = os.environ.get("TVVOICE_ASR_COMPUTE", "").strip() or default_compute
    default_model = "large-v3-turbo" if device == "cuda" else "small.en"
    saved_model = HOST_CONFIG_STORE.saved_asr_model()
    model_name = saved_model or os.environ.get("TVVOICE_ASR_MODEL", "").strip() or default_model

    data_dir = os.environ.get("TVVOICE_DATA_DIR", "").strip()
    default_models = str(Path(data_dir) / "models") if data_dir else "models"
    models_dir = os.environ.get("TVVOICE_MODELS_DIR", "").strip() or default_models
    local_only = os.environ.get("TVVOICE_ASR_LOCAL_ONLY", "").strip().lower() in ("1", "true", "yes")
    return {
        "model_name": model_name,
        "requested_device": raw_device,
        "device": device,
        "compute_type": compute_type,
        "download_root": models_dir,
        "local_files_only": local_only,
    }


def _safe_contained_model_dir(root_dir: str, model_name: str) -> Path | None:
    if not root_dir or not model_name:
        return None
    if Path(model_name).is_absolute() or model_name.startswith(("/", "\\")) or ".." in Path(model_name).parts:
        return None
    base = Path(root_dir).resolve()
    candidate = (base / model_name).resolve()
    if not candidate.is_relative_to(base):
        return None
    return candidate


def _resolve_model_source(model_name: str, models_dir: str) -> tuple[str, bool]:
    """Use pre-baked container model directory offline when present, else cache in models_dir."""
    bundled_root = os.environ.get("TVVOICE_BUNDLED_MODELS_DIR", "").strip()
    candidate = _safe_contained_model_dir(bundled_root, model_name)
    if candidate is not None and (candidate / "model.bin").is_file():
        return str(candidate), True
    direct = _safe_contained_model_dir(models_dir, model_name)
    if direct is not None and (direct / "model.bin").is_file():
        return str(direct), True
    return model_name, False


def load_whisper_model(cfg: dict[str, Any]) -> tuple[WhisperModel, str, str]:
    """Load WhisperModel with bundled-model lookup and automatic CUDA-to-CPU fallback."""
    requested_device = (
        str(cfg.get("requested_device") or os.environ.get("TVVOICE_ASR_DEVICE", "auto")).strip().lower()
    )
    explicit_model = os.environ.get("TVVOICE_ASR_MODEL", "").strip()
    src, is_bundled = _resolve_model_source(str(cfg["model_name"]), str(cfg["download_root"]))
    try:
        loaded = WhisperModel(
            src,
            device=cfg["device"],
            compute_type=cfg["compute_type"],
            download_root=cfg["download_root"],
            local_files_only=True if is_bundled else cfg["local_files_only"],
        )
        return loaded, str(cfg["device"]), str(cfg["model_name"])
    except Exception as exc:
        if requested_device != "auto" or cfg["device"] == "cpu":
            raise
        fallback_model = explicit_model or "small.en"
        fb_src, fb_bundled = _resolve_model_source(fallback_model, str(cfg["download_root"]))
        logging.warning(
            "CUDA Whisper initialization failed (%s); falling back to CPU int8 (%s)",
            exc,
            fallback_model,
        )
        loaded = WhisperModel(
            fb_src,
            device="cpu",
            compute_type="int8",
            download_root=cfg["download_root"],
            local_files_only=True if fb_bundled else cfg["local_files_only"],
        )
        return loaded, "cpu", fallback_model


def _asr_reload_loop() -> None:
    global model, active_asr_device, active_asr_model, active_asr_status, active_asr_error
    global _asr_reload_worker_running, _asr_reload_pending
    while True:
        with _asr_reload_lock:
            job = _asr_reload_pending
            if job is None:
                _asr_reload_worker_running = False
                return
            _asr_reload_pending = None
        my_gen, target_model, requested_dev = job
        try:
            cfg = resolve_asr_config(device_override=requested_dev)
            cfg["model_name"] = target_model
            print(f"Hot-swapping Whisper model to {target_model} (device={cfg['device']})...", flush=True)
            loaded, dev, loaded_name = load_whisper_model(cfg)
            with _asr_reload_lock:
                if my_gen != _asr_reload_gen:
                    print(f"Ignoring superseded Whisper hot-swap gen={my_gen} ({loaded_name})", flush=True)
                    continue
                with asr_lock:
                    model = loaded
                    active_asr_device = dev
                    active_asr_model = loaded_name
                    active_asr_status = "ready"
                    active_asr_error = ""
                HOST_CONFIG_STORE.update(
                    asr_model=loaded_name,
                    asr_device=requested_dev if requested_dev is not None else None,
                    verify_runtime=False,
                )
            print(f"Hot-swap complete: {loaded_name} on {dev}", flush=True)
        except Exception as exc:
            logging.exception("Failed to hot-swap Whisper model to %s", target_model)
            with _asr_reload_lock:
                if my_gen != _asr_reload_gen:
                    continue
                active_asr_status = "error"
                active_asr_error = (
                    f"Could not load '{target_model}' on {requested_dev or active_asr_device}: {exc}"
                )


def schedule_asr_reload(new_model_name: str, new_device: str | None = None) -> None:
    """Hot-swap the Whisper model/device on a serialized, coalescing worker with generation safety."""
    global active_asr_status, active_asr_error, _asr_reload_gen
    global _asr_reload_worker_running, _asr_reload_pending
    target_model = new_model_name or active_asr_model
    with _asr_reload_lock:
        in_flight = _asr_reload_worker_running or active_asr_status.startswith("loading:")
        if (
            not in_flight
            and target_model == active_asr_model
            and (new_device is None or new_device == active_asr_device)
        ):
            return
        _asr_reload_gen += 1
        my_gen = _asr_reload_gen
        if target_model == active_asr_model and (new_device is None or new_device == active_asr_device):
            _asr_reload_pending = None
            active_asr_status = "ready"
            active_asr_error = ""
            HOST_CONFIG_STORE.update(
                asr_model=active_asr_model,
                asr_device=new_device if new_device is not None else None,
                verify_runtime=False,
            )
            return
        active_asr_status = f"loading:{target_model}"
        active_asr_error = ""
        _asr_reload_pending = (my_gen, target_model, new_device)
        if not _asr_reload_worker_running:
            _asr_reload_worker_running = True
            threading.Thread(target=_asr_reload_loop, name="TVAsrHotSwap", daemon=True).start()


if __name__ == "__main__":
    for path in (Path(sys.prefix) / "Lib/site-packages/nvidia").glob("*/bin"):
        os.environ["PATH"] = str(path) + os.pathsep + os.environ["PATH"]
    cfg = resolve_asr_config()
    Path(cfg["download_root"]).mkdir(parents=True, exist_ok=True)
    startup_timeout = 300 if not cfg["local_files_only"] else 90
    startup_deadline = threading.Timer(startup_timeout, expire_stuck_asr)
    startup_deadline.daemon = True
    startup_deadline.start()
    print(
        f"Loading Whisper model={cfg['model_name']} device={cfg['device']} compute={cfg['compute_type']}",
        flush=True,
    )
    model, active_asr_device, active_asr_model = load_whisper_model(cfg)
    transcribe(bytes(32000))
    startup_deadline.cancel()
    bind_host = os.environ.get("TVVOICE_ASR_HOST", "127.0.0.1")
    bind_port = int(os.environ.get("TVVOICE_ASR_PORT", "8765"))
    print(
        f"Ready on {bind_host}:{bind_port} (device={active_asr_device} model={active_asr_model})",
        flush=True,
    )
    server = ThreadingHTTPServer((bind_host, bind_port), SpeechHandler)
    server.daemon_threads = True
    server.serve_forever()
