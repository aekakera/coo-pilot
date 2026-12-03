"""Crash / fuzz test for Drive Copilot API.

Run:  python -m pytest tests/crash_test.py -v -s
Or:   python tests/crash_test.py
"""
from __future__ import annotations

import asyncio
import json
import os
import sys
import time
import uuid
from pathlib import Path
from urllib.parse import quote

# Make the backend package importable when run as a plain script.
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backend"))

from drive_copilot.data import ROOT as DATA_ROOT  # noqa: E402
from drive_copilot.main import create_app  # noqa: E402

# ---------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------

def _now_iso() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime()) + "+00:00"


class CrashRunner:
    def __init__(self, client):
        self.client = client
        self.results: list[dict] = []

    def check(self, name: str, resp, expect_ok: bool = True):
        """Record a result and return the raw response for caller inspection."""
        status = resp.status_code
        ok = (200 <= status < 300) if expect_ok else (status >= 400)
        entry = {"test": name, "status": status, "ok": ok,
                 "body": resp.text[:300] if not ok else ""}
        self.results.append(entry)
        return resp

    def summary(self) -> str:
        total = len(self.results)
        passed = sum(1 for r in self.results if r["ok"])
        failed = total - passed
        lines = [
            f"\n{'='*64}",
            f"CRASH TEST RESULTS: {total} tests → {passed} passed, {failed} failed",
            f"{'='*64}",
        ]
        if failed:
            lines.append(f"\nFAILED ({failed}):")
            for r in self.results:
                if not r["ok"]:
                    lines.append(f"  ✗ {r['test']}: HTTP {r['status']}  {r['body'][:120]}")
        errors_500 = [r for r in self.results if r["status"] >= 500]
        if errors_500:
            lines.append(f"\n5xx ERRORS ({len(errors_500)}):")
            for r in errors_500:
                lines.append(f"  ✗ {r['test']}: HTTP {r['status']}  {r['body'][:120]}")
        return "\n".join(lines)


# ---------------------------------------------------------------------------
# test groups
# ---------------------------------------------------------------------------

def test_health_and_state(runner: CrashRunner, C):
    """Basic endpoints, session bootstrap."""
    runner.check("health", C.get("/api/health"))
    C.cookies.clear()  # ensure a truly cookie-less request
    r = runner.check("state-no-cookie", C.get("/api/state"))
    sid = r.cookies.get("drive_session")
    assert sid and len(sid) == 32, f"bad session cookie: {sid!r}"
    runner.check("state-with-cookie", C.get("/api/state", cookies={"drive_session": sid}))
    runner.check("shifts", C.get("/api/shifts"))
    runner.check("model", C.get("/api/model"))


def test_playback(runner: CrashRunner, C, sid):
    ck = {"drive_session": sid}
    for action, payload in [
        ("play", {"action": "play"}),
        ("pause", {"action": "pause"}),
        ("restart", {"action": "restart"}),
        ("speed-2x", {"action": "speed", "speed": 2.0}),
        ("speed-min", {"action": "speed", "speed": 0.25}),
        ("speed-max", {"action": "speed", "speed": 20}),
    ]:
        runner.check(f"playback-{action}", C.post("/api/playback", json=payload, cookies=ck))
    for name, payload, ok in [
        ("speed-low", {"action": "speed", "speed": 0.24}, False),
        ("speed-high", {"action": "speed", "speed": 20.1}, False),
        ("speed-none", {"action": "speed"}, False),
        ("bad-action", {"action": "jump"}, False),
        ("empty", {}, False),
    ]:
        runner.check(f"playback-{name}", C.post("/api/playback", json=payload, cookies=ck), expect_ok=ok)


