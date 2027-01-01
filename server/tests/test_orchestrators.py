"""Adversarial unit tests for all 4 CLI orchestrators (codex, claude-code, antigravity, omp)."""

from __future__ import annotations

import base64
import json
import os
import subprocess
import sys
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from concurrent.futures import TimeoutError as FutureTimeout
from pathlib import Path
from unittest import mock

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import orchestrators
from capabilities import CapabilityRegistry
from orchestrators import (
    SUPPORTED_ORCHESTRATORS,
    HostConfigStore,
    OrchestratorConfig,
    create_orchestrator,
    describe_host_capabilities,
)
from planner import CodexPlanner, ScreenContext

SAMPLE_APPS = [
    {
        "key": "youtube",
        "label": "YouTube",
        "package": "com.google.android.youtube.tv",
        "capabilities": ["launch"],
    },
]


class TestMultiOrchestratorSupport(unittest.TestCase):
    def test_supports_all_ten_orchestrators_and_aliases(self) -> None:
        self.assertEqual(
            SUPPORTED_ORCHESTRATORS,
            (
                "codex",
                "claude-code",
                "antigravity",
                "gemini-cli",
                "copilot",
                "grok",
                "cursor",
                "opencode",
                "omp",
                "acp",
            ),
        )
        self.assertEqual(OrchestratorConfig.from_env(name="claude").name, "claude-code")
        self.assertEqual(OrchestratorConfig.from_env(name="agy").name, "antigravity")
        self.assertEqual(OrchestratorConfig.from_env(name="gemini").name, "gemini-cli")
        self.assertEqual(OrchestratorConfig.from_env(name="github-copilot").name, "copilot")
        self.assertEqual(OrchestratorConfig.from_env(name="grok-cli").name, "grok")
        with self.assertRaises(ValueError):
            OrchestratorConfig.from_env(name="unknown-cli")
        with self.assertRaises(ValueError):
            create_orchestrator("unknown-cli")

    def test_overlapping_config_writers_keep_independent_changes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "host_config.json"
            cli = HostConfigStore(path)
            tv = HostConfigStore(path)
            staged = threading.Event()
            release = threading.Event()
            tv_started = threading.Event()
            real_dump = json.dump

            def pause_first_writer(value, handle, **options):
                if value.get("orchestrator") == "claude-code" and not staged.is_set():
                    staged.set()
                    if not release.wait(5):
                        self.fail("The setup writer was not released")
                return real_dump(value, handle, **options)

            def change_profile():
                tv_started.set()
                return tv.update(subscription_profile="work")

            with (
                mock.patch("orchestrators.json.dump", side_effect=pause_first_writer),
                ThreadPoolExecutor() as pool,
            ):
                setup_write = pool.submit(cli.update, orchestrator="claude-code")
                try:
                    self.assertTrue(staged.wait(3))
                    tv_write = pool.submit(change_profile)
                    self.assertTrue(tv_started.wait(3))
                    with self.assertRaises(FutureTimeout):
                        tv_write.result(timeout=0.3)
                finally:
                    release.set()
                setup_write.result(timeout=5)
                tv_write.result(timeout=5)
            config = cli.resolve_config()
            self.assertEqual(config.name, "claude-code")
            self.assertEqual(config.subscription_profile, "work")

    def test_host_config_store_persists_overrides_and_rejects_impossible_settings(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            store = HostConfigStore(Path(td) / "host_config.json")
            cfg = store.update(
                orchestrator="claude-code",
                model="opus",
                reasoning_effort="high",
                subscription_profile="work",
                asr_model="distil-large-v3",
                asr_device="cpu",
                verify_runtime=False,
            )
            self.assertEqual(cfg.name, "claude-code")
            self.assertEqual(cfg.model, "opus")
            self.assertEqual(cfg.reasoning_effort, "high")
            self.assertEqual(cfg.subscription_profile, "work")
            self.assertEqual(store.saved_asr_model(), "distil-large-v3")
            self.assertEqual(store.saved_asr_device(), "cpu")

            # Claude Code only supports low/medium/high — xhigh must be rejected with a clear error.
            with self.assertRaisesRegex(ValueError, "does not support 'xhigh'"):
                store.update(reasoning_effort="xhigh")

            # Path traversal in subscription profile must be rejected.
            with self.assertRaisesRegex(ValueError, "Invalid subscription profile"):
                store.update(subscription_profile="../escape")

            caps = describe_host_capabilities(asr_device="cpu", asr_model="distil-large-v3", store=store)
            self.assertEqual(caps["orchestrator"], "claude-code")
            self.assertEqual(caps["subscription_profile"], "work")
            self.assertGreaterEqual(len(caps["tools"]), 10)
            self.assertTrue(any(m["id"] == "distil-large-v3" for m in caps["asr_models"]))

    def test_profile_api_key_persists_isolated_dotenv_and_marks_signed_in(self) -> None:
        import os
        from unittest import mock

        import host_auth
        from orchestrators import resolve_profile_env

        with tempfile.TemporaryDirectory() as td:
            with mock.patch.dict(os.environ, {"TVVOICE_DATA_DIR": td}, clear=False):
                os.environ.pop("ANTHROPIC_API_KEY", None)
                self.assertFalse(host_auth.is_profile_signed_in("claude-code", "work"))
                env_var = host_auth.save_profile_api_key("claude-code", "work", "sk-ant-test-123")
                self.assertEqual(env_var, "ANTHROPIC_API_KEY")
                self.assertTrue(host_auth.is_profile_signed_in("claude-code", "work"))
                self.assertFalse(host_auth.is_profile_signed_in("claude-code", "personal"))
                env = resolve_profile_env("claude-code", "work")
                self.assertEqual(env["ANTHROPIC_API_KEY"], "sk-ant-test-123")
                self.assertEqual(Path(env["CLAUDE_CONFIG_DIR"]).parts[-2:], ("claude", "work"))

    def test_codex_orchestrator_supports_native_and_wsl_modes(self) -> None:
        captured = {}

        def fake_run(cmd, input=None, capture_output=True, timeout=None, env=None):
            captured["cmd"] = cmd
            return subprocess.CompletedProcess(
                cmd, 0, stdout=b'{"tool":"control","value":"pause"}', stderr=b""
            )

        planner = CodexPlanner(
            runner=fake_run,
            orchestrator="codex",
            model="gpt-6-luna",
            reasoning_effort="medium",
            use_wsl=False,
        )
        res = planner.plan("Pause playback", CapabilityRegistry.from_payload(SAMPLE_APPS))
        self.assertEqual(res["tool"], "control")
        self.assertEqual(captured["cmd"][0], "codex")
        self.assertIn("gpt-6-luna", captured["cmd"])
        self.assertIn("model_reasoning_effort=medium", captured["cmd"])

        wsl_planner = CodexPlanner(
            runner=fake_run,
            orchestrator="codex",
            use_wsl=True,
            wsl_distro="Ubuntu",
            wsl_workdir="/opt/tvvoice-planner",
        )
        wsl_planner.plan("Pause playback", CapabilityRegistry.from_payload(SAMPLE_APPS))
        self.assertEqual(captured["cmd"][:5], ["wsl.exe", "-d", "Ubuntu", "--cd", "/opt/tvvoice-planner"])

    def test_claude_code_orchestrator_unwraps_json_envelope_and_attaches_screenshot(self) -> None:
        captured = {}
        envelope = {
            "type": "result",
            "structured_output": {
                "tool": "screen_select",
                "value": "Top Pick",
                "node_index": -1,
                "x": 320,
                "y": 240,
                "keys": ["right", "enter"],
            },
        }

        def fake_run(cmd, input=None, capture_output=True, timeout=None, env=None):
            captured["cmd"] = cmd
            captured["stdin"] = input.decode("utf-8")
            return subprocess.CompletedProcess(
                cmd, 0, stdout=json.dumps(envelope).encode("utf-8"), stderr=b""
            )

        with tempfile.TemporaryDirectory() as td:
            planner = CodexPlanner(
                tmp_dir=Path(td),
                runner=fake_run,
                orchestrator="claude-code",
                model="sonnet",
                reasoning_effort="medium",
            )
            screen = ScreenContext(
                package="com.google.android.youtube.tv",
                width=1920,
                height=1080,
                nodes=[],
                screenshot_b64=base64.b64encode(b"\xff\xd8\xff\xe0testjpeg").decode("ascii"),
            )
            res = planner.plan(
                "Select the second card on screen",
                CapabilityRegistry.from_payload(SAMPLE_APPS),
                screen=screen,
            )
            self.assertEqual(res["tool"], "screen_select")
            self.assertEqual(res["keys"], ["right", "enter"])
            self.assertEqual(captured["cmd"][0], "claude")
            self.assertIn("--json-schema", captured["cmd"])
            self.assertIn("--effort", captured["cmd"])
            self.assertIn("--add-dir", captured["cmd"])
            self.assertIn("Inspect the TV screenshot image at", captured["stdin"])

    def test_antigravity_orchestrator_builds_agy_print_command_and_parses_result(self) -> None:
        captured = {}
        envelope = {"result": '{"tool":"app","value":"youtube"}'}

        def fake_run(cmd, input=None, capture_output=True, timeout=None, env=None):
            captured["cmd"] = cmd
            return subprocess.CompletedProcess(
                cmd, 0, stdout=json.dumps(envelope).encode("utf-8"), stderr=b""
            )

        planner = CodexPlanner(
            runner=fake_run,
            orchestrator="antigravity",
            model="Gemini Helium (Medium)",
            reasoning_effort="medium",
        )
        res = planner.plan("Open YouTube", CapabilityRegistry.from_payload(SAMPLE_APPS))
        self.assertEqual(res, {"tool": "app", "value": "youtube"})
        self.assertEqual(captured["cmd"][0], "agy")
        self.assertIn("--print", captured["cmd"])
        self.assertIn("--json-schema", captured["cmd"])
        self.assertIn("--mode", captured["cmd"])
        self.assertIn("plan", captured["cmd"])

    def test_omp_orchestrator_attaches_at_image_and_parses_ndjson_stream(self) -> None:
        captured = {}
        ndjson = "\n".join(
            [
                json.dumps({"type": "status", "message": "thinking"}),
                json.dumps(
                    {
                        "type": "assistant",
                        "message": {
                            "content": [{"type": "text", "text": '{"tool":"control","value":"mute"}'}]
                        },
                    }
                ),
            ]
        )

        def fake_run(cmd, input=None, capture_output=True, timeout=None, env=None):
            captured["cmd"] = cmd
            return subprocess.CompletedProcess(cmd, 0, stdout=ndjson.encode("utf-8"), stderr=b"")

        with tempfile.TemporaryDirectory() as td:
            planner = CodexPlanner(
                tmp_dir=Path(td),
                runner=fake_run,
                orchestrator="omp",
                model="sonnet",
                reasoning_effort="low",
            )
            screen = ScreenContext(
                package="com.google.android.youtube.tv",
                width=1920,
                height=1080,
                nodes=[],
                screenshot_b64=base64.b64encode(b"\xff\xd8\xff\xe0jpg").decode("ascii"),
            )
            res = planner.plan(
                "Click the blue icon on screen", CapabilityRegistry.from_payload(SAMPLE_APPS), screen=screen
            )
            self.assertEqual(res, {"tool": "control", "value": "mute"})
            self.assertEqual(captured["cmd"][0], "omp")
            self.assertIn("--no-tools", captured["cmd"])
            self.assertIn("--thinking=low", captured["cmd"])
            self.assertTrue(any(arg.startswith("@") for arg in captured["cmd"]), "omp must pass @<image>")

    def test_detect_host_accelerators_and_gpu_validation(self) -> None:
        with mock.patch.object(orchestrators, "cuda_available", return_value=False):
            with mock.patch.dict(
                os.environ,
                {
                    "TVVOICE_ASR_ENDPOINT": "http://host.docker.internal:8000/v1/audio/transcriptions",
                    "TVVOICE_ASR_ACCELERATOR": "apple-ane",
                },
                clear=False,
            ):
                accels = orchestrators.detect_host_accelerators()
                self.assertIn("apple-ane", accels)
                # "gpu" validates cleanly whenever any accelerator is available
                orchestrators.HostConfigStore.validate_asr_update(asr_device="gpu", verify_runtime=True)
            with mock.patch.object(orchestrators, "detect_host_accelerators", return_value=[]):
                with self.assertRaises(ValueError):
                    orchestrators.HostConfigStore.validate_asr_update(asr_device="gpu", verify_runtime=True)


if __name__ == "__main__":
    unittest.main()
