#!/usr/bin/env python3
"""Cross-platform container entrypoint & process supervisor for TV Voice host.

Responsibilities:
- Bootstraps durable credentials (Bearer token + local TLS cert/key) inside TVVOICE_DATA_DIR
  on first run so `docker compose up -d` works out-of-the-box as an always-on background service.
- Installs user-selected CLI agents and signs in through the vendor CLI.
- Supports one-time interactive TV Remote v2 pairing via `pair <tv_ip> [tv_id]`.
- Supervises both `indic_tv.py` (ASR + planner) and `lan/relay.py` (TLS relay), forwarding
  SIGTERM/SIGINT cleanly and exiting non-zero if either child crashes so Docker restarts it.
"""

from __future__ import annotations

import argparse
import hashlib
import ipaddress
import json
import os
import secrets
import shlex
import shutil
import signal
import site
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path
from urllib.parse import urlsplit

SERVER_DIR = Path(__file__).resolve().parent


def discover_nvidia_lib_dirs() -> list[str]:
    """Locate pip-installed NVIDIA CUDA shared library dirs on Linux for LD_LIBRARY_PATH."""
    dirs: list[str] = []
    for sp in site.getsitepackages():
        nvidia_root = Path(sp) / "nvidia"
        if not nvidia_root.is_dir():
            continue
        for lib_dir in sorted(nvidia_root.glob("*/lib")):
            if lib_dir.is_dir():
                dirs.append(str(lib_dir))
    return dirs


def ensure_token(data_dir: Path) -> tuple[Path, bool]:
    """Ensure a high-entropy Bearer token exists in data_dir/token; return (path, created)."""
    token_path = Path(os.environ.get("TVVOICE_TOKEN_FILE", "").strip() or (data_dir / "token"))
    token_path.parent.mkdir(parents=True, exist_ok=True)
    if token_path.is_file() and token_path.read_text(encoding="utf-8").strip():
        return token_path, False
    env_token = os.environ.get("TVVOICE_BEARER_TOKEN", "").strip()
    token = env_token or secrets.token_urlsafe(32)
    token_path.write_text(token + "\n", encoding="utf-8")
    try:
        os.chmod(token_path, 0o600)
    except OSError:
        pass
    return token_path, True


def ensure_tls_cert(data_dir: Path) -> tuple[Path, Path, bool]:
    """Ensure a local TLS server cert/key pair exists for the LAN relay."""
    cert_dir = data_dir / "certs"
    cert_path = Path(os.environ.get("TVVOICE_TLS_CERT", "").strip() or (cert_dir / "server.crt"))
    key_path = Path(os.environ.get("TVVOICE_TLS_KEY", "").strip() or (cert_dir / "server.key"))
    if cert_path.is_file() and key_path.is_file():
        return cert_path, key_path, False

    cert_path.parent.mkdir(parents=True, exist_ok=True)
    key_path.parent.mkdir(parents=True, exist_ok=True)
    san_entries = ["DNS:localhost", "IP:127.0.0.1"]
    host_ip = os.environ.get("TVVOICE_HOST_IP", "").strip()
    if host_ip:
        san_entries.append(f"IP:{host_ip}")
    cmd = [
        "openssl",
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        str(key_path),
        "-out",
        str(cert_path),
        "-days",
        "825",
        "-subj",
        "/CN=tvvoice-host",
        "-addext",
        "subjectAltName=" + ",".join(san_entries),
    ]
    subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    try:
        os.chmod(key_path, 0o600)
    except OSError:
        pass
    return cert_path, key_path, True


def bootstrap_data_dir(data_dir: Path) -> None:
    """Initialize persistent volume structure, Bearer token, and TLS certificates."""
    data_dir.mkdir(parents=True, exist_ok=True)
    (data_dir / "models").mkdir(parents=True, exist_ok=True)
    (data_dir / "remote_pairings").mkdir(parents=True, exist_ok=True)
    (data_dir / "auth" / "codex").mkdir(parents=True, exist_ok=True)

    token_path, created_token = ensure_token(data_dir)
    cert_path, _, created_cert = ensure_tls_cert(data_dir)
    if created_token:
        from host_auth import create_pairing_code

        code = create_pairing_code(data_dir)
        print("============================================================", flush=True)
        print("TV Voice Host initialized — ready for first-time TV pairing!", flush=True)
        print(f"  Pairing Code (valid 10 min): {code}", flush=True)
        print("  Enter this code on TV: TV Voice -> AI & Host -> Pair With Host", flush=True)
        print("  Need a new code later? Run: docker compose run --rm tvvoice pair-code", flush=True)
        print("============================================================", flush=True)
    if created_cert:
        print(f"Generated local TLS certificate at {cert_path}", flush=True)


