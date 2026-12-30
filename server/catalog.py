"""Unicode-safe media catalog lookup for movie and series deep links."""

from __future__ import annotations

import json
import re
import threading
import time
import unicodedata
import urllib.parse
import urllib.request
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

CATALOG_BASE = "https://v3-cinemeta.strem.io"
IMDB_ID_RE = re.compile(r"tt\d{7,10}")
DEFAULT_TIMEOUT_S = 2.5
CACHE_TTL_S = 300.0
CACHE_MAX_SIZE = 128

_WORDS = ("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
_ROMAN = ("", "i", "ii", "iii", "iv", "v", "vi", "vii", "viii", "ix")


class CatalogError(Exception):
    """Raised when the remote media catalog fails or times out."""


@dataclass(frozen=True)
class CatalogCandidate:
    name: str
    year: str
    id: str
    kind: str
    cast: tuple[str, ...] = ()

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "year": self.year,
            "id": self.id,
            "kind": self.kind,
            "cast": list(self.cast),
        }


@dataclass(frozen=True)
class CatalogResult:
    exact_uri: str | None
    candidates: tuple[CatalogCandidate, ...]


def normalize_title(text: str) -> str:
    """Normalize a title preserving Unicode letters, marks, and digits (safe for Hindi/Malayalam)."""
    if not isinstance(text, str):
        return ""
    folded = unicodedata.normalize("NFKC", text).casefold()
    return "".join(ch for ch in folded if unicodedata.category(ch)[0] in ("L", "M", "N"))


def clean_raw_title(text: str) -> str:
    """Strip conversational command wrappers ONLY from raw user utterances, never canonical titles."""
    cleaned = text.strip().strip("\"' ")
    cleaned = re.sub(r"^(?:please\s+)?(?:play|open|watch|find|show(?:\s+me)?)\s+", "", cleaned, flags=re.I)
    cleaned = re.sub(r"\s+(?:in|on)\s+(?:nuvio|tv)\s*$", "", cleaned, flags=re.I)
    cleaned = re.sub(r"\s+(?:in|on)\s+season\s+\w+.*$", "", cleaned, flags=re.I)
    return cleaned.strip().rstrip(".?!")


def default_fetch_json(url: str, timeout: float = DEFAULT_TIMEOUT_S) -> dict[str, Any]:
    request = urllib.request.Request(url, headers={"User-Agent": "TVVoice/2.0"})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            if response.status != 200:
                raise CatalogError(f"Catalog HTTP {response.status}")
            payload = json.loads(response.read(1_000_000).decode("utf-8"))
            if not isinstance(payload, dict):
                raise CatalogError("Invalid catalog payload")
            return payload
    except CatalogError:
        raise
    except Exception as exc:
        raise CatalogError("Catalog unavailable") from exc


def _candidate_from_meta(item: Any, media_type: str) -> CatalogCandidate | None:
    if not isinstance(item, dict):
        return None
    identifier = item.get("imdb_id", "")
    if not isinstance(identifier, str) or not IMDB_ID_RE.fullmatch(identifier):
        return None
    label = item.get("name", "")
    if not isinstance(label, str) or not label.strip():
        return None
    year = str(item.get("releaseInfo", ""))[:4]
    raw_cast = item.get("cast", [])
    cast = tuple(
        actor
        for actor in (raw_cast[:3] if isinstance(raw_cast, list) else [])
        if isinstance(actor, str) and actor
    )
    return CatalogCandidate(name=label.strip(), year=year, id=identifier, kind=media_type, cast=cast)


def _target_names(title: str, media_type: str) -> tuple[str, set[str]]:
    """Return (search_query, acceptable_normalized_names)."""
    normalized = normalize_title(title)
    if not normalized:
        return "", set()
    number = re.fullmatch(r"(.+?)\s+(?:part\s+)?([2-9])", title, re.I)
    if number and media_type == "movie":
        base = normalize_title(number.group(1))
        if not base:
            return title, {normalized}
        index = int(number.group(2))
        names = {
            base + part + variant
            for variant in (str(index), _WORDS[index], _ROMAN[index])
            for part in ("", "part")
        }
        names.add(normalized)
        return number.group(1).strip(), names
    return title, {normalized}


