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

        def _send_json_error(self, status: int, message: str) -> None:
            payload = json.dumps(
                {"text": "", "action": "", "action_data": {}, "error": message, "question": ""}
            ).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def do_POST(self) -> None:
            if not is_allowed_client(self.client_address[0], allowlist_env) or not hmac.compare_digest(
                self.headers.get("Authorization", ""), "Bearer " + expected_token
            ):
                return self._send_json_error(403, "Unauthorized")
            if self.path not in ("/voice", "/dpad", "/partial"):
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
                    self.end_headers()
                    if err_body.strip().startswith(b"{"):
                        self.wfile.write(err_body)
                    else:
                        self.wfile.write(
                            json.dumps(
                                {
                                    "text": "",
                                    "action": "",
                                    "action_data": {},
                                    "error": "TV service error",
                                    "question": "",
                                }
                            ).encode("utf-8")
                        )
                    return

                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                transcript = response.getheader("X-Transcript")
                if transcript:
                    self.send_header("X-Transcript", transcript)
                self.end_headers()
                self.wfile.flush()

                try:
                    result = response.read()
                    message = json.loads(result)
                    if not isinstance(message, dict) or (self.path == "/voice" and "text" not in message):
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


if __name__ == "__main__":
    root = Path(__file__).resolve().parent
    token = (root / "token").read_text(encoding="utf-8").strip()
    bind_host = os.environ.get("TVVOICE_RELAY_HOST", "0.0.0.0")
    bind_port = int(os.environ.get("TVVOICE_RELAY_PORT", "8766"))

    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.minimum_version = ssl.TLSVersion.TLSv1_2
    tls.load_cert_chain(str(root / "server.crt"), str(root / "server.key"))
    server = ThreadingHTTPServer((bind_host, bind_port), make_handler(token))
    server.daemon_threads = True
    # Defer TLS handshake into worker threads so a stalled client never blocks accept().
    server.socket = tls.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)
    print(f"Relay ready on {bind_host}:{bind_port}", flush=True)
    server.serve_forever()