def test_profile(runner: CrashRunner, C, sid):
    ck = {"drive_session": sid}
    cases = [
        ("min-fare-500", {"min_fare": 500}, True),
        ("min-fare-0", {"min_fare": 0}, True),
        ("min-fare-neg", {"min_fare": -1}, False),
        ("min-fare-huge", {"min_fare": 100_001}, False),
        ("pickup-0.1", {"max_pickup_km": 0.1}, True),
        ("pickup-100", {"max_pickup_km": 100}, True),
        ("pickup-low", {"max_pickup_km": 0.09}, False),
        ("pickup-high", {"max_pickup_km": 100.1}, False),
        ("zones-ok", {"excluded_zones": ["12", "18"]}, True),
        ("zones-other", {"excluded_zones": ["other"]}, True),
        ("zones-empty", {"excluded_zones": []}, True),
        ("zones-bad", {"excluded_zones": ["abc"]}, False),
        ("zones-long", {"excluded_zones": ["1" * 21]}, False),
        ("zones-101", {"excluded_zones": [str(i) for i in range(101)]}, False),
        ("zones-dup", {"excluded_zones": ["12", "12"]}, True),
        ("cost-15.5", {"cost_per_km": 15.5}, True),
        ("cost-neg", {"cost_per_km": -1}, False),
        ("cost-huge", {"cost_per_km": 201}, False),
        ("goal-5000", {"earnings_goal": 5000}, True),
        ("goal-huge", {"earnings_goal": 1_000_001}, False),
        ("stt-vosk", {"stt_provider": "vosk"}, True),
        ("stt-bad", {"stt_provider": "unknown"}, False),
        ("all-null", {"min_fare": None, "max_pickup_km": None, "excluded_zones": None,
                       "cost_per_km": None, "earnings_goal": None}, True),
    ]
    for name, payload, ok in cases:
        runner.check(f"profile-{name}", C.post("/api/profile", json=payload, cookies=ck), expect_ok=ok)


def test_commands(runner: CrashRunner, C, sid):
    ck = {"drive_session": sid}
    ts = _now_iso()
    phrases = [
        ("earnings", "сколько заработал"),
        ("help", "помощь"),
        ("demand", "где больше заказов"),
        ("accept", "бери"),
        ("skip", "пропусти"),
        ("bid-400", "ставь 400"),
        ("min-fare", "заказы от 500"),
        ("mute", "помолчи на 5 минут"),
        ("compare", "сравни заказы"),
        ("repeat", "повтори заказ"),
        ("explain", "объясни заказ"),
        ("goal", "сколько до цели"),
        ("strategy", "куда лучше поехать"),
        ("shift-review", "разбери смену"),
        ("reset-filters", "сбрось фильтры"),
        ("exclude-zone", "исключи зону 12"),
        ("outskirts", "в область не беру"),
        ("set-filters", "заказы от 500 и подача до 3 км"),
        ("number-words", "ставь четыреста"),
        ("number-words-2", "ставь тысяча двести"),
        ("number-words-bad", "ставь сто двадцать три четыре"),
        ("prefix", "эй, бери"),
        ("prefix-2", "слушай, бери"),
        ("ruble", "ставь 400 ₽"),
        ("comma-num", "ставь 1,500"),
        ("unicode", "бери 🚗💨"),
        ("html", "бери <script>alert(1)</script>"),
        ("sql", "бери'; DROP TABLE events; --"),
        ("targeted", "бери на заказ abc123"),
        ("targeted-long", "бери на заказ " + "a" * 65),
        ("targeted-unicode", "бери на заказ смена"),
        ("yo", "прими"),
    ]
    for name, text in phrases:
        runner.check(f"cmd-{name}", C.post("/api/command", json={"text": text, "real_ts": ts}, cookies=ck))

    # edge: real_ts
    for name, ts_val, ok in [
        ("ts-future", "2099-01-01T00:00:00+00:00", False),
        ("ts-past", "2000-01-01T00:00:00+00:00", False),
        ("ts-no-tz", "2026-12-01T12:00:00", False),
        ("ts-bad", "not-a-date", False),
        ("ts-empty", "", True),
    ]:
        runner.check(f"cmd-{name}", C.post("/api/command", json={"text": "бери", "real_ts": ts_val}, cookies=ck), expect_ok=ok)

    # edge: text length
    runner.check("cmd-empty", C.post("/api/command", json={"text": "   ", "real_ts": ts}, cookies=ck), expect_ok=False)
    runner.check("cmd-240", C.post("/api/command", json={"text": "б" * 240, "real_ts": ts}, cookies=ck))
    runner.check("cmd-241", C.post("/api/command", json={"text": "б" * 241, "real_ts": ts}, cookies=ck), expect_ok=False)

    # edge: order_id
    runner.check("cmd-oid", C.post("/api/command", json={"text": "бери", "order_id": "abc123", "real_ts": ts}, cookies=ck))
    runner.check("cmd-oid-81", C.post("/api/command", json={"text": "бери", "order_id": "a" * 81, "real_ts": ts}, cookies=ck), expect_ok=False)

    # edge: bad JSON
    runner.check("cmd-bad-json", C.post("/api/command", content="not json",
                                        headers={"Content-Type": "application/json"}, cookies=ck), expect_ok=False)
    runner.check("cmd-empty-body", C.post("/api/command", content="",
                                          headers={"Content-Type": "application/json"}, cookies=ck), expect_ok=False)
    runner.check("cmd-wrong-ct", C.post("/api/command", content="text=бери",
                                        headers={"Content-Type": "text/plain"}, cookies=ck), expect_ok=False)


