"""Production Android TV Remote Protocol v2 (ATVR2) D-pad executor (zero runtime ADB).

Architecture:
- Single dedicated asyncio event loop thread bridging synchronous HTTP handlers cleanly.
- Persistent authenticated TLS sessions per enrolled TV IP / identity.
- Pins and verifies the TV's TLS peer certificate SHA-256 fingerprint observed during pairing
  (hardening androidtvremote2's default CERT_NONE behavior).
- Strict delivery semantics (NOT_SENT / SUBMITTED / UNKNOWN): never blindly replays 'enter'
  after an ambiguous socket drop!
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import os
import socket
import ssl
import threading
from collections.abc import Callable
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Protocol

from dpad import (
    ATVR2_KEY_NAMES,
    KEY_DELAY_S,
    Delivery,
    DeliveryReceipt,
    DpadError,
    validate_keys,
    validate_target_ip,
)

ATVR2_CONTROL_PORT = 6466
ATVR2_PAIR_PORT = 6467


@dataclass(frozen=True)
class PairingRecord:
    tv_id: str
    host: str
    certfile: str
    keyfile: str
    peer_fingerprint: str = ""


class PairingStore(Protocol):
    def get_by_host(self, host: str) -> PairingRecord | None: ...
    def save(self, record: PairingRecord) -> None: ...


class JsonPairingStore:
    """Durable per-TV Remote v2 pairing & pinned TLS fingerprint store."""

    def __init__(self, store_dir: Path) -> None:
        self._dir = Path(store_dir)
        self._index_path = self._dir / "pairings.json"
        self._lock = threading.Lock()

    def _load(self) -> dict[str, dict[str, Any]]:
        if not self._index_path.is_file():
            return {}
        try:
            data = json.loads(self._index_path.read_text(encoding="utf-8"))
            return data if isinstance(data, dict) else {}
        except (OSError, ValueError):
            return {}

    def _write(self, data: dict[str, dict[str, Any]]) -> None:
        self._dir.mkdir(parents=True, exist_ok=True)
        tmp = self._index_path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, indent=2, sort_keys=True), encoding="utf-8")
        tmp.replace(self._index_path)

    def _resolve_cert_path(self, raw_path: str) -> str:
        p = Path(raw_path)
        if p.is_file():
            return str(p)
        # Support migrating pairings.json across hosts/containers (e.g., Windows -> Docker /data).
        basename = raw_path.replace("\\", "/").rsplit("/", 1)[-1]
        candidate = self._dir / basename
        if candidate.is_file():
            return str(candidate)
        return raw_path

    def get_by_host(self, host: str) -> PairingRecord | None:
        with self._lock:
            entries = self._load()
            for item in entries.values():
                if item.get("host") == host:
                    return PairingRecord(
                        tv_id=str(item["tv_id"]),
                        host=str(item["host"]),
                        certfile=self._resolve_cert_path(str(item["certfile"])),
                        keyfile=self._resolve_cert_path(str(item["keyfile"])),
                        peer_fingerprint=str(item.get("peer_fingerprint", "")),
                    )
        return None

    def save(self, record: PairingRecord) -> None:
        with self._lock:
            entries = self._load()
            entries[record.tv_id] = asdict(record)
            self._write(entries)


def fetch_peer_cert_sha256(host: str, port: int = ATVR2_CONTROL_PORT, timeout: float = 3.0) -> str:
    """Fetches the DER-encoded TLS peer certificate SHA-256 hex digest from the TV."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    with socket.create_connection((host, port), timeout=timeout) as raw_sock:
        with ctx.wrap_socket(raw_sock, server_hostname=host) as tls_sock:
            der = tls_sock.getpeercert(binary_form=True)
            if not der:
                raise DpadError("TV did not present a TLS certificate")
            return hashlib.sha256(der).hexdigest()


class RemoteSession(Protocol):
    """Testable transport seam wrapping androidtvremote2.AndroidTVRemote."""

    async def async_connect(self) -> None: ...
    def is_connected(self) -> bool: ...
    def send_key_command(self, key_name: str) -> None: ...
    def disconnect(self) -> None: ...


