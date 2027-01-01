"""Pluggable CLI agent harness & subscription abstraction (Tern / Herdr / ACP pattern).

Follows SOLID Open/Closed & Dependency Inversion:
- Single Source of Truth `ORCHESTRATOR_SPECS` defines every supported subscription CLI harness
  (Codex, Claude Code, Antigravity, Gemini CLI, GitHub Copilot, Grok CLI, Cursor Agent, OpenCode,
  OMP, and generic JSON-RPC 2.0 ACP).
- `HostConfigStore` persists live runtime selection (`orchestrator`, `model`, `reasoning_effort`,
  `subscription_profile`) in `$TVVOICE_DATA_DIR/host_config.json` so TV Settings can switch tools,
  models, effort levels, and subscription profiles immediately without restarting the host.
"""

from __future__ import annotations

import json
import os
import platform
import shutil
import sys
import tempfile
import threading
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Protocol

HOST_API_VERSION = 1
MIN_SUPPORTED_CLIENT_API_VERSION = 1


def check_client_api_version(raw_header: str | None) -> str | None:
    """Return an upgrade error message if the client sends an incompatible API version."""
    if not raw_header or not raw_header.strip():
        return None
    try:
        client_v = int(raw_header.strip())
    except ValueError:
        return (
            f"Unrecognized TV Voice API version '{raw_header}'. "
            f"Please update both the TV Voice app and Docker host image to the latest release (API v{HOST_API_VERSION})."
        )
    if client_v < MIN_SUPPORTED_CLIENT_API_VERSION or client_v > HOST_API_VERSION:
        return (
            f"API version mismatch (TV app v{client_v} vs Host v{HOST_API_VERSION}). "
            "Please update both the TV Voice app and Docker host image to the latest release."
        )
    return None


@dataclass(frozen=True)
class OrchestratorSpec:
    """Declarative capability & subscription descriptor for a host CLI agent harness."""

    id: str
    display_name: str
    subscription_label: str
    binary: str
    default_model: str
    models: tuple[str, ...]
    efforts: tuple[str, ...]
    auth_env_var: str
    auth_subdir: str
    aliases: tuple[str, ...] = ()
    npm_package: str | None = None
    npm_runtime: tuple[str, str] | None = None