def run_supervisor(data_dir: Path) -> int:
    bootstrap_data_dir(data_dir)
    env = os.environ.copy()
    env["TVVOICE_DATA_DIR"] = str(data_dir)
    env["PYTHONUNBUFFERED"] = "1"
    nvidia_libs = discover_nvidia_lib_dirs()
    if nvidia_libs:
        existing_ld = env.get("LD_LIBRARY_PATH", "")
        env["LD_LIBRARY_PATH"] = os.pathsep.join(nvidia_libs + ([existing_ld] if existing_ld else []))

    asr_proc = subprocess.Popen(
        [sys.executable, str(SERVER_DIR / "indic_tv.py")], cwd=str(SERVER_DIR), env=env
    )
    relay_proc = subprocess.Popen(
        [sys.executable, str(SERVER_DIR / "lan" / "relay.py")], cwd=str(SERVER_DIR), env=env
    )
    children = [asr_proc, relay_proc]
    stopping = False

    def _handle_stop(signum: int, _frame: object) -> None:
        nonlocal stopping
        stopping = True
        for proc in children:
            if proc.poll() is None:
                proc.terminate()

    signal.signal(signal.SIGTERM, _handle_stop)
    signal.signal(signal.SIGINT, _handle_stop)

    try:
        while True:
            for proc in children:
                rc = proc.poll()
                if rc is not None:
                    if not stopping:
                        print(f"Child pid={proc.pid} exited with code {rc}; shutting down.", flush=True)
                    for other in children:
                        if other.poll() is None:
                            other.terminate()
                    for other in children:
                        try:
                            other.wait(timeout=5)
                        except subprocess.TimeoutExpired:
                            other.kill()
                    return 0 if stopping else (rc or 1)
            time.sleep(0.5)
    finally:
        for proc in children:
            if proc.poll() is None:
                proc.kill()


def _download_verified_release_apk(dest_dir: Path, repo: str, sdk: int, abis: list[str]) -> Path:
    """Download the latest GitHub Release APK and verify its SHA-256 checksum before installing."""
    api_url = f"https://api.github.com/repos/{repo}/releases/latest"
    req = urllib.request.Request(
        api_url, headers={"Accept": "application/vnd.github+json", "User-Agent": "tvvoice-host"}
    )
    with urllib.request.urlopen(req, timeout=15) as resp:
        release = json.loads(resp.read().decode("utf-8"))
    assets = {asset["name"]: asset for asset in release.get("assets", [])}
    targets = json.loads((SERVER_DIR.parent / "targets.json").read_text(encoding="utf-8"))
    candidates = []
    for variant in targets["android_variants"]:
        min_sdk = int(variant["min_sdk"])
        variant_abis = variant["abis"].split()
        name = f"tvvoice-{release['tag_name']}-{variant['variant']}.apk"
        if min_sdk <= sdk and name in assets and f"{name}.sha256" in assets:
            candidates.extend(
                (abis.index(abi), -min_sdk, len(variant_abis), name) for abi in variant_abis if abi in abis
            )
    if not candidates:
        raise RuntimeError(f"No compatible APK with a checksum for Android API {sdk} ({', '.join(abis)})")
    apk_name = min(candidates)[-1]
    apk_url = assets[apk_name]["browser_download_url"]
    sha_asset = assets[f"{apk_name}.sha256"]
    apk_path = dest_dir / apk_name
    print(f"Downloading {apk_name} from {repo} latest release...", flush=True)
    urllib.request.urlretrieve(apk_url, str(apk_path))
    sha_req = urllib.request.Request(
        str(sha_asset["browser_download_url"]), headers={"User-Agent": "tvvoice-host"}
    )
    with urllib.request.urlopen(sha_req, timeout=15) as sresp:
        checksum_fields = sresp.read().decode("utf-8").split()
    if not checksum_fields:
        raise RuntimeError(f"Empty SHA-256 checksum for {apk_name}")
    expected_hex = checksum_fields[0].lower()
    actual_hex = hashlib.sha256(apk_path.read_bytes()).hexdigest().lower()
    if actual_hex != expected_hex:
        apk_path.unlink(missing_ok=True)
        raise RuntimeError(f"SHA-256 mismatch for {apk_name} (expected {expected_hex}, got {actual_hex})")
    print(f"Verified SHA-256 checksum for {apk_name}", flush=True)
    return apk_path


