#!/usr/bin/env python3
"""Synchronize per-folder AGENTS.md files across the repository.

Responsibilities:
- Discovers every qualifying tracked source/tooling directory in the repository.
- Creates a starter AGENTS.md (What, Why, Special Commands, Auto-Index) for any new
  qualifying directory that does not have one yet.
- Keeps the managed `<!-- BEGIN AUTO-INDEX -->` / `<!-- END AUTO-INDEX -->` section in
  every AGENTS.md (and the root Folder Routing table) synchronized with tracked files
  and subdirectories while preserving hand-authored What/Why/Gotchas prose.
- Exits 1 when files were created or updated (matching ruff/yamlfmt pre-commit behavior)
  so new/changed AGENTS.md files are reviewed and staged before commit.
"""

from __future__ import annotations

import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

INDEX_START = "<!-- BEGIN AUTO-INDEX -->"
INDEX_END = "<!-- END AUTO-INDEX -->"
ROUTING_START = "<!-- BEGIN FOLDER-ROUTING -->"
ROUTING_END = "<!-- END FOLDER-ROUTING -->"

# Directories that contain only resources, vendored wrappers, build output, or metadata
# and do not warrant their own standalone AGENTS.md.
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


def tracked_files() -> list[str]:
    """Return tracked and staged/untracked-non-ignored repo-relative POSIX paths."""
    out = subprocess.check_output(
        ["git", "-C", str(ROOT), "ls-files", "--cached", "--others", "--exclude-standard"],
        text=True,
    )
    paths: list[str] = []
    for line in out.splitlines():
        p = line.strip()
        if not p:
            continue
        if (ROOT / p).exists():
            paths.append(p)
    return sorted(set(paths))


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
            # Prefer subtitle after em-dash when present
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


def main(argv: list[str]) -> int:
    check_only = "--check" in argv
    files = tracked_files()
    managed_list = discover_directories(files)
    managed_set = set(managed_list)

    modified: list[str] = []

    # Pass 1: create or update all non-root AGENTS.md files first so root routing sees fresh titles.
    for rel_dir in managed_list:
        if rel_dir == ".":
            continue
        agents_path = ROOT / rel_dir / "AGENTS.md"
        index_block = build_auto_index(rel_dir, files, managed_set)
        if not agents_path.is_file():
            new_content = starter_template(rel_dir, index_block)
            if not check_only:
                agents_path.write_text(new_content, encoding="utf-8")
            modified.append(f"{rel_dir}/AGENTS.md (created)")
        else:
            old_content = agents_path.read_text(encoding="utf-8")
            new_content = replace_or_append_block(old_content, INDEX_START, INDEX_END, index_block)
            if not new_content.endswith("\n"):
                new_content += "\n"
            if new_content != old_content:
                if not check_only:
                    agents_path.write_text(new_content, encoding="utf-8")
                modified.append(f"{rel_dir}/AGENTS.md (updated)")

    # Pass 2: update root AGENTS.md folder routing table.
    root_agents = ROOT / "AGENTS.md"
    routing_block = build_routing_table(managed_list)
    if root_agents.is_file():
        old_root = root_agents.read_text(encoding="utf-8")
        new_root = replace_or_append_block(old_root, ROUTING_START, ROUTING_END, routing_block)
        if not new_root.endswith("\n"):
            new_root += "\n"
        if new_root != old_root:
            if not check_only:
                root_agents.write_text(new_root, encoding="utf-8")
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