ORCHESTRATOR_SPECS: tuple[OrchestratorSpec, ...] = (
    OrchestratorSpec(
        id="codex",
        display_name="OpenAI Codex",
        subscription_label="ChatGPT Plus / Pro / API",
        binary="codex",
        npm_package="@openai/codex",
        default_model="gpt-6-luna",
        models=("gpt-6-luna", "gpt-5.4", "gpt-5.3-codex", "o4-mini"),
        efforts=("low", "medium", "high", "xhigh"),
        auth_env_var="CODEX_HOME",
        auth_subdir="codex",
    ),
    OrchestratorSpec(
        id="claude-code",
        display_name="Claude Code",
        subscription_label="Claude Pro / Max / Team",
        binary="claude",
        npm_package="@anthropic-ai/claude-code",
        default_model="sonnet",
        models=("sonnet", "opus", "haiku"),
        efforts=("low", "medium", "high"),
        auth_env_var="CLAUDE_CONFIG_DIR",
        auth_subdir="claude",
        aliases=("claude", "claudecode"),
    ),
    OrchestratorSpec(
        id="antigravity",
        display_name="Antigravity (agy)",
        subscription_label="Google AI Pro / Ultra / Workspace",
        binary="agy",
        default_model="Gemini Helium (Medium)",
        models=("Gemini Helium (Medium)", "Gemini Neon (High)", "Gemini Carbon (Medium)"),
        efforts=("low", "medium", "high", "xhigh"),
        auth_env_var="AGY_HOME",
        auth_subdir="antigravity",
        aliases=("agy",),
    ),
    OrchestratorSpec(
        id="gemini-cli",
        display_name="Gemini CLI",
        subscription_label="Google One AI / Code Assist",
        binary="gemini",
        npm_package="@google/gemini-cli",
        default_model="gemini-2.5-flash",
        models=("gemini-2.5-flash", "gemini-2.5-pro"),
        efforts=("low", "medium", "high"),
        auth_env_var="GEMINI_CLI_HOME",
        auth_subdir="gemini",
        aliases=("gemini",),
    ),
    OrchestratorSpec(
        id="copilot",
        display_name="GitHub Copilot CLI",
        subscription_label="GitHub Copilot Pro / Business",
        binary="copilot",
        npm_package="@github/copilot",
        default_model="claude-sonnet-4.5",
        models=("claude-sonnet-4.5", "gpt-5", "gemini-2.5-pro"),
        efforts=("low", "medium", "high"),
        auth_env_var="COPILOT_HOME",
        auth_subdir="copilot",
        aliases=("github-copilot", "gh-copilot"),
    ),
    OrchestratorSpec(
        id="grok",
        display_name="Grok CLI",
        subscription_label="SuperGrok / X Premium+ / xAI",
        binary="grok",
        npm_package="@xai-official/grok",
        default_model="grok-4",
        models=("grok-4", "grok-3-mini"),
        efforts=("low", "medium", "high"),
        auth_env_var="GROK_HOME",
        auth_subdir="grok",
        aliases=("grok-cli", "xai"),
    ),
    OrchestratorSpec(
        id="cursor",
        display_name="Cursor Agent",
        subscription_label="Cursor Pro / Ultra",
        binary="cursor-agent",
        default_model="auto",
        models=("auto", "claude-sonnet-4.5", "gpt-5"),
        efforts=("low", "medium", "high"),
        auth_env_var="CURSOR_CONFIG_DIR",
        auth_subdir="cursor",
        aliases=("cursor-agent",),
    ),
    OrchestratorSpec(
        id="opencode",
        display_name="OpenCode",
        subscription_label="Multi-Provider Subscriptions / BYOK",
        binary="opencode",
        npm_package="opencode-ai",
        default_model="anthropic/claude-sonnet-4-5",
        models=("anthropic/claude-sonnet-4-5", "openai/gpt-5", "google/gemini-2.5-flash"),
        efforts=("low", "medium", "high"),
        auth_env_var="OPENCODE_CONFIG_DIR",
        auth_subdir="opencode",
    ),
    OrchestratorSpec(
        id="omp",
        display_name="Oh My Pi (omp)",
        subscription_label="Multi-Provider Subscriptions / BYOK",
        binary="omp",
        npm_package="@oh-my-pi/pi-coding-agent",
        npm_runtime=("bun", "bun"),
        default_model="sonnet",
        models=("sonnet", "opus", "gpt-5"),
        efforts=("low", "medium", "high"),
        auth_env_var="PI_CODING_AGENT_DIR",
        auth_subdir="omp",
    ),
    OrchestratorSpec(
        id="acp",
        display_name="ACP Agent (Standard)",
        subscription_label="Any Agent Client Protocol CLI",
        binary="acp-agent",
        default_model="default",
        models=("default",),
        efforts=("low", "medium", "high"),
        auth_env_var="ACP_HOME",
        auth_subdir="acp",
    ),
)

SPEC_BY_ID: dict[str, OrchestratorSpec] = {spec.id: spec for spec in ORCHESTRATOR_SPECS}
ALIAS_TO_ID: dict[str, str] = {
    alias: spec.id for spec in ORCHESTRATOR_SPECS for alias in (spec.id, *spec.aliases)
}
SUPPORTED_ORCHESTRATORS: tuple[str, ...] = tuple(spec.id for spec in ORCHESTRATOR_SPECS)
DEFAULT_MODELS: dict[str, str] = {spec.id: spec.default_model for spec in ORCHESTRATOR_SPECS}


def normalize_orchestrator_name(raw: str | None) -> str:
    key = (raw or "codex").strip().lower()
    resolved = ALIAS_TO_ID.get(key)
    if resolved is None:
        raise ValueError(
            f"Unsupported orchestrator '{raw}'. Choose one of: {', '.join(SUPPORTED_ORCHESTRATORS)}"
        )
    return resolved


def to_wsl_path(path: Path) -> str:
    """Convert a Windows drive path to /mnt/<drive>/... when invoking a CLI inside WSL."""
    resolved = str(path.resolve()).replace("\\", "/")
    if len(resolved) >= 2 and resolved[1] == ":":
        return f"/mnt/{resolved[0].lower()}{resolved[2:]}"
    return resolved


def _data_dir() -> Path | None:
    raw = os.environ.get("TVVOICE_DATA_DIR", "").strip()
    return Path(raw) if raw else None