def _discover_host_endpoints(adb: list[str], port: str) -> list[str]:
    # The TV observes the LAN address after Docker's bridge or desktop VM translates it.
    sockets = (
        """ss -tn 2>/dev/null | awk '$1 == "ESTAB" && $4 ~ /:5555$/ {print $5}'; """
        """netstat -tn 2>/dev/null | awk '$6 == "ESTABLISHED" && $4 ~ /:5555$/ {print $5}'"""
    )
    peers = subprocess.check_output([*adb, "shell", sockets], text=True, timeout=8)
    endpoints = {}
    for peer in peers.split():
        try:
            address = ipaddress.ip_address(peer.rsplit(":", 1)[0].strip("[]"))
        except ValueError:
            continue
        if isinstance(address, ipaddress.IPv6Address) and address.ipv4_mapped:
            address = address.ipv4_mapped
        if address.is_private and not (
            address.is_loopback or address.is_unspecified or address.is_link_local
        ):
            host = f"[{address}]" if address.version == 6 else str(address)
            endpoints[f"https://{host}:{port}"] = None
    return list(endpoints)


def _configure_tv_permissions(adb: list[str]) -> None:
    try:
        user = str(
            int(subprocess.check_output([*adb, "shell", "am", "get-current-user"], text=True, timeout=8))
        )
    except (ValueError, subprocess.SubprocessError):
        user = "0"
    settings = ["settings", "--user", user]
    current = subprocess.check_output(
        [*adb, "shell", *settings, "get", "secure", "enabled_accessibility_services"], text=True, timeout=8
    ).strip()
    # Keep other accessibility services enabled, including launcher integrations.
    services = [] if current in ("", "null") else current.split(":")
    if not {"local.tvvoice/.Shortcut", "local.tvvoice/local.tvvoice.Shortcut"}.intersection(services):
        services.append("local.tvvoice/local.tvvoice.Shortcut")
    for command in (
        ["pm", "grant", "--user", user, "local.tvvoice", "android.permission.RECORD_AUDIO"],
        [*settings, "put", "secure", "enabled_accessibility_services", ":".join(services)],
        [*settings, "put", "secure", "accessibility_enabled", "1"],
    ):
        subprocess.run([*adb, "shell", shlex.join(command)], check=True, timeout=8)

    # Prefer Android 10+ Role Manager so the default assistant survives reboot;
    # fall back to secure settings on older Android / Fire OS builds without `cmd role`.
    subprocess.run(
        [
            *adb,
            "shell",
            shlex.join(
                [
                    "cmd",
                    "role",
                    "add-role-holder",
                    "--user",
                    user,
                    "android.app.role.ASSISTANT",
                    "local.tvvoice",
                ]
            ),
        ],
        check=False,
        timeout=8,
    )
    assistant = subprocess.check_output(
        [*adb, "shell", *settings, "get", "secure", "voice_interaction_service"], text=True, timeout=8
    ).strip()
    if not assistant.startswith("local.tvvoice/"):
        for key, value in (
            ("assistant", "local.tvvoice/.Assistant"),
            ("voice_interaction_service", "local.tvvoice/.Assistant"),
            ("voice_recognition_service", "local.tvvoice/.Recognizer"),
        ):
            subprocess.run(
                [*adb, "shell", shlex.join([*settings, "put", "secure", key, value])],
                check=True,
                timeout=8,
            )
        assistant = subprocess.check_output(
            [*adb, "shell", *settings, "get", "secure", "voice_interaction_service"], text=True, timeout=8
        ).strip()
    if not assistant.startswith("local.tvvoice/"):
        raise RuntimeError("The TV did not activate TV Voice as its default assistant")


