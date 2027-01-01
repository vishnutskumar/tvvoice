"""Install and authenticate user-selected CLI agents in the Docker data volume."""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import tempfile
from functools import partial
from pathlib import Path

from host_auth import (
    DEVICE_LOGIN_COMMANDS,
    is_profile_signed_in,
    profile_auth_env,
    profile_dir,
    profile_has_api_key,
)
from orchestrators import (
    ORCHESTRATOR_SPECS,
    SPEC_BY_ID,
    HostConfigStore,
    OrchestratorSpec,
    is_tool_installed,
    normalize_orchestrator_name,
)


def install_agent(spec: OrchestratorSpec, data_dir: Path) -> Path | None:
    package = spec.npm_package
    if package is None:
        if not is_tool_installed(spec):
            raise ValueError(
                f"Install {spec.display_name} separately and make {spec.binary} available on PATH."
            )
        return None

    manifest = Path(__file__).with_name("package.json")
    versions_by_package = json.loads(manifest.read_text(encoding="utf-8"))["dependencies"]
    tools = [spec.npm_runtime] if spec.npm_runtime else []
    tools.append((package, spec.binary))
    installs = [(name, binary, versions_by_package[name]) for name, binary in tools]
    for name, _, version in installs:
        if (
            not version
            or not version[0].isdigit()
            or any(not (ch.isalnum() or ch in ".-+") for ch in version)
        ):
            raise ValueError(f"Expected an exact npm version for {name} in {manifest.name}.")

    agents = data_dir / "agents"
    agent_packages = agents / "packages" / spec.id
    agent_packages.mkdir(parents=True, exist_ok=True)
    destination = agent_packages / "-".join(version for _, _, version in installs)
    binaries = [binary for _, binary in tools]

    def has_binaries(prefix: Path) -> bool:
        return all(os.access(prefix / "bin" / binary, os.X_OK) for binary in binaries)

    if not has_binaries(destination):
        with tempfile.TemporaryDirectory(prefix=".install-", dir=agent_packages) as staging:
            prefix = Path(staging) / "npm"
            package_versions = [f"{name}@{version}" for name, _, version in installs]
            print(
                f"Installing {spec.display_name} {installs[-1][2]} from npm into the host data volume...",
                flush=True,
            )
            subprocess.run(
                [
                    "npm",
                    "install",
                    "--global",
                    "--prefix",
                    str(prefix),
                    "--no-audit",
                    "--no-fund",
                    *package_versions,
                ],
                check=True,
            )
            if not has_binaries(prefix):
                raise ValueError(
                    f"{package} did not provide its expected executables: {', '.join(binaries)}."
                )
            try:
                prefix.rename(destination)
            except OSError:
                # Another setup process may have published the same version.
                if not has_binaries(destination):
                    raise

    return destination / "bin"


def publish_agent(spec: OrchestratorSpec, data_dir: Path, installed_bin: Path) -> None:
    bin_dir = data_dir / "agents" / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    binaries = [spec.npm_runtime[1], spec.binary] if spec.npm_runtime else [spec.binary]
    with tempfile.TemporaryDirectory(prefix=".link-", dir=bin_dir) as staging:
        for binary in binaries:
            link = Path(staging) / binary
            link.symlink_to(installed_bin / binary)
            link.replace(bin_dir / binary)


AUTH_STATUS_COMMANDS = {
    "codex": ["codex", "login", "status"],
    "claude-code": ["claude", "auth", "status"],
}


