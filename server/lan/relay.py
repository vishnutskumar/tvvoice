"""TLS-terminating LAN relay with worker-thread handshakes and HMAC auth."""

from __future__ import annotations

import hmac
import http.client
import ipaddress
import json
import os
import ssl
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MAX_JSON_BODY_BYTES = 2_500_000
MIN_PCM_BYTES = 6400
MAX_PCM_BYTES = 384_000
CLIENT_TIMEOUT_S = 20.0
UPSTREAM_TIMEOUT_S = 18.0


def is_allowed_client(ip_str: str, allowlist_env: str | None = None) -> bool:
    """Allow private RFC1918 LAN devices (always paired with HMAC Bearer auth) or explicit allowlist."""
    if allowlist_env:
        allowed = {item.strip() for item in allowlist_env.split(",") if item.strip()}
        if ip_str in allowed:
            return True
        return False
    try:
        addr = ipaddress.ip_address(ip_str)
        return addr.is_private or addr.is_loopback
    except ValueError:
        return False


def make_handler(expected_token: str, upstream_host: str = "127.0.0.1", upstream_port: int = 8765):
    allowlist_env = os.environ.get("TVVOICE_ALLOW_IPS", "").strip() or None

    class RelayHandler(BaseHTTPRequestHandler):
        timeout = CLIENT_TIMEOUT_S

        def setup(self) -> None:
            # Perform TLS handshake inside the worker thread under a strict timeout so stalled clients
            # can never block the ThreadingHTTPServer accept loop.
            self.request.settimeout(CLIENT_TIMEOUT_S)
            if isinstance(self.request, ssl.SSLSocket):
                self.request.do_handshake()
            super().setup()

        def _handle_host_pair(self) -> None:
            import sys

            server_root = str(Path(__file__).resolve().parents[1])
            if server_root not in sys.path:
                sys.path.insert(0, server_root)
            from host_auth import PairingExchangeError, exchange_pairing_code
            from orchestrators import HOST_API_VERSION, check_client_api_version

            ver_err = check_client_api_version(self.headers.get("X-TVVoice-API-Version"))
            if ver_err is not None:
                payload = json.dumps(
                    {
                        "text": "",
                        "action": "",
                        "action_data": {},
                        "error": ver_err,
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
                return
            try:
                size = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                return self._send_json_error(400, "Invalid Content-Length")
            if not (2 <= size <= 1024):
                return self._send_json_error(400, "Invalid pairing payload size")
            try:
                body = json.loads(self.rfile.read(size).decode("utf-8"))
                code = str(body.get("code", "")) if isinstance(body, dict) else ""
                setup_id = body.get("setup_id") if isinstance(body, dict) else None
                token_out = exchange_pairing_code(code, expected_token, setup_id=setup_id)
            except PairingExchangeError as err:
                return self._send_json_error(err.status_code, str(err))
            except Exception:
                return self._send_json_error(400, "Invalid pairing request")
            payload = json.dumps(
                {"paired": True, "token": token_out, "api_version": HOST_API_VERSION}
            ).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("X-TVVoice-API-Version", str(HOST_API_VERSION))
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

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
            if not is_allowed_client(self.client_address[0], allowlist_env):
                return self._send_json_error(403, "Unauthorized")
            is_health = self.path == "/health"
            is_auth_get = self.path == "/config" or self.path.startswith("/auth/status")
            if not (is_health or is_auth_get):
                return self._send_json_error(404, "Not found")
            auth_header = self.headers.get("Authorization", "")
            is_authed = bool(auth_header) and hmac.compare_digest(auth_header, "Bearer " + expected_token)
            if is_auth_get:
                if not is_authed:
                    return self._send_json_error(403, "Unauthorized")
            elif auth_header and not is_authed:
                return self._send_json_error(403, "Unauthorized")
            upstream = http.client.HTTPConnection(upstream_host, upstream_port, timeout=3.0)
            try:
                fwd_headers: dict[str, str] = {}
                if is_authed:
                    fwd_headers["X-TVVoice-Authenticated"] = "1"
                api_ver = self.headers.get("X-TVVoice-API-Version", "")
                if api_ver:
                    fwd_headers["X-TVVoice-API-Version"] = api_ver
                upstream.request("GET", self.path, headers=fwd_headers)
                response = upstream.getresponse()
                body = response.read(65536)
                self.send_response(response.status)
                self.send_header("Content-Type", "application/json")
                resp_ver = response.getheader("X-TVVoice-API-Version")
                if resp_ver:
                    self.send_header("X-TVVoice-API-Version", resp_ver)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            except (TimeoutError, OSError, http.client.HTTPException):
                return self._send_json_error(503, "TV service unavailable")
            finally:
                upstream.close()

        def do_POST(self) -> None:
            if not is_allowed_client(self.client_address[0], allowlist_env):
                return self._send_json_error(403, "Unauthorized")
            if self.path == "/pair":
                return self._handle_host_pair()
            if not hmac.compare_digest(self.headers.get("Authorization", ""), "Bearer " + expected_token):
                return self._send_json_error(403, "Unauthorized")
            if self.path not in (
                "/voice",
                "/voice/step",
                "/dpad",
                "/partial",
                "/config",
                "/auth/start",
                "/auth/key",
            ):
                return self._send_json_error(404, "Not found")
            try:
                size = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                return self._send_json_error(400, "Invalid Content-Length")

            content_type = self.headers.get("Content-Type", "application/octet-stream")
            ct = content_type.split(";", 1)[0].strip().lower()
            if ct == "application/json":
                if not (2 <= size <= MAX_JSON_BODY_BYTES):
                    return self._send_json_error(400, "Payload size out of bounds")
            else:
                if not (MIN_PCM_BYTES <= size <= MAX_PCM_BYTES) or size % 2:
                    return self._send_json_error(400, "Audio size out of bounds")

            try:
                body = self.rfile.read(size)
            except TimeoutError:
                return self._send_json_error(408, "Upload timed out")
            if len(body) != size:
                return self._send_json_error(400, "Incomplete request body")

            upstream = http.client.HTTPConnection(upstream_host, upstream_port, timeout=UPSTREAM_TIMEOUT_S)
            try:
                headers = {
                    "Content-Type": content_type,
                    "X-TV-Apps": self.headers.get("X-TV-Apps", "W10="),
                    "X-Session": self.headers.get("X-Session", ""),
                    "X-Client-IP": self.client_address[0],
                    "X-TVVoice-API-Version": self.headers.get("X-TVVoice-API-Version", ""),
                }
                upstream.request("POST", self.path, body, headers)
                response = upstream.getresponse()
            except TimeoutError:
                upstream.close()
                return self._send_json_error(504, "TV service timed out")
            except (OSError, http.client.HTTPException):
                upstream.close()
                return self._send_json_error(503, "TV service unavailable")

            try:
                if response.status != 200:
                    err_body = response.read(65536)
                    self.send_response(response.status)
                    self.send_header("Content-Type", "application/json")
                    resp_ver = response.getheader("X-TVVoice-API-Version")
                    if resp_ver:
                        self.send_header("X-TVVoice-API-Version", resp_ver)
                    out_body = (
                        err_body
                        if err_body.strip().startswith(b"{")
                        else json.dumps(
                            {
                                "text": "",
                                "action": "",
                                "action_data": {},
                                "error": "TV service error",
                                "question": "",
                            }
                        ).encode("utf-8")
                    )
                    self.send_header("Content-Length", str(len(out_body)))
                    self.end_headers()
                    self.wfile.write(out_body)
                    return

                resp_ver = response.getheader("X-TVVoice-API-Version")
                transcript = response.getheader("X-Transcript")
                if self.path != "/voice":
                    # Buffer & validate control-plane responses before committing HTTP 200.
                    try:
                        result = response.read(65536)
                        message = json.loads(result)
                        if not isinstance(message, dict):
                            raise ValueError("Invalid control response")
                    except (OSError, http.client.HTTPException, ValueError):
                        return self._send_json_error(502, "TV service response interrupted")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    if resp_ver:
                        self.send_header("X-TVVoice-API-Version", resp_ver)
                    self.send_header("Content-Length", str(len(result)))
                    self.end_headers()
                    self.wfile.write(result)
                    return

                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                if resp_ver:
                    self.send_header("X-TVVoice-API-Version", resp_ver)
                if transcript:
                    self.send_header("X-Transcript", transcript)
                self.end_headers()
                self.wfile.flush()

                try:
                    result = response.read()
                    message = json.loads(result)
                    if not isinstance(message, dict) or "text" not in message:
                        raise ValueError("Invalid speech response")
                except (OSError, http.client.HTTPException, ValueError):
                    result = json.dumps(
                        {
                            "text": "",
                            "action": "",
                            "action_data": {},
                            "error": "TV service response interrupted",
                            "question": "",
                        }
                    ).encode("utf-8")
                self.wfile.write(result)
            finally:
                upstream.close()

    return RelayHandler


def resolve_relay_paths(root: Path) -> tuple[Path, Path, Path]:
    """Resolve token and TLS cert/key paths from TVVOICE_* env vars or legacy server/lan/ defaults."""
    data_dir = os.environ.get("TVVOICE_DATA_DIR", "").strip()
    base = Path(data_dir) if data_dir else root
    token_path = Path(os.environ.get("TVVOICE_TOKEN_FILE", "").strip() or (base / "token"))
    cert_dir = (base / "certs") if data_dir else root
    cert_path = Path(os.environ.get("TVVOICE_TLS_CERT", "").strip() or (cert_dir / "server.crt"))
    key_path = Path(os.environ.get("TVVOICE_TLS_KEY", "").strip() or (cert_dir / "server.key"))
    return token_path, cert_path, key_path


if __name__ == "__main__":
    root = Path(__file__).resolve().parent
    token_path, cert_path, key_path = resolve_relay_paths(root)
    token = token_path.read_text(encoding="utf-8").strip()
    bind_host = os.environ.get("TVVOICE_RELAY_HOST", "0.0.0.0")
    bind_port = int(os.environ.get("TVVOICE_RELAY_PORT", "8766"))
    upstream_host = os.environ.get("TVVOICE_UPSTREAM_HOST", "127.0.0.1")
    upstream_port = int(os.environ.get("TVVOICE_UPSTREAM_PORT", "8765"))

    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.minimum_version = ssl.TLSVersion.TLSv1_2
    tls.load_cert_chain(str(cert_path), str(key_path))
    server = ThreadingHTTPServer(
        (bind_host, bind_port),
        make_handler(token, upstream_host=upstream_host, upstream_port=upstream_port),
    )
    server.daemon_threads = True
    # Defer TLS handshake into worker threads so a stalled client never blocks accept().
    server.socket = tls.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)
    print(f"Relay ready on {bind_host}:{bind_port}", flush=True)
    server.serve_forever()
