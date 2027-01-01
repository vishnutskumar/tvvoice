"""Tests for cross-platform Docker host bootstrap and TVVOICE_DATA_DIR path resolution."""

from __future__ import annotations

import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

from lan import relay  # noqa: E402

import docker_entrypoint  # noqa: E402
import host_auth  # noqa: E402
import remote_v2  # noqa: E402
from orchestrators import HostConfigStore  # noqa: E402


@unittest.skipIf(os.name == "nt", "The Docker host installer runs in a Linux container.")
class ContainerAgentSetupTests(unittest.TestCase):
    def test_interactive_setup_reprompts_and_uses_the_selected_agent(self) -> None:
        with (
            tempfile.TemporaryDirectory() as tmp,
            mock.patch.dict(os.environ, {"TVVOICE_DATA_DIR": tmp, "TVVOICE_ORCHESTRATOR": "codex"}),
            mock.patch("sys.stdin.isatty", return_value=True),
            mock.patch("builtins.input", side_effect=["unknown", "2"]) as prompt,
            mock.patch("agent_setup.install_agent") as install,
            mock.patch("agent_setup.sign_in", return_value=False) as sign_in,
        ):
            self.assertEqual(docker_entrypoint.main(["docker_entrypoint.py", "setup-agent"]), 1)
            self.assertEqual(prompt.call_count, 2)
            self.assertEqual(install.call_args.args[0].id, "claude-code")
            self.assertEqual(sign_in.call_args.args[0].id, "claude-code")
            self.assertFalse((Path(tmp) / "host_config.json").exists())

    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.data = Path(tmp.name)
        self.installs: list[str] = []
        self.sign_ins: list[str] = []
        self.after_login = lambda: None
        self.login_saves_credentials = True
        env = {**os.environ, "TVVOICE_DATA_DIR": tmp.name, "TVVOICE_ORCHESTRATOR": "codex"}
        for key in (*host_auth.TOOL_API_KEY_ENV.values(), "TVVOICE_SUBSCRIPTION_PROFILE", "TVVOICE_AGENT"):
            env.pop(key, None)
        env_patch = mock.patch.dict(os.environ, env, clear=True)
        env_patch.start()
        self.addCleanup(env_patch.stop)

    @staticmethod
    def auth_file(binary, env):
        profile = Path(env["CLAUDE_CONFIG_DIR" if binary == "claude" else "CODEX_HOME"])
        return profile / (".credentials.json" if binary == "claude" else "auth.json")

    def fake_run(self, args, **kwargs):
        if args[0] == "npm":
            self.assertEqual(len([part for part in args if part.startswith("@")]), 1)
            binary = "claude" if args[-1].startswith("@anthropic-ai/claude-code@") else "codex"
            self.installs.append(binary)
            executable = Path(args[args.index("--prefix") + 1]) / "bin" / binary
            executable.parent.mkdir(parents=True)
            executable.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            executable.chmod(0o755)
            return subprocess.CompletedProcess(args, 0)
        self.assertEqual(args[-1], "status")
        marker = self.auth_file(args[0], kwargs["env"])
        return subprocess.CompletedProcess(args, 0 if marker.is_file() else 1)

    def fake_login(self, args, *, env):
        binary = args[0]
        self.sign_ins.append(binary)
        self.assertIsNotNone(shutil.which(binary, path=env["PATH"]))
        self.after_login()
        if self.login_saves_credentials:
            auth = self.auth_file(binary, env)
            payload = (
                {"claudeAiOauth": {"accessToken": "fixture"}}
                if binary == "claude"
                else {"tokens": {"access_token": "fixture"}}
            )
            auth.write_text(json.dumps(payload), encoding="utf-8")
        return 0

    def run_setup(self, *args):
        with (
            mock.patch("agent_setup.subprocess.run", side_effect=self.fake_run),
            mock.patch("agent_setup.subprocess.call", side_effect=self.fake_login),
        ):
            return docker_entrypoint.main(["docker_entrypoint.py", "setup-agent", *args])

    def test_setup_installs_selected_agent_signs_in_and_reuses_volume(self) -> None:
        self.assertEqual(self.run_setup("claude-code"), 0)
        self.assertEqual(HostConfigStore().resolve_config().name, "claude-code")
        self.assertTrue((self.data / "agents/bin/claude").is_symlink())
        self.assertEqual(self.run_setup(), 0)
        self.assertEqual(self.installs, ["claude"])
        self.assertEqual(self.sign_ins, ["claude"])

    def test_setup_requires_credentials_and_keeps_existing_agent_if_login_is_incomplete(self) -> None:
        preferences = self.data / "auth/claude/config.json"
        preferences.parent.mkdir(parents=True)
        preferences.write_text('{"theme":"dark"}', encoding="utf-8")
        self.login_saves_credentials = False
        self.assertEqual(self.run_setup("claude-code"), 1)
        self.assertEqual(self.sign_ins, ["claude"])
        self.assertEqual(HostConfigStore().resolve_config().name, "codex")
        self.assertFalse((self.data / "agents/bin/claude").exists())

    def test_setup_keeps_a_newer_profile_selection_when_login_was_for_the_old_profile(self) -> None:
        store = HostConfigStore()
        store.update(subscription_profile="work")
        self.after_login = lambda: store.update(subscription_profile="personal")
        self.assertEqual(self.run_setup("claude-code"), 1)
        self.assertTrue((self.data / "auth/claude/work/.credentials.json").is_file())
        self.assertFalse((self.data / "agents/bin/claude").is_symlink())
        self.assertEqual(store.resolve_config().subscription_profile, "personal")
        self.assertEqual(store.resolve_config().name, "codex")

    def test_setup_detects_a_newer_agent_choice_even_when_selecting_the_previous_agent(self) -> None:
        store = HostConfigStore()
        self.after_login = lambda: store.update(orchestrator="claude-code")
        self.assertEqual(self.run_setup("codex"), 1)
        self.assertEqual(store.resolve_config().name, "claude-code")

    def test_failed_install_or_unknown_agent_does_not_select_an_agent(self) -> None:
        with (
            tempfile.TemporaryDirectory() as tmp,
            mock.patch.dict(os.environ, {"TVVOICE_DATA_DIR": tmp, "TVVOICE_ORCHESTRATOR": "codex"}),
            mock.patch("agent_setup.subprocess.run", side_effect=OSError("registry offline")) as npm,
            mock.patch("agent_setup.subprocess.call") as login,
        ):
            self.assertEqual(
                docker_entrypoint.main(["docker_entrypoint.py", "setup-agent", "unknown-agent"]), 1
            )
            npm.assert_not_called()
            self.assertEqual(
                docker_entrypoint.main(["docker_entrypoint.py", "setup-agent", "claude-code"]), 1
            )
            npm.assert_called_once()
            login.assert_not_called()
            self.assertFalse((Path(tmp) / "host_config.json").exists())


