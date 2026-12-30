#!/usr/bin/env python3
"""Pre-commit guard rejecting personal home paths, private home LAN IPs, or local secrets."""

from __future__ import annotations

import os
import re
import sys
from pathlib import Path

FORBIDDEN_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ("macOS home path", re.compile(r"/Users/[A-Za-z0-9._-]+/")),
    ("Linux home path", re.compile(r"/home/[A-Za-z0-9._-]+/")),
    ("Windows user path", re.compile(r"[A-Za-z]:\\Users\\[A-Za-z0-9._-]+\\")),
    ("WSL Windows user path", re.compile(r"/mnt/[a-z]/Users/[A-Za-z0-9._-]+/")),
    ("private home LAN IP", re.compile(r"\b10\.0\.0\.\d{1,3}\b")),
]

_EXTRA_TERMS = [t.strip() for t in os.environ.get("TVVOICE_PII_DENYLIST", "").split(",") if t.strip()]
for _term in _EXTRA_TERMS:
    FORBIDDEN_PATTERNS.append(("custom denylist term", re.compile(re.escape(_term), re.IGNORECASE)))

SELF_PATH = Path(__file__).resolve()


def check_file(path: Path) -> list[str]:
    if path.resolve() == SELF_PATH or not path.is_file():
        return []
    try:
        text = path.read_text(encoding="utf-8")
    except (UnicodeDecodeError, OSError):
        return []
    violations: list[str] = []
    for lineno, line in enumerate(text.splitlines(), start=1):
        for label, pattern in FORBIDDEN_PATTERNS:
            if pattern.search(line):
                violations.append(f"{path}:{lineno}: forbidden {label}: {line.strip()[:100]}")
    return violations


def main(argv: list[str]) -> int:
    all_violations: list[str] = []
    for arg in argv:
        all_violations.extend(check_file(Path(arg)))
    if all_violations:
        print("PII / local-environment guard failed:", file=sys.stderr)
        for v in all_violations:
            print(f"  - {v}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
