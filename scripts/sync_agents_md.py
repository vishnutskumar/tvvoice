#!/usr/bin/env python3
"""Synchronize per-folder AGENTS.md files across the repository.

Responsibilities:
- Discovers every qualifying tracked source/tooling directory in the repository.
- Creates a starter AGENTS.md (What, Why, Special Commands, Auto-Index) for any new
  qualifying directory that does not have one yet.
- On local commits (skipped automatically in CI, `--check`, `--no-llm`, or `TVVOICE_AGENTS_LLM=0`),
  probes installed coding-agent CLIs (`codex`, `claude`, `gemini`, `agy`, `copilot`, `opencode`,
  `omp`) using cheap/fast models and uses the first working CLI to draft/update concise
  `What & Why` and `Special Commands & Gotchas` prose for newly created or changed folders.
- Always keeps the deterministic `<!-- BEGIN AUTO-INDEX -->` / `<!-- END AUTO-INDEX -->` section
  and root `<!-- BEGIN FOLDER-ROUTING -->` table synchronized with tracked files and folders.
- Exits 1 when files were created or updated (matching ruff/yamlfmt pre-commit behavior)
  so new/changed AGENTS.md files are reviewed and staged before commit.
"""

from __future__ import annotations

import os
import re
import shutil
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

INDEX_START = "<!-- BEGIN AUTO-INDEX -->"
INDEX_END = "<!-- END AUTO-INDEX -->"
ROUTING_START = "<!-- BEGIN FOLDER-ROUTING -->"
ROUTING_END = "<!-- END FOLDER-ROUTING -->"

EXCLUDED_EXACT = {
    ".github",
    "android/assets",
    "android/gradle",
    "android/lib",
    "android/res",
}
EXCLUDED_PREFIXES = (
    ".git/",
    "android/assets/",
    "android/gradle/",
    "android/lib/",
    "android/res/",
    "build/",
)
EXCLUDED_PARTS = {
    ".git",
    ".gradle",
    ".kotlin",
    ".pytest_cache",
    ".ruff_cache",
    ".venv",
    "__pycache__",
    "build",
}

PII_GUARD_RE = re.compile(r"(/Users/|/home/|C:\\Users\\|\b10\.0\.0\.\d+\b)")


@dataclass(frozen=True)
class AgentCliSpec:
    id: str
    binary: str
    command: tuple[str, ...]
    prompt_via_stdin: bool = True


# Ordered cheapest/fastest-first; tries each installed CLI until one succeeds.
CHEAP_AGENT_CLIS: tuple[AgentCliSpec, ...] = (
    AgentCliSpec(
        id="codex",
        binary="codex",
        command=(
            "codex",
            "exec",
            "-m",
            "gpt-5.1-codex-mini",
            "-c",
            'model_reasoning_effort="low"',
            "--sandbox",
            "read-only",
            "-",
        ),
        prompt_via_stdin=True,
    ),
    AgentCliSpec(
        id="claude",
        binary="claude",
        command=("claude", "-p", "--model", "haiku", "--bare"),
        prompt_via_stdin=True,
    ),
    AgentCliSpec(
        id="gemini",
        binary="gemini",
        command=("gemini", "-p", "", "--model", "gemini-2.5-flash"),
        prompt_via_stdin=True,
    ),
    AgentCliSpec(
        id="agy",
        binary="agy",
        command=("agy", "--print", "--mode", "plan"),
        prompt_via_stdin=True,
    ),
    AgentCliSpec(
        id="copilot",
        binary="copilot",
        command=("copilot", "-p"),
        prompt_via_stdin=False,
    ),
    AgentCliSpec(
        id="opencode",
        binary="opencode",
        command=("opencode", "run"),
        prompt_via_stdin=False,
    ),
    AgentCliSpec(
        id="omp",
        binary="omp",
        command=("omp", "--print", "--no-session", "--no-tools", "--thinking=low"),
        prompt_via_stdin=True,
    ),
)


