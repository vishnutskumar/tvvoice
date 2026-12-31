"""Unit tests for multi-CLI cheap-model AGENTS.md synchronization hook."""

from __future__ import annotations

import importlib.util
import os
import subprocess
import sys
import unittest
from pathlib import Path
from unittest import mock

SCRIPT_PATH = Path(__file__).resolve().parents[2] / "scripts" / "sync_agents_md.py"
_SPEC = importlib.util.spec_from_file_location("sync_agents_md", SCRIPT_PATH)
assert _SPEC is not None and _SPEC.loader is not None
sync_agents_md = importlib.util.module_from_spec(_SPEC)
sys.modules[_SPEC.name] = sync_agents_md
_SPEC.loader.exec_module(sync_agents_md)


class TestSyncAgentsMd(unittest.TestCase):
    def test_falls_back_across_installed_cheap_clis_until_one_succeeds(self) -> None:
        attempted: list[str] = []

        def fake_runner(cmd, **_kwargs):
            attempted.append(cmd[0])
            if cmd[0] == "codex":
                return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="not signed in")
            if cmd[0] == "claude":
                return subprocess.CompletedProcess(
                    cmd,
                    0,
                    stdout=(
                        "# `scripts/` — Helper Scripts\n\n"
                        "## What & Why\n\n- Owns scripts.\n\n"
                        "## Special Commands & Gotchas\n\n- Run bash -n.\n"
                    ),
                    stderr="",
                )
            return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="unused")

        candidates = [
            spec for spec in sync_agents_md.CHEAP_AGENT_CLIS if spec.id in ("codex", "claude", "gemini")
        ]
        prose, used = sync_agents_md.draft_prose_with_any_agent(
            "scripts", "", ["start-host.sh"], "1 file changed", candidates=candidates, runner=fake_runner
        )
        self.assertEqual(used, "claude")
        self.assertEqual(attempted, ["codex", "claude"])
        assert prose is not None
        self.assertIn("## What & Why", prose)

    def test_rejects_llm_output_with_personal_paths_and_tries_next_cli(self) -> None:
        bad_path = "/" + "Users/alice/code"

        def fake_runner(cmd, **_kwargs):
            if cmd[0] == "codex":
                return subprocess.CompletedProcess(
                    cmd,
                    0,
                    stdout=f"# `scripts/` — Bad\n\n## What & Why\n\n- Found at {bad_path}\n",
                    stderr="",
                )
            return subprocess.CompletedProcess(
                cmd,
                0,
                stdout="# `scripts/` — Clean\n\n## What & Why\n\n- Clean relative guide.\n",
                stderr="",
            )

        candidates = [spec for spec in sync_agents_md.CHEAP_AGENT_CLIS if spec.id in ("codex", "gemini")]
        prose, used = sync_agents_md.draft_prose_with_any_agent(
            "scripts", "", ["start-host.sh"], "", candidates=candidates, runner=fake_runner
        )
        self.assertEqual(used, "gemini")
        assert prose is not None
        self.assertNotIn(bad_path, prose)

    def test_skips_llm_in_ci_and_honors_preferred_cli(self) -> None:
        with mock.patch.dict(os.environ, {"CI": "true"}, clear=False):
            self.assertFalse(sync_agents_md._llm_enabled([]))
        with mock.patch.dict(os.environ, {"TVVOICE_AGENTS_CLI": "agy"}, clear=False):
            selected = sync_agents_md.select_candidate_clis(which_fn=lambda b: f"C:\\Tools\\{b}.cmd")
            self.assertEqual(selected[0][0].id, "agy")
            self.assertEqual(selected[0][1], "C:\\Tools\\agy.cmd")

        captured_cmd: list[str] = []

        def fake_win_runner(cmd, **_kwargs):
            captured_cmd.extend(cmd)
            return subprocess.CompletedProcess(
                cmd, 0, stdout="# `scripts/` — Win\n\n## What & Why\n\n- Works on Windows.\n", stderr=""
            )

        codex_spec = sync_agents_md.CHEAP_AGENT_CLIS[0]
        prose, used = sync_agents_md.draft_prose_with_any_agent(
            "scripts",
            "",
            ["start-host.sh"],
            "",
            candidates=[(codex_spec, "C:\\Tools\\codex.cmd")],
            runner=fake_win_runner,
        )
        self.assertEqual(used, "codex")
        self.assertEqual(captured_cmd[0], "C:\\Tools\\codex.cmd")
        assert prose is not None


if __name__ == "__main__":
    unittest.main()