class _AndroidTVRemoteAdapter:
    """Production adapter over androidtvremote2.AndroidTVRemote."""

    def __init__(self, record: PairingRecord, client_name: str = "TV Voice") -> None:
        from androidtvremote2 import AndroidTVRemote

        self._record = record
        self._remote = AndroidTVRemote(
            client_name=client_name,
            certfile=record.certfile,
            keyfile=record.keyfile,
            host=record.host,
            loop=asyncio.get_running_loop(),
            enable_ime=False,
        )
        self._available = False
        self._remote.add_is_available_updated_callback(self._on_available)

    def _on_available(self, available: bool) -> None:
        self._available = bool(available)

    async def async_connect(self) -> None:
        await self._remote.async_connect()
        if self._record.peer_fingerprint:
            # Verify the live TLS peer certificate on the actual Remote v2 transport.
            iface = getattr(self._remote, "_remote_message_interface", None)
            transport = getattr(iface, "_transport", None) if iface is not None else None
            ssl_obj = transport.get_extra_info("ssl_object") if transport is not None else None
            der = ssl_obj.getpeercert(binary_form=True) if ssl_obj is not None else None
            if not der:
                self.disconnect()
                raise DpadError(f"TV {self._record.host} TLS peer certificate unavailable — re-pair required")
            observed = hashlib.sha256(der).hexdigest()
            if observed.lower() != self._record.peer_fingerprint.lower():
                self.disconnect()
                raise DpadError(
                    f"TV {self._record.host} TLS certificate fingerprint mismatch — re-pair required"
                )
        self._available = True
        self._remote.keep_reconnecting()

    def is_connected(self) -> bool:
        return self._available

    def send_key_command(self, key_name: str) -> None:
        if not self._available:
            raise ConnectionError("Remote v2 transport unavailable")
        self._remote.send_key_command(key_name)

    def disconnect(self) -> None:
        self._available = False
        try:
            self._remote.disconnect()
        except Exception:
            pass


def default_pairings_dir() -> Path:
    explicit = os.environ.get("TVVOICE_PAIRINGS_DIR", "").strip()
    if explicit:
        return Path(explicit)
    data_dir = os.environ.get("TVVOICE_DATA_DIR", "").strip()
    if data_dir:
        return Path(data_dir) / "remote_pairings"
    return Path(__file__).resolve().parent / "remote_pairings"