def _pair_installed_tv(adb: list[str], endpoints: list[str], data_dir: Path) -> int:
    from lan.relay import resolve_relay_paths

    from host_auth import create_pairing_code, discard_setup_pairing_code

    token_path, cert_path, _ = resolve_relay_paths(SERVER_DIR / "lan")
    if not token_path.is_file() or not cert_path.is_file():
        print("Start the Docker host before pairing the TV.", file=sys.stderr)
        return 1

    pin = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert_path.read_text(encoding="utf-8"))).hexdigest()
    request = secrets.token_hex(16)
    code = create_pairing_code(data_dir, ttl_seconds=150, setup_id=request)
    try:
        launch = [
            "am",
            "start",
            "-W",
            "-n",
            "local.tvvoice/.HostSetupActivity",
            "--es",
            "host_urls",
            ",".join(endpoints[:8]),
            "--es",
            "request_id",
            request,
            "--es",
            "certificate_pin",
            pin,
            "--es",
            "pairing_code",
            code,
        ]
        result = subprocess.run(
            [*adb, "shell", shlex.join(launch)], capture_output=True, text=True, check=False, timeout=15
        )
        if result.returncode or "Status: ok" not in result.stdout:
            print("The APK could not open TV Voice setup. Open TV Voice to pair manually.", file=sys.stderr)
            return 1

        print(
            "Pairing with the local Docker host. Choose Yes or No for the TV Voice permissions and default assistant on the TV.",
            flush=True,
        )
        deadline = time.monotonic() + 125
        while time.monotonic() < deadline:
            output = subprocess.check_output(
                [*adb, "logcat", "-d", "-b", "main", "-v", "raw", "-s", "TVVoiceHostSetup:I"],
                text=True,
                timeout=8,
            )
            lines = output.splitlines()
            allow_permissions = f"{request} paired_allow_permissions" in lines
            if allow_permissions or f"{request} paired_skip_permissions" in lines:
                if allow_permissions:
                    try:
                        _configure_tv_permissions(adb)
                    except (OSError, RuntimeError, subprocess.SubprocessError):
                        print(
                            "TV Voice is paired. Android did not finish applying every approved setting.",
                            file=sys.stderr,
                        )
                        print(
                            "Review microphone, accessibility, and default assistant in TV Voice → Bringup & Status.",
                            file=sys.stderr,
                        )
                        return 1
                else:
                    print(
                        "You can review microphone, accessibility, and default assistant later in Bringup & Status.",
                        flush=True,
                    )
                print("TV Voice is installed and paired in Local LAN Host mode.", flush=True)
                print("Turn off ADB debugging and Developer options on your TV.", flush=True)
                return 0
            if f"{request} failed" in lines:
                print(
                    "The TV could not reach or pair with this host. See the TV screen for details.",
                    file=sys.stderr,
                )
                return 1
            time.sleep(1)
        print("The TV did not complete pairing in time. Run the installer again to retry.", file=sys.stderr)
        return 1
    finally:
        discard_setup_pairing_code(data_dir, request)


def _has_compatible_setup_activity(adb: list[str]) -> bool:
    result = subprocess.run(
        [
            *adb,
            "shell",
            "cmd",
            "package",
            "resolve-activity",
            "--brief",
            "-a",
            "local.tvvoice.action.SETUP_HOST_V1",
            "-p",
            "local.tvvoice",
        ],
        capture_output=True,
        text=True,
        check=False,
        timeout=8,
    )
    return result.returncode == 0 and "local.tvvoice/.HostSetupActivity" in result.stdout.splitlines()


