"""Thread-safe multi-turn dialogue and clarification state machine."""

from __future__ import annotations

import re
import threading
import time
from dataclasses import dataclass, field
from typing import Any

from capabilities import CapabilityRegistry
from catalog import CatalogCandidate, CatalogError, CinemetaCatalog
from planner import (
    DEFAULT_CODEX_TIMEOUT_S,
    DEFAULT_ROUTING_BUDGET_S,
    CodexPlanner,
    DeterministicRouter,
    PlanningError,
    ScreenContext,
    dispatch_decision,
)

SESSION_TTL_S = 90.0
MAX_QUESTION_CHARS = 140
CANCEL_PHRASES = frozenset({"cancel", "stop listening", "never mind", "nevermind"})
AFFIRM_SINGLE = frozenset({"yes", "yeah", "yep", "correct", "that's it", "thats it", "that one", "sure"})
CONTINUATION_WORDS = frozenset(
    {
        "and",
        "or",
        "but",
        "the",
        "a",
        "an",
        "to",
        "for",
        "of",
        "in",
        "on",
        "at",
        "with",
        "from",
        "open",
        "launch",
        "play",
        "watch",
        "search",
        "find",
        "show",
        "select",
        "click",
        "tap",
        "choose",
        "go",
        "turn",
        "put",
        "start",
        "please",
        "um",
        "uh",
        "uhh",
        "umm",
        "like",
        "about",
        "some",
        "my",
    }
)
COMPLETE_SHORT_PHRASES = frozenset(
    {
        "pause",
        "play",
        "resume",
        "mute",
        "unmute",
        "home",
        "go home",
        "back",
        "go back",
        "volume up",
        "volume down",
        "cancel",
        "never mind",
        "nevermind",
    }
)


def evaluate_turn_state(text: str) -> str:
    """Classify partial transcript for adaptive TV endpointing: mid_thought | complete | neutral."""
    cleaned = (text or "").strip()
    if not cleaned:
        return "neutral"
    if cleaned.endswith(("...", ",", "-", "—")):
        return "mid_thought"
    folded = re.sub(r"[.?!,]+", " ", cleaned.casefold())
    folded = re.sub(r"\s+", " ", folded).strip()
    if not folded:
        return "neutral"
    words = folded.split()
    if words[-1] in CONTINUATION_WORDS:
        return "mid_thought"
    if folded in COMPLETE_SHORT_PHRASES:
        return "complete"
    if len(words) >= 3 and cleaned[-1] in ".?!":
        return "complete"
    return "neutral"


_AMBIGUOUS_OR_NEGATED_RE = re.compile(
    r"\b(?:not|no|nope|don'?t|do\s+not|never|wait|hold\s+on|actually|neither|none|except|instead|other)\b",
    re.I,
)
_ORDINAL_PATTERNS = (
    (0, re.compile(r"(?:\b(?:first|1st)\b|\b(?:number|option)\s+(?:1|one)\b|^(?:1|one)$)", re.I)),
    (1, re.compile(r"(?:\b(?:second|2nd)\b|\b(?:number|option)\s+(?:2|two)\b|^(?:2|two)$)", re.I)),
    (2, re.compile(r"(?:\b(?:third|3rd)\b|\b(?:number|option)\s+(?:3|three)\b|^(?:3|three)$)", re.I)),
)


@dataclass(frozen=True)
class DialogueReply:
    action: str = ""
    action_data: dict[str, Any] = field(default_factory=dict)
    question: str = ""
    error: str = ""
    done: bool = True
    wait_ms: int = 0
    summary: str = ""


def format_question(options: tuple[CatalogCandidate, ...] | list[dict[str, Any]]) -> str:
    """Format a bounded spoken clarification question (<=140 chars)."""
    if not options:
        return "What's the title or who stars in it?"
    labels: list[str] = []
    for item in options:
        name = item.name if isinstance(item, CatalogCandidate) else str(item.get("name", ""))
        year = item.year if isinstance(item, CatalogCandidate) else str(item.get("year", ""))
        if not name:
            continue
        labels.append(f"{name} ({year})" if year else name)
    if not labels:
        return "What's the title or who stars in it?"
    if len(labels) == 1:
        text = f"Did you mean {labels[0]}?"
    else:
        text = "Which one? " + " or ".join(labels)
    if len(text) <= MAX_QUESTION_CHARS:
        return text
    # Drop trailing candidates cleanly rather than cutting mid-word.
    while len(labels) > 1:
        labels.pop()
        candidate = (
            ("Did you mean " + labels[0] + "?") if len(labels) == 1 else ("Which one? " + " or ".join(labels))
        )
        if len(candidate) <= MAX_QUESTION_CHARS:
            return candidate
    return labels[0][: MAX_QUESTION_CHARS - 1] + "?"