def resolve_profile_env(orchestrator_id: str, profile: str) -> dict[str, str]:
    """Return environment overrides isolating subscription auth & saved .env keys per tool + profile."""
    from host_auth import TOOL_API_KEY_ENV, load_profile_dotenv, profile_dir

    spec = SPEC_BY_ID.get(orchestrator_id)
    if spec is None or not spec.auth_env_var:
        return {}
    clean_profile = (profile or "default").strip() or "default"
    target = profile_dir(orchestrator_id, clean_profile)
    env: dict[str, str] = {spec.auth_env_var: str(target)}
    if orchestrator_id == "opencode":
        env["XDG_DATA_HOME"] = str(target)
    allowed_key = TOOL_API_KEY_ENV.get(orchestrator_id, "API_KEY")
    dotenv = load_profile_dotenv(orchestrator_id, clean_profile)
    if allowed_key in dotenv:
        env[allowed_key] = dotenv[allowed_key]
    return env


@dataclass(frozen=True)
class OrchestratorConfig:
    """Runtime configuration resolved from constructor args, live host_config.json, or TVVOICE_* env vars."""

    name: str = "codex"
    model: str | None = None
    reasoning_effort: str = "medium"
    subscription_profile: str = "default"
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
        subscription_profile: str | None = None,
        cli_bin: str | None = None,
        use_wsl: bool | None = None,
        wsl_distro: str | None = None,
        wsl_workdir: str | None = None,
    ) -> OrchestratorConfig:
        orch = normalize_orchestrator_name(name or os.environ.get("TVVOICE_ORCHESTRATOR", "codex"))
        resolved_model = (
            model if model is not None else os.environ.get("TVVOICE_MODEL") or DEFAULT_MODELS[orch]
        )
        resolved_effort = (
            reasoning_effort
            if reasoning_effort is not None
            else os.environ.get("TVVOICE_REASONING_EFFORT", "medium")
        )
        resolved_profile = (
            subscription_profile
            if subscription_profile is not None
            else os.environ.get("TVVOICE_SUBSCRIPTION_PROFILE", "default")
        ).strip() or "default"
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
            subscription_profile=resolved_profile,
            cli_bin=resolved_bin,
            use_wsl=resolved_wsl,
            wsl_distro=resolved_distro,
            wsl_workdir=resolved_workdir,
        )


def cuda_available() -> bool:
    try:
        import ctranslate2

        return ctranslate2.get_cuda_device_count() > 0
    except Exception:
        return False


def detect_host_accelerators() -> list[str]:
    """Return hardware accelerators visible inside this host process/container."""
    found: list[str] = []
    if cuda_available():
        found.append("cuda")
    if Path("/dev/kfd").exists():
        found.append("rocm")
    if sys.platform == "darwin" and platform.machine().lower() in ("arm64", "aarch64"):
        found.append("apple-ane")
    accel_dir = Path("/dev/accel")
    if accel_dir.is_dir() and any(accel_dir.iterdir()):
        found.append("intel-npu")
    dri_dir = Path("/dev/dri")
    if dri_dir.is_dir() and any(dri_dir.glob("renderD*")):
        found.append("drm-gpu")
    if Path("/dev/rknpu").exists():
        found.append("rockchip-npu")
    if Path("/dev").is_dir() and any(Path("/dev").glob("hailo*")):
        found.append("hailo-npu")
    if Path("/dev").is_dir() and any(Path("/dev").glob("apex_*")):
        found.append("coral-tpu")
    if os.environ.get("TVVOICE_ASR_ENDPOINT", "").strip():
        custom = os.environ.get("TVVOICE_ASR_ACCELERATOR", "").strip().lower()
        tag = custom or "external"
        if tag not in found:
            found.append(tag)
    return found


def is_tool_installed(spec: OrchestratorSpec) -> bool:
    bin_name = os.environ.get("TVVOICE_ACP_BIN", spec.binary) if spec.id == "acp" else spec.binary
    return shutil.which(bin_name) is not None


@contextmanager
def _host_config_file_lock(path: Path) -> Iterator[None]:
    path.parent.mkdir(parents=True, exist_ok=True)
    # Keep the lock inode stable when the JSON file is atomically replaced.
    with path.with_suffix(".lock").open("a+b") as lock:
        if os.name == "nt":
            import msvcrt

            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_LOCK, 1)
            try:
                yield
            finally:
                lock.seek(0)
                msvcrt.locking(lock.fileno(), msvcrt.LK_UNLCK, 1)
        else:
            import fcntl

            fcntl.flock(lock, fcntl.LOCK_EX)
            try:
                yield
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)


