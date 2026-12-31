"""Adversarial unit and integration tests for the TV Voice backend."""

from __future__ import annotations

import base64
import json
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SERVER_DIR))
sys.path.insert(0, str(SERVER_DIR / "lan"))

import numpy as np

import relay
from audio_dsp import normalize_utterance, should_retry_without_vad
from capabilities import (
    CAP_DEEPLINK_NUVIO,
    CAP_DEEPLINK_YOUTUBE,
    CAP_LAUNCH,
    CAP_SEARCH_ACTION,
    CAP_SEARCH_MEDIA,
    CapabilityRegistry,
)
from catalog import CatalogError, CinemetaCatalog, normalize_title
from dialogue import DialogueManager, evaluate_turn_state, format_question, select_option
from dpad import DpadError, validate_keys, validate_selection_keys, validate_target_ip
from planner import (
    CodexPlanner,
    DeterministicRouter,
    PlanningError,
    ScreenContext,
    dispatch_decision,
    needs_screenshot,
    parse_strict_json,
)

RICH_APPS = [
    {
        "key": "youtube",
        "label": "YouTube",
        "package": "com.google.android.youtube.tv",
        "capabilities": [CAP_LAUNCH, CAP_SEARCH_MEDIA, CAP_DEEPLINK_YOUTUBE],
    },
    {
        "key": "hulu",
        "label": "Hulu",
        "package": "com.hulu.livingroomplus",
        "capabilities": [CAP_LAUNCH, CAP_SEARCH_ACTION],
    },
    {
        "key": "tubi",
        "label": "Tubi",
        "package": "com.tubitv",
        "capabilities": [CAP_LAUNCH, CAP_SEARCH_ACTION],
    },
    {
        "key": "nuvio",
        "label": "Nuvio",
        "package": "com.nuvio.tv",
        "capabilities": [CAP_LAUNCH, CAP_DEEPLINK_NUVIO],
    },
    {
        "key": "plex",
        "label": "Plex",
        "package": "com.plexapp.android",
        "capabilities": [CAP_LAUNCH, CAP_SEARCH_ACTION],
    },
    {
        "key": "tv",
        "label": "TV",
        "package": "com.tcl.tv",
        "capabilities": [CAP_LAUNCH],
    },
]


class StubPlanner(CodexPlanner):
    def __init__(self, responses):
        super().__init__()
        self._responses = list(responses)
        self.calls = []

    def plan(self, text, registry, history=None, screen=None, *, timeout=10.5):
        self.calls.append({"text": text, "history": history, "screen": screen, "timeout": timeout})
        if not self._responses:
            raise AssertionError(f"Unexpected Codex invocation for: {text!r}")
        item = self._responses.pop(0)
        if isinstance(item, Exception):
            raise item
        return item


def make_pcm_burst(silence_s: float, tone_s: float, amplitude: int, sample_rate: int = 16000) -> bytes:
    """Synthesize PCM16 audio with silence followed by a 440 Hz tone burst."""
    n_silence = int(silence_s * sample_rate)
    n_tone = int(tone_s * sample_rate)
    t = np.arange(n_tone, dtype=np.float32) / sample_rate
    tone = (np.sin(2.0 * np.pi * 440.0 * t) * amplitude).astype("<i2")
    silence = np.zeros(n_silence, dtype="<i2")
    return np.concatenate([silence, tone]).tobytes()


class TestAudioDsp(unittest.TestCase):
    def test_normalizes_short_speech_embedded_in_long_silence(self):
        # 7s silence + 1s speech: old 80th-percentile algorithm saw active_rms == 0.
        pcm = make_pcm_burst(silence_s=7.0, tone_s=1.0, amplitude=1000)
        normalized, pre_norm_rms = normalize_utterance(pcm)
        self.assertGreater(pre_norm_rms, 0.015)
        self.assertTrue(should_retry_without_vad(pre_norm_rms))
        # The 1s speech region at the end should be boosted toward ~0.10 RMS.
        speech_slice = normalized[-16000:]
        post_rms = float(np.sqrt(np.mean(speech_slice * speech_slice)))
        self.assertGreater(post_rms, 0.07)

    def test_rejects_low_level_noise_from_vad_off_retry(self):
        # Constant low-level noise (~+/-70 PCM counts) must NOT trigger VAD-off hallucination retry.
        rng = np.random.default_rng(42)
        noise = rng.integers(-70, 71, size=32000, dtype="<i2").tobytes()
        _, pre_norm_rms = normalize_utterance(noise)
        self.assertFalse(should_retry_without_vad(pre_norm_rms))


