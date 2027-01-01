"""Host-side subscription login & profile auth manager (device-code OAuth + per-profile .env keys).

Supports TV-initiated sign-in so users can authenticate any installed CLI harness (Codex,
Claude Code, Gemini CLI, GitHub Copilot, Grok CLI, OpenCode, OMP, Antigravity) directly
from the 10-foot TV Settings UI without SSHing into the host.
"""

from __future__ import annotations

import contextlib
import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
import subprocess
import tempfile
import threading
import time
from collections.abc import Iterator
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

try:
    import fcntl
except ImportError:  # Windows
    fcntl = None  # type: ignore[assignment]

from orchestrators import (
    SPEC_BY_ID,
    _data_dir,
    is_tool_installed,
    normalize_orchestrator_name,
    resolve_profile_env,
)

# API key env var name per tool (used when user enters an API key / token from TV Settings).
TOOL_API_KEY_ENV: dict[str, str] = {
    "codex": "OPENAI_API_KEY",
    "claude-code": "ANTHROPIC_API_KEY",
    "antigravity": "GEMINI_API_KEY",
    "gemini-cli": "GEMINI_API_KEY",
    "copilot": "GITHUB_TOKEN",
    "grok": "XAI_API_KEY",
    "cursor": "CURSOR_API_KEY",
    "opencode": "OPENROUTER_API_KEY",
    "omp": "ANTHROPIC_API_KEY",
    "acp": "ACP_API_KEY",
}

# Known device-code / headless login command per CLI tool.
DEVICE_LOGIN_COMMANDS: dict[str, list[str]] = {
    "codex": ["codex", "login", "--device-auth"],
    "claude-code": ["claude", "auth", "login"],
    "antigravity": ["agy", "login"],
    "gemini-cli": ["gemini"],
    "copilot": ["copilot", "login", "--device-code"],
    "grok": ["grok", "login", "--device-auth"],
    "cursor": ["cursor-agent", "login"],
    "opencode": ["opencode", "auth", "login"],
    "omp": ["omp", "login"],
}

URL_RE = re.compile(r"https?://[^\s\"'<>)\]]+")
CODE_RE = re.compile(r"\b([A-Z0-9]{4,5}-[A-Z0-9]{4,5})\b")
ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")


def profile_dir(orchestrator_id: str, profile: str = "default") -> Path:
    norm = normalize_orchestrator_name(orchestrator_id)
    spec = SPEC_BY_ID[norm]
    base = _data_dir() or (Path(__file__).resolve().parent / ".tvvoice_data")
    clean = (profile or "default").strip() or "default"
    if any(ch in clean for ch in ("/", "\\", "..")):
        raise ValueError("Invalid subscription profile name")
    root = base / "auth" / spec.auth_subdir
    return root if clean == "default" else (root / clean)


_PROFILE_IO_LOCK = threading.Lock()


def _atomic_write_secret(target: Path, content: str) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(dir=str(target.parent), prefix=f".{target.name}.", suffix=".tmp")
    tmp_path = Path(tmp_name)
    try:
        try:
            os.chmod(tmp_path, 0o600)
        except OSError:
            pass
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(content)
        tmp_path.replace(target)
    except Exception:
        tmp_path.unlink(missing_ok=True)
        raise


def load_profile_dotenv(orchestrator_id: str, profile: str = "default") -> dict[str, str]:
    """Load the allowlisted KEY=VALUE credential from `<data>/auth/<tool>/<profile>/.env`."""
    norm = normalize_orchestrator_name(orchestrator_id)
    allowed_key = TOOL_API_KEY_ENV.get(norm, "API_KEY")
    env_file = profile_dir(norm, profile) / ".env"
    if not env_file.is_file():
        return {}
    out: dict[str, str] = {}
    try:
        for line in env_file.read_text(encoding="utf-8").splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith("#") or "=" not in stripped:
                continue
            k, v = stripped.split("=", 1)
            k = k.strip()
            v = v.strip()
            if k == allowed_key and v and len(v.splitlines()) == 1:
                out[k] = v
    except OSError:
        return {}
    return out