class HostConfigStore:
    """Persistent host configuration shared by the TV API and setup containers."""

    def __init__(self, path: Path | None = None) -> None:
        self._explicit_path = path
        self._lock = threading.Lock()

    def _path(self) -> Path:
        if self._explicit_path is not None:
            return self._explicit_path
        data = _data_dir()
        if data is not None:
            return data / "host_config.json"
        return Path(__file__).resolve().parent / "host_config.json"

    def load_overrides(self) -> dict[str, str]:
        with self._lock:
            p = self._path()
            if not p.is_file():
                return {}
            try:
                raw = json.loads(p.read_text(encoding="utf-8"))
                return raw if isinstance(raw, dict) else {}
            except (OSError, ValueError):
                return {}

    def resolve_config(self) -> OrchestratorConfig:
        return self._resolve_overrides(self.load_overrides())

    @staticmethod
    def _resolve_overrides(saved: dict[str, str]) -> OrchestratorConfig:
        name = saved.get("orchestrator") or None
        model = saved.get("model") or None
        effort = saved.get("reasoning_effort") or None
        profile = saved.get("subscription_profile") or None
        return OrchestratorConfig.from_env(
            name=name,
            model=model,
            reasoning_effort=effort,
            subscription_profile=profile,
        )

    def update(
        self,
        *,
        orchestrator: str | None = None,
        model: str | None = None,
        reasoning_effort: str | None = None,
        subscription_profile: str | None = None,
        asr_model: str | None = None,
        asr_device: str | None = None,
        verify_runtime: bool = False,
        expected_selection: tuple[str, str] | None = None,
        before_commit: Callable[[], None] | None = None,
    ) -> OrchestratorConfig:
        path = self._path()
        with self._lock, _host_config_file_lock(path):
            current = self._load_unlocked()
            if expected_selection is not None:
                config = self._resolve_overrides(current)
                if (config.name, config.subscription_profile) != expected_selection:
                    raise ValueError(
                        "The host agent or profile changed during sign-in. Run setup again to select it."
                    )
            prev_orch = current.get("orchestrator") or os.environ.get("TVVOICE_ORCHESTRATOR", "codex")
            target_orch = normalize_orchestrator_name(orchestrator if orchestrator is not None else prev_orch)
            spec = SPEC_BY_ID[target_orch]

            if orchestrator is not None:
                if verify_runtime and not is_tool_installed(spec):
                    installed = [s.display_name for s in ORCHESTRATOR_SPECS if is_tool_installed(s)]
                    avail = ", ".join(installed) if installed else "none detected"
                    raise ValueError(
                        f"{spec.display_name} ('{spec.binary}') is not installed on this host. "
                        f"Installed tools: {avail}."
                    )
                current["orchestrator"] = target_orch
                if target_orch != prev_orch and model is None:
                    current["model"] = DEFAULT_MODELS[target_orch]
                if current.get("reasoning_effort") and current["reasoning_effort"] not in spec.efforts:
                    current["reasoning_effort"] = "medium"

            if model is not None and model.strip():
                clean_model = model.strip()
                if any(ch in clean_model for ch in ("\n", "\r")):
                    raise ValueError("Invalid model ID")
                current["model"] = clean_model

            if reasoning_effort is not None and reasoning_effort.strip():
                eff = reasoning_effort.strip().lower()
                if eff not in spec.efforts:
                    raise ValueError(
                        f"{spec.display_name} does not support '{eff}' reasoning effort "
                        f"(supported: {', '.join(spec.efforts)})."
                    )
                current["reasoning_effort"] = eff

            if subscription_profile is not None:
                prof = subscription_profile.strip() or "default"
                if any(ch in prof for ch in ("/", "\\", "..", "\n", "\r")):
                    raise ValueError("Invalid subscription profile name (no slashes or '..')")
                current["subscription_profile"] = prof

            if asr_model is not None and asr_model.strip():
                self.validate_asr_update(asr_model=asr_model, verify_runtime=verify_runtime)
                current["asr_model"] = asr_model.strip()

            if asr_device is not None and asr_device.strip():
                self.validate_asr_update(asr_device=asr_device, verify_runtime=verify_runtime)
                current["asr_device"] = asr_device.strip().lower()

            with tempfile.NamedTemporaryFile(
                mode="w", encoding="utf-8", dir=path.parent, delete=False
            ) as handle:
                tmp = Path(handle.name)
                try:
                    json.dump(current, handle, indent=2, sort_keys=True)
                    handle.close()
                    if before_commit is not None:
                        before_commit()
                    tmp.replace(path)
                finally:
                    tmp.unlink(missing_ok=True)
        return self.resolve_config()

    @staticmethod
    def validate_asr_update(
        *,
        asr_model: str | None = None,
        asr_device: str | None = None,
        verify_runtime: bool = False,
    ) -> None:
        if asr_model is not None and asr_model.strip():
            clean_asr = asr_model.strip()
            if (
                Path(clean_asr).is_absolute()
                or clean_asr.startswith(("/", "\\"))
                or any(ch in clean_asr for ch in ("..", "\n", "\r", "\x00"))
                or len(clean_asr.splitlines()) != 1
            ):
                raise ValueError(
                    "Invalid transcription model ID (must be a model name, not a filesystem path)"
                )
        if asr_device is not None and asr_device.strip():
            dev = asr_device.strip().lower()
            if dev not in ("auto", "gpu", "cuda", "cpu"):
                raise ValueError(f"Unsupported ASR device '{dev}' (choose auto, gpu, cuda, or cpu)")
            if verify_runtime and dev == "cuda" and not cuda_available():
                raise ValueError(
                    "NVIDIA CUDA GPU is not available on this host. Keep 'auto' or select 'cpu'."
                )
            if verify_runtime and dev == "gpu" and not detect_host_accelerators():
                raise ValueError(
                    "No GPU or NPU accelerator is available on this host. Keep 'auto' or select 'cpu'."
                )

    def saved_asr_model(self) -> str:
        return str(self.load_overrides().get("asr_model", "")).strip()

    def saved_asr_device(self) -> str:
        return str(self.load_overrides().get("asr_device", "")).strip().lower()

    def _load_unlocked(self) -> dict[str, str]:
        p = self._path()
        if not p.is_file():
            return {}
        try:
            raw = json.loads(p.read_text(encoding="utf-8"))
            return dict(raw) if isinstance(raw, dict) else {}
        except (OSError, ValueError):
            return {}