class TestCapabilitiesAndDynamicDiscovery(unittest.TestCase):
    def test_discovers_newly_installed_app_capabilities_without_hardcoding(self):
        apps = RICH_APPS + [
            {
                "key": "crunchyroll",
                "label": "Crunchyroll",
                "package": "com.crunchyroll.crunchyroid",
                "capabilities": [CAP_LAUNCH, CAP_SEARCH_ACTION],
            }
        ]
        registry = CapabilityRegistry.from_payload(apps)
        router = DeterministicRouter(CinemetaCatalog(fetcher=lambda u, t: {"metas": []}))

        action = router.route("Search Crunchyroll for One Piece", registry)
        self.assertIsNotNone(action)
        self.assertEqual(action.action, "app_search:crunchyroll:one piece")

        action2 = router.route("Open Hulu and play comedies", registry)
        self.assertIsNotNone(action2)
        self.assertEqual(action2.action, "app_search:hulu:comedies")

    def test_rejects_empty_normalized_key_against_tv_app(self):
        registry = CapabilityRegistry.from_payload(RICH_APPS)
        router = DeterministicRouter(CinemetaCatalog(fetcher=lambda u, t: {"metas": []}))
        # Punctuation / music symbols must never collapse to "" and match "tv" via "" + "tv".
        self.assertIsNone(router.route("...", registry))
        self.assertIsNone(router.route("♪", registry))
        self.assertIsNone(
            router.match_name("") if hasattr(router, "match_name") else registry.match_name("...")
        )

    def test_respects_installed_app_gate_for_search(self):
        # Without YouTube installed, deterministic routing must NOT emit YouTube search.
        no_yt = [a for a in RICH_APPS if a["key"] != "youtube"]
        registry = CapabilityRegistry.from_payload(no_yt)
        router = DeterministicRouter(CinemetaCatalog(fetcher=lambda u, t: {"metas": []}))
        self.assertIsNone(router.route("Search YouTube for volcanoes", registry))

    def test_builds_dynamic_asr_hotwords_from_capability_registry(self):
        import types
        from unittest.mock import patch

        fake_fw = types.ModuleType("faster_whisper")
        fake_fw.WhisperModel = object
        with patch.dict(sys.modules, {"faster_whisper": fake_fw}):
            import indic_tv

        reg = CapabilityRegistry.from_payload(RICH_APPS)
        hotwords = indic_tv.build_asr_hotwords(reg)
        self.assertIsNotNone(hotwords)
        self.assertIn("Nuvio", hotwords)
        self.assertIn("YouTube", hotwords)
        self.assertIn("Plex", hotwords)
        self.assertIsNone(indic_tv.build_asr_hotwords(CapabilityRegistry([])))


class TestDeterministicRouterEdgeCases(unittest.TestCase):
    def setUp(self):
        self.registry = CapabilityRegistry.from_payload(RICH_APPS)
        self.catalog_calls = []

        def fake_fetch(url, timeout):
            self.catalog_calls.append(url)
            if "Dune" in url or "dune" in url:
                return {"metas": [{"name": "Dune: Part Two", "imdb_id": "tt15239678", "releaseInfo": "2024"}]}
            return {"metas": []}

        self.catalog = CinemetaCatalog(fetcher=fake_fetch)
        self.router = DeterministicRouter(self.catalog)

    def test_parses_platform_first_search_without_leaking_app_name(self):
        action = self.router.route("Search YouTube for volcanoes", self.registry)
        self.assertIsNotNone(action)
        self.assertEqual(action.action, "app_search:youtube:volcanoes")

    def test_defers_negated_platform_command_to_planner(self):
        self.assertIsNone(self.router.route("Play jazz, not on YouTube", self.registry))

    def test_ignores_substring_youtubers_false_positive(self):
        self.assertIsNone(self.router.route("Show me videos about YouTubers", self.registry))

    def test_ignores_non_movie_numbered_phrases(self):
        self.assertIsNone(self.router.route("Playback 2", self.registry))
        self.assertIsNone(self.router.route("Play episode 2", self.registry))
        self.assertEqual(self.catalog_calls, [])

    def test_supports_distinct_mute_and_unmute_controls(self):
        mute = self.router.route("Mute", self.registry)
        unmute = self.router.route("Unmute", self.registry)
        self.assertEqual(mute.action, "mute")
        self.assertEqual(unmute.action, "unmute")


