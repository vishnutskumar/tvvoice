"""Canonical D-pad key validation, delivery receipt contracts, and transport Protocol.

Zero runtime ADB dependency: ADB is strictly a development/diagnostic tool.
Production D-pad delivery uses Android 13+ native Accessibility global actions on-device
and Android TV Remote Protocol v2 (RemoteV2DpadExecutor) on the backend for API 29-32 TVs.
"""

from __future__ import annotations

import ipaddress
from dataclasses import dataclass
from enum import Enum
from typing import Any, Protocol

# Single Source of Truth for canonical D-pad keys across planner, schema, and transports.
DPAD_KEYCODES: dict[str, int] = {
    "up": 19,
    "down": 20,
    "left": 21,
    "right": 22,
    "enter": 23,
    "back": 4,
}
ATVR2_KEY_NAMES: dict[str, str] = {
    "up": "DPAD_UP",
    "down": "DPAD_DOWN",
    "left": "DPAD_LEFT",
    "right": "DPAD_RIGHT",
    "enter": "DPAD_CENTER",
    "back": "BACK",
}
ALLOWED_DPAD_KEYS = frozenset(DPAD_KEYCODES)
MAX_DPAD_KEYS = 15
KEY_DELAY_S = 0.14


class Delivery(Enum):
    """Explicit key delivery outcome preventing blind retries after ambiguous submission."""

    NOT_SENT = "not_sent"
    SUBMITTED = "submitted"
    UNKNOWN = "unknown"


@dataclass(frozen=True)
class DeliveryReceipt:
    delivery: Delivery
    transport: str
    keys_sent: int = 0
    reason: str | None = None


class DpadExecutor(Protocol):
    """Transport-agnostic D-pad command delivery interface (Remote v2, HID, fake in tests)."""

    def send(self, client_ip: str, raw_keys: list[str], *, timeout: float = 5.0) -> DeliveryReceipt: ...


class DpadError(Exception):
    """Raised when D-pad key validation or non-ADB delivery fails."""


def validate_keys(raw_keys: Any) -> list[str]:
    """Validate and normalize a D-pad key sequence strictly against the canonical allowlist."""
    if not isinstance(raw_keys, list) or not (1 <= len(raw_keys) <= MAX_DPAD_KEYS):
        raise DpadError("Invalid D-pad key sequence")
    cleaned: list[str] = []
    for item in raw_keys:
        if not isinstance(item, str):
            raise DpadError("Invalid D-pad key")
        key = item.strip().casefold()
        if key not in DPAD_KEYCODES:
            raise DpadError(f"Unsupported D-pad key: {item}")
        cleaned.append(key)
    return cleaned


def validate_selection_keys(raw_keys: Any) -> list[str]:
    """Stricter validator for screen_select sequences: forbids repeated 'enter' and 'back'."""
    keys = validate_keys(raw_keys)
    if "back" in keys:
        raise DpadError("Selection sequence cannot contain 'back'")
    if keys.count("enter") > 1:
        raise DpadError("Selection sequence cannot contain repeated 'enter'")
    if "enter" in keys and keys[-1] != "enter":
        raise DpadError("'enter' must only appear as the final selection key")
    return keys


def validate_target_ip(ip_str: str) -> str:
    """Ensure target TV address is strictly a private LAN IPv4 address."""
    try:
        addr = ipaddress.ip_address((ip_str or "").strip())
    except ValueError as exc:
        raise DpadError("Invalid TV IP address") from exc
    if not isinstance(addr, ipaddress.IPv4Address) or not (addr.is_private or addr.is_loopback):
        raise DpadError("TV IP address must be on local LAN")
    return str(addr)