HOST_CONFIG_STORE = HostConfigStore()


def list_subscription_profiles(spec: OrchestratorSpec) -> list[str]:
    """List available subscription profiles for a tool (always includes 'default')."""
    profiles = ["default"]
    data = _data_dir()
    if data is None:
        return profiles
    tool_dir = data / "auth" / spec.auth_subdir
    if tool_dir.is_dir():
        for child in sorted(tool_dir.iterdir()):
            if child.is_dir() and not child.name.startswith(".") and child.name not in profiles:
                profiles.append(child.name)
    return profiles


CURATED_ASR_MODELS: tuple[tuple[str, str], ...] = (
    ("large-v3-turbo", "Best multilingual & noisy far-field accuracy (GPU recommended)"),
    ("small.en", "Fast English accuracy (great on CPU & Raspberry Pi)"),
    ("distil-large-v3", "Fast distilled large English model"),
    ("large-v3", "Maximum multilingual accuracy (heavier GPU)"),
    ("medium.en", "Balanced English accuracy"),
    ("medium", "Balanced multilingual accuracy"),
    ("base.en", "Lightweight fast English"),
    ("tiny.en", "Ultra-lightweight English (lowest RAM)"),
)


def _is_asr_model_cached(model_name: str) -> bool:
    for env_key in ("TVVOICE_BUNDLED_MODELS_DIR", "TVVOICE_MODELS_DIR"):
        root = os.environ.get(env_key, "").strip()
        if root and (Path(root) / model_name / "model.bin").is_file():
            return True
    data = _data_dir()
    if data and (data / "models" / model_name / "model.bin").is_file():
        return True
    return False