class TestCatalogUnicodeAndPriority(unittest.TestCase):
    def test_preserves_malayalam_and_hindi_scripts_in_normalization(self):
        self.assertNotEqual(normalize_title("മഴ"), "")
        self.assertNotEqual(normalize_title("മഴ"), normalize_title("കഥ"))
        self.assertNotEqual(normalize_title("हवा"), normalize_title("दवा"))

        def fake_fetch(url, timeout):
            return {
                "metas": [
                    {"name": "മഴ", "imdb_id": "tt0255359", "releaseInfo": "2000"},
                    {"name": "കഥ", "imdb_id": "tt0355615", "releaseInfo": "2002"},
                ]
            }

        catalog = CinemetaCatalog(fetcher=fake_fetch)
        res = catalog.lookup("മഴ", "movie", is_raw=False)
        self.assertEqual(res.exact_uri, "nuvio:movie:tt0255359")

    def test_preserves_leading_verb_in_canonical_planner_title(self):
        queries = []

        def fake_fetch(url, timeout):
            queries.append(url)
            return {"metas": [{"name": "Open Season", "imdb_id": "tt0400717", "releaseInfo": "2006"}]}

        catalog = CinemetaCatalog(fetcher=fake_fetch)
        res = catalog.lookup("Open Season", "movie", is_raw=False)
        self.assertEqual(res.exact_uri, "nuvio:movie:tt0400717")
        self.assertIn("Open%20Season", queries[0])

    def test_accepts_ten_digit_imdb_ids_consistently(self):
        def fake_fetch(url, timeout):
            return {"metas": [{"name": "Future Film", "imdb_id": "tt1234567890", "releaseInfo": "2027"}]}

        catalog = CinemetaCatalog(fetcher=fake_fetch)
        res = catalog.lookup("Future Film", "movie", is_raw=False)
        self.assertEqual(res.exact_uri, "nuvio:movie:tt1234567890")

    def test_prioritizes_exact_matches_at_later_indices_before_slicing(self):
        def fake_fetch(url, timeout):
            return {
                "metas": [
                    {"name": "Dune Documentary", "imdb_id": "tt1000001", "releaseInfo": "2020"},
                    {"name": "Dune Making Of", "imdb_id": "tt1000002", "releaseInfo": "2021"},
                    {"name": "Dune Explained", "imdb_id": "tt1000003", "releaseInfo": "2022"},
                    {"name": "Dune", "imdb_id": "tt0087182", "releaseInfo": "1984"},
                    {"name": "Dune", "imdb_id": "tt1160419", "releaseInfo": "2021"},
                ]
            }

        catalog = CinemetaCatalog(fetcher=fake_fetch)
        res = catalog.lookup("Dune", "movie", is_raw=False)
        self.assertIsNone(res.exact_uri)
        self.assertEqual([c.id for c in res.candidates], ["tt0087182", "tt1160419"])

    def test_raises_dedicated_catalog_error_on_network_failure(self):
        def failing_fetch(url, timeout):
            raise OSError("network down")

        catalog = CinemetaCatalog(fetcher=failing_fetch)
        with self.assertRaises(CatalogError):
            catalog.lookup("Inception", "movie", is_raw=False)