def save_profile_api_key(orchestrator_id: str, profile: str, api_key: str) -> str:
    """Persist an API key/token for a tool + subscription profile with 0600 permissions."""
    norm = normalize_orchestrator_name(orchestrator_id)
    key_val = api_key.strip()
    if (
        not key_val
        or len(key_val.splitlines()) != 1
        or any(ord(ch) < 32 or ord(ch) == 127 or ch in ("\u0085", "\u2028", "\u2029") for ch in key_val)
    ):
        raise ValueError("API key must be a single non-empty line without control characters")
    env_name = TOOL_API_KEY_ENV.get(norm, "API_KEY")
    pdir = profile_dir(norm, profile)
    with _PROFILE_IO_LOCK:
        env_file = pdir / ".env"
        existing = load_profile_dotenv(norm, profile)
        existing[env_name] = key_val
        lines = [f"{k}={v}" for k, v in sorted(existing.items())]
        _atomic_write_secret(env_file, "\n".join(lines) + "\n")
    HOST_AUTH_MANAGER.cancel_login(norm, profile)
    return env_name


def profile_has_api_key(orchestrator_id: str, profile: str = "default") -> bool:
    norm = normalize_orchestrator_name(orchestrator_id)
    env_key = TOOL_API_KEY_ENV.get(norm, "")
    return bool(
        (profile == "default" and env_key and os.environ.get(env_key, "").strip())
        or load_profile_dotenv(norm, profile)
    )


def profile_auth_env(orchestrator_id: str, profile: str) -> dict[str, str]:
    env = os.environ.copy()
    if profile != "default":
        for key in set(TOOL_API_KEY_ENV.values()):
            env.pop(key, None)
    env.update(resolve_profile_env(orchestrator_id, profile))
    return env


def _read_auth_json(path: Path) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return value if isinstance(value, dict) else {}


def _has_token(value: object, *keys: str) -> bool:
    return isinstance(value, dict) and any(
        isinstance(value.get(key), str) and value[key].strip() for key in keys
    )


def is_profile_signed_in(orchestrator_id: str, profile: str = "default") -> bool:
    """Report local credential evidence without making a billable provider request."""
    norm = normalize_orchestrator_name(orchestrator_id)
    profile = (profile or "default").strip() or "default"
    if profile_has_api_key(norm, profile):
        return True
    pdir = profile_dir(norm, profile)

    if norm == "codex":
        auth = _read_auth_json(pdir / "auth.json")
        return _has_token(auth, "OPENAI_API_KEY") or _has_token(
            auth.get("tokens"), "access_token", "refresh_token"
        )
    if norm == "claude-code":
        auth = _read_auth_json(pdir / ".credentials.json")
        return _has_token(auth.get("claudeAiOauth"), "accessToken", "refreshToken")
    if norm == "copilot":
        tokens = _read_auth_json(pdir / "config.json").get("copilot_tokens")
        return isinstance(tokens, dict) and any(
            isinstance(token, str) and token.strip() for token in tokens.values()
        )
    if norm == "gemini-cli":
        return any(
            _has_token(_read_auth_json(pdir / name), "access_token", "refresh_token")
            for name in (".gemini/oauth_creds.json", "oauth_creds.json")
        )
    if norm == "opencode":
        return any(
            _has_token(entry, "access", "refresh", "key")
            for entry in _read_auth_json(pdir / "opencode/auth.json").values()
        )
    if norm == "omp":
        try:
            with contextlib.closing(
                sqlite3.connect((pdir / "agent.db").resolve().as_uri() + "?mode=ro", uri=True)
            ) as db:
                return (
                    db.execute(
                        "SELECT 1 FROM auth_credentials WHERE disabled_cause IS NULL OR disabled_cause = '' LIMIT 1"
                    ).fetchone()
                    is not None
                )
        except sqlite3.Error:
            return False
    return _has_token(
        _read_auth_json(pdir / "auth.json"),
        "access_token",
        "refresh_token",
        "accessToken",
        "refreshToken",
        "token",
    )


