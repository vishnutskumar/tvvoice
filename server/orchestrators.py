"""Pluggable CLI orchestrator adapters (codex, claude-code, antigravity, omp).

Follows SOLID Open/Closed & Dependency Inversion: adding a new AI coding/harness CLI
only requires implementing `OrchestratorAdapter` and registering it in `ORCHESTRATOR_REGISTRY`.
"""

from __future__ import annotations

import json
import os
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Protocol

SUPPORTED_ORCHESTRATORS = ("codex", "claude-code", "antigravity", "omp")

DEFAULT_MODELS: dict[str, str] = {
    "codex": "gpt-6-luna",
    "claude-code": "sonnet",
    "antigravity": "Gemini Helium (Medium)",
    "omp": "sonnet",
}


def to_wsl_path(path: Path) -> str:
    """Convert a Windows drive path to /mnt/<drive>/... when invoking a CLI inside WSL."""
    resolved = str(path.resolve()).replace("\\", "/")
    if len(resolved) >= 2 and resolved[1] == ":":
        return f"/mnt/{resolved[0].lower()}{resolved[2:]}"
    return resolved


@dataclass(frozen=True)
class OrchestratorConfig:
    """Runtime configuration resolved from constructor arguments or TVVOICE_* env vars."""

    name: str = "codex"
    model: str | None = None
    reasoning_effort: str = "medium"
    cli_bin: str | None = None
    use_wsl: bool = False
    wsl_distro: str = "Ubuntu"
    wsl_workdir: str | None = None

    @classmethod
    def from_env(
        cls,
        *,
        name: str | None = None,
        model: str | None = None,
        reasoning_effort: str | None = None,
        cli_bin: str | None = None,
        use_wsl: bool | None = None,
        wsl_distro: str | None = None,
        wsl_workdir: str | None = None,
    ) -> OrchestratorConfig:
        orch = (name or os.environ.get("TVVOICE_ORCHESTRATOR", "codex")).strip().lower()
        aliases = {
            "claude": "claude-code",
            "claudecode": "claude-code",
            "agy": "antigravity",
        }
        orch = aliases.get(orch, orch)
        if orch not in SUPPORTED_ORCHESTRATORS:
            raise ValueError(
                f"Unsupported orchestrator '{orch}'. Choose one of: {', '.join(SUPPORTED_ORCHESTRATORS)}"
            )
        resolved_model = (
            model if model is not None else os.environ.get("TVVOICE_MODEL") or DEFAULT_MODELS[orch]
        )
        resolved_effort = (
            reasoning_effort
            if reasoning_effort is not None
            else os.environ.get("TVVOICE_REASONING_EFFORT", "medium")
        )
        resolved_bin = cli_bin or os.environ.get("TVVOICE_CLI_BIN") or None
        if use_wsl is None:
            env_wsl = os.environ.get("TVVOICE_USE_WSL", "").strip().lower()
            resolved_wsl = env_wsl in ("1", "true", "yes")
        else:
            resolved_wsl = use_wsl
        resolved_distro = wsl_distro or os.environ.get("TVVOICE_WSL_DISTRO", "Ubuntu")
        resolved_workdir = wsl_workdir or os.environ.get("TVVOICE_WSL_WORKDIR") or None
        return cls(
            name=orch,
            model=resolved_model,
            reasoning_effort=resolved_effort,
            cli_bin=resolved_bin,
            use_wsl=resolved_wsl,
            wsl_distro=resolved_distro,
            wsl_workdir=resolved_workdir,
        )


@dataclass(frozen=True)
class CliInvocation:
    command: list[str]
    stdin_bytes: bytes


class OrchestratorAdapter(Protocol):
    """Strategy interface implemented by each supported CLI orchestrator."""

    name: str

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation: ...

    def extract_text(self, stdout_text: str) -> str: ...


def _wrap_wsl(cmd: list[str], config: OrchestratorConfig) -> list[str]:
    if not config.use_wsl:
        return cmd
    prefix = ["wsl.exe", "-d", config.wsl_distro]
    if config.wsl_workdir:
        prefix.extend(["--cd", config.wsl_workdir])
    prefix.append("--")
    return prefix + cmd


def _format_path(path: Path, config: OrchestratorConfig) -> str:
    return to_wsl_path(path) if config.use_wsl else str(path.resolve())


def _extract_from_envelope(stdout_text: str) -> str:
    """Extracts structured JSON or assistant text from CLI JSON envelopes or NDJSON streams."""
    raw = (stdout_text or "").strip()
    if not raw:
        return ""
    try:
        parsed = json.loads(raw)
        return _unwrap_envelope_obj(parsed, raw)
    except ValueError:
        pass

    # Fallback: scan NDJSON lines from bottom up (used by stream-json / omp --mode=json).
    for line in reversed(raw.splitlines()):
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
        except ValueError:
            continue
        extracted = _unwrap_envelope_obj(obj, "")
        if extracted:
            return extracted
    return raw


def _unwrap_envelope_obj(obj: Any, fallback: str) -> str:
    if isinstance(obj, dict):
        # Already a direct TV Voice planner decision object?
        if "tool" in obj and "value" in obj:
            return json.dumps(obj, ensure_ascii=False)
        for key in ("structured_output", "result", "response", "text", "output", "content"):
            val = obj.get(key)
            if isinstance(val, dict):
                return json.dumps(val, ensure_ascii=False)
            if isinstance(val, str) and val.strip():
                return val.strip()
            if isinstance(val, list):
                parts = [
                    item.get("text", "")
                    for item in val
                    if isinstance(item, dict) and isinstance(item.get("text"), str)
                ]
                joined = "\n".join(p.strip() for p in parts if p.strip())
                if joined:
                    return joined
        msg = obj.get("message")
        if isinstance(msg, dict):
            return _unwrap_envelope_obj(msg, fallback)
    return fallback