def select_option(text: str, options: list[dict[str, Any]]) -> dict[str, Any] | None:
    """Deterministically pick an option ONLY on clean, unambiguous affirmative answers."""
    if not options or not text or not text.strip():
        return None
    # Any negation, hesitation ("wait a second"), or contrast ("second, not first") defers to Codex.
    if _AMBIGUOUS_OR_NEGATED_RE.search(text):
        return None

    phrase = re.sub(r"[.?!,]+", " ", text.casefold())
    phrase = re.sub(r"\s+", " ", phrase).strip()
    if not phrase:
        return None

    if len(options) == 1 and phrase in AFFIRM_SINGLE:
        return options[0]

    # Check ordinals: must match strictly one option (reject competing refs).
    ordinal_hits: list[int] = []
    for idx, pattern in _ORDINAL_PATTERNS:
        if idx < len(options) and pattern.search(phrase):
            ordinal_hits.append(idx)
    if len(ordinal_hits) == 1:
        # Ensure we didn't also match a conflicting year for another option.
        year_hits = [
            idx
            for idx, item in enumerate(options)
            if item.get("year") and re.search(rf"\b{re.escape(str(item['year']))}\b", phrase)
        ]
        if not year_hits or year_hits == ordinal_hits:
            return options[ordinal_hits[0]]
        return None
    if len(ordinal_hits) > 1:
        return None

    # Check explicit year match (word-bounded, strictly unique).
    year_matches = [
        item
        for item in options
        if item.get("year") and re.search(rf"\b{re.escape(str(item['year']))}\b", phrase)
    ]
    if len(year_matches) == 1:
        return year_matches[0]
    if len(year_matches) > 1:
        return None

    # Check cast member match (strictly unique).
    cast_matches = [
        item
        for item in options
        if any(
            isinstance(actor, str)
            and actor.strip()
            and re.search(rf"\b{re.escape(actor.casefold().strip())}\b", phrase)
            for actor in item.get("cast", [])
        )
    ]
    if len(cast_matches) == 1:
        return cast_matches[0]
    return None