def test_scene(runner: CrashRunner, C, sid):
    ck = {"drive_session": sid}
    ts = _now_iso()

    runner.check("scene-get", C.get("/api/scene", cookies=ck))
    runner.check("scene-editor", C.get("/api/scene/editor", cookies=ck))
    runner.check("scene-start", C.post("/api/scene/start", cookies=ck))
    runner.check("scene-start-dup", C.post("/api/scene/start", cookies=ck), expect_ok=False)

    # editor edits
    ed = C.get("/api/scene/editor", cookies=ck).json()
    rev, cfg = ed["revision"], ed["config"]

    runner.check("scene-edit-ok", C.post("/api/scene/editor", json={"revision": rev, "config": cfg}, cookies=ck))
    runner.check("scene-edit-bad-rev", C.post("/api/scene/editor", json={"revision": 9999, "config": cfg}, cookies=ck), expect_ok=False)
    runner.check("scene-edit-bad-key", C.post("/api/scene/editor", json={"revision": rev + 1, "config": {**cfg, "bogus": 1}}, cookies=ck), expect_ok=False)
    runner.check("scene-edit-missing", C.post("/api/scene/editor", json={"revision": rev + 1, "config": {k: v for k, v in cfg.items() if k != "trip_s"}}, cookies=ck), expect_ok=False)

    # boundary params
    for name, patch, ok in [
        ("min-params", {"arrival_min_s": 1, "arrival_max_s": 1, "offer_ttl_s": 5, "trip_s": 1, "duration_s": 60, "max_offers": 1}, True),
        ("max-params", {"arrival_min_s": 120, "arrival_max_s": 120, "offer_ttl_s": 600, "trip_s": 600, "duration_s": 3600, "max_offers": 12}, True),
        ("min>max", {"arrival_min_s": 10, "arrival_max_s": 5}, False),
        ("float-param", {"trip_s": 60.5}, False),
        ("neg-param", {"trip_s": -1}, False),
        ("str-param", {"trip_s": "60"}, False),
        ("null-param", {"trip_s": None}, False),
        ("auto-int", {"automatic_replies": 1}, False),
        ("auto-str", {"automatic_replies": "true"}, False),
        ("orders-null", {"orders": None}, False),
        ("orders-dict", {"orders": {"1": "A"}}, False),
        ("orders-empty", {"orders": []}, True),
    ]:
        new_cfg = {**cfg, **patch}
        ed2 = C.get("/api/scene/editor", cookies=ck).json()
        runner.check(f"scene-{name}", C.post("/api/scene/editor", json={"revision": ed2["revision"], "config": new_cfg}, cookies=ck), expect_ok=ok)

    # order edge cases
    def order(**kw):
        base = {"id": 1, "pickup": "A", "destination": "B", "price": 100,
                "pickup_m": 100, "distance_m": 1000, "route_s": 60}
        base.update(kw)
        return base

    for name, orders, ok in [
        ("24-orders", [order(id=i, pickup=f"Z{i}", destination=f"D{i}") for i in range(1, 25)], True),
        ("25-orders", [order(id=i, pickup=f"Z{i}", destination=f"D{i}") for i in range(1, 26)], False),
        ("dup-ids", [order(id=1), order(id=1, pickup="C")], False),
        ("at-s-eq-dur", [order(at_s=cfg["duration_s"])], False),  # at_s == duration_s → boundary reject
        ("at-s-neg", [order(at_s=-1)], False),
        ("coord-boundary", [order(pickup_lat=90, pickup_lon=180, destination_lat=-90, destination_lon=-180)], True),
        ("coord-oob", [order(pickup_lat=91, pickup_lon=180)], False),
        ("coord-half", [order(pickup_lat=62.0, pickup_lon=None)], False),
        ("str-id", [order(id="1")], False),
        ("float-id", [order(id=1.5)], False),
        ("null-price", [order(price=None)], False),
        ("extra-field", [order(extra="x")], False),
        ("empty-pickup", [order(pickup="")], False),
        ("ws-pickup", [order(pickup="   ")], False),
        ("long-pickup", [order(pickup="А" * 61)], False),
        ("pickup-60", [order(pickup="А" * 60)], True),
    ]:
        new_cfg = {**cfg, "orders": orders}
        ed2 = C.get("/api/scene/editor", cookies=ck).json()
        runner.check(f"scene-{name}", C.post("/api/scene/editor", json={"revision": ed2["revision"], "config": new_cfg}, cookies=ck), expect_ok=ok)

    # scene commands
    runner.check("scene-cmd-earnings", C.post("/api/scene/command", json={"text": "сколько заработал", "real_ts": ts}, cookies=ck))
    runner.check("scene-cmd-compare", C.post("/api/scene/command", json={"text": "сравни заказы", "real_ts": ts}, cookies=ck))
    runner.check("scene-cmd-empty", C.post("/api/scene/command", json={"text": "  ", "real_ts": ts}, cookies=ck), expect_ok=False)

    # scene voice / reset / trigger / accept
    runner.check("scene-voice-on", C.post("/api/scene/voice", json={"automatic_replies": True}, cookies=ck))
    runner.check("scene-voice-off", C.post("/api/scene/voice", json={"automatic_replies": False}, cookies=ck))
    runner.check("scene-reset", C.post("/api/scene/editor/reset", json={"start": False}, cookies=ck))
    runner.check("scene-reset-start", C.post("/api/scene/editor/reset", json={"start": True}, cookies=ck))
    runner.check("scene-trigger-1", C.post("/api/scene/editor/trigger", json={"event_id": 1}, cookies=ck))
    runner.check("scene-trigger-9999", C.post("/api/scene/editor/trigger", json={"event_id": 9999}, cookies=ck), expect_ok=False)
    runner.check("scene-trigger-0", C.post("/api/scene/editor/trigger", json={"event_id": 0}, cookies=ck), expect_ok=False)

    scene = C.get("/api/scene", cookies=ck).json()
    if scene["offers"]:
        oid = scene["offers"][0]["order_id"]
        runner.check("scene-accept", C.post("/api/scene/accept", json={"order_id": oid}, cookies=ck))
        runner.check("scene-accept-dup", C.post("/api/scene/accept", json={"order_id": oid}, cookies=ck), expect_ok=False)
    runner.check("scene-accept-bad", C.post("/api/scene/accept", json={"order_id": "not-uuid"}, cookies=ck), expect_ok=False)

    runner.check("scene-android-src", C.get("/api/scene/android-source"))