class DockerHostConfigTests(unittest.TestCase):
    def test_relay_paths_use_data_dir_when_set(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"TVVOICE_DATA_DIR": tmp}, clear=False):
                token, cert, key = relay.resolve_relay_paths(Path("/legacy"))
                self.assertEqual(token, Path(tmp) / "token")
                self.assertEqual(cert, Path(tmp) / "certs" / "server.crt")
                self.assertEqual(key, Path(tmp) / "certs" / "server.key")

    def test_pairings_dir_uses_data_dir_when_set(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            env = {"TVVOICE_DATA_DIR": tmp}
            with mock.patch.dict(os.environ, env, clear=False):
                os.environ.pop("TVVOICE_PAIRINGS_DIR", None)
                self.assertEqual(remote_v2.default_pairings_dir(), Path(tmp) / "remote_pairings")

    def test_ensure_token_creates_once_and_is_idempotent(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            data = Path(tmp)
            with mock.patch.dict(os.environ, {}, clear=False):
                os.environ.pop("TVVOICE_TOKEN_FILE", None)
                os.environ.pop("TVVOICE_BEARER_TOKEN", None)
                path1, created1 = docker_entrypoint.ensure_token(data)
                tok1 = path1.read_text(encoding="utf-8").strip()
                self.assertTrue(created1)
                self.assertGreaterEqual(len(tok1), 32)

                path2, created2 = docker_entrypoint.ensure_token(data)
                tok2 = path2.read_text(encoding="utf-8").strip()
                self.assertFalse(created2)
                self.assertEqual(tok1, tok2)

    def test_bootstrap_generates_tls_cert_and_token_when_openssl_present(self) -> None:
        if not shutil.which("openssl"):
            self.skipTest("openssl not installed")
        with tempfile.TemporaryDirectory() as tmp:
            data = Path(tmp)
            with mock.patch.dict(os.environ, {"TVVOICE_HOST_IP": "192.168.1.50"}, clear=False):
                os.environ.pop("TVVOICE_TOKEN_FILE", None)
                os.environ.pop("TVVOICE_TLS_CERT", None)
                os.environ.pop("TVVOICE_TLS_KEY", None)
                docker_entrypoint.bootstrap_data_dir(data)
                self.assertTrue((data / "token").is_file())
                self.assertTrue((data / "certs" / "server.crt").is_file())
                self.assertTrue((data / "certs" / "server.key").is_file())
                self.assertTrue((data / "models").is_dir())
                self.assertTrue((data / "remote_pairings").is_dir())

                # Second call must keep existing cert/key intact.
                cert_before = (data / "certs" / "server.crt").read_bytes()
                docker_entrypoint.bootstrap_data_dir(data)
                self.assertEqual((data / "certs" / "server.crt").read_bytes(), cert_before)

    def test_pairing_store_resolves_windows_paths_inside_linux_volume(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            store_dir = Path(tmp)
            cert = store_dir / "living_room_cert.pem"
            key = store_dir / "living_room_key.pem"
            cert.write_text("CERT", encoding="utf-8")
            key.write_text("KEY", encoding="utf-8")
            (store_dir / "pairings.json").write_text(
                '{"living_room": {"tv_id": "living_room", "host": "192.168.1.99", '
                '"certfile": "C:\\\\tvvoice\\\\remote_pairings\\\\living_room_cert.pem", '
                '"keyfile": "C:\\\\tvvoice\\\\remote_pairings\\\\living_room_key.pem", '
                '"peer_fingerprint": "abc"}}',
                encoding="utf-8",
            )
            store = remote_v2.JsonPairingStore(store_dir)
            rec = store.get_by_host("192.168.1.99")
            self.assertIsNotNone(rec)
            assert rec is not None
            self.assertEqual(rec.certfile, str(cert))
            self.assertEqual(rec.keyfile, str(key))

    def test_pairing_code_exchange_is_case_insensitive_and_single_use(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            data = Path(tmp)
            code = host_auth.create_pairing_code(data_dir=data)
            self.assertRegex(code, r"^[A-Z2-9]{3}-[A-Z2-9]{3}$")

            # Lowercase without hyphen is normalized and accepted once.
            tok = host_auth.exchange_pairing_code(
                code.replace("-", "").lower(), "secret-token-123", data_dir=data
            )
            self.assertEqual(tok, "secret-token-123")

            # Replaying the exact same code must fail with 403 (burned).
            with self.assertRaises(host_auth.PairingExchangeError) as ctx:
                host_auth.exchange_pairing_code(code, "secret-token-123", data_dir=data)
            self.assertEqual(ctx.exception.status_code, 403)

    def test_pairing_code_locks_out_after_five_wrong_attempts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            data = Path(tmp)
            code = host_auth.create_pairing_code(data_dir=data)
            wrong = "AAA-AAA" if code != "AAA-AAA" else "BBB-BBB"

            for _ in range(4):
                with self.assertRaises(host_auth.PairingExchangeError) as ctx:
                    host_auth.exchange_pairing_code(wrong, "tok", data_dir=data)
                self.assertEqual(ctx.exception.status_code, 403)

            # 5th wrong attempt triggers 429 lockout and deletes pairing state.
            with self.assertRaises(host_auth.PairingExchangeError) as ctx:
                host_auth.exchange_pairing_code(wrong, "tok", data_dir=data)
            self.assertEqual(ctx.exception.status_code, 429)

            # Even the real code is now rejected because state was burned.
            with self.assertRaises(host_auth.PairingExchangeError) as ctx:
                host_auth.exchange_pairing_code(code, "tok", data_dir=data)
            self.assertEqual(ctx.exception.status_code, 403)

    def test_pairing_code_rejects_expired_and_malformed_codes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            data = Path(tmp)
            with self.assertRaises(host_auth.PairingExchangeError) as bad_ctx:
                host_auth.exchange_pairing_code("AB-1", "tok", data_dir=data)
            self.assertEqual(bad_ctx.exception.status_code, 422)

            code = host_auth.create_pairing_code(data_dir=data, ttl_seconds=-1)
            with self.assertRaises(host_auth.PairingExchangeError) as exp_ctx:
                host_auth.exchange_pairing_code(code, "tok", data_dir=data)
            self.assertEqual(exp_ctx.exception.status_code, 410)


class DockerApkInstallerTests(unittest.TestCase):
    def test_downloads_32_bit_release_apk_for_32_bit_android_11_tv(self) -> None:
        tag = "v1.0.0"
        apk = b"test APK"
        variants = ["android30-fireos8-armeabi-v7a", "android33-arm64-v8a", "universal-android-firetv"]
        apk_names = [f"tvvoice-{tag}-{variant}.apk" for variant in variants]
        assets = [
            {"name": name, "browser_download_url": f"https://example.test/{name}"}
            for apk_name in apk_names
            for name in (apk_name, f"{apk_name}.sha256")
        ]
        release = io.BytesIO(json.dumps({"tag_name": tag, "assets": assets}).encode())
        checksum = io.BytesIO(hashlib.sha256(apk).hexdigest().encode())

        with (
            tempfile.TemporaryDirectory() as tmp,
            mock.patch.object(docker_entrypoint.urllib.request, "urlopen", side_effect=[release, checksum]),
            mock.patch.object(
                docker_entrypoint.urllib.request,
                "urlretrieve",
                side_effect=lambda _, path: Path(path).write_bytes(apk),
            ) as download,
        ):
            result = docker_entrypoint._download_verified_release_apk(
                Path(tmp), "example/repo", 30, ["armeabi-v7a"]
            )
            self.assertEqual(result.name, apk_names[0])
            self.assertEqual(result.read_bytes(), apk)
            download.assert_called_once_with(f"https://example.test/{apk_names[0]}", str(result))

    def test_refuses_to_download_when_release_lacks_a_compatible_verified_apk(self) -> None:
        release = {
            "tag_name": "v1.0.0",
            "assets": [{"name": "tvvoice-v1.0.0-universal-android-firetv.apk"}],
        }
        with (
            tempfile.TemporaryDirectory() as tmp,
            mock.patch.object(
                docker_entrypoint.urllib.request,
                "urlopen",
                return_value=io.BytesIO(json.dumps(release).encode()),
            ),
            mock.patch.object(docker_entrypoint.urllib.request, "urlretrieve") as download,
            self.assertRaisesRegex(RuntimeError, "No compatible APK with a checksum"),
        ):
            docker_entrypoint._download_verified_release_apk(Path(tmp), "example/repo", 30, ["armeabi-v7a"])
        download.assert_not_called()

    def test_configure_tv_permissions_uses_role_manager_and_preserves_existing_services(self) -> None:
        executed: list[list[str]] = []

        def fake_check_output(cmd: list[str], **_kwargs: object) -> str:
            if cmd[-2:] == ["am", "get-current-user"]:
                return "0\n"
            if cmd[-1] == "enabled_accessibility_services":
                return "com.other/.Service\n"
            if cmd[-1] == "voice_interaction_service":
                return "local.tvvoice/.Assistant\n"
            raise AssertionError(f"Unexpected check_output: {cmd}")

        def fake_run(cmd: list[str], **_kwargs: object) -> mock.MagicMock:
            executed.append(cmd)
            return mock.MagicMock(returncode=0)

        with (
            mock.patch.object(docker_entrypoint.subprocess, "check_output", side_effect=fake_check_output),
            mock.patch.object(docker_entrypoint.subprocess, "run", side_effect=fake_run),
        ):
            docker_entrypoint._configure_tv_permissions(["adb", "-s", "192.0.2.10:5555"])

        shell_cmds = [cmd[-1] for cmd in executed]
        self.assertTrue(
            any("com.other/.Service:local.tvvoice/local.tvvoice.Shortcut" in c for c in shell_cmds)
        )
        self.assertTrue(
            any(
                "cmd role add-role-holder --user 0 android.app.role.ASSISTANT local.tvvoice" in c
                for c in shell_cmds
            )
        )
        self.assertFalse(any("put secure voice_interaction_service" in c for c in shell_cmds))

    def test_configure_tv_permissions_falls_back_to_secure_settings_without_role_manager(self) -> None:
        executed: list[list[str]] = []
        voice_reads = iter(["null\n", "local.tvvoice/.Assistant\n"])

        def fake_check_output(cmd: list[str], **_kwargs: object) -> str:
            if cmd[-2:] == ["am", "get-current-user"]:
                return "0\n"
            if cmd[-1] == "enabled_accessibility_services":
                return "null\n"
            if cmd[-1] == "voice_interaction_service":
                return next(voice_reads)
            raise AssertionError(f"Unexpected check_output: {cmd}")

        def fake_run(cmd: list[str], **_kwargs: object) -> mock.MagicMock:
            executed.append(cmd)
            rc = 1 if "cmd role" in cmd[-1] else 0
            return mock.MagicMock(returncode=rc)

        with (
            mock.patch.object(docker_entrypoint.subprocess, "check_output", side_effect=fake_check_output),
            mock.patch.object(docker_entrypoint.subprocess, "run", side_effect=fake_run),
        ):
            docker_entrypoint._configure_tv_permissions(["adb", "-s", "192.0.2.10:5555"])

        shell_cmds = [cmd[-1] for cmd in executed]
        self.assertTrue(any("put secure assistant local.tvvoice/.Assistant" in c for c in shell_cmds))
        self.assertTrue(
            any("put secure voice_interaction_service local.tvvoice/.Assistant" in c for c in shell_cmds)
        )
        self.assertTrue(
            any("put secure voice_recognition_service local.tvvoice/.Recognizer" in c for c in shell_cmds)
        )


class CrossPlatformSetupScriptTests(unittest.TestCase):
    REPO_ROOT = Path(__file__).resolve().parents[2]

    def test_posix_setup_script_syntax_and_mocked_flow(self) -> None:
        setup_sh = self.REPO_ROOT / "scripts" / "setup.sh"
        self.assertTrue(setup_sh.is_file())
        if shutil.which("sh") is None:
            self.skipTest("sh not available on this OS")

        # Strict POSIX syntax check (works on dash/ash/sh/zsh/bash)
        res = subprocess.run(["sh", "-n", str(setup_sh)], capture_output=True, text=True, check=False)
        self.assertEqual(res.returncode, 0, res.stderr)

        # --help exits 0 without touching Docker
        help_res = subprocess.run(
            ["sh", str(setup_sh), "--help"], capture_output=True, text=True, check=False
        )
        self.assertEqual(help_res.returncode, 0, help_res.stderr)
        self.assertIn("--tv <IP>", help_res.stdout)

        # End-to-end mocked Docker run inside a local repo copy (avoids network)
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            fake_bin = tmp_path / "bin"
            fake_bin.mkdir()
            log_file = tmp_path / "docker.log"
            fake_docker = fake_bin / "docker"
            fake_docker.write_text(
                f'#!/usr/bin/env sh\necho "$*" >> "{log_file}"\n'
                'case " $* " in *" agent-setup "*) exit "${FIXTURE_AGENT_STATUS:-0}";; esac\nexit 0\n',
                encoding="utf-8",
            )
            fake_docker.chmod(0o755)

            repo_copy = tmp_path / "repo"
            (repo_copy / "scripts").mkdir(parents=True)
            shutil.copy2(self.REPO_ROOT / "docker-compose.yml", repo_copy / "docker-compose.yml")
            shutil.copy2(self.REPO_ROOT / "docker-compose.gpu.yml", repo_copy / "docker-compose.gpu.yml")
            shutil.copy2(
                self.REPO_ROOT / "scripts" / "start-host.sh", repo_copy / "scripts" / "start-host.sh"
            )
            (repo_copy / "Dockerfile").write_text("FROM scratch\n", encoding="utf-8")

            env = os.environ.copy()
            env["PATH"] = f"{fake_bin}{os.pathsep}{env.get('PATH', '')}"
            run_res = subprocess.run(
                [
                    "sh",
                    str(setup_sh),
                    "--dir",
                    str(repo_copy),
                    "--cpu",
                    "--agent",
                    "claude-code",
                    "--tv",
                    "192.0.2.55",
                ],
                capture_output=True,
                text=True,
                env=env,
                check=False,
            )
            self.assertEqual(run_res.returncode, 0, run_res.stdout + run_res.stderr)
            logged = log_file.read_text(encoding="utf-8")
            self.assertIn("compose version", logged)
            self.assertIn("pull", logged)
            self.assertIn("up -d", logged)
            self.assertIn("TVVOICE_AGENT=claude-code", logged)
            self.assertIn("compose run --rm tvvoice install-apk 192.0.2.55", logged)
            self.assertLess(logged.index("setup-agent"), logged.index("up -d"))
            self.assertLess(logged.index("up -d"), logged.index("install-apk"))

            for status in (17, 130, 42):
                with self.subTest(agent_status=status):
                    log_file.unlink()
                    env["FIXTURE_AGENT_STATUS"] = str(status)
                    result = subprocess.run(
                        ["sh", str(setup_sh), "--dir", str(repo_copy), "--skip-tv", "--cpu"],
                        stdin=subprocess.DEVNULL,
                        capture_output=True,
                        text=True,
                        env=env,
                        check=False,
                    )
                    calls = log_file.read_text(encoding="utf-8")
                    if status == 42:
                        self.assertEqual(result.returncode, 0, result.stderr)
                        self.assertIn("predates guided agent setup", result.stdout)
                        self.assertIn("up -d", calls)
                    else:
                        self.assertEqual(result.returncode, status)
                        self.assertNotIn("predates guided agent setup", result.stdout)
                        self.assertNotIn("up -d", calls)

    def test_windows_powershell_setup_script_has_expected_flags_and_parity(self) -> None:
        setup_ps1 = self.REPO_ROOT / "scripts" / "setup.ps1"
        self.assertTrue(setup_ps1.is_file())
        src = setup_ps1.read_text(encoding="utf-8")
        for expected in (
            "[string]$TvIp",
            "[string]$Agent",
            "setup-agent",
            "[string]$Dir",
            "[switch]$Cpu",
            "[switch]$Build",
            "[switch]$SkipTv",
            "TVVOICE_TV_IP",
            "TVVOICE_FORCE_CPU",
            "docker-compose.yml",
            "docker-compose.gpu.yml",
            "install-apk",
        ):
            self.assertIn(expected, src)
        self.assertEqual(src.count("{"), src.count("}"))
        self.assertEqual(src.count("("), src.count(")"))


if __name__ == "__main__":
    unittest.main()
