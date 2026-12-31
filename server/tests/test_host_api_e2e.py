"""Adversarial end-to-end API boundary tests for TV App <-> LAN Relay <-> SpeechHandler."""

from __future__ import annotations

import http.client
import json
import os
import stat
import sys
import tempfile
import threading
import time
import types
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path
from typing import Any
from unittest import mock

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

from lan import relay  # noqa: E402

import host_auth  # noqa: E402
import orchestrators  # noqa: E402

if "faster_whisper" not in sys.modules:
    _fake_fw = types.ModuleType("faster_whisper")
    _fake_fw.WhisperModel = object
    sys.modules["faster_whisper"] = _fake_fw

import indic_tv  # noqa: E402

TEST_TOKEN = "e2e-boundary-secret-token-9876543210"
API_VERSION_HEADER = "X-TVVoice-API-Version"


class QuietSpeechHandler(indic_tv.SpeechHandler):
    def log_message(self, format: str, *args: Any) -> None:
        return


def _make_quiet_relay_handler(token: str, upstream_host: str, upstream_port: int):
    base = relay.make_handler(token, upstream_host=upstream_host, upstream_port=upstream_port)

    class QuietRelayHandler(base):
        def log_message(self, format: str, *args: Any) -> None:
            return

    return QuietRelayHandler


class _LoopbackHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 64