class DialogueManager:
    """Manages per-session clarification turns with thread safety and clean terminal cleanup."""

    def __init__(
        self,
        catalog: CinemetaCatalog | None = None,
        planner: CodexPlanner | None = None,
        router: DeterministicRouter | None = None,
        *,
        budget_s: float = DEFAULT_ROUTING_BUDGET_S,
    ) -> None:
        self._catalog = catalog or CinemetaCatalog()
        self._planner = planner or CodexPlanner()
        self._router = router or DeterministicRouter(self._catalog)
        self._budget_s = budget_s
        self._lock = threading.Lock()
        self._sessions: dict[str, dict[str, Any]] = {}

    def _evict_expired_locked(self, now: float) -> None:
        for key in [k for k, state in self._sessions.items() if now - state["time"] > SESSION_TTL_S]:
            self._sessions.pop(key, None)

    def clear_session(self, session: str) -> None:
        if not session:
            return
        with self._lock:
            self._sessions.pop(session, None)

    def respond(
        self,
        text: str,
        apps: Any,
        session: str,
        screen: ScreenContext | None = None,
        *,
        max_steps: int = 1,
    ) -> DialogueReply:
        registry = apps if isinstance(apps, CapabilityRegistry) else CapabilityRegistry.from_payload(apps)
        clamped_steps = max(1, min(8, int(max_steps)))
        now = time.monotonic()
        with self._lock:
            self._evict_expired_locked(now)
            state = dict(self._sessions[session]) if session and session in self._sessions else None

        try:
            reply, next_state = self._handle_turn(text, registry, state, screen, max_steps=clamped_steps)
        except (PlanningError, CatalogError):
            # Never leak stale clarification options across terminal timeouts or catalog outages.
            self.clear_session(session)
            raise

        with self._lock:
            if session:
                if reply.question and next_state is not None:
                    next_state["time"] = time.monotonic()
                    self._sessions[session] = next_state
                else:
                    self._sessions.pop(session, None)
        return reply

    def step(
        self,
        text: str,
        apps: Any,
        session: str,
        screen: ScreenContext | None,
        *,
        step: int,
        max_steps: int,
        history: list[dict[str, Any]] | None = None,
        media_playing: bool = False,
        stuck_hint: bool = False,
    ) -> DialogueReply:
        """Execute a follow-up Observe -> Act -> Verify step for a multi-step host CLI agent turn."""
        cleaned = (text or "").strip()
        if not cleaned or cleaned.casefold().strip(" .!?") in CANCEL_PHRASES:
            self.clear_session(session)
            return DialogueReply(done=True)

        registry = apps if isinstance(apps, CapabilityRegistry) else CapabilityRegistry.from_payload(apps)
        clamped_max = max(1, min(8, int(max_steps)))
        clamped_step = max(1, min(clamped_max, int(step)))
        compact_history = list(history or [])[-12:]
        step_context: dict[str, Any] = {
            "step": clamped_step,
            "max_steps": clamped_max,
            "media_playing": bool(media_playing),
            "stuck_hint": bool(stuck_hint),
            "step_history": compact_history,
        }

        deadline = time.monotonic() + self._budget_s
        remaining = max(1.0, deadline - time.monotonic())
        decision = self._planner.plan(
            cleaned,
            registry,
            history=[{"request": cleaned}],
            screen=screen,
            timeout=min(DEFAULT_CODEX_TIMEOUT_S, remaining),
            step_context=step_context,
        )
        remaining_cat = max(0.5, deadline - time.monotonic())
        outcome = dispatch_decision(
            decision,
            registry,
            self._catalog,
            screen=screen,
            catalog_timeout=min(2.5, remaining_cat),
        )
        return self._outcome_to_reply(
            decision,
            outcome,
            state=None,
            history=[{"request": cleaned}],
            session=session,
            is_last_step=(clamped_step >= clamped_max),
        )

    def _outcome_to_reply(
        self,
        decision: dict[str, Any],
        outcome: Any,
        *,
        state: dict[str, Any] | None,
        history: list[dict[str, Any]],
        session: str,
        is_last_step: bool,
    ) -> DialogueReply:
        if outcome.done:
            return DialogueReply(done=True, summary=outcome.summary)
        if outcome.wait_ms > 0:
            return DialogueReply(done=is_last_step, wait_ms=outcome.wait_ms)
        if outcome.action is not None:
            return DialogueReply(
                action=outcome.action.action,
                action_data=outcome.action.data,
                done=is_last_step,
            )

        tool = decision.get("tool")
        if tool == "none":
            return DialogueReply(error=outcome.error or "No supported TV action", done=True)

        if tool == "clarify":
            options = list(state["options"]) if state else []
            prompt = outcome.question[:MAX_QUESTION_CHARS] or "Which title did you mean?"
            if session:
                with self._lock:
                    self._sessions[session] = {
                        "options": options,
                        "history": (history + [{"question": prompt, "choices": options}])[-8:],
                        "time": time.monotonic(),
                    }
            return DialogueReply(question=prompt, done=True)

        if tool in ("nuvio_movie", "nuvio_series"):
            options = [cand.to_dict() for cand in outcome.candidates]
            if state and not options:
                options = list(state["options"])
            prompt = format_question(options)
            if session:
                with self._lock:
                    self._sessions[session] = {
                        "options": options,
                        "history": (history + [{"question": prompt, "choices": options}])[-8:],
                        "time": time.monotonic(),
                    }
            return DialogueReply(question=prompt, done=True)

        return DialogueReply(error=outcome.error or "App or action unavailable", done=True)

    def _handle_turn(
        self,
        text: str,
        registry: CapabilityRegistry,
        state: dict[str, Any] | None,
        screen: ScreenContext | None,
        *,
        max_steps: int = 1,
    ) -> tuple[DialogueReply, dict[str, Any] | None]:
        cleaned = (text or "").strip()
        if not cleaned or cleaned.casefold().strip(" .!?") in CANCEL_PHRASES:
            return DialogueReply(done=True), None

        deadline = time.monotonic() + self._budget_s
        step_context = (
            {
                "step": 1,
                "max_steps": max_steps,
                "media_playing": False,
                "stuck_hint": False,
                "step_history": [],
            }
            if max_steps > 1
            else None
        )

        if state is not None:
            # 1. Try unambiguous selection against active clarification options.
            picked = select_option(cleaned, state["options"])
            if picked is not None:
                uri = f"nuvio:{picked['kind']}:{picked['id']}"
                return (
                    DialogueReply(
                        action=uri,
                        action_data={"tool": f"nuvio_{picked['kind']}", "value": picked["name"]},
                        done=True,
                    ),
                    None,
                )

            # 2. If user switched goals cleanly (e.g., "open YouTube" / "pause"), honor it & clear old session.
            fast_override = self._router.route(
                cleaned,
                registry,
                screen=screen,
                catalog_timeout=min(2.5, max(0.5, deadline - time.monotonic())),
            )
            if fast_override is not None:
                return DialogueReply(
                    action=fast_override.action, action_data=fast_override.data, done=True
                ), None

            history = list(state["history"]) + [{"answer": cleaned}]
            remaining = max(1.0, deadline - time.monotonic())
            plan_kwargs: dict[str, Any] = {
                "history": history,
                "screen": screen,
                "timeout": min(DEFAULT_CODEX_TIMEOUT_S, remaining),
            }
            if step_context is not None:
                plan_kwargs["step_context"] = step_context
            decision = self._planner.plan(cleaned, registry, **plan_kwargs)
        else:
            fast = self._router.route(
                cleaned,
                registry,
                screen=screen,
                catalog_timeout=min(2.5, max(0.5, deadline - time.monotonic())),
            )
            if fast is not None:
                return DialogueReply(action=fast.action, action_data=fast.data, done=True), None
            history = [{"request": cleaned}]
            remaining = max(1.0, deadline - time.monotonic())
            plan_kwargs = {
                "history": history,
                "screen": screen,
                "timeout": min(DEFAULT_CODEX_TIMEOUT_S, remaining),
            }
            if step_context is not None:
                plan_kwargs["step_context"] = step_context
            decision = self._planner.plan(cleaned, registry, **plan_kwargs)

        remaining_cat = max(0.5, deadline - time.monotonic())
        outcome = dispatch_decision(
            decision,
            registry,
            self._catalog,
            screen=screen,
            catalog_timeout=min(2.5, remaining_cat),
        )
        if outcome.done:
            return DialogueReply(done=True, summary=outcome.summary), None
        if outcome.wait_ms > 0:
            return DialogueReply(done=(max_steps <= 1), wait_ms=outcome.wait_ms), None
        if outcome.action is not None:
            return (
                DialogueReply(
                    action=outcome.action.action,
                    action_data=outcome.action.data,
                    done=(max_steps <= 1),
                ),
                None,
            )

        tool = decision.get("tool")
        if tool == "none":
            # Terminal refusal: do NOT loop back to "Which title did you mean?".
            return DialogueReply(error=outcome.error or "No supported TV action", done=True), None

        if tool == "clarify":
            options = list(state["options"]) if state else []
            prompt = outcome.question[:MAX_QUESTION_CHARS] or "Which title did you mean?"
            next_state = {
                "options": options,
                "history": (history + [{"question": prompt, "choices": options}])[-8:],
            }
            return DialogueReply(question=prompt, done=True), next_state

        if tool in ("nuvio_movie", "nuvio_series"):
            options = [cand.to_dict() for cand in outcome.candidates]
            if state and not options:
                options = list(state["options"])
            prompt = format_question(options)
            next_state = {
                "options": options,
                "history": (history + [{"question": prompt, "choices": options}])[-8:],
            }
            return DialogueReply(question=prompt, done=True), next_state

        return DialogueReply(error=outcome.error or "App or action unavailable", done=True), None


_default_manager = DialogueManager()


def select(text: str, options: list[dict[str, Any]]) -> dict[str, Any] | None:
    return select_option(text, options)


def respond(
    text: str,
    apps: Any,
    session: str,
    screen: ScreenContext | None = None,
) -> tuple[str, str]:
    """Backward-compatible wrapper returning (action, question)."""
    reply = _default_manager.respond(text, apps, session, screen=screen)
    if reply.error and not reply.action and not reply.question:
        raise PlanningError(reply.error)
    return reply.action, reply.question
