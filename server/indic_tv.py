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
from planner import PlanningError, ScreenContext
from remote_v2 import RemoteV2DpadExecutor

MAX_JSON_BODY_BYTES = 2_500_000
MIN_PCM_BYTES = 6400
MAX_PCM_BYTES = 384_000
ASR_WATCHDOG_S = 15.0
SOCKET_TIMEOUT_S = 12.0

log = logging.getLogger("tvvoice")
log.setLevel(logging.INFO)
if not log.handlers:
    log.addHandler(
        RotatingFileHandler("transcripts.jsonl", maxBytes=1_000_000, backupCount=2, encoding="utf-8")
    )

asr_lock = threading.Lock()
dialogue_manager = DialogueManager()
dpad_executor = RemoteV2DpadExecutor()
model: WhisperModel | None = None


def expire_stuck_asr() -> None:
    """Only triggered if native CUDA Whisper inference deadlocks; supervisor restarts process."""
    logging.error("Whisper GPU inference hung past %.1fs; exiting for supervisor restart", ASR_WATCHDOG_S)
    os._exit(1)


def _whisper_language() -> str | None:
    raw = os.environ.get("TVVOICE_LANG", "en").strip().lower()
    if raw in ("", "auto", "none"):
        return None
    return raw


def transcribe(pcm_bytes: bytes) -> str:
    """Run normalized Whisper inference serialized on GPU with an inference-only deadlock watchdog."""
    assert model is not None
    audio, pre_norm_active_rms = normalize_utterance(pcm_bytes)
    if audio.size == 0:
        return ""
    lang = _whisper_language()

    with asr_lock:
        watchdog = threading.Timer(ASR_WATCHDOG_S, expire_stuck_asr)
        watchdog.daemon = True
        watchdog.start()
        try:
            segments, _ = model.transcribe(
                audio,
                language=lang,
                beam_size=3,
                temperature=(0.0, 0.2),
                condition_on_previous_text=False,
                vad_filter=True,
                vad_parameters=dict(
                    threshold=0.35,
                    min_speech_duration_ms=120,
                    min_silence_duration_ms=350,
                    speech_pad_ms=250,
                ),
            )
            text = " ".join(s.text.strip() for s in segments if s.no_speech_prob < 0.70 and s.text.strip())
            if not text and should_retry_without_vad(pre_norm_active_rms):
                segments, _ = model.transcribe(
                    audio,
                    language=lang,
                    beam_size=3,
                    temperature=(0.0, 0.2),
                    condition_on_previous_text=False,
                    vad_filter=False,
                )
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


def parse_request_envelope(
    content_type: str,
    body: bytes,
    headers: Any,
) -> tuple[bytes, CapabilityRegistry, str, ScreenContext | None]:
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
        return pcm, registry, session, screen

    if len(body) < MIN_PCM_BYTES or len(body) > MAX_PCM_BYTES or len(body) % 2:
        raise ValueError("Audio size out of bounds")
    try:
        raw_apps = json.loads(base64.b64decode(headers.get("X-TV-Apps", "W10=")))
    except (ValueError, TypeError):
        raw_apps = []
    registry = CapabilityRegistry.from_payload(raw_apps)
    session = str(headers.get("X-Session", ""))[:48]
    return body, registry, session, None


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
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self) -> None:
        if self.path == "/health":
            payload = json.dumps({"status": "ready"}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return
        self._send_json_error(404, "Not found")

    def do_POST(self) -> None:
        if self.path == "/dpad":
            return self._handle_dpad()
        if self.path == "/partial":
            return self._handle_partial()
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
            pcm, registry, session, screen = parse_request_envelope(content_type, body, self.headers)
        except ValueError as err:
            return self._send_json_error(400, str(err))

        self._process_request(pcm, registry, session, screen)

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

    def _process_request(
        self,
        pcm: bytes,
        registry: CapabilityRegistry,
        session: str,
        screen: ScreenContext | None,
    ) -> None:
        try:
            Path("last_capture.pcm").write_bytes(pcm)
        except OSError:
            pass

        start = time.perf_counter()
        try:
            text = transcribe(pcm)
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
        try:
            reply = dialogue_manager.respond(text, registry, session, screen=screen)
            action = reply.action
            action_data = reply.action_data
            question = reply.question
            problem = reply.error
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
            f"speech_ms={speech_ms} route_ms={route_ms} apps={len(registry)} screen={bool(screen)}",
            flush=True,
        )
        response = {
            "text": text,
            "action": action,
            "action_data": action_data,
            "error": problem,
            "question": question,
        }
        log.info(json.dumps(dict(response, time=time.strftime("%Y-%m-%dT%H:%M:%S")), ensure_ascii=False))
        self.wfile.write(json.dumps(response, ensure_ascii=False).encode("utf-8"))


if __name__ == "__main__":
    for path in (Path(sys.prefix) / "Lib/site-packages/nvidia").glob("*/bin"):
        os.environ["PATH"] = str(path) + os.pathsep + os.environ["PATH"]
    startup_deadline = threading.Timer(90, expire_stuck_asr)
    startup_deadline.daemon = True
    startup_deadline.start()
    model = WhisperModel(
        "large-v3-turbo",
        device="cuda",
        compute_type="float16",
        download_root="models",
        local_files_only=True,
    )
    transcribe(bytes(32000))
    startup_deadline.cancel()
    print("Ready", flush=True)
    server = ThreadingHTTPServer(("127.0.0.1", 8765), SpeechHandler)
    server.daemon_threads = True
    server.serve_forever()