def tracked_files() -> list[str]:
    """Return tracked and staged/untracked-non-ignored repo-relative POSIX paths."""
    out = subprocess.check_output(
        ["git", "-C", str(ROOT), "ls-files", "--cached", "--others", "--exclude-standard"],
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    paths: list[str] = []
    for line in out.splitlines():
        p = line.strip().replace("\\", "/")
        if not p:
            continue
        if (ROOT / p).exists():
            paths.append(p)
    return sorted(set(paths))


def staged_changed_files() -> list[str]:
    """Return currently staged repo-relative file paths."""
    try:
        out = subprocess.check_output(
            ["git", "-C", str(ROOT), "diff", "--cached", "--name-only", "--diff-filter=ACMRD"],
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        return [line.strip().replace("\\", "/") for line in out.splitlines() if line.strip()]
    except subprocess.SubprocessError:
        return []


def is_excluded_dir(rel_dir: str) -> bool:
    if not rel_dir or rel_dir == ".":
        return False
    if rel_dir in EXCLUDED_EXACT:
        return True
    if any(rel_dir.startswith(prefix) for prefix in EXCLUDED_PREFIXES):
        return True
    parts = Path(rel_dir).parts
    return any(part in EXCLUDED_PARTS for part in parts)


def discover_directories(files: list[str]) -> list[str]:
    """Return sorted repo-relative directories that should contain an AGENTS.md."""
    dirs: set[str] = {"."}
    for rel in files:
        parent = Path(rel).parent
        cur = parent
        while True:
            cur_str = "." if str(cur) in ("", ".") else cur.as_posix()
            if cur_str == ".":
                break
            if not is_excluded_dir(cur_str):
                dirs.add(cur_str)
            cur = cur.parent
    return sorted(dirs, key=lambda d: ("" if d == "." else d))


def direct_children(rel_dir: str, files: list[str], managed_dirs: set[str]) -> tuple[list[str], list[str]]:
    """Return (direct tracked files excluding AGENTS.md, direct managed child dirs)."""
    dir_files: list[str] = []
    child_dirs: set[str] = set()
    prefix = "" if rel_dir == "." else rel_dir + "/"
    for f in files:
        if prefix and not f.startswith(prefix):
            continue
        rest = f[len(prefix) :]
        if "/" not in rest:
            if rest != "AGENTS.md":
                dir_files.append(rest)
        else:
            first_sub = rest.split("/", 1)[0]
            sub_rel = first_sub if rel_dir == "." else f"{rel_dir}/{first_sub}"
            if sub_rel in managed_dirs:
                child_dirs.add(first_sub)
    return sorted(dir_files), sorted(child_dirs)


def extract_summary_line(agents_path: Path, rel_dir: str) -> str:
    """Extract a concise one-line purpose summary from an AGENTS.md file."""
    if not agents_path.is_file():
        return f"Guide for `{rel_dir}/`"
    lines = agents_path.read_text(encoding="utf-8").splitlines()
    for line in lines:
        s = line.strip()
        if s.startswith("# "):
            for sep in (" — ", " - "):
                if sep in s:
                    return s.split(sep, 1)[1].strip()
    for line in lines:
        s = line.strip()
        if not s or s.startswith("#") or s.startswith("<!--") or s.startswith("|") or s.startswith("```"):
            continue
        return s.lstrip("-* ").strip()[:140]
    return f"Guide for `{rel_dir}/`"


def build_auto_index(rel_dir: str, files: list[str], managed_dirs: set[str]) -> str:
    dir_files, child_dirs = direct_children(rel_dir, files, managed_dirs)
    lines = [INDEX_START, "## Auto-Indexed Layout", ""]
    if child_dirs:
        sub_links = ", ".join(f"[`{d}/`]({d}/AGENTS.md)" for d in child_dirs)
        lines.append(f"- **Subdirectories:** {sub_links}")
    if dir_files:
        shown = dir_files[:25]
        file_list = ", ".join(f"`{name}`" for name in shown)
        if len(dir_files) > len(shown):
            file_list += f", … (+{len(dir_files) - len(shown)} more)"
        lines.append(f"- **Files:** {file_list}")
    if not child_dirs and not dir_files:
        lines.append("- *(No tracked files yet)*")
    lines.append(INDEX_END)
    return "\n".join(lines)


def build_routing_table(managed_dirs: list[str]) -> str:
    lines = [
        ROUTING_START,
        "| Directory | Owns | Guide |",
        "| --- | --- | --- |",
    ]
    for d in managed_dirs:
        if d == ".":
            continue
        summary = extract_summary_line(ROOT / d / "AGENTS.md", d).replace("|", "\\|")
        lines.append(f"| `{d}/` | {summary} | [{d}/AGENTS.md]({d}/AGENTS.md) |")
    lines.append(ROUTING_END)
    return "\n".join(lines)


def replace_or_append_block(text: str, start_marker: str, end_marker: str, block: str) -> str:
    if start_marker in text and end_marker in text:
        before, rest = text.split(start_marker, 1)
        _, after = rest.split(end_marker, 1)
        return before + block + after
    trimmed = text.rstrip()
    return f"{trimmed}\n\n{block}\n"


def starter_template(rel_dir: str, index_block: str) -> str:
    return (
        f"# `{rel_dir}/` — Agent Guide\n\n"
        f"## What & Why\n\n"
        f"- Owns `{rel_dir}/` in TV Voice. Update this section with module purpose and key invariants.\n\n"
        f"## Special Commands & Gotchas\n\n"
        f"- Run `prek run --all-files` before committing changes in this directory.\n\n"
        f"{index_block}\n"
    )


def _strip_auto_index(text: str) -> str:
    if INDEX_START in text and INDEX_END in text:
        before, rest = text.split(INDEX_START, 1)
        _, after = rest.split(INDEX_END, 1)
        return (before.rstrip() + "\n" + after.lstrip()).strip()
    return text.strip()


def _validate_llm_agents_md(rel_dir: str, raw: str) -> str | None:
    cleaned = raw.strip()
    if cleaned.startswith("```"):
        cleaned = re.sub(r"^```[a-zA-Z0-9_-]*\n", "", cleaned)
        cleaned = re.sub(r"\n```$", "", cleaned).strip()
    if not cleaned or len(cleaned) > 6000:
        return None
    if not cleaned.startswith("# "):
        return None
    if "## What" not in cleaned:
        return None
    if PII_GUARD_RE.search(cleaned):
        return None
    # Strip any auto-index block the LLM may have echoed so we always stamp the deterministic one
    return _strip_auto_index(cleaned)


def _build_llm_prompt(rel_dir: str, existing_prose: str, dir_files: list[str], diff_summary: str) -> str:
    return (
        f"Update the concise agent guide for directory `{rel_dir}/` in the TV Voice repository.\n"
        "Output ONLY clean Markdown (no fences, no preamble) with:\n"
        f"1. Title line: `# `{rel_dir}/` — <short 4-8 word purpose>`\n"
        "2. `## What & Why` (2-5 terse bullets explaining what this folder owns and why it exists)\n"
        "3. `## Special Commands & Gotchas` (2-5 terse bullets for commands/invariants an agent needs)\n"
        "Rules: preserve important existing gotchas, keep under 30 lines total, NO personal paths or private IPs, "
        "and do NOT include an Auto-Indexed Layout section (it is appended automatically).\n\n"
        f"Current files in `{rel_dir}/`: {', '.join(dir_files[:30]) or '(none)'}\n\n"
        f"Existing AGENTS.md:\n{existing_prose or '(new directory)'}\n\n"
        f"Recent staged diff summary:\n{diff_summary or '(none)'}\n"
    )


def select_candidate_clis(which_fn=shutil.which) -> list[tuple[AgentCliSpec, str]]:
    """Return installed (spec, resolved_executable) pairs across Windows, macOS, and Linux."""
    preferred = os.environ.get("TVVOICE_AGENTS_CLI", "").strip().lower()
    ordered = list(CHEAP_AGENT_CLIS)
    if preferred:
        ordered.sort(key=lambda spec: (0 if spec.id == preferred else 1))
    resolved_list: list[tuple[AgentCliSpec, str]] = []
    for spec in ordered:
        resolved = which_fn(spec.binary)
        if resolved:
            resolved_list.append((spec, resolved))
    return resolved_list


def draft_prose_with_any_agent(
    rel_dir: str,
    existing_prose: str,
    dir_files: list[str],
    diff_summary: str,
    *,
    candidates: list[AgentCliSpec] | list[tuple[AgentCliSpec, str]] | None = None,
    runner=subprocess.run,
    timeout_s: int = 35,
) -> tuple[str | None, str | None]:
    """Try each installed cheap-model agent CLI in order until one produces valid AGENTS.md prose."""
    prompt = _build_llm_prompt(rel_dir, existing_prose, dir_files, diff_summary)
    if candidates is None:
        resolved_clis = select_candidate_clis()
    else:
        resolved_clis = [item if isinstance(item, tuple) else (item, item.binary) for item in candidates]
    for spec, exe in resolved_clis:
        # Use the resolved executable path so Windows .cmd/.exe npm shims run without shell=True.
        cmd = [exe, *spec.command[1:]]
        stdin_text: str | None = prompt if spec.prompt_via_stdin else None
        if not spec.prompt_via_stdin:
            cmd.append(prompt)
        try:
            proc = runner(
                cmd,
                input=stdin_text,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=timeout_s,
                cwd=str(ROOT),
                check=False,
            )
        except (OSError, subprocess.SubprocessError):
            continue
        if proc.returncode != 0:
            continue
        validated = _validate_llm_agents_md(rel_dir, proc.stdout or "")
        if validated is not None:
            return validated, spec.id
    return None, None


def _llm_enabled(argv: list[str]) -> bool:
    if "--check" in argv or "--no-llm" in argv:
        return False
    if os.environ.get("CI", "").strip().lower() in ("1", "true", "yes"):
        return False
    if os.environ.get("TVVOICE_AGENTS_LLM", "1").strip().lower() in ("0", "false", "no"):
        return False
    return True


def _staged_diff_stat(rel_dir: str) -> str:
    try:
        out = subprocess.check_output(
            ["git", "-C", str(ROOT), "diff", "--cached", "--stat", "--", rel_dir],
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        return out.strip()[:1200]
    except subprocess.SubprocessError:
        return ""


def _write_lf(path: Path, text: str) -> None:
    """Write UTF-8 LF text consistently on Windows, macOS, and Linux."""
    with path.open("w", encoding="utf-8", newline="\n") as fh:
        fh.write(text)


def main(argv: list[str]) -> int:
    check_only = "--check" in argv
    use_llm = _llm_enabled(argv)
    files = tracked_files()
    managed_list = discover_directories(files)
    managed_set = set(managed_list)

    staged = staged_changed_files() if use_llm else []
    staged_set = set(staged)
    dirs_with_staged_code: set[str] = set()
    for path in staged:
        if Path(path).name == "AGENTS.md":
            continue
        parent = Path(path).parent.as_posix()
        if parent in managed_set:
            dirs_with_staged_code.add(parent)

    modified: list[str] = []

    for rel_dir in managed_list:
        if rel_dir == ".":
            continue
        agents_path = ROOT / rel_dir / "AGENTS.md"
        index_block = build_auto_index(rel_dir, files, managed_set)
        dir_files, _ = direct_children(rel_dir, files, managed_set)
        rel_agents = f"{rel_dir}/AGENTS.md"
        is_new = not agents_path.is_file()
        needs_llm_refresh = use_llm and (
            is_new or (rel_dir in dirs_with_staged_code and rel_agents not in staged_set)
        )

        if is_new:
            base_text = starter_template(rel_dir, index_block)
            agent_used: str | None = None
            if needs_llm_refresh:
                drafted, agent_used = draft_prose_with_any_agent(
                    rel_dir, "", dir_files, _staged_diff_stat(rel_dir)
                )
                if drafted:
                    base_text = replace_or_append_block(drafted, INDEX_START, INDEX_END, index_block)
            if not base_text.endswith("\n"):
                base_text += "\n"
            if not check_only:
                _write_lf(agents_path, base_text)
            suffix = f"created via {agent_used}" if agent_used else "created"
            modified.append(f"{rel_agents} ({suffix})")
        else:
            old_content = agents_path.read_text(encoding="utf-8")
            working = old_content
            agent_used = None
            if needs_llm_refresh:
                drafted, agent_used = draft_prose_with_any_agent(
                    rel_dir,
                    _strip_auto_index(old_content),
                    dir_files,
                    _staged_diff_stat(rel_dir),
                )
                if drafted:
                    working = drafted
            new_content = replace_or_append_block(working, INDEX_START, INDEX_END, index_block)
            if not new_content.endswith("\n"):
                new_content += "\n"
            if new_content != old_content:
                if not check_only:
                    _write_lf(agents_path, new_content)
                suffix = f"updated via {agent_used}" if agent_used else "updated"
                modified.append(f"{rel_agents} ({suffix})")

    root_agents = ROOT / "AGENTS.md"
    routing_block = build_routing_table(managed_list)
    if root_agents.is_file():
        old_root = root_agents.read_text(encoding="utf-8")
        new_root = replace_or_append_block(old_root, ROUTING_START, ROUTING_END, routing_block)
        if not new_root.endswith("\n"):
            new_root += "\n"
        if new_root != old_root:
            if not check_only:
                _write_lf(root_agents, new_root)
            modified.append("AGENTS.md (updated routing)")

    if modified:
        action = "Out-of-date AGENTS.md files" if check_only else "Updated AGENTS.md files"
        print(f"{action}:")
        for item in modified:
            print(f"  - {item}")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