def test_analytics_expenses(runner: CrashRunner, C, sid):
    ck = {"drive_session": sid}
    for period in ["day", "week", "month"]:
        runner.check(f"analytics-{period}", C.get(f"/api/analytics?period={period}", cookies=ck))
    runner.check("analytics-bad", C.get("/api/analytics?period=quarter", cookies=ck), expect_ok=False)

    # Re-select shift to reset context after scene tests
    C.post("/api/shift", json={"shift_id": "102", "dataset": "demo"}, cookies=ck)
    state = C.get("/api/state", cookies=ck).json()
    shift_date = state["now"][:10]  # "YYYY-MM-DD HH:MM:SS" → "YYYY-MM-DD"

    base = {"shift_id": "102", "dataset": "demo", "day": shift_date}
    for name, extra, ok in [
        ("ok", {"fuel": 500, "other": 100}, True),
        ("null", {"fuel": None, "other": None}, True),
        ("neg-fuel", {"fuel": -1, "other": 0}, False),
        ("huge-fuel", {"fuel": 100_001, "other": 0}, False),
        ("wrong-shift", {"shift_id": "999", "fuel": 100}, False),
        ("wrong-day", {"day": "2020-01-01", "fuel": 100}, False),
        ("wrong-dataset", {"dataset": "abc", "fuel": 100}, False),
    ]:
        payload = {**base, **extra}
        runner.check(f"expenses-{name}", C.post("/api/analytics/expenses", json=payload, cookies=ck), expect_ok=ok)


