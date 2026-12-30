"""Backward-compatible facade over catalog.py."""

from catalog import (
    CATALOG_BASE as CATALOG,
)
from catalog import (
    CatalogCandidate,
    CatalogError,
    CatalogResult,
    CinemetaCatalog,
    normalize_title,
    route,
)
from catalog import (
    clean_raw_title as _clean_title,
)
from catalog import (
    default_fetch_json as _get_json,
)

__all__ = [
    "CATALOG",
    "CatalogCandidate",
    "CatalogError",
    "CatalogResult",
    "CinemetaCatalog",
    "_clean_title",
    "_get_json",
    "normalize_title",
    "route",
]
