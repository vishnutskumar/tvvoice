"""Dynamic Android TV app and capability registry."""

from __future__ import annotations

import re
import unicodedata
from collections.abc import Iterable
from dataclasses import dataclass
from typing import Any

CAP_LAUNCH = "launch"
CAP_SEARCH_ACTION = "search:action"
CAP_SEARCH_MEDIA = "search:media"
CAP_DEEPLINK_NUVIO = "deeplink:nuvio"
CAP_DEEPLINK_STREMIO = "deeplink:stremio"
CAP_DEEPLINK_YOUTUBE = "deeplink:youtube"

SEARCH_CAPABILITIES = frozenset({CAP_SEARCH_ACTION, CAP_SEARCH_MEDIA, CAP_DEEPLINK_YOUTUBE})
CATALOG_DEEPLINK_CAPABILITIES = frozenset({CAP_DEEPLINK_NUVIO, CAP_DEEPLINK_STREMIO})


def normalize_key(text: str) -> str:
    """Normalize an app label or key while preserving Unicode letters and digits."""
    if not isinstance(text, str):
        return ""
    folded = unicodedata.normalize("NFKC", text).casefold()
    return "".join(ch for ch in folded if unicodedata.category(ch)[0] in ("L", "M", "N"))


@dataclass(frozen=True)
class AppCapability:
    key: str
    label: str
    package: str
    capabilities: frozenset[str]

    @property
    def can_search(self) -> bool:
        return bool(self.capabilities & SEARCH_CAPABILITIES)

    def supports(self, capability: str) -> bool:
        return capability in self.capabilities

    def to_prompt_dict(self) -> dict[str, Any]:
        return {
            "key": self.key,
            "label": self.label,
            "capabilities": sorted(self.capabilities),
        }


class CapabilityRegistry:
    """Stores installed TV apps and their dynamically discovered capabilities."""

    def __init__(self, apps: Iterable[AppCapability]) -> None:
        self._by_key: dict[str, AppCapability] = {}
        self._by_label: dict[str, AppCapability] = {}
        for app in apps:
            if not app.key:
                continue
            self._by_key[app.key] = app
            label_key = normalize_key(app.label)
            if label_key and label_key not in self._by_label:
                self._by_label[label_key] = app

    @classmethod
    def from_payload(cls, raw_apps: Any) -> CapabilityRegistry:
        """Parse either rich capability dicts or legacy string app-key lists."""
        parsed: list[AppCapability] = []
        if not isinstance(raw_apps, list):
            return cls(parsed)
        for entry in raw_apps:
            if isinstance(entry, str):
                key = normalize_key(entry)
                if not key:
                    continue
                caps = {CAP_LAUNCH}
                # Minimal legacy inference only when old string-only clients omit capabilities.
                if key in ("youtube", "youtubetv"):
                    caps.update({CAP_SEARCH_MEDIA, CAP_DEEPLINK_YOUTUBE})
                elif key == "nuvio":
                    caps.add(CAP_DEEPLINK_NUVIO)
                parsed.append(
                    AppCapability(
                        key=key, label=entry.strip() or key, package="", capabilities=frozenset(caps)
                    )
                )
            elif isinstance(entry, dict):
                raw_key = entry.get("key", "")
                raw_label = entry.get("label", "")
                key = normalize_key(raw_key) or normalize_key(raw_label)
                if not key:
                    continue
                label = raw_label.strip() if isinstance(raw_label, str) and raw_label.strip() else key
                package = entry.get("package", "").strip() if isinstance(entry.get("package"), str) else ""
                raw_caps = entry.get("capabilities", [CAP_LAUNCH])
                caps = {
                    cap.strip()
                    for cap in (raw_caps if isinstance(raw_caps, list) else [])
                    if isinstance(cap, str) and cap.strip()
                }
                caps.add(CAP_LAUNCH)
                parsed.append(
                    AppCapability(key=key, label=label, package=package, capabilities=frozenset(caps))
                )
        return cls(parsed)

    def __len__(self) -> int:
        return len(self._by_key)

    def __contains__(self, key: object) -> bool:
        return isinstance(key, str) and normalize_key(key) in self._by_key

    def all_apps(self) -> list[AppCapability]:
        return [self._by_key[k] for k in sorted(self._by_key)]

    def keys(self) -> list[str]:
        return sorted(self._by_key)

    def get(self, key: str) -> AppCapability | None:
        norm = normalize_key(key)
        if not norm:
            return None
        return self._by_key.get(norm) or self._by_label.get(norm)

    def match_name(self, phrase: str) -> AppCapability | None:
        """Match an app by exact normalized key, label, or `<key>tv` suffix."""
        key = normalize_key(phrase)
        if not key:
            return None
        direct = self._by_key.get(key) or self._by_label.get(key)
        if direct:
            return direct
        return self._by_key.get(key + "tv") or self._by_label.get(key + "tv")

    def find_by_capability(self, capability: str) -> list[AppCapability]:
        return [app for app in self.all_apps() if app.supports(capability)]

    def has_capability(self, capability: str) -> bool:
        return any(app.supports(capability) for app in self._by_key.values())

    def has_catalog_player(self) -> bool:
        return any(bool(app.capabilities & CATALOG_DEEPLINK_CAPABILITIES) for app in self._by_key.values())

    def searchable_apps(self) -> list[AppCapability]:
        return [app for app in self.all_apps() if app.can_search]

    def search_aliases(self, app: AppCapability) -> list[str]:
        """Return deduplicated lowercase phrases that identify this app in speech."""
        aliases: list[str] = []
        for candidate in (app.label.casefold().strip(), app.key.casefold().strip()):
            cleaned = re.sub(r"\s+", " ", candidate).strip()
            if cleaned and cleaned not in aliases:
                aliases.append(cleaned)
        # Prefer longer aliases first so e.g. "youtube tv" matches before "youtube".
        return sorted(aliases, key=len, reverse=True)

    def to_prompt_payload(self) -> list[dict[str, Any]]:
        return [app.to_prompt_dict() for app in self.all_apps()]