def test_shift_select(runner: CrashRunner, C, sid):
    ck = {"drive_session": sid}
    for name, payload, ok in [
        ("ok", {"shift_id": "102", "dataset": "demo"}, True),
        ("bad-dataset", {"shift_id": "102", "dataset": "invalid"}, False),
        ("bad-id", {"shift_id": "999", "dataset": "demo"}, False),
        ("empty-id", {"shift_id": "", "dataset": "demo"}, False),
        ("unicode-id", {"shift_id": "смена", "dataset": "demo"}, False),
        ("long-id", {"shift_id": "a" * 81, "dataset": "demo"}, False),
        ("hex-dataset", {"shift_id": "102", "dataset": "a" * 32}, False),
    ]:
        runner.check(f"shift-{name}", C.post("/api/shift", json=payload, cookies=ck), expect_ok=ok)


def test_tts_speech(runner: CrashRunner, C, sid):
    ck = {"drive_session": sid}
    ts = _now_iso()
    # Re-select shift and trigger speech so demo-mode TTS has a pending item
    C.post("/api/shift", json={"shift_id": "102", "dataset": "demo"}, cookies=ck)
    C.post("/api/playback", json={"action": "play"}, cookies=ck)
    C.post("/api/command", json={"text": "сколько заработал", "real_ts": ts}, cookies=ck)
    state = C.get("/api/state", cookies=ck).json()
    speech_items = state.get("speech", [])

    if speech_items:
        txt = speech_items[0]["text"]
        runner.check("tts-basic", C.post("/api/tts", json={"text": txt, "lang": "ru"}, cookies=ck))
        runner.check("tts-180", C.post("/api/tts", json={"text": txt[:180], "lang": "ru"}, cookies=ck))
    else:
        runner.check("tts-basic", C.post("/api/tts", json={"text": "x", "lang": "ru"}, cookies=ck), expect_ok=False)
        runner.check("tts-180", C.post("/api/tts", json={"text": "а" * 180, "lang": "ru"}, cookies=ck), expect_ok=False)

    # Edge cases (demo mode: 404 when text not in pending is acceptable 4xx)
    for name, payload, ok in [
        ("181-chars", {"text": "а" * 181, "lang": "ru"}, False),
        ("wrong-lang", {"text": "test", "lang": "en"}, False),
        ("empty", {"text": "", "lang": "ru"}, False),
        ("special", {"text": "Тест 123 ₽ 45.6 км 78%", "lang": "ru"}, False),
        ("emoji", {"text": "Привет 🚗💨", "lang": "ru"}, False),
        ("html", {"text": "<b>Тест</b>", "lang": "ru"}, False),
        ("sql", {"text": "'; DROP TABLE events; --", "lang": "ru"}, False),
    ]:
        runner.check(f"tts-{name}", C.post("/api/tts", json=payload, cookies=ck), expect_ok=ok)

    runner.check("speech-check", C.post("/api/speech/test-id/check", cookies=ck))
    runner.check("speech-check-scene", C.post("/api/speech/scene-test/check", cookies=ck))
    runner.check("speech-start", C.post("/api/speech/test-id/start", json={"real_ts": ts}, cookies=ck))
    runner.check("speech-start-bad-ts", C.post("/api/speech/test-id/start", json={"real_ts": "bad"}, cookies=ck), expect_ok=False)


def test_assistant(runner: CrashRunner, C, sid):
    runner.check("asst-session", C.get("/api/assistant/session"))
    for name, payload, ok in [
        ("basic", {"text": "привет", "dialogue": []}, True),
        ("dialogue", {"text": "привет", "dialogue": [["вопрос", "ответ"], ["ещё", "ответ"]]}, True),
        ("long-text", {"text": "а" * 241, "dialogue": []}, False),
        ("long-dlg", {"text": "привет", "dialogue": [["а" * 241, "б"]]}, False),
        ("4-dlg", {"text": "привет", "dialogue": [["a", "b"], ["c", "d"], ["e", "f"], ["g", "h"]]}, False),
        ("empty-text", {"text": "  ", "dialogue": []}, False),
        ("extra-field", {"text": "привет", "dialogue": [], "x": 1}, False),
        ("null-dlg", {"text": "привет", "dialogue": None}, False),
    ]:
        runner.check(f"asst-{name}", C.post("/api/assistant/question", json=payload), expect_ok=ok)