def describe_host_capabilities(
    *,
    asr_device: str = "",
    asr_model: str = "",
    asr_status: str = "ready",
    asr_error: str = "",
    store: HostConfigStore | None = None,
) -> dict[str, Any]:
    """Return active host agent configuration plus full installed tool, ASR model, & subscription catalog."""
    active_store = store or HOST_CONFIG_STORE
    cfg = active_store.resolve_config()
    has_cuda = cuda_available()
    from host_auth import TOOL_API_KEY_ENV, is_profile_signed_in

    tools_payload: list[dict[str, Any]] = []
    for spec in ORCHESTRATOR_SPECS:
        prof = cfg.subscription_profile if spec.id == cfg.name else "default"
        tools_payload.append(
            {
                "id": spec.id,
                "display_name": spec.display_name,
                "subscription_label": spec.subscription_label,
                "installed": is_tool_installed(spec),
                "signed_in": is_profile_signed_in(spec.id, prof),
                "api_key_env": TOOL_API_KEY_ENV.get(spec.id, "API_KEY"),
                "default_model": spec.default_model,
                "models": list(spec.models),
                "efforts": list(spec.efforts),
                "profiles": list_subscription_profiles(spec),
            }
        )
    effective_asr = asr_model or active_store.saved_asr_model() or "large-v3-turbo"
    asr_models_payload = [
        {"id": mid, "description": desc, "cached": _is_asr_model_cached(mid)}
        for mid, desc in CURATED_ASR_MODELS
    ]
    if effective_asr and all(item["id"] != effective_asr for item in asr_models_payload):
        asr_models_payload.insert(
            0,
            {
                "id": effective_asr,
                "description": "Custom Whisper / CTranslate2 model",
                "cached": _is_asr_model_cached(effective_asr),
            },
        )
    return {
        "api_version": HOST_API_VERSION,
        "min_client_api_version": MIN_SUPPORTED_CLIENT_API_VERSION,
        "orchestrator": cfg.name,
        "model": cfg.model or DEFAULT_MODELS[cfg.name],
        "reasoning_effort": cfg.reasoning_effort,
        "subscription_profile": cfg.subscription_profile,
        "asr_device": asr_device,
        "asr_device_pref": active_store.saved_asr_device() or "auto",
        "cuda_available": has_cuda,
        "accelerators": detect_host_accelerators(),
        "asr_model": effective_asr,
        "asr_status": asr_status,
        "asr_error": asr_error,
        "asr_models": asr_models_payload,
        "tools": tools_payload,
    }


@dataclass(frozen=True)
class CliInvocation:
    command: list[str]
    stdin_bytes: bytes
    env_overrides: dict[str, str] = field(default_factory=dict)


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
        return CliInvocation(
            _wrap_wsl(cmd, config),
            stdin_bytes,
            resolve_profile_env(self.name, config.subscription_profile),
        )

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
        return CliInvocation(
            _wrap_wsl(cmd, config),
            full_prompt.encode("utf-8"),
            resolve_profile_env(self.name, config.subscription_profile),
        )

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
        return CliInvocation(
            _wrap_wsl(cmd, config),
            full_prompt.encode("utf-8"),
            resolve_profile_env(self.name, config.subscription_profile),
        )

    def extract_text(self, stdout_text: str) -> str:
        return _extract_from_envelope(stdout_text)


class GeminiCliOrchestrator:
    """Google Gemini CLI adapter (`gemini -p`)."""

    name = "gemini-cli"

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation:
        binary = config.cli_bin or "gemini"
        cmd = [binary, "--output-format", "json"]
        if config.model:
            cmd.extend(["-m", config.model])
        full_prompt = f"{prompt}\n{payload_json}"
        if image_file is not None:
            full_prompt = (
                f"Inspect the TV screenshot image at {_format_path(image_file, config)}.\n{full_prompt}"
            )
        cmd.extend(["-p", full_prompt])
        return CliInvocation(
            _wrap_wsl(cmd, config),
            b"",
            resolve_profile_env(self.name, config.subscription_profile),
        )

    def extract_text(self, stdout_text: str) -> str:
        return _extract_from_envelope(stdout_text)


class CopilotCliOrchestrator:
    """GitHub Copilot CLI adapter (`copilot -p`)."""

    name = "copilot"

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation:
        binary = config.cli_bin or "copilot"
        cmd = [binary, "-p"]
        full_prompt = f"{prompt}\n{payload_json}"
        if image_file is not None:
            full_prompt = (
                f"Inspect the TV screenshot image at {_format_path(image_file, config)}.\n{full_prompt}"
            )
        cmd.append(full_prompt)
        if config.model:
            cmd.extend(["--model", config.model])
        return CliInvocation(
            _wrap_wsl(cmd, config),
            b"",
            resolve_profile_env(self.name, config.subscription_profile),
        )

    def extract_text(self, stdout_text: str) -> str:
        return _extract_from_envelope(stdout_text)