class CodexOrchestrator:
    """OpenAI Codex CLI adapter (`codex exec`)."""

    name = "codex"

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation:
        binary = config.cli_bin or "codex"
        cmd = [
            binary,
            "exec",
            "--skip-git-repo-check",
            "--ignore-user-config",
            "--ignore-rules",
            "--ephemeral",
            "-s",
            "read-only",
            "--disable",
            "shell_tool",
            "--disable",
            "unified_exec",
        ]
        if config.model:
            cmd.extend(["-m", config.model])
        if config.reasoning_effort:
            cmd.extend(["-c", f"model_reasoning_effort={config.reasoning_effort}"])
        if schema_path and schema_path.is_file():
            cmd.extend(["--output-schema", _format_path(schema_path, config)])
        if image_file is not None:
            cmd.extend(["-i", _format_path(image_file, config)])
        cmd.append("-")
        stdin_bytes = f"{prompt}\n{payload_json}".encode()
        return CliInvocation(_wrap_wsl(cmd, config), stdin_bytes)

    def extract_text(self, stdout_text: str) -> str:
        return stdout_text


class ClaudeCodeOrchestrator:
    """Anthropic Claude Code CLI adapter (`claude -p`)."""

    name = "claude-code"

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation:
        binary = config.cli_bin or "claude"
        cmd = [
            binary,
            "-p",
            "--bare",
            "--output-format",
            "json",
            "--no-session-persistence",
            "--disable-slash-commands",
            "--tools",
            "",
        ]
        if config.model:
            cmd.extend(["--model", config.model])
        if config.reasoning_effort:
            cmd.extend(["--effort", config.reasoning_effort])
        if schema_path and schema_path.is_file():
            schema_inline = json.dumps(
                json.loads(schema_path.read_text(encoding="utf-8")), separators=(",", ":")
            )
            cmd.extend(["--json-schema", schema_inline])
        full_prompt = f"{prompt}\n{payload_json}"
        if image_file is not None:
            img_path = _format_path(image_file, config)
            cmd.extend(["--add-dir", _format_path(image_file.parent, config)])
            full_prompt = f"Inspect the TV screenshot image at {img_path}.\n{full_prompt}"
        return CliInvocation(_wrap_wsl(cmd, config), full_prompt.encode("utf-8"))

    def extract_text(self, stdout_text: str) -> str:
        return _extract_from_envelope(stdout_text)


class AntigravityOrchestrator:
    """Google Antigravity CLI adapter (`agy --print`)."""

    name = "antigravity"

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation:
        binary = config.cli_bin or "agy"
        cmd = [
            binary,
            "--print",
            "--output-format",
            "json",
            "--mode",
            "plan",
            "--disable-slash-commands",
        ]
        if config.model:
            cmd.extend(["--model", config.model])
        if config.reasoning_effort:
            cmd.extend(["--effort", config.reasoning_effort])
        if schema_path and schema_path.is_file():
            cmd.extend(["--json-schema", _format_path(schema_path, config)])
        full_prompt = f"{prompt}\n{payload_json}"
        if image_file is not None:
            img_path = _format_path(image_file, config)
            cmd.extend(["--add-dir", _format_path(image_file.parent, config)])
            full_prompt = f"Inspect the TV screenshot image at {img_path}.\n{full_prompt}"
        return CliInvocation(_wrap_wsl(cmd, config), full_prompt.encode("utf-8"))

    def extract_text(self, stdout_text: str) -> str:
        return _extract_from_envelope(stdout_text)


class OmpOrchestrator:
    """Oh My Pi CLI adapter (`omp --print`)."""

    name = "omp"

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation:
        binary = config.cli_bin or "omp"
        cmd = [
            binary,
            "--print",
            "--no-session",
            "--no-tools",
            "--no-lsp",
            "--mode=json",
        ]
        if config.model:
            cmd.append(f"--model={config.model}")
        if config.reasoning_effort:
            cmd.append(f"--thinking={config.reasoning_effort}")
        cmd.append(f"--system-prompt={prompt}")
        if image_file is not None:
            cmd.append(f"@{_format_path(image_file, config)}")
        message = payload_json
        if schema_path and schema_path.is_file():
            schema_inline = json.dumps(
                json.loads(schema_path.read_text(encoding="utf-8")), separators=(",", ":")
            )
            message = f"Return ONLY valid JSON matching schema {schema_inline}.\n{payload_json}"
        cmd.append(message)
        return CliInvocation(_wrap_wsl(cmd, config), b"")

    def extract_text(self, stdout_text: str) -> str:
        return _extract_from_envelope(stdout_text)


ORCHESTRATOR_REGISTRY: dict[str, Callable[[], OrchestratorAdapter]] = {
    "codex": CodexOrchestrator,
    "claude-code": ClaudeCodeOrchestrator,
    "antigravity": AntigravityOrchestrator,
    "omp": OmpOrchestrator,
}


def create_orchestrator(name: str) -> OrchestratorAdapter:
    """Factory returning the requested CLI orchestrator strategy."""
    normalized = (name or "codex").strip().lower()
    factory = ORCHESTRATOR_REGISTRY.get(normalized)
    if factory is None:
        raise ValueError(
            f"Unsupported orchestrator '{name}'. Supported: {', '.join(SUPPORTED_ORCHESTRATORS)}"
        )
    return factory()
