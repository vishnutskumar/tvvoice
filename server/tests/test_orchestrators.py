"""Adversarial unit tests for all 4 CLI orchestrators (codex, claude-code, antigravity, omp)."""

from __future__ import annotations

import base64
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

from capabilities import CapabilityRegistry
from orchestrators import (
    SUPPORTED_ORCHESTRATORS,
    OrchestratorConfig,
    create_orchestrator,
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
    def test_supports_all_four_orchestrators_and_aliases(self) -> None:
        self.assertEqual(SUPPORTED_ORCHESTRATORS, ("codex", "claude-code", "antigravity", "omp"))
        self.assertEqual(OrchestratorConfig.from_env(name="claude").name, "claude-code")
        self.assertEqual(OrchestratorConfig.from_env(name="agy").name, "antigravity")
        with self.assertRaises(ValueError):
            OrchestratorConfig.from_env(name="unknown-cli")
        with self.assertRaises(ValueError):
            create_orchestrator("unknown-cli")

    def test_codex_orchestrator_supports_native_and_wsl_modes(self) -> None:
        captured = {}

        def fake_run(cmd, input=None, capture_output=True, timeout=None):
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

        def fake_run(cmd, input=None, capture_output=True, timeout=None):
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

        def fake_run(cmd, input=None, capture_output=True, timeout=None):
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

        def fake_run(cmd, input=None, capture_output=True, timeout=None):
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


if __name__ == "__main__":
    unittest.main()