class GrokCliOrchestrator:
    """xAI Grok CLI adapter (`grok -p`)."""

    name = "grok"

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation:
        binary = config.cli_bin or "grok"
        cmd = [binary]
        if config.model:
            cmd.extend(["--model", config.model])
        full_prompt = f"{prompt}\n{payload_json}"
        cmd.extend(["-p", full_prompt])
        return CliInvocation(
            _wrap_wsl(cmd, config),
            b"",
            resolve_profile_env(self.name, config.subscription_profile),
        )

    def extract_text(self, stdout_text: str) -> str:
        return _extract_from_envelope(stdout_text)


class CursorAgentOrchestrator:
    """Cursor Agent CLI adapter (`cursor-agent -p --output-format json`)."""

    name = "cursor"

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation:
        binary = config.cli_bin or "cursor-agent"
        cmd = [binary, "-p", "--output-format", "json"]
        if config.model and config.model != "auto":
            cmd.extend(["--model", config.model])
        full_prompt = f"{prompt}\n{payload_json}"
        if image_file is not None:
            full_prompt = (
                f"Inspect the TV screenshot image at {_format_path(image_file, config)}.\n{full_prompt}"
            )
        cmd.append(full_prompt)
        return CliInvocation(
            _wrap_wsl(cmd, config),
            b"",
            resolve_profile_env(self.name, config.subscription_profile),
        )

    def extract_text(self, stdout_text: str) -> str:
        return _extract_from_envelope(stdout_text)


class OpenCodeOrchestrator:
    """OpenCode CLI adapter (`opencode run --format json`)."""

    name = "opencode"

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation:
        binary = config.cli_bin or "opencode"
        cmd = [binary, "run", "--format", "json"]
        if config.model:
            cmd.extend(["--model", config.model])
        if image_file is not None:
            cmd.extend(["--file", _format_path(image_file, config)])
        cmd.append(f"{prompt}\n{payload_json}")
        return CliInvocation(
            _wrap_wsl(cmd, config),
            b"",
            resolve_profile_env(self.name, config.subscription_profile),
        )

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
        return CliInvocation(
            _wrap_wsl(cmd, config),
            b"",
            resolve_profile_env(self.name, config.subscription_profile),
        )

    def extract_text(self, stdout_text: str) -> str:
        return _extract_from_envelope(stdout_text)


class AcpGenericOrchestrator:
    """Agent Client Protocol (ACP) JSON-RPC 2.0 over stdio adapter for any ACP-compliant harness."""

    name = "acp"

    def build_invocation(
        self,
        *,
        prompt: str,
        payload_json: str,
        schema_path: Path | None,
        image_file: Path | None,
        config: OrchestratorConfig,
    ) -> CliInvocation:
        binary = config.cli_bin or os.environ.get("TVVOICE_ACP_BIN", "acp-agent")
        rpc_req = {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "session/prompt",
            "params": {
                "model": config.model,
                "effort": config.reasoning_effort,
                "prompt": [{"type": "text", "text": f"{prompt}\n{payload_json}"}],
            },
        }
        stdin_bytes = (json.dumps(rpc_req, ensure_ascii=False) + "\n").encode("utf-8")
        return CliInvocation(
            _wrap_wsl([binary], config),
            stdin_bytes,
            resolve_profile_env(self.name, config.subscription_profile),
        )

    def extract_text(self, stdout_text: str) -> str:
        return _extract_from_envelope(stdout_text)


ORCHESTRATOR_REGISTRY: dict[str, Callable[[], OrchestratorAdapter]] = {
    "codex": CodexOrchestrator,
    "claude-code": ClaudeCodeOrchestrator,
    "antigravity": AntigravityOrchestrator,
    "gemini-cli": GeminiCliOrchestrator,
    "copilot": CopilotCliOrchestrator,
    "grok": GrokCliOrchestrator,
    "cursor": CursorAgentOrchestrator,
    "opencode": OpenCodeOrchestrator,
    "omp": OmpOrchestrator,
    "acp": AcpGenericOrchestrator,
}


def create_orchestrator(name: str) -> OrchestratorAdapter:
    """Factory returning the requested CLI orchestrator strategy."""
    resolved = normalize_orchestrator_name(name)
    return ORCHESTRATOR_REGISTRY[resolved]()