def test_log_and_tiles(runner: CrashRunner, C, sid):
    ck = {"drive_session": sid}
    r = runner.check("log-csv", C.get("/api/log.csv", cookies=ck))
    assert "ts,speaker" in r.text[:20], f"log.csv header missing: {r.text[:50]!r}"

    for name, path, ok in [
        ("tile-5", "/api/map/tiles/5/16/10.png", True),
        ("tile-1", "/api/map/tiles/1/1/1.png", False),
        ("tile-20", "/api/map/tiles/20/1/1.png", False),
        ("tile-neg", "/api/map/tiles/5/-1/1.png", False),
        ("tile-hd", "/api/map/tiles/5/16/10.png?hd=true", True),
    ]:
        runner.check(f"tile-{name}", C.get(path), expect_ok=ok)


def test_sessions_and_cookies(runner: CrashRunner, C):
    for name, cookie, ok in [
        ("valid", {"drive_session": uuid.uuid4().hex}, True),
        ("short", {"drive_session": "a" * 31}, True),
        ("long", {"drive_session": "a" * 33}, True),
        ("upper", {"drive_session": "ABCDEF"}, True),
        ("empty", {"drive_session": ""}, True),
        ("unicode", {"drive_session": "смена"}, True),
    ]:
        if name == "unicode":
            # httpx cookiejar / header normalizer is ASCII-only;
            # percent-encode the value so the server decodes it back.
            C.cookies.clear()
            val = quote(cookie["drive_session"], safe="")
            runner.check(f"cookie-{name}", C.get("/api/state",
                                                headers={"Cookie": f"drive_session={val}"}),
                         expect_ok=ok)
        else:
            runner.check(f"cookie-{name}", C.get("/api/state", cookies=cookie), expect_ok=ok)

    # rapid play/pause
    ck = {"drive_session": uuid.uuid4().hex}
    for _ in range(8):
        C.post("/api/playback", json={"action": "play"}, cookies=ck)
        C.post("/api/playback", json={"action": "pause"}, cookies=ck)
    runner.check("rapid-play-pause", C.get("/api/state", cookies=ck))

    # multiple restarts
    for i in range(5):
        C.post("/api/playback", json={"action": "restart"}, cookies=ck)
    runner.check("multi-restart", C.get("/api/state", cookies=ck))


def test_stress(runner: CrashRunner, C, sid):
    """Light concurrent stress."""
    ck = {"drive_session": sid}
    ts = _now_iso()

    async def _concurrent():
        import httpx
        transport = httpx.ASGITransport(app=C.app if hasattr(C, 'app') else None)
        # Fallback: just do sequential rapid-fire
        for i in range(20):
            await C.post("/api/command", json={"text": f"бери {i}", "real_ts": ts}, cookies=ck)
            await C.get("/api/state", cookies=ck)

    # Sequential rapid-fire (simpler with TestClient)
    for i in range(15):
        C.post("/api/command", json={"text": f"бери {i}", "real_ts": _now_iso()}, cookies=ck)
    runner.check("stress-commands", C.get("/api/state", cookies=ck))

    for i in range(10):
        C.post("/api/playback", json={"action": "restart"}, cookies=ck)
        C.post("/api/playback", json={"action": "speed", "speed": 1.0 + i * 2}, cookies=ck)
    runner.check("stress-playback", C.get("/api/state", cookies=ck))


# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------

def run_all() -> list[dict]:
    from starlette.testclient import TestClient

    db_path = DATA_ROOT / ".runtime" / "crash_test.sqlite"
    if db_path.exists():
        db_path.unlink()
    for suffix in ("-wal", "-shm"):
        p = Path(str(db_path) + suffix)
        if p.exists():
            p.unlink()

    app = create_app(location=db_path, demo_only=True)
    C = TestClient(app)
    runner = CrashRunner(C)

    with C:
        r = runner.check("bootstrap-state", C.get("/api/state"))
        sid = r.cookies.get("drive_session")

        test_health_and_state(runner, C)
        test_playback(runner, C, sid)
        test_profile(runner, C, sid)
        test_commands(runner, C, sid)
        test_scene(runner, C, sid)
        test_analytics_expenses(runner, C, sid)
        test_shift_select(runner, C, sid)
        test_tts_speech(runner, C, sid)
        test_assistant(runner, C, sid)
        test_log_and_tiles(runner, C, sid)
        test_sessions_and_cookies(runner, C)
        test_stress(runner, C, sid)

    print(runner.summary())
    return runner.results


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    results = run_all()
    failed = [r for r in results if not r["ok"]]
    sys.exit(1 if failed else 0)
