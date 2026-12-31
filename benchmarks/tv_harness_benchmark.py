#!/usr/bin/env python3
"""30-task reproducible TV Voice Harness benchmark.

Evaluates deterministic routing, dynamic third-party/sideloaded app capabilities,
concrete app closing, screen selection validation, playback controls, and privacy/rejection
boundaries with zero cloud calls.
"""

from __future__ import annotations

import sys
import time
from dataclasses import dataclass
from pathlib import Path

SERVER_DIR = Path(__file__).resolve().parents[1] / "server"
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

from capabilities import (  # noqa: E402
    CAP_DEEPLINK_NUVIO,
    CAP_DEEPLINK_YOUTUBE,
    CAP_LAUNCH,
    CAP_SEARCH_ACTION,
    CAP_SEARCH_MEDIA,
    CapabilityRegistry,
)
from catalog import CinemetaCatalog  # noqa: E402
from planner import DeterministicRouter, ScreenContext, dispatch_decision  # noqa: E402

BENCHMARK_APPS = [
    {
        "key": "youtube",
        "label": "YouTube",
        "package": "com.google.android.youtube.tv",
        "capabilities": [CAP_LAUNCH, CAP_SEARCH_MEDIA, CAP_DEEPLINK_YOUTUBE],
    },
    {
        "key": "smarttube",
        "label": "SmartTube",
        "package": "com.teamsmart.videomanager.tv",
        "capabilities": [CAP_LAUNCH, CAP_SEARCH_MEDIA, CAP_DEEPLINK_YOUTUBE],
    },
    {
        "key": "nuvio",
        "label": "Nuvio",
        "package": "com.nuvio.app",
        "capabilities": [CAP_LAUNCH, CAP_DEEPLINK_NUVIO],
    },
    {
        "key": "plex",
        "label": "Plex",
        "package": "com.plexapp.android",
        "capabilities": [CAP_LAUNCH, CAP_SEARCH_ACTION],
    },
    {
        "key": "jellyfin",
        "label": "Jellyfin",
        "package": "org.jellyfin.androidtv",
        "capabilities": [CAP_LAUNCH, CAP_SEARCH_ACTION],
    },
    {"key": "netflix", "label": "Netflix", "package": "com.netflix.ninja", "capabilities": [CAP_LAUNCH]},
    {
        "key": "spotify",
        "label": "Spotify",
        "package": "com.spotify.tv.android",
        "capabilities": [CAP_LAUNCH, CAP_SEARCH_MEDIA],
    },
    {
        "key": "crunchyroll",
        "label": "Crunchyroll",
        "package": "com.crunchyroll.crunchyroid",
        "capabilities": [CAP_LAUNCH, CAP_SEARCH_ACTION],
    },
]


@dataclass(frozen=True)
class BenchmarkCase:
    category: str
    utterance: str
    expected_action: str | None


CASES: list[BenchmarkCase] = [
    # 1. Third-party & sideloaded app launches (6)
    BenchmarkCase("launch", "Open Nuvio", "app:nuvio"),
    BenchmarkCase("launch", "Launch SmartTube", "app:smarttube"),
    BenchmarkCase("launch", "Open Jellyfin", "app:jellyfin"),
    BenchmarkCase("launch", "Start Plex", "app:plex"),
    BenchmarkCase("launch", "Open Crunchyroll", "app:crunchyroll"),
    BenchmarkCase("launch", "Go to Spotify", "app:spotify"),
    # 2. Dynamic capability-gated app search (6)
    BenchmarkCase("search", "Search YouTube for 24 news live", "app_search:youtube:24 news live"),
    BenchmarkCase(
        "search", "Search SmartTube for space documentary", "app_search:smarttube:space documentary"
    ),
    BenchmarkCase("search", "Search Plex for Interstellar", "app_search:plex:interstellar"),
    BenchmarkCase("search", "Search Jellyfin for Dune", "app_search:jellyfin:dune"),
    BenchmarkCase("search", "Search Spotify for lo-fi beats", "app_search:spotify:lo-fi beats"),
    BenchmarkCase(
        "search", "Search Crunchyroll for Attack on Titan", "app_search:crunchyroll:attack on titan"
    ),
    # 3. Concrete app closing & force-stop settings (5)
    BenchmarkCase("close", "Close this app", "close_app"),
    BenchmarkCase("close", "Close YouTube", "close_app:youtube"),
    BenchmarkCase("close", "Exit Nuvio", "close_app:nuvio"),
    BenchmarkCase("close", "Quit Jellyfin", "close_app:jellyfin"),
    BenchmarkCase("close", "Force stop YouTube", "app_settings:youtube"),
    # 4. Playback & system controls (7)
    BenchmarkCase("control", "Pause", "pause"),
    BenchmarkCase("control", "Resume the video", "play"),
    BenchmarkCase("control", "Go home", "home"),
    BenchmarkCase("control", "Go back", "back"),
    BenchmarkCase("control", "Mute the TV", "mute"),
    BenchmarkCase("control", "Unmute", "unmute"),
    BenchmarkCase("control", "Volume up", "volume_up"),
    # 5. Negation, ambiguity & capability-gating safety (6)
    BenchmarkCase("safety", "Play jazz, not on YouTube", None),
    BenchmarkCase("safety", "Search Netflix for Stranger Things", None),
    BenchmarkCase("safety", "...", None),
    BenchmarkCase("safety", "Open UnknownApp123", None),
    BenchmarkCase("safety", "Close UnknownApp123", None),
    BenchmarkCase("safety", "Select the second video", None),
]


def main() -> int:
    registry = CapabilityRegistry.from_payload(BENCHMARK_APPS)
    catalog = CinemetaCatalog(fetcher=lambda _u, _t: {"metas": []})
    router = DeterministicRouter(catalog)
    screen = ScreenContext(package="com.google.android.youtube.tv", width=1920, height=1080, nodes=[])

    passed = 0
    t0 = time.perf_counter()
    for idx, case in enumerate(CASES, start=1):
        res = router.route(case.utterance, registry, screen=screen)
        actual = res.action if res is not None else None
        ok = actual == case.expected_action
        if ok:
            passed += 1
        else:
            print(
                f"FAIL [{idx:02d}/{case.category}] {case.utterance!r}: expected={case.expected_action!r} got={actual!r}"
            )

    # Verify screen_select + close_app LLM dispatch validation
    sel_ok = dispatch_decision(
        {
            "tool": "screen_select",
            "value": "Play",
            "node_index": -1,
            "x": 400,
            "y": 300,
            "keys": ["right", "enter"],
        },
        registry,
        catalog,
        screen=screen,
    )
    close_ok = dispatch_decision(
        {
            "tool": "close_app",
            "value": "nuvio",
            "target_app": None,
            "x": None,
            "y": None,
            "node_index": None,
            "keys": None,
        },
        registry,
        catalog,
        screen=screen,
    )
    assert sel_ok.action is not None and sel_ok.action.action == "dpad:right,enter"
    assert close_ok.action is not None and close_ok.action.action == "close_app:nuvio"

    elapsed_ms = (time.perf_counter() - t0) * 1000.0
    print(
        f"TV Voice Harness Benchmark: {passed}/{len(CASES)} deterministic tasks passed + dispatch checks OK ({elapsed_ms:.1f} ms)"
    )
    return 0 if passed == len(CASES) else 1


if __name__ == "__main__":
    raise SystemExit(main())
