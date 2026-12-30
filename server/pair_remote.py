#!/usr/bin/env python3
"""One-time interactive Android TV Remote Protocol v2 pairing utility (zero ADB).

Usage:
    python pair_remote.py <tv_lan_ip> [tv_id]
    # Example:
    python pair_remote.py 192.168.1.50 living_room_tv
"""

from __future__ import annotations

import asyncio
import sys
from pathlib import Path

from androidtvremote2 import AndroidTVRemote

from remote_v2 import (
    ATVR2_CONTROL_PORT,
    JsonPairingStore,
    PairingRecord,
    fetch_peer_cert_sha256,
)


async def pair(host: str, tv_id: str) -> None:
    store_dir = Path(__file__).resolve().parent / "remote_pairings"
    store_dir.mkdir(parents=True, exist_ok=True)
    certfile = store_dir / f"{tv_id}_cert.pem"
    keyfile = store_dir / f"{tv_id}_key.pem"

    remote = AndroidTVRemote(
        client_name="TV Voice",
        certfile=str(certfile),
        keyfile=str(keyfile),
        host=host,
    )
    if await remote.async_generate_cert_if_missing():
        print(f"Generated client certificate: {certfile}", flush=True)

    print(f"Starting Android TV Remote v2 pairing with {host} (port 6467)...", flush=True)
    await remote.async_start_pairing()
    print("A 6-character pairing code is now shown on your TV screen.", flush=True)
    code = input("Enter 6-character code from TV: ").strip()
    await remote.async_finish_pairing(code)
    print("Pairing succeeded! Pinning TV TLS certificate fingerprint...", flush=True)

    fp = fetch_peer_cert_sha256(host, ATVR2_CONTROL_PORT, timeout=3.0)
    store = JsonPairingStore(store_dir)
    store.save(
        PairingRecord(
            tv_id=tv_id,
            host=host,
            certfile=str(certfile),
            keyfile=str(keyfile),
            peer_fingerprint=fp,
        )
    )
    print(f"Saved pairing for {tv_id} ({host}) fingerprint={fp[:16]}...", flush=True)

    # Verify live authenticated connection
    await remote.async_connect()
    print("Authenticated Remote v2 control session verified!", flush=True)
    remote.disconnect()


def main() -> None:
    if len(sys.argv) < 2:
        print("Usage: python pair_remote.py <tv_ip> [tv_id]")
        raise SystemExit(2)
    host = sys.argv[1].strip()
    tv_id = sys.argv[2].strip() if len(sys.argv) >= 3 else f"tv_{host.replace('.', '_')}"
    asyncio.run(pair(host, tv_id))


if __name__ == "__main__":
    main()