def sign_in(spec: OrchestratorSpec, profile: str, installed_bin: Path | None) -> bool:
    env = profile_auth_env(spec.id, profile)
    env.update(BROWSER="true", NO_BROWSER="true")
    if installed_bin is not None:
        env["PATH"] = f"{installed_bin}{os.pathsep}{env.get('PATH', os.defpath)}"

    def has_credentials() -> bool:
        if profile_has_api_key(spec.id, profile):
            return True
        status_command = AUTH_STATUS_COMMANDS.get(spec.id)
        if status_command is None:
            return is_profile_signed_in(spec.id, profile)
        try:
            return (
                subprocess.run(
                    status_command,
                    env=env,
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    timeout=10,
                ).returncode
                == 0
            )
        except subprocess.TimeoutExpired:
            return False

    if has_credentials():
        print(f"{spec.display_name} already has saved credentials for {profile}.", flush=True)
        return True

    command = DEVICE_LOGIN_COMMANDS.get(spec.id)
    if not command:
        print(
            f"Save credentials for {spec.display_name} in TV Voice Settings and retry setup.",
            file=sys.stderr,
        )
        return False

    profile_dir(spec.id, profile).mkdir(parents=True, exist_ok=True)
    print(
        f"Sign in to {spec.display_name} using its prompts. If the agent opens a session, exit it when done.",
        flush=True,
    )
    return subprocess.call(command, env=env) == 0 and has_credentials()


def prompt_for_agent(default: str) -> str:
    choices = tuple(spec for spec in ORCHESTRATOR_SPECS if spec.npm_package)
    print("Choose the agent that will orchestrate TV Voice:")
    for number, spec in enumerate(choices, start=1):
        print(f"  {number}. {spec.display_name}")
    while True:
        try:
            choice = input(f"Agent [{default}]: ").strip()
        except EOFError:
            return default
        if not choice:
            return default
        for number, spec in enumerate(choices, start=1):
            if choice == str(number) or choice.lower() == spec.id:
                return spec.id
        print("Enter a listed number or agent ID.", file=sys.stderr)


def main(argv: list[str], data_dir: Path) -> int:
    command, *args = argv
    available = ", ".join(spec.id for spec in ORCHESTRATOR_SPECS if spec.npm_package)
    parser = argparse.ArgumentParser(
        prog=f"docker compose run --rm tvvoice {command}", epilog=f"Agents: {available}."
    )
    if command == "setup-agent":
        parser.add_argument(
            "agent", nargs="?", help="Defaults to the host's configured agent (Codex on a new host)."
        )
    else:
        parser.add_argument("agent")
    options = parser.parse_args(args)

    data_dir = data_dir.resolve()
    os.environ["TVVOICE_DATA_DIR"] = str(data_dir)
    os.environ["PATH"] = f"{data_dir / 'agents' / 'bin'}{os.pathsep}{os.environ.get('PATH', os.defpath)}"
    store = HostConfigStore()
    try:
        config = store.resolve_config()
        selection = options.agent or os.environ.get("TVVOICE_AGENT")
        if selection is None and sys.stdin.isatty():
            selection = prompt_for_agent(config.name)
        agent = normalize_orchestrator_name(selection) if selection else config.name
        spec = SPEC_BY_ID[agent]
        installed_bin = install_agent(spec, data_dir)
        if command == "setup-agent" and not sign_in(spec, config.subscription_profile, installed_bin):
            print("Agent sign-in did not complete. Run setup again to retry.", file=sys.stderr)
            return 1
        publish = partial(publish_agent, spec, data_dir, installed_bin) if installed_bin is not None else None
        if command == "setup-agent":
            # The candidate is already executable. Publish it only after the selection check.
            store.update(
                orchestrator=agent,
                expected_selection=(config.name, config.subscription_profile),
                before_commit=publish,
            )
        elif publish is not None:
            publish()
        print(f"{spec.display_name} is installed.", flush=True)
        return 0
    except KeyboardInterrupt:
        print("Agent setup canceled.", file=sys.stderr)
        return 130
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as exc:
        print(f"Agent setup failed: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    if len(sys.argv) < 2 or sys.argv[1] not in ("install-agent", "setup-agent"):
        raise SystemExit("Expected install-agent or setup-agent.")
    raise SystemExit(main(sys.argv[1:], Path(os.environ.get("TVVOICE_DATA_DIR", "/data"))))