@dataclass
class LoginSession:
    orchestrator: str
    profile: str
    started_at: float = field(default_factory=time.time)
    proc: subprocess.Popen[bytes] | None = None
    verification_url: str = ""
    user_code: str = ""
    output_lines: list[str] = field(default_factory=list)
    finished: bool = False
    returncode: int | None = None
    error: str = ""


class HostAuthManager:
    """Coordinates headless device-code / OAuth login processes and surfaces status to TV Settings."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._sessions: dict[tuple[str, str], LoginSession] = {}
        self._profile_locks: dict[tuple[str, str], threading.Lock] = {}

    def _profile_lock(self, key: tuple[str, str]) -> threading.Lock:
        with self._lock:
            lock = self._profile_locks.get(key)
            if lock is None:
                lock = threading.Lock()
                self._profile_locks[key] = lock
            return lock

    @staticmethod
    def _reap_proc(proc: subprocess.Popen[bytes] | None) -> None:
        if proc is None:
            return
        if proc.poll() is None:
            try:
                proc.terminate()
                proc.wait(timeout=2.0)
            except subprocess.TimeoutExpired:
                try:
                    proc.kill()
                    proc.wait(timeout=1.0)
                except Exception:
                    pass
            except Exception:
                pass
        if proc.stdout is not None:
            try:
                proc.stdout.close()
            except OSError:
                pass

    def cancel_login(self, orchestrator_id: str, profile: str = "default") -> None:
        """Terminate and clear any active device-login session for this tool + profile."""
        norm = normalize_orchestrator_name(orchestrator_id)
        clean_profile = (profile or "default").strip() or "default"
        key = (norm, clean_profile)
        with self._profile_lock(key):
            with self._lock:
                prev = self._sessions.pop(key, None)
            if prev is not None:
                self._reap_proc(prev.proc)

    def start_device_login(self, orchestrator_id: str, profile: str = "default") -> dict[str, Any]:
        norm = normalize_orchestrator_name(orchestrator_id)
        spec = SPEC_BY_ID[norm]
        clean_profile = (profile or "default").strip() or "default"
        if not is_tool_installed(spec):
            raise ValueError(f"{spec.display_name} ('{spec.binary}') is not installed on this host.")

        cmd = DEVICE_LOGIN_COMMANDS.get(norm)
        if not cmd:
            return {
                "mode": "api_key",
                "orchestrator": norm,
                "profile": clean_profile,
                "env_var": TOOL_API_KEY_ENV.get(norm, "API_KEY"),
                "detail": f"{spec.display_name} uses an API key/token for headless host login.",
            }

        pdir = profile_dir(norm, clean_profile)
        pdir.mkdir(parents=True, exist_ok=True)
        env = profile_auth_env(norm, clean_profile)
        env["NO_COLOR"] = "1"
        env["BROWSER"] = "true"

        key = (norm, clean_profile)
        with self._profile_lock(key):
            with self._lock:
                prev = self._sessions.pop(key, None)
            if prev is not None:
                self._reap_proc(prev.proc)

            session = LoginSession(orchestrator=norm, profile=clean_profile)
            try:
                proc = subprocess.Popen(
                    cmd,
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.STDOUT,
                    env=env,
                )
            except OSError as exc:
                raise ValueError(f"Failed to launch login for {spec.display_name}: {exc}") from exc
            session.proc = proc
            with self._lock:
                self._sessions[key] = session

            reader = threading.Thread(target=self._drain_output, args=(session,), daemon=True)
            reader.start()

        # Give the CLI up to 3.5s to emit its verification URL and device code.
        deadline = time.time() + 3.5
        while time.time() < deadline:
            with self._lock:
                if session.verification_url or session.user_code or session.finished:
                    break
            time.sleep(0.15)

        return self.get_status(norm, clean_profile)

    def _drain_output(self, session: LoginSession) -> None:
        proc = session.proc
        if proc is None or proc.stdout is None:
            return
        try:
            for raw_line in iter(proc.stdout.readline, b""):
                text = ANSI_RE.sub("", raw_line.decode("utf-8", errors="replace")).strip()
                if not text:
                    continue
                with self._lock:
                    session.output_lines.append(text)
                    if len(session.output_lines) > 30:
                        session.output_lines = session.output_lines[-30:]
                    if not session.verification_url:
                        m_url = URL_RE.search(text)
                        if m_url:
                            session.verification_url = m_url.group(0).rstrip(".,;")
                    if not session.user_code:
                        m_code = CODE_RE.search(text)
                        if m_code:
                            session.user_code = m_code.group(1)
            rc = proc.wait(timeout=5)
            with self._lock:
                session.finished = True
                session.returncode = rc
        except Exception as exc:
            with self._lock:
                session.finished = True
                session.error = str(exc)

    def get_status(self, orchestrator_id: str, profile: str = "default") -> dict[str, Any]:
        norm = normalize_orchestrator_name(orchestrator_id)
        clean_profile = (profile or "default").strip() or "default"
        signed_in = is_profile_signed_in(norm, clean_profile)
        with self._lock:
            sess = self._sessions.get((norm, clean_profile))
            if sess is None:
                return {
                    "orchestrator": norm,
                    "profile": clean_profile,
                    "signed_in": signed_in,
                    "login_running": False,
                    "verification_url": "",
                    "user_code": "",
                    "env_var": TOOL_API_KEY_ENV.get(norm, "API_KEY"),
                    "detail": "Signed in" if signed_in else "Not signed in yet",
                }
            running = sess.proc is not None and sess.proc.poll() is None
            tail = " | ".join(sess.output_lines[-3:]) if sess.output_lines else ""
            if signed_in and not running:
                detail = "Signed in"
            elif sess.verification_url and sess.user_code:
                detail = f"Open {sess.verification_url} and enter code {sess.user_code}"
            elif sess.verification_url:
                detail = f"Open {sess.verification_url} on your phone or laptop to complete sign-in"
            elif sess.error:
                detail = sess.error
            elif tail:
                detail = tail[:220]
            else:
                detail = "Waiting for sign-in prompt — or enter an API key/token instead"
            return {
                "orchestrator": norm,
                "profile": clean_profile,
                "signed_in": signed_in,
                "login_running": running,
                "verification_url": sess.verification_url,
                "user_code": sess.user_code,
                "env_var": TOOL_API_KEY_ENV.get(norm, "API_KEY"),
                "detail": detail,
            }


PAIRING_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
PAIRING_TTL_SECONDS = 600
PAIRING_MAX_ATTEMPTS = 5
_PAIRING_LOCK = threading.Lock()


def _pairing_file(data_dir: Path | None = None, setup_id: str | None = None) -> Path:
    base = data_dir or _data_dir() or (Path(__file__).resolve().parent / ".tvvoice_data")
    if setup_id is None:
        return base / "pairing_code.json"
    if not isinstance(setup_id, str) or not re.fullmatch(r"[a-f0-9]{32}", setup_id):
        raise PairingExchangeError("Invalid setup request", 422)
    return base / f"setup-code-{setup_id}.json"


def _normalize_pairing_code(raw: str) -> str:
    return re.sub(r"[^A-Z0-9]", "", (raw or "").upper())


def _hash_pairing_code(norm_code: str) -> str:
    return hashlib.sha256(norm_code.encode("utf-8")).hexdigest()


@contextlib.contextmanager
def _pairing_ipc_lock(pfile: Path) -> Iterator[None]:
    """Serialize pairing file read-modify-write across threads AND sibling Docker processes."""
    pfile.parent.mkdir(parents=True, exist_ok=True)
    lock_path = pfile.with_name("pairing_code.lock")
    with _PAIRING_LOCK:
        if fcntl is None:
            yield
            return
        with lock_path.open("a+", encoding="utf-8") as lock_handle:
            fcntl.flock(lock_handle.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                fcntl.flock(lock_handle.fileno(), fcntl.LOCK_UN)


def _write_pairing_record(pfile: Path, record: dict[str, Any]) -> None:
    _atomic_write_secret(pfile, json.dumps(record))


def create_pairing_code(
    data_dir: Path | None = None, ttl_seconds: int = PAIRING_TTL_SECONDS, *, setup_id: str | None = None
) -> str:
    """Mint a short-lived single-use 6-character LAN pairing code (XXX-XXX) stored hashed (0600)."""
    raw = "".join(secrets.choice(PAIRING_ALPHABET) for _ in range(6))
    formatted = f"{raw[:3]}-{raw[3:]}"
    pfile = _pairing_file(data_dir, setup_id)
    record = {
        "code_hash": _hash_pairing_code(raw),
        "expires_at": time.time() + ttl_seconds,
        "attempts_remaining": PAIRING_MAX_ATTEMPTS,
    }
    with _pairing_ipc_lock(pfile):
        if setup_id is not None:
            for previous in pfile.parent.glob("setup-code-*.json"):
                if time.time() - previous.stat().st_mtime > PAIRING_TTL_SECONDS:
                    previous.unlink(missing_ok=True)
        _write_pairing_record(pfile, record)
    return formatted


def discard_setup_pairing_code(data_dir: Path, setup_id: str) -> None:
    pfile = _pairing_file(data_dir, setup_id)
    with _pairing_ipc_lock(pfile):
        pfile.unlink(missing_ok=True)


class PairingExchangeError(ValueError):
    def __init__(self, message: str, status_code: int = 403) -> None:
        super().__init__(message)
        self.status_code = status_code


def exchange_pairing_code(
    submitted_code: str, expected_token: str, data_dir: Path | None = None, *, setup_id: str | None = None
) -> str:
    """Validate and burn a one-time 6-character pairing code, returning the host Bearer token."""
    norm = _normalize_pairing_code(submitted_code)
    if len(norm) != 6:
        raise PairingExchangeError(
            "Enter the 6-character pairing code shown by your host (e.g. K7M-9P2).", 422
        )

    pfile = _pairing_file(data_dir, setup_id)
    with _pairing_ipc_lock(pfile):
        if not pfile.is_file():
            raise PairingExchangeError(
                "No active pairing request on host. Run 'docker compose run --rm tvvoice pair-code' on your host.",
                403,
            )
        try:
            record = json.loads(pfile.read_text(encoding="utf-8"))
        except (OSError, ValueError) as exc:
            raise PairingExchangeError(
                "Pairing state corrupted; generate a fresh code on host.", 500
            ) from exc

        if time.time() > float(record.get("expires_at", 0)):
            pfile.unlink(missing_ok=True)
            raise PairingExchangeError(
                "Pairing code expired. Run 'docker compose run --rm tvvoice pair-code' on your host.",
                410,
            )

        remaining = int(record.get("attempts_remaining", 0))
        if remaining <= 0:
            pfile.unlink(missing_ok=True)
            raise PairingExchangeError(
                "Too many wrong attempts. Run 'docker compose run --rm tvvoice pair-code' for a new code.",
                429,
            )

        expected_hash = str(record.get("code_hash", ""))
        if not hmac.compare_digest(_hash_pairing_code(norm), expected_hash):
            remaining -= 1
            if remaining <= 0:
                pfile.unlink(missing_ok=True)
                raise PairingExchangeError(
                    "Pairing code locked after too many wrong attempts. Generate a new code on host.",
                    429,
                )
            record["attempts_remaining"] = remaining
            _write_pairing_record(pfile, record)
            raise PairingExchangeError(f"Incorrect pairing code ({remaining} attempts remaining).", 403)

        # Burn code immediately on first successful exchange.
        pfile.unlink(missing_ok=True)
        return expected_token


HOST_AUTH_MANAGER = HostAuthManager()