class TestStrictJsonAndScreenSelection(unittest.TestCase):
    def test_rejects_duplicate_json_keys(self):
        with self.assertRaises(ValueError):
            parse_strict_json('{"tool":"app","tool":"control","value":"pause"}')

    def test_strips_markdown_code_fences_defensively(self):
        parsed = parse_strict_json('```json\n{"tool":"control","value":"pause"}\n```')
        self.assertEqual(parsed["tool"], "control")

    def test_validates_and_dispatches_youtube_video_and_screen_select(self):
        registry = CapabilityRegistry.from_payload(RICH_APPS)
        catalog = CinemetaCatalog(fetcher=lambda u, t: {"metas": []})
        screen = ScreenContext.from_payload(
            {
                "width": 1920,
                "height": 1080,
                "package": "com.google.android.youtube.tv",
                "nodes": [
                    {
                        "i": 0,
                        "text": "24 News Live",
                        "x": 400,
                        "y": 500,
                        "w": 320,
                        "h": 180,
                        "clickable": True,
                    },
                    {
                        "i": 1,
                        "text": "Breaking Bad",
                        "x": 900,
                        "y": 500,
                        "w": 320,
                        "h": 180,
                        "clickable": True,
                    },
                ],
                "screenshot_b64": base64.b64encode(b"\xff\xd8\xff\xe0fakejpeg").decode(),
            }
        )

        yt_out = dispatch_decision(
            {"tool": "youtube_video", "value": "dQw4w9WgXcQ"}, registry, catalog, screen
        )
        self.assertEqual(yt_out.action.action, "youtube_video:dQw4w9WgXcQ")

        # Screen select using node_index automatically fills coordinates from node if omitted.
        sel_out = dispatch_decision(
            {"tool": "screen_select", "value": "Breaking Bad", "node_index": 1, "x": None, "y": None},
            registry,
            catalog,
            screen,
        )
        self.assertEqual(sel_out.action.action, "screen_select:1:900:500")

        # Pure visual screenshot selection without an accessibility node (node_index = -1).
        vis_out = dispatch_decision(
            {
                "tool": "screen_select",
                "value": "Top right poster",
                "node_index": -1,
                "x": 1520,
                "y": 240,
                "keys": None,
            },
            registry,
            catalog,
            screen,
        )
        self.assertEqual(vis_out.action.action, "screen_select:-1:1520:240")

        # D-pad-only TV app selection (empty nodes, validated D-pad key sequence).
        dpad_screen = ScreenContext.from_payload(
            {
                "width": 1920,
                "height": 1080,
                "package": "com.google.android.youtube.tv",
                "nodes": [],
                "screenshot_b64": base64.b64encode(b"\xff\xd8\xff\xe0fakejpeg").decode(),
            }
        )
        dpad_out = dispatch_decision(
            {
                "tool": "screen_select",
                "value": "Kumbalangi Nights",
                "node_index": -1,
                "x": 1200,
                "y": 520,
                "keys": ["right", "enter"],
            },
            registry,
            catalog,
            dpad_screen,
        )
        self.assertEqual(dpad_out.action.action, "dpad:right,enter")
        self.assertEqual(dpad_out.action.data["keys"], ["right", "enter"])

        # Reject shell-injection or unsupported D-pad keys.
        bad_keys = dispatch_decision(
            {
                "tool": "screen_select",
                "value": "Bad",
                "node_index": -1,
                "x": 100,
                "y": 100,
                "keys": ["right; rm -rf /"],
            },
            registry,
            catalog,
            dpad_screen,
        )
        self.assertIsNone(bad_keys.action)

        # Out-of-bounds coordinates are rejected.
        bad_out = dispatch_decision(
            {"tool": "screen_select", "value": "Offscreen", "node_index": -1, "x": 9999, "y": 100},
            registry,
            catalog,
            screen,
        )
        self.assertIsNone(bad_out.action)

    def test_attaches_screenshot_temp_file_and_cleans_up_in_codex_planner(self):
        captured_cmd = []
        file_existed_during_call = []

        def fake_run(cmd, input=None, capture_output=True, timeout=None, env=None):
            captured_cmd.extend(cmd)
            if "-i" in cmd:
                img_path = Path(cmd[cmd.index("-i") + 1])
                file_existed_during_call.append(img_path.is_file())
            return subprocess.CompletedProcess(
                cmd,
                0,
                stdout=json.dumps(
                    {
                        "tool": "screen_select",
                        "value": "Top right video",
                        "target_app": None,
                        "x": 1400,
                        "y": 300,
                        "node_index": -1,
                    }
                ).encode(),
                stderr=b"",
            )

        with tempfile.TemporaryDirectory() as tmp:
            planner = CodexPlanner(schema_path=SERVER_DIR / "schema.json", tmp_dir=Path(tmp), runner=fake_run)
            screen = ScreenContext.from_payload(
                {
                    "width": 1920,
                    "height": 1080,
                    "nodes": [],
                    "screenshot_b64": base64.b64encode(b"\xff\xd8\xff\xe0jpegdata").decode(),
                }
            )
            self.assertTrue(needs_screenshot("Select the top right video", screen))
            decision = planner.plan(
                "Select the top right video", CapabilityRegistry.from_payload(RICH_APPS), screen=screen
            )
            self.assertEqual(decision["tool"], "screen_select")
            self.assertIn("--output-schema", captured_cmd)
            self.assertIn("-i", captured_cmd)
            self.assertEqual(file_existed_during_call, [True])
            # Temporary screenshot file must be deleted after the call.
            self.assertEqual(list(Path(tmp).glob(".tmp_screen_*.jpg")), [])