class CinemetaCatalog:
    """Single-fetch media catalog resolver with short-TTL thread-safe caching."""

    def __init__(
        self,
        base_url: str = CATALOG_BASE,
        fetcher: Callable[[str, float], dict[str, Any]] = default_fetch_json,
        timeout: float = DEFAULT_TIMEOUT_S,
        ttl_s: float = CACHE_TTL_S,
    ) -> None:
        self._base_url = base_url.rstrip("/")
        self._fetcher = fetcher
        self._timeout = timeout
        self._ttl_s = ttl_s
        self._lock = threading.Lock()
        self._cache: dict[tuple[str, str], tuple[float, CatalogResult]] = {}

    def lookup(
        self,
        title: str,
        kind: str | None = None,
        *,
        is_raw: bool = False,
        timeout: float | None = None,
    ) -> CatalogResult:
        cleaned = clean_raw_title(title) if is_raw else title.strip().strip("\"' ")
        if not cleaned or len(cleaned) > 120:
            return CatalogResult(exact_uri=None, candidates=())
        if not normalize_title(cleaned):
            return CatalogResult(exact_uri=None, candidates=())

        media_types = [kind] if kind in ("movie", "series") else ["series", "movie"]
        effective_timeout = self._timeout if timeout is None else max(0.5, min(self._timeout, timeout))
        cache_key = (cleaned.casefold(), ",".join(media_types))
        now = time.monotonic()

        with self._lock:
            cached = self._cache.get(cache_key)
            if cached and now - cached[0] < self._ttl_s:
                return cached[1]

        errors: list[Exception] = []
        prioritized_all: list[CatalogCandidate] = []
        seen_ids: set[tuple[str, str]] = set()

        for media_type in media_types:
            query_text, target_names = _target_names(cleaned, media_type)
            if not target_names:
                continue
            query = urllib.parse.quote(query_text[:120], safe="")
            url = f"{self._base_url}/catalog/{media_type}/top/search={query}.json"
            try:
                payload = self._fetcher(url, effective_timeout)
            except CatalogError as exc:
                errors.append(exc)
                continue
            except Exception:
                errors.append(CatalogError("Catalog unavailable"))
                continue

            raw_metas = payload.get("metas", [])
            if not isinstance(raw_metas, list):
                continue

            exact_matches: list[CatalogCandidate] = []
            other_matches: list[CatalogCandidate] = []
            for meta in raw_metas:
                candidate = _candidate_from_meta(meta, media_type)
                if not candidate:
                    continue
                dedup_key = (candidate.kind, candidate.id)
                if dedup_key in seen_ids:
                    continue
                seen_ids.add(dedup_key)
                cand_norm = normalize_title(candidate.name)
                if cand_norm and cand_norm in target_names:
                    exact_matches.append(candidate)
                else:
                    other_matches.append(candidate)

            # Prioritize exact matches before non-exact results so exact titles at index 3-4 are never dropped.
            ordered = exact_matches + other_matches
            prioritized_all.extend(ordered)

            if len(exact_matches) == 1:
                result = CatalogResult(
                    exact_uri=f"nuvio:{media_type}:{exact_matches[0].id}",
                    candidates=tuple(ordered[:3]),
                )
                self._store_cache(cache_key, result, now)
                return result
            if len(exact_matches) > 1:
                result = CatalogResult(exact_uri=None, candidates=tuple(exact_matches[:3]))
                self._store_cache(cache_key, result, now)
                return result

        if errors and not prioritized_all:
            raise CatalogError("Catalog unavailable") from errors[-1]

        result = CatalogResult(exact_uri=None, candidates=tuple(prioritized_all[:3]))
        self._store_cache(cache_key, result, now)
        return result

    def _store_cache(self, key: tuple[str, str], value: CatalogResult, now: float) -> None:
        with self._lock:
            if len(self._cache) >= CACHE_MAX_SIZE:
                oldest = min(self._cache, key=lambda k: self._cache[k][0])
                self._cache.pop(oldest, None)
            self._cache[key] = (now, value)


_default_catalog = CinemetaCatalog()


def route(text: str, kind: str | None = None, *, is_raw: bool = True) -> str | None:
    """Compatibility helper returning a verified `nuvio://` URI or None."""
    result = _default_catalog.lookup(text, kind, is_raw=is_raw)
    if not result.exact_uri:
        return None
    parts = result.exact_uri.split(":")
    return f"nuvio://{parts[1]}/{parts[2]}"