class RemoteV2DpadExecutor:
    """Non-ADB Android TV Remote Protocol v2 D-pad executor with pinned TLS verification."""

    def __init__(
        self,
        pairing_store: PairingStore | None = None,
        session_factory: Callable[[PairingRecord], RemoteSession] = _AndroidTVRemoteAdapter,
        fingerprint_fetcher: Callable[[str, int, float], str] = fetch_peer_cert_sha256,
        key_delay_s: float = KEY_DELAY_S,
    ) -> None:
        self._store: PairingStore = pairing_store or JsonPairingStore(default_pairings_dir())
        self._session_factory = session_factory
        self._fingerprint_fetcher = fingerprint_fetcher
        self._key_delay_s = key_delay_s
        self._sessions: dict[str, RemoteSession] = {}
        self._tv_locks: dict[str, asyncio.Lock] = {}
        self._loop = asyncio.new_event_loop()
        self._closed = False
        self._thread = threading.Thread(target=self._run_loop, name="TVRemoteV2Loop", daemon=True)
        self._thread.start()

    def _run_loop(self) -> None:
        asyncio.set_event_loop(self._loop)
        self._loop.run_forever()

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True

        async def _shutdown() -> None:
            for sess in list(self._sessions.values()):
                sess.disconnect()
            self._sessions.clear()

        try:
            fut = asyncio.run_coroutine_threadsafe(_shutdown(), self._loop)
            fut.result(timeout=2.0)
        except Exception:
            pass
        self._loop.call_soon_threadsafe(self._loop.stop)
        self._thread.join(timeout=2.0)

    def send(self, client_ip: str, raw_keys: list[str], *, timeout: float = 6.0) -> DeliveryReceipt:
        if self._closed:
            raise DpadError("Remote v2 executor is closed")
        host = validate_target_ip(client_ip)
        keys = validate_keys(raw_keys)
        record = self._store.get_by_host(host)
        if record is None:
            raise DpadError(
                f"TV {host} is not paired for Android TV Remote v2 — run 'docker compose run --rm tvvoice pair {host}'"
            )
        if not Path(record.certfile).is_file() or not Path(record.keyfile).is_file():
            raise DpadError(f"Missing Remote v2 certificate files for {host} — re-pair required")

        fut = asyncio.run_coroutine_threadsafe(self._send_async(record, keys, timeout), self._loop)
        try:
            return fut.result(timeout=timeout + 2.0)
        except DpadError:
            raise
        except TimeoutError as exc:
            raise DpadError("TV Remote v2 navigation timed out") from exc
        except Exception as exc:
            raise DpadError(f"TV Remote v2 navigation failed: {exc}") from exc

    async def _ensure_connected(self, record: PairingRecord, timeout: float) -> RemoteSession:
        sess = self._sessions.get(record.tv_id)
        if sess is not None and sess.is_connected():
            return sess

        # Pin-verify the TV's TLS certificate before authenticating or sending keys!
        if record.peer_fingerprint:
            observed = await asyncio.to_thread(
                self._fingerprint_fetcher, record.host, ATVR2_CONTROL_PORT, min(timeout, 3.0)
            )
            if observed.lower() != record.peer_fingerprint.lower():
                raise DpadError(f"TV {record.host} TLS certificate fingerprint mismatch — re-pair required")

        if sess is not None:
            sess.disconnect()
        new_sess = self._session_factory(record)
        await asyncio.wait_for(new_sess.async_connect(), timeout=min(timeout, 4.0))
        self._sessions[record.tv_id] = new_sess
        return new_sess

    async def _send_async(self, record: PairingRecord, keys: list[str], timeout: float) -> DeliveryReceipt:
        lock = self._tv_locks.setdefault(record.tv_id, asyncio.Lock())
        async with lock:
            try:
                sess = await self._ensure_connected(record, timeout)
            except DpadError:
                raise
            except Exception as exc:
                self._sessions.pop(record.tv_id, None)
                raise DpadError(f"Could not connect to TV Remote v2 at {record.host}: {exc}") from exc

            sent = 0
            for idx, key in enumerate(keys):
                atvr2_name = ATVR2_KEY_NAMES[key]
                try:
                    sess.send_key_command(atvr2_name)
                    sent += 1
                except Exception as exc:
                    sess.disconnect()
                    self._sessions.pop(record.tv_id, None)
                    # NEVER blindly replay 'enter' or partial batch after an ambiguous send!
                    if sent == 0 and key != "enter":
                        try:
                            sess = await self._ensure_connected(record, timeout)
                            sess.send_key_command(atvr2_name)
                            sent += 1
                        except Exception as retry_exc:
                            raise DpadError(
                                f"TV Remote v2 send failed after reconnect: {retry_exc}"
                            ) from retry_exc
                    else:
                        logging.warning(
                            "Remote v2 failed mid-sequence at key=%s (sent=%d); refusing replay: %s",
                            key,
                            sent,
                            exc,
                        )
                        return DeliveryReceipt(
                            delivery=Delivery.UNKNOWN,
                            transport="androidtv_remote_v2",
                            keys_sent=sent,
                            reason=f"Connection lost at key {key}",
                        )
                if idx + 1 < len(keys) and self._key_delay_s > 0:
                    await asyncio.sleep(self._key_delay_s)

            return DeliveryReceipt(
                delivery=Delivery.SUBMITTED,
                transport="androidtv_remote_v2",
                keys_sent=sent,
            )