def install_apk_on_tv(args: list[str], data_dir: Path) -> int:
    """Install a compatible APK over LAN, optionally pair, then disconnect ADB."""
    parser = argparse.ArgumentParser(prog="docker compose run --rm tvvoice install-apk")
    parser.add_argument("tv_lan_ip")
    parser.add_argument("apk_path", nargs="?", type=Path)
    parser.add_argument(
        "--host-url", help="LAN URL of the running Docker host, such as https://192.168.1.10:8766"
    )
    opts = parser.parse_args(args)
    host_ip = os.environ.get("TVVOICE_HOST_IP", "").strip()
    port = os.environ.get("TVVOICE_PUBLIC_PORT", "8766")
    endpoint = (opts.host_url or (f"https://{host_ip}:{port}" if host_ip else "")).strip().rstrip("/")
    if endpoint:
        try:
            url = urlsplit(endpoint)
            if (
                url.scheme != "https"
                or not url.hostname
                or url.username
                or url.password
                or url.path
                or url.query
                or url.fragment
            ):
                raise ValueError()
            if url.port == 0:
                raise ValueError()
        except ValueError:
            print("Host URL must be an HTTPS origin, such as https://192.168.1.10:8766.", file=sys.stderr)
            return 2

    if not shutil.which("adb"):
        print("adb binary not found in container.", file=sys.stderr)
        return 1
    sys.path.insert(0, str(SERVER_DIR))
    from dpad import DpadError, validate_target_ip

    try:
        tv_ip = validate_target_ip(opts.tv_lan_ip)
    except DpadError as exc:
        print(f"Invalid TV LAN IP: {exc}", file=sys.stderr)
        return 2

    target = f"{tv_ip}:5555"
    repo = os.environ.get("TVVOICE_RELEASE_REPO", "vishnutskumar/tvvoice").strip() or "vishnutskumar/tvvoice"
    with tempfile.TemporaryDirectory(prefix="tvvoice-apk-") as tmp:
        apk_path = opts.apk_path
        if apk_path is not None:
            if not apk_path.is_file():
                print(f"APK file not found: {apk_path}", file=sys.stderr)
                return 2
        print(
            f"Connecting to Android TV at {target} (accept the debugging prompt on your TV if shown)...",
            flush=True,
        )
        adb = ["adb", "-s", target]
        try:
            subprocess.run(["adb", "connect", target], check=True, timeout=15)
            subprocess.run([*adb, "wait-for-device"], check=True, timeout=60)
            if apk_path is None and _has_compatible_setup_activity(adb):
                print("A compatible TV Voice APK is already installed. Continuing setup.", flush=True)
            else:
                if apk_path is None:
                    sdk = int(
                        subprocess.check_output(
                            [*adb, "shell", "getprop", "ro.build.version.sdk"], text=True, timeout=5
                        )
                    )
                    abis = (
                        subprocess.check_output(
                            [*adb, "shell", "getprop", "ro.product.cpu.abilist"], text=True, timeout=5
                        )
                        .strip()
                        .split(",")
                    )
                    apk_path = _download_verified_release_apk(Path(tmp), repo, sdk, abis)
                res = subprocess.run([*adb, "install", "-r", str(apk_path)], check=False)
                if res.returncode:
                    return res.returncode
            endpoints = [endpoint] if endpoint else _discover_host_endpoints(adb, port)
            if not endpoints:
                print(
                    "TV Voice is installed. Automatic discovery was unavailable. Retry with --host-url.",
                    file=sys.stderr,
                )
                return 1
            return _pair_installed_tv(adb, endpoints, data_dir)
        except subprocess.TimeoutExpired:
            print(
                "Timed out reaching the TV. Enable network debugging and approve the prompt on the TV.",
                file=sys.stderr,
            )
            return 1
        except (OSError, RuntimeError, ValueError, KeyError, subprocess.CalledProcessError) as exc:
            print(f"Could not install TV Voice: {exc}", file=sys.stderr)
            return 1
        finally:
            subprocess.run(
                ["adb", "disconnect", target],
                check=False,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )


def main(argv: list[str]) -> int:
    data_dir = Path(os.environ.get("TVVOICE_DATA_DIR", "/data")).resolve()
    os.environ["PATH"] = f"{data_dir / 'agents' / 'bin'}{os.pathsep}{os.environ.get('PATH', os.defpath)}"
    if len(argv) >= 2 and argv[1] in ("install-agent", "setup-agent"):
        from agent_setup import main as agent_setup

        return agent_setup(argv[1:], data_dir)
    if len(argv) >= 2 and argv[1] == "install-apk":
        return install_apk_on_tv(argv[2:], data_dir)
    if len(argv) >= 2 and argv[1] == "pair":
        os.environ["TVVOICE_DATA_DIR"] = str(data_dir)
        cmd = [sys.executable, str(SERVER_DIR / "pair_remote.py"), *argv[2:]]
        return subprocess.call(cmd, cwd=str(SERVER_DIR))
    if len(argv) >= 2 and argv[1] == "pair-code":
        from host_auth import create_pairing_code

        ensure_token(data_dir)
        code = create_pairing_code(data_dir)
        print(f"Pairing Code (valid 10 min, single-use): {code}")
        return 0
    if len(argv) >= 2 and argv[1] == "token":
        token_path, _ = ensure_token(data_dir)
        print(token_path.read_text(encoding="utf-8").strip())
        return 0
    if len(argv) >= 2 and argv[1] == "login":
        (data_dir / "auth" / "codex").mkdir(parents=True, exist_ok=True)
        env = os.environ.copy()
        env.setdefault("CODEX_HOME", str(data_dir / "auth" / "codex"))
        return subprocess.call(["codex", "login", *argv[2:]], env=env)
    return run_supervisor(data_dir)


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