class TestDialogueSelectionAndSessionLifecycle(unittest.TestCase):
    def setUp(self):
        self.options = [
            {"name": "Dune", "year": "1984", "id": "tt0087182", "kind": "movie", "cast": ["Kyle MacLachlan"]},
            {
                "name": "Dune",
                "year": "2021",
                "id": "tt1160419",
                "kind": "movie",
                "cast": ["Timothee Chalamet"],
            },
        ]

    def test_defers_negated_and_hesitation_selections_to_codex(self):
        self.assertIsNone(select_option("the second one, not the first", self.options))
        self.assertIsNone(select_option("wait a second", self.options))
        self.assertIsNone(select_option("not 2021", self.options))
        self.assertIsNone(select_option("1984 or 2021", self.options))

    def test_accepts_clean_unambiguous_selection(self):
        self.assertEqual(select_option("the second one", self.options)["id"], "tt1160419")
        self.assertEqual(select_option("1984", self.options)["id"], "tt0087182")

    def test_clears_session_on_none_or_timeout_and_fetches_catalog_once(self):
        fetch_count = [0]

        def fake_fetch(url, timeout):
            fetch_count[0] += 1
            return {
                "metas": [
                    {"name": "Dune", "imdb_id": "tt0087182", "releaseInfo": "1984"},
                    {"name": "Dune", "imdb_id": "tt1160419", "releaseInfo": "2021"},
                ]
            }

        catalog = CinemetaCatalog(fetcher=fake_fetch)
        planner = StubPlanner(
            [
                {"tool": "nuvio_movie", "value": "Dune"},
                {"tool": "none", "value": "Not a TV command"},
                {"tool": "nuvio_movie", "value": "Dune"},
                PlanningError("Codex timed out"),
            ]
        )
        mgr = DialogueManager(catalog=catalog, planner=planner)

        # Turn 1: ambiguous Dune -> single catalog fetch, asks bounded clarification.
        reply1 = mgr.respond("Watch Dune", RICH_APPS, "sess-1")
        self.assertEqual(fetch_count[0], 1)
        self.assertIn("1984", reply1.question)
        self.assertIn("2021", reply1.question)
        self.assertLessEqual(len(reply1.question), 140)

        # Turn 2: planner returns tool=none -> must terminate cleanly, NOT loop back to "Which title did you mean?".
        reply2 = mgr.respond("nevermind just talking to my friend", RICH_APPS, "sess-1")
        self.assertEqual(reply2.question, "")
        self.assertEqual(reply2.error, "Not a TV command")

        # Turn 3 + 4: timeout clears session cleanly.
        reply3 = mgr.respond("Watch Dune", RICH_APPS, "sess-2")
        self.assertTrue(reply3.question)
        with self.assertRaises(PlanningError):
            mgr.respond("maybe the older one", RICH_APPS, "sess-2")
        self.assertNotIn("sess-2", mgr._sessions)

    def test_bounds_long_clarification_questions_without_mid_word_truncation(self):
        long_opts = [
            {"name": "A Very Long Movie Title Part One Extended Edition", "year": "2020"},
            {"name": "Another Extremely Long Sequel Title Directors Cut", "year": "2022"},
            {"name": "Third Super Long Movie Title Special Release", "year": "2024"},
        ]
        q = format_question(long_opts)
        self.assertLessEqual(len(q), 140)
        self.assertTrue(q.endswith(")") or q.endswith("?"))

    def test_concurrent_sessions_are_thread_safe(self):
        catalog = CinemetaCatalog(fetcher=lambda u, t: {"metas": []})
        mgr = DialogueManager(catalog=catalog, planner=StubPlanner([]))
        errors = []

        def worker(i: int):
            try:
                reply = mgr.respond("Open Hulu and play drama", RICH_APPS, f"sess-{i}")
                assert reply.action == "app_search:hulu:drama"
            except Exception as exc:
                errors.append(exc)

        threads = [threading.Thread(target=worker, args=(i,)) for i in range(16)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(errors, [])


class TestRelayAccessPolicy(unittest.TestCase):
    def test_allows_private_lan_and_blocks_public_ips(self):
        self.assertTrue(relay.is_allowed_client("192.168.1.50"))
        self.assertTrue(relay.is_allowed_client("172.16.0.15"))
        self.assertTrue(relay.is_allowed_client("192.168.1.42"))
        self.assertFalse(relay.is_allowed_client("8.8.8.8"))
        self.assertTrue(relay.is_allowed_client("192.168.1.50", "192.168.1.50,192.168.1.51"))
        self.assertFalse(relay.is_allowed_client("192.168.1.99", "192.168.1.50,192.168.1.51"))

    def test_relay_handler_rejects_unauthorized_with_structured_json(self):
        import http.client
        from http.server import ThreadingHTTPServer

        server = ThreadingHTTPServer(("127.0.0.1", 0), relay.make_handler("secret-token"))
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
            conn.request(
                "POST", "/voice", b"{}", {"Authorization": "Bearer wrong", "Content-Type": "application/json"}
            )
            resp = conn.getresponse()
            body = json.loads(resp.read().decode("utf-8"))
            self.assertEqual(resp.status, 403)
            self.assertEqual(body["error"], "Unauthorized")
            conn.close()
        finally:
            server.shutdown()
            server.server_close()

    def test_switches_goal_cleanly_during_active_clarification_session(self):
        def fake_fetch(url, timeout):
            return {
                "metas": [
                    {"name": "Dune", "imdb_id": "tt0087182", "releaseInfo": "1984"},
                    {"name": "Dune", "imdb_id": "tt1160419", "releaseInfo": "2021"},
                ]
            }

        catalog = CinemetaCatalog(fetcher=fake_fetch)
        planner = StubPlanner([{"tool": "nuvio_movie", "value": "Dune"}])
        mgr = DialogueManager(catalog=catalog, planner=planner)

        reply1 = mgr.respond("Watch Dune", RICH_APPS, "sess-switch")
        self.assertTrue(reply1.question)
        reply2 = mgr.respond("Open YouTube", RICH_APPS, "sess-switch")
        self.assertEqual(reply2.action, "app:youtube")
        self.assertEqual(reply2.question, "")
        self.assertNotIn("sess-switch", mgr._sessions)

    def test_defers_comparative_pronoun_phrase_instead_of_picking_first(self):
        options = [
            {"name": "Dune", "year": "1984", "id": "tt0087182", "kind": "movie", "cast": []},
            {"name": "Dune", "year": "2021", "id": "tt1160419", "kind": "movie", "cast": []},
        ]
        self.assertIsNone(select_option("the older one", options))
        self.assertEqual(select_option("number two", options)["id"], "tt1160419")
        self.assertEqual(select_option("1", options)["id"], "tt0087182")


class TestDpadNavigation(unittest.TestCase):
    def test_validates_dpad_keys_and_forbids_invalid_sequences(self):
        self.assertEqual(validate_keys(["Right", "DOWN", "enter"]), ["right", "down", "enter"])
        self.assertEqual(validate_selection_keys(["right", "enter"]), ["right", "enter"])
        with self.assertRaises(DpadError):
            validate_keys([])
        with self.assertRaises(DpadError):
            validate_keys(["right"] * 16)
        with self.assertRaises(DpadError):
            validate_keys(["enter; reboot"])
        with self.assertRaises(DpadError):
            validate_target_ip("8.8.8.8")

    def test_codex_planner_invokes_gpt_6_luna_at_medium_effort(self):
        captured = {}

        def fake_run(cmd, input=None, capture_output=True, timeout=None, env=None):
            captured["cmd"] = cmd
            return subprocess.CompletedProcess(
                cmd, 0, stdout=b'{"tool":"control","value":"pause"}', stderr=b""
            )

        planner = CodexPlanner(runner=fake_run)
        reg = CapabilityRegistry.from_payload(RICH_APPS)
        res = planner.plan("Pause playback", reg)
        self.assertEqual(res["tool"], "control")
        cmd = captured["cmd"]
        self.assertIn("gpt-6-luna", cmd)
        self.assertIn("model_reasoning_effort=medium", cmd)

    def test_classifies_partial_transcript_turn_state_for_thoughtful_pauses(self):
        self.assertEqual(evaluate_turn_state("Open YouTube and"), "mid_thought")
        self.assertEqual(evaluate_turn_state("Play..."), "mid_thought")
        self.assertEqual(evaluate_turn_state("Open"), "mid_thought")
        self.assertEqual(evaluate_turn_state("Pause"), "complete")
        self.assertEqual(evaluate_turn_state("Open Nuvio and play Dune 3."), "complete")
        self.assertEqual(evaluate_turn_state("Dune"), "neutral")


if __name__ == "__main__":
    unittest.main()