class HostApiBoundaryE2ETests(unittest.TestCase):
    """Drives real loopback HTTP traffic through lan.relay -> indic_tv.SpeechHandler."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.data_dir = Path(self._tmp.name)

        clean_env: dict[str, str] = {
            "TVVOICE_DATA_DIR": str(self.data_dir),
            "TVVOICE_ORCHESTRATOR": "codex",
            "TVVOICE_REASONING_EFFORT": "medium",
            "TVVOICE_SUBSCRIPTION_PROFILE": "default",
            "TVVOICE_ALLOW_IPS": "",
        }
        self._env_patch = mock.patch.dict(os.environ, clean_env, clear=False)
        self._env_patch.start()
        for key in set(host_auth.TOOL_API_KEY_ENV.values()) | {
            "TVVOICE_MODEL",
            "TVVOICE_ASR_MODEL",
            "TVVOICE_ASR_DEVICE",
        }:
            os.environ.pop(key, None)

        self._orig_asr_state = (
            indic_tv.active_asr_device,
            indic_tv.active_asr_model,
            indic_tv.active_asr_status,
            indic_tv.active_asr_error,
        )
        indic_tv.active_asr_device = "cpu"
        indic_tv.active_asr_model = "small.en"
        indic_tv.active_asr_status = "ready"
        indic_tv.active_asr_error = ""

        with host_auth.HOST_AUTH_MANAGER._lock:
            host_auth.HOST_AUTH_MANAGER._sessions.clear()

        self.upstream_server = _LoopbackHTTPServer(("127.0.0.1", 0), QuietSpeechHandler)
        upstream_port = self.upstream_server.server_address[1]
        self._upstream_thread = threading.Thread(target=self.upstream_server.serve_forever, daemon=True)
        self._upstream_thread.start()

        relay_cls = _make_quiet_relay_handler(TEST_TOKEN, "127.0.0.1", upstream_port)
        self.relay_server = _LoopbackHTTPServer(("127.0.0.1", 0), relay_cls)
        self.relay_port = self.relay_server.server_address[1]
        self._relay_thread = threading.Thread(target=self.relay_server.serve_forever, daemon=True)
        self._relay_thread.start()

    def tearDown(self) -> None:
        self.relay_server.shutdown()
        self.relay_server.server_close()
        self.upstream_server.shutdown()
        self.upstream_server.server_close()
        with host_auth.HOST_AUTH_MANAGER._lock:
            sessions = list(host_auth.HOST_AUTH_MANAGER._sessions.values())
            host_auth.HOST_AUTH_MANAGER._sessions.clear()
        for sess in sessions:
            if sess.proc is not None:
                if sess.proc.poll() is None:
                    sess.proc.terminate()
                try:
                    sess.proc.wait(timeout=2)
                except Exception:
                    sess.proc.kill()
                if sess.proc.stdout is not None:
                    sess.proc.stdout.close()
        (
            indic_tv.active_asr_device,
            indic_tv.active_asr_model,
            indic_tv.active_asr_status,
            indic_tv.active_asr_error,
        ) = self._orig_asr_state
        self._env_patch.stop()
        self._tmp.cleanup()

    def _request(
        self,
        method: str,
        path: str,
        *,
        body: dict[str, Any] | None = None,
        token: str | None = TEST_TOKEN,
        api_version: str | None = str(orchestrators.HOST_API_VERSION),
    ) -> tuple[int, dict[str, str], dict[str, Any]]:
        headers: dict[str, str] = {}
        if token is not None:
            headers["Authorization"] = f"Bearer {token}"
        if api_version is not None:
            headers[API_VERSION_HEADER] = api_version
        raw_body: bytes | None = None
        if body is not None:
            raw_body = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
            headers["Content-Length"] = str(len(raw_body))

        conn = http.client.HTTPConnection("127.0.0.1", self.relay_port, timeout=5)
        try:
            conn.request(method, path, body=raw_body, headers=headers)
            resp = conn.getresponse()
            raw = resp.read().decode("utf-8")
            resp_headers = {k.lower(): v for k, v in resp.getheaders()}
            parsed = json.loads(raw) if raw.strip() else {}
            return resp.status, resp_headers, parsed
        finally:
            conn.close()

    def test_health_exposes_version_runtime_and_header(self) -> None:
        # Unauthenticated /health returns minimal readiness/version info only (zero metadata leak).
        st_anon, hdr_anon, body_anon = self._request("GET", "/health", token=None)
        self.assertEqual(st_anon, 200)
        self.assertEqual(hdr_anon.get("x-tvvoice-api-version"), str(orchestrators.HOST_API_VERSION))
        self.assertEqual(body_anon["status"], "ready")
        self.assertEqual(body_anon["api_version"], orchestrators.HOST_API_VERSION)
        self.assertEqual(body_anon["min_client_api_version"], orchestrators.MIN_SUPPORTED_CLIENT_API_VERSION)
        self.assertNotIn("subscription_profile", body_anon)
        self.assertNotIn("orchestrator", body_anon)

        # Authenticated /health returns full runtime metadata.
        status, headers, body = self._request("GET", "/health", token=TEST_TOKEN)
        self.assertEqual(status, 200)
        self.assertEqual(headers.get("x-tvvoice-api-version"), str(orchestrators.HOST_API_VERSION))
        self.assertEqual(body["orchestrator"], "codex")
        self.assertEqual(body["asr_device"], "cpu")
        self.assertEqual(body["asr_model"], "small.en")

    def test_health_rejects_wrong_bearer_token_when_supplied(self) -> None:
        status, _, body = self._request("GET", "/health", token="wrong-token")
        self.assertEqual(status, 403)
        self.assertEqual(body["error"], "Unauthorized")

    def test_config_and_auth_endpoints_reject_missing_or_wrong_bearer_token(self) -> None:
        endpoints: list[tuple[str, str, dict[str, Any] | None]] = [
            ("GET", "/config", None),
            ("POST", "/config", {"reasoning_effort": "low"}),
            ("GET", "/auth/status?orchestrator=codex&profile=default", None),
            ("POST", "/auth/start", {"orchestrator": "codex", "subscription_profile": "default"}),
            (
                "POST",
                "/auth/key",
                {"orchestrator": "codex", "subscription_profile": "default", "api_key": "k"},
            ),
        ]
        for method, path, payload in endpoints:
            for bad_token in (None, "", "wrong-secret-token"):
                with self.subTest(method=method, path=path, token=bad_token):
                    status, _, body = self._request(method, path, body=payload, token=bad_token)
                    self.assertEqual(status, 403)
                    self.assertEqual(body["error"], "Unauthorized")

    def test_incompatible_api_version_header_returns_426_upgrade_required(self) -> None:
        for bad_ver in ("99", "0", "abc"):
            for method, path, payload in (
                ("GET", "/config", None),
                ("POST", "/config", {"reasoning_effort": "low"}),
                ("GET", "/auth/status?orchestrator=codex&profile=default", None),
                ("POST", "/auth/start", {"orchestrator": "codex"}),
                ("POST", "/auth/key", {"orchestrator": "codex", "api_key": "sk-test"}),
            ):
                with self.subTest(version=bad_ver, method=method, path=path):
                    status, headers, body = self._request(method, path, body=payload, api_version=bad_ver)
                    self.assertEqual(status, 426)
                    self.assertTrue(body.get("upgrade_required"))
                    self.assertEqual(body.get("api_version"), orchestrators.HOST_API_VERSION)
                    self.assertIn("update both the TV Voice app and Docker host image", body["error"])
                    if method == "GET":
                        self.assertEqual(
                            headers.get("x-tvvoice-api-version"), str(orchestrators.HOST_API_VERSION)
                        )

    def test_config_update_rejects_uninstalled_tool_with_human_readable_error(self) -> None:
        with mock.patch.object(
            orchestrators, "is_tool_installed", side_effect=lambda spec: spec.id == "codex"
        ):
            status, _, body = self._request("POST", "/config", body={"orchestrator": "grok"})
        self.assertEqual(status, 422)
        self.assertIn("Grok CLI", body["error"])
        self.assertIn("not installed on this host", body["error"])
        self.assertIn("OpenAI Codex", body["error"])
        self.assertFalse((self.data_dir / "host_config.json").exists())

    def test_config_update_rejects_cuda_on_cpu_only_host(self) -> None:
        with mock.patch.object(orchestrators, "cuda_available", return_value=False):
            status, _, body = self._request("POST", "/config", body={"asr_device": "cuda"})
        self.assertEqual(status, 422)
        self.assertIn("NVIDIA CUDA GPU is not available on this host", body["error"])
        self.assertFalse((self.data_dir / "host_config.json").exists())

    def test_config_update_rejects_unsupported_reasoning_effort(self) -> None:
        with mock.patch.object(orchestrators, "is_tool_installed", return_value=True):
            status, _, body = self._request(
                "POST",
                "/config",
                body={"orchestrator": "claude-code", "reasoning_effort": "xhigh"},
            )
        self.assertEqual(status, 422)
        self.assertIn("Claude Code does not support 'xhigh' reasoning effort", body["error"])
        self.assertIn("low, medium, high", body["error"])
        self.assertFalse((self.data_dir / "host_config.json").exists())

    def test_config_update_rejects_path_traversal_subscription_profile(self) -> None:
        for bad_profile in ("../escape", "work/nested", r"work\nested", "bad\nprofile"):
            with self.subTest(profile=bad_profile):
                status, _, body = self._request("POST", "/config", body={"subscription_profile": bad_profile})
                self.assertEqual(status, 422)
                self.assertIn("Invalid subscription profile name", body["error"])
        self.assertFalse((self.data_dir / "host_config.json").exists())

    def test_auth_key_persists_isolated_0600_profile_env_and_flips_status(self) -> None:
        # Both profiles start signed out.
        st_work_0, _, body_work_0 = self._request("GET", "/auth/status?orchestrator=codex&profile=work")
        st_def_0, _, body_def_0 = self._request("GET", "/auth/status?orchestrator=codex&profile=default")
        self.assertEqual(st_work_0, 200)
        self.assertEqual(st_def_0, 200)
        self.assertFalse(body_work_0["signed_in"])
        self.assertFalse(body_def_0["signed_in"])

        # Reject empty, whitespace, and newline-injected keys.
        for bad_key in ("", "   ", "sk-line1\nEXTRA=1", "sk-line1\rEXTRA=1"):
            with self.subTest(api_key=bad_key):
                st_bad, _, body_bad = self._request(
                    "POST",
                    "/auth/key",
                    body={"orchestrator": "codex", "subscription_profile": "work", "api_key": bad_key},
                )
                self.assertEqual(st_bad, 422)
                self.assertIn("API key must be a single non-empty line", body_bad["error"])

        # Save valid key strictly for 'work' profile.
        st_save, _, body_save = self._request(
            "POST",
            "/auth/key",
            body={"orchestrator": "codex", "subscription_profile": "work", "api_key": "sk-work-isolated-123"},
        )
        self.assertEqual(st_save, 200)
        self.assertTrue(body_save["signed_in"])
        self.assertEqual(body_save["saved_env_var"], "OPENAI_API_KEY")
        self.assertEqual(body_save["profile"], "work")

        env_file = self.data_dir / "auth" / "codex" / "work" / ".env"
        self.assertTrue(env_file.is_file())
        self.assertEqual(env_file.read_text(encoding="utf-8"), "OPENAI_API_KEY=sk-work-isolated-123\n")
        if os.name == "posix":
            self.assertEqual(stat.S_IMODE(env_file.stat().st_mode), 0o600)

        # 'work' is now signed in; 'default' and 'personal' remain strictly signed out.
        st_work_1, _, body_work_1 = self._request("GET", "/auth/status?orchestrator=codex&profile=work")
        st_def_1, _, body_def_1 = self._request("GET", "/auth/status?orchestrator=codex&profile=default")
        st_pers_1, _, body_pers_1 = self._request("GET", "/auth/status?orchestrator=codex&profile=personal")
        self.assertEqual((st_work_1, st_def_1, st_pers_1), (200, 200, 200))
        self.assertTrue(body_work_1["signed_in"])
        self.assertFalse(body_def_1["signed_in"])
        self.assertFalse(body_pers_1["signed_in"])

    def test_auth_start_rejects_uninstalled_tool_and_reports_status_gracefully(self) -> None:
        with mock.patch.object(host_auth, "is_tool_installed", return_value=False):
            st_uninst, _, body_uninst = self._request(
                "POST",
                "/auth/start",
                body={"orchestrator": "claude-code", "subscription_profile": "default"},
            )
        self.assertEqual(st_uninst, 422)
        self.assertIn("Claude Code", body_uninst["error"])
        self.assertIn("not installed on this host", body_uninst["error"])

        # Installed tool without a device-code command (ACP) gracefully returns api_key mode.
        with mock.patch.object(host_auth, "is_tool_installed", return_value=True):
            st_acp, _, body_acp = self._request(
                "POST",
                "/auth/start",
                body={"orchestrator": "acp", "subscription_profile": "default"},
            )
        self.assertEqual(st_acp, 200)
        self.assertEqual(body_acp["mode"], "api_key")
        self.assertEqual(body_acp["env_var"], "ACP_API_KEY")

        # Installed device-code tool surfaces verification URL and user code cleanly.
        fake_cmd = [
            sys.executable,
            "-c",
            (
                "import sys; "
                "print('Visit https://example.invalid/device and enter code ABCD-1234', flush=True)"
            ),
        ]
        with (
            mock.patch.object(host_auth, "is_tool_installed", return_value=True),
            mock.patch.dict(host_auth.DEVICE_LOGIN_COMMANDS, {"codex": fake_cmd}),
        ):
            st_ok, _, body_ok = self._request(
                "POST",
                "/auth/start",
                body={"orchestrator": "codex", "subscription_profile": "work"},
            )
        self.assertEqual(st_ok, 200)
        self.assertEqual(body_ok["verification_url"], "https://example.invalid/device")
        self.assertEqual(body_ok["user_code"], "ABCD-1234")
        self.assertIn("ABCD-1234", body_ok["detail"])

    def test_concurrent_config_updates_never_corrupt_host_config_json(self) -> None:
        errors: list[Exception] = []
        statuses: list[int] = []
        efforts = ("low", "medium", "high", "xhigh")
        profiles = ("default", "work", "personal", "family")
        status_lock = threading.Lock()

        def worker(idx: int) -> None:
            try:
                patch_body = {
                    "reasoning_effort": efforts[idx % len(efforts)],
                    "subscription_profile": profiles[idx % len(profiles)],
                }
                st, _, body = self._request("POST", "/config", body=patch_body)
                with status_lock:
                    statuses.append(st)
                if st != 200 or "tools" not in body:
                    raise AssertionError(f"Unexpected response {st}: {body}")
            except Exception as exc:
                with status_lock:
                    errors.append(exc)

        with mock.patch.object(orchestrators, "is_tool_installed", return_value=True):
            threads = [threading.Thread(target=worker, args=(i,)) for i in range(16)]
            for t in threads:
                t.start()
            for t in threads:
                t.join()

        self.assertEqual(errors, [])
        self.assertEqual(statuses, [200] * 16)

        cfg_path = self.data_dir / "host_config.json"
        self.assertTrue(cfg_path.is_file())
        parsed = json.loads(cfg_path.read_text(encoding="utf-8"))
        self.assertIsInstance(parsed, dict)
        self.assertIn(parsed.get("reasoning_effort"), efforts)
        self.assertIn(parsed.get("subscription_profile"), profiles)

        # Follow-up GET /config succeeds and agrees with persisted config.
        st_get, _, body_get = self._request("GET", "/config")
        self.assertEqual(st_get, 200)
        self.assertEqual(body_get["reasoning_effort"], parsed["reasoning_effort"])
        self.assertEqual(body_get["subscription_profile"], parsed["subscription_profile"])

    def test_overlapping_installers_and_manual_pairing_use_independent_single_use_codes(self) -> None:
        first_id, second_id = "a" * 32, "b" * 32
        first = host_auth.create_pairing_code(self.data_dir, setup_id=first_id)
        second = host_auth.create_pairing_code(self.data_dir, setup_id=second_id)
        manual = host_auth.create_pairing_code(self.data_dir)

        status, _, _ = self._request(
            "POST", "/pair", token=None, body={"code": first, "setup_id": "../invalid"}
        )
        self.assertEqual(status, 422)

        for code, setup_id in ((first, first_id), (second, second_id), (manual, None)):
            payload = {"code": code}
            if setup_id is not None:
                payload["setup_id"] = setup_id
            status, _, response = self._request("POST", "/pair", token=None, body=payload)
            self.assertEqual(status, 200)
            self.assertEqual(response["token"], TEST_TOKEN)
            status, _, _ = self._request("POST", "/pair", token=None, body=payload)
            self.assertEqual(status, 403)

    def test_host_pair_endpoint_exchanges_single_use_code_and_rejects_replay_and_mismatch(self) -> None:
        code = host_auth.create_pairing_code(data_dir=self.data_dir)

        # Incompatible API version header on POST /pair must return 426 without burning the code.
        st_ver, _, body_ver = self._request(
            "POST",
            "/pair",
            token=None,
            api_version="99",
            body={"code": code},
        )
        self.assertEqual(st_ver, 426)
        self.assertTrue(body_ver.get("upgrade_required"))

        # Valid unauthenticated LAN pairing exchanges 6-char code for the host token.
        st_ok, hdr_ok, body_ok = self._request(
            "POST",
            "/pair",
            token=None,
            body={"code": code.lower().replace("-", "")},
        )
        self.assertEqual(st_ok, 200)
        self.assertEqual(hdr_ok.get("x-tvvoice-api-version"), str(indic_tv.HOST_API_VERSION))
        self.assertEqual(body_ok["token"], TEST_TOKEN)

        # Replaying the burned code must fail with 403.
        st_rep, _, body_rep = self._request("POST", "/pair", token=None, body={"code": code})
        self.assertEqual(st_rep, 403)
        self.assertIn("No active pairing request", body_rep["error"])

    def test_asr_hotswap_failure_does_not_persist_unusable_model(self) -> None:
        indic_tv.active_asr_model = "small.en"
        indic_tv.active_asr_device = "cpu"
        indic_tv.active_asr_status = "ready"
        indic_tv.active_asr_error = ""

        def fail_load(_cfg: dict[str, object]) -> tuple[object, str, str]:
            raise RuntimeError("404 model not found")

        with mock.patch.object(indic_tv, "load_whisper_model", side_effect=fail_load):
            st, _, _ = self._request("POST", "/config", body={"asr_model": "broken-model"})
            self.assertEqual(st, 200)
            for _ in range(30):
                if indic_tv.active_asr_status == "error":
                    break
                time.sleep(0.02)

        self.assertEqual(indic_tv.active_asr_status, "error")
        self.assertNotEqual(orchestrators.HOST_CONFIG_STORE.saved_asr_model(), "broken-model")

    def test_saving_api_key_terminates_active_device_login_and_clears_prompt(self) -> None:
        long_cmd = [
            sys.executable,
            "-c",
            "import time; print('Open https://example.invalid/auth code WXYZ-5678', flush=True); time.sleep(30)",
        ]
        with (
            mock.patch.object(host_auth, "is_tool_installed", return_value=True),
            mock.patch.dict(host_auth.DEVICE_LOGIN_COMMANDS, {"codex": long_cmd}),
        ):
            st1, _, body1 = self._request(
                "POST",
                "/auth/start",
                body={"orchestrator": "codex", "subscription_profile": "canceltest"},
            )
            self.assertEqual(st1, 200)
            self.assertTrue(body1["login_running"])
            self.assertEqual(body1["user_code"], "WXYZ-5678")

            st2, _, body2 = self._request(
                "POST",
                "/auth/key",
                body={
                    "orchestrator": "codex",
                    "subscription_profile": "canceltest",
                    "api_key": "sk-replaces-oauth-123",
                },
            )
            self.assertEqual(st2, 200)
            self.assertTrue(body2["signed_in"])
            self.assertFalse(body2["login_running"])
            self.assertEqual(body2["detail"], "Signed in")
            self.assertNotIn(("codex", "canceltest"), host_auth.HOST_AUTH_MANAGER._sessions)

    def test_security_rejects_unicode_line_separator_api_key_and_absolute_asr_model_path(self) -> None:
        st_key, _, body_key = self._request(
            "POST",
            "/auth/key",
            body={
                "orchestrator": "codex",
                "subscription_profile": "default",
                "api_key": "sk-good\u2028LD_PRELOAD=/tmp/evil.so",
            },
        )
        self.assertEqual(st_key, 422)
        self.assertIn("single non-empty line", body_key["error"])

    def test_voice_and_voice_step_run_multi_step_autonomous_loop_and_honor_done(self) -> None:
        apps = [
            {
                "key": "youtube",
                "label": "YouTube",
                "package": "com.google.android.youtube.tv",
                "capabilities": ["launch", "search:action", "deeplink:youtube"],
            }
        ]
        # Step 1 returns an action with done=False when max_steps=4; Step 2 returns tool="done" -> done=True.
        step_decisions = iter(
            [
                {
                    "tool": "app_search",
                    "value": "lofi beats",
                    "target_app": "youtube",
                    "x": None,
                    "y": None,
                    "node_index": None,
                    "keys": None,
                },
                {
                    "tool": "done",
                    "value": "Playing lofi beats on YouTube",
                    "target_app": None,
                    "x": None,
                    "y": None,
                    "node_index": None,
                    "keys": None,
                },
            ]
        )
        seen_contexts: list[object] = []

        def fake_plan(text: str, _registry: object, **_kwargs: object) -> dict[str, object]:
            seen_contexts.append(_kwargs.get("step_context"))
            return next(step_decisions)

        pcm_b64 = __import__("base64").b64encode(b"\x01\x00" * 4000).decode("ascii")
        with (
            mock.patch.object(
                indic_tv, "transcribe", return_value="find something chill and play the second video"
            ),
            mock.patch.object(indic_tv.dialogue_manager._planner, "plan", side_effect=fake_plan),
        ):
            st1, _, body1 = self._request(
                "POST",
                "/voice",
                body={
                    "audio_b64": pcm_b64,
                    "apps": apps,
                    "session": "loop-session-1",
                    "max_steps": 4,
                },
            )
            self.assertEqual(st1, 200)
            self.assertEqual(body1["action"], "app_search:youtube:lofi beats")
            self.assertFalse(body1["done"])

            st2, _, body2 = self._request(
                "POST",
                "/voice/step",
                body={
                    "transcript": body1["text"],
                    "apps": apps,
                    "session": "loop-session-1",
                    "step": 2,
                    "max_steps": 4,
                    "history": [{"step": 1, "action": body1["action"], "ok": True, "error": ""}],
                    "media_playing": True,
                    "stuck_hint": False,
                    "screen": {
                        "width": 1920,
                        "height": 1080,
                        "package": "com.google.android.youtube.tv",
                        "nodes": [],
                    },
                },
            )
            self.assertEqual(st2, 200)
            self.assertTrue(body2["done"])
            self.assertEqual(body2["summary"], "Playing lofi beats on YouTube")

        self.assertEqual(len(seen_contexts), 2)
        self.assertEqual(seen_contexts[0]["step"], 1)  # type: ignore[index]
        self.assertEqual(seen_contexts[1]["step"], 2)  # type: ignore[index]
        self.assertTrue(seen_contexts[1]["media_playing"])  # type: ignore[index]

    def test_voice_step_rejects_unauthenticated_and_out_of_bounds_steps(self) -> None:
        st_unauth, _, _ = self._request(
            "POST",
            "/voice/step",
            token=None,
            body={"transcript": "play next", "step": 2, "max_steps": 4},
        )
        self.assertEqual(st_unauth, 403)

        st_oob, _, body_oob = self._request(
            "POST",
            "/voice/step",
            body={"transcript": "play next", "step": 5, "max_steps": 4},
        )
        self.assertEqual(st_oob, 400)
        self.assertIn("max_steps", body_oob["error"])

        st_empty, _, _ = self._request(
            "POST",
            "/voice/step",
            body={"transcript": "   ", "step": 2, "max_steps": 4},
        )
        self.assertEqual(st_empty, 400)

        st_asr, _, body_asr = self._request(
            "POST",
            "/config",
            body={"asr_model": "/etc/passwd"},
        )
        self.assertEqual(st_asr, 422)
        self.assertIn("Invalid transcription model ID", body_asr["error"])


if __name__ == "__main__":
    unittest.main()
