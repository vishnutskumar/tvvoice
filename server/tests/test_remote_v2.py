"""Adversarial unit tests for non-ADB Android TV Remote v2 navigation & planner safety."""

from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parents[1]
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

from capabilities import CapabilityRegistry
from catalog import CinemetaCatalog
from dpad import Delivery, DpadError, validate_selection_keys
from planner import ScreenContext, dispatch_decision
from remote_v2 import JsonPairingStore, PairingRecord, RemoteV2DpadExecutor


class FakeRemoteSession:
    def __init__(self, fail_on_call: int = -1) -> None:
        self.connected = False
        self.sent_keys: list[str] = []
        self.fail_on_call = fail_on_call
        self.call_count = 0

    async def async_connect(self) -> None:
        self.connected = True

    def is_connected(self) -> bool:
        return self.connected

    def send_key_command(self, key_name: str) -> None:
        self.call_count += 1
        if self.call_count == self.fail_on_call:
            self.connected = False
            raise ConnectionResetError("Simulated socket drop")
        self.sent_keys.append(key_name)

    def disconnect(self) -> None:
        self.connected = False


class TestRemoteV2Navigation(unittest.TestCase):
    def _make_store_and_record(self, tmp: Path, host: str = "192.168.1.50", fp: str = "abcd1234"):
        cert = tmp / "cert.pem"
        key = tmp / "key.pem"
        cert.write_text("CERT", encoding="utf-8")
        key.write_text("KEY", encoding="utf-8")
        store = JsonPairingStore(tmp)
        rec = PairingRecord(
            tv_id="tcl_living_room",
            host=host,
            certfile=str(cert),
            keyfile=str(key),
            peer_fingerprint=fp,
        )
        store.save(rec)
        return store, rec

    def test_delivers_keys_over_remote_v2_with_pinned_fingerprint_and_zero_adb(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            store, _ = self._make_store_and_record(Path(td), fp="deadbeef")
            sessions: list[FakeRemoteSession] = []

            def factory(rec):
                s = FakeRemoteSession()
                sessions.append(s)
                return s

            executor = RemoteV2DpadExecutor(
                pairing_store=store,
                session_factory=factory,
                fingerprint_fetcher=lambda h, p, t: "deadbeef",
                key_delay_s=0.0,
            )
            try:
                receipt = executor.send("192.168.1.50", ["right", "down", "enter"])
                self.assertEqual(receipt.delivery, Delivery.SUBMITTED)
                self.assertEqual(receipt.transport, "androidtv_remote_v2")
                self.assertEqual(receipt.keys_sent, 3)
                self.assertEqual(sessions[0].sent_keys, ["DPAD_RIGHT", "DPAD_DOWN", "DPAD_CENTER"])
            finally:
                executor.close()

    def test_rejects_untrusted_peer_when_tls_fingerprint_changes(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            store, _ = self._make_store_and_record(Path(td), fp="expected_fp")
            executor = RemoteV2DpadExecutor(
                pairing_store=store,
                session_factory=lambda rec: FakeRemoteSession(),
                fingerprint_fetcher=lambda h, p, t: "rogue_device_fp",
                key_delay_s=0.0,
            )
            try:
                with self.assertRaises(DpadError) as ctx:
                    executor.send("192.168.1.50", ["right"])
                self.assertIn("fingerprint mismatch", str(ctx.exception))
            finally:
                executor.close()

    def test_never_replays_enter_after_mid_sequence_connection_loss(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            store, _ = self._make_store_and_record(Path(td), fp="okfp")
            sessions: list[FakeRemoteSession] = []

            def factory(rec):
                # Drop on 2nd key ('enter')
                s = FakeRemoteSession(fail_on_call=2)
                sessions.append(s)
                return s

            executor = RemoteV2DpadExecutor(
                pairing_store=store,
                session_factory=factory,
                fingerprint_fetcher=lambda h, p, t: "okfp",
                key_delay_s=0.0,
            )
            try:
                receipt = executor.send("192.168.1.50", ["right", "enter"])
                self.assertEqual(receipt.delivery, Delivery.UNKNOWN)
                self.assertEqual(receipt.keys_sent, 1)
                self.assertEqual(len(sessions), 1, "Must NOT reconnect and double-send enter")
                self.assertEqual(sessions[0].sent_keys, ["DPAD_RIGHT"])
            finally:
                executor.close()

    def test_rejects_unpaired_tv_with_actionable_error(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            executor = RemoteV2DpadExecutor(
                pairing_store=JsonPairingStore(Path(td)),
                session_factory=lambda rec: FakeRemoteSession(),
                fingerprint_fetcher=lambda h, p, t: "fp",
                key_delay_s=0.0,
            )
            try:
                with self.assertRaises(DpadError) as ctx:
                    executor.send("192.168.1.50", ["enter"])
                self.assertIn("not paired", str(ctx.exception))
            finally:
                executor.close()

    def test_selection_validator_blocks_repeated_enter_back_and_out_of_bounds_coords(self) -> None:
        with self.assertRaises(DpadError):
            validate_selection_keys(["right", "enter", "enter"])
        with self.assertRaises(DpadError):
            validate_selection_keys(["back", "enter"])
        with self.assertRaises(DpadError):
            validate_selection_keys(["enter", "right"])
        self.assertEqual(validate_selection_keys(["right", "enter"]), ["right", "enter"])

        screen = ScreenContext(package="com.google.android.youtube.tv", width=1920, height=1080, nodes=[])
        reg = CapabilityRegistry([])
        cat = CinemetaCatalog(fetcher=lambda u, t: {})
        bad_coords = dispatch_decision(
            {
                "tool": "screen_select",
                "value": "Video",
                "node_index": -1,
                "x": 9000,
                "y": -4,
                "keys": ["right", "enter"],
            },
            reg,
            cat,
            screen=screen,
        )
        self.assertIsNone(bad_coords.action)
        self.assertEqual(bad_coords.error, "Invalid screen selection target")


if __name__ == "__main__":
    unittest.main()
