import csv
import io
import json
import shutil
from datetime import UTC, datetime, timedelta
from zipfile import ZipFile

import pytest
from fastapi.testclient import TestClient

from backend.drive_copilot.data import ROOT, DatasetError, Store, parse_time
from backend.drive_copilot.main import create_app
from backend.drive_copilot.rules import Rules
from backend.drive_copilot.simulator import LOG_FIELDS, Replay


@pytest.fixture
def client(tmp_path):
    with TestClient(create_app(tmp_path / "test.sqlite")) as test_client:
        yield test_client


@pytest.fixture
def replay(tmp_path):
    store = Store(tmp_path / "replay.sqlite")
    store.import_data(ROOT / "data" / "demo", "Sample", demo=True)
    return Replay(store, Rules(), "one", store.select_shift("demo", "101"))


def at(replay, offset):
    replay.now = replay.start + timedelta(seconds=offset)
    replay.tick()


def test_legacy_language_preferences_keep_driver_filters(replay):
    with replay.store.connect() as db:
        db.execute("INSERT INTO profiles VALUES (?,?)", (replay.session_id, json.dumps({
            "ui_lang": "sah", "stt_lang": "mixed", "tts_lang": "sah",
            "stt_provider": "sakha", "min_fare": 450,
        })))
    profile = replay.load_profile().export()
    assert profile["min_fare"] == 450
    assert profile["stt_provider"] == "auto"
    assert "stt_lang" not in profile


def test_recommendation_uses_visible_orders_and_published_demand(replay):
    initial = replay.state({})
    assert initial["recommendation"]["order_id"] == "1247"
    assert {row["order_id"] for row in initial["orders"]} == {"1247", "1248", "1249"}
    assert all(0 <= row["score"] <= 100 for row in initial["orders"])
    assert initial["stats"]["earnings"] is None
    assert all(parse_time(row["slot_start"]) + timedelta(minutes=15) <= replay.now for row in initial["demand"])
    assert initial["recommendation"]["bid_probability"] is not None
    at(replay, 14)
    assert replay.visible["1250"]["source"] == "smartnotif"
    at(replay, 22)
    assert "1250" not in replay.visible
    at(replay, 35)
    assert "1247" not in replay.visible


def test_earnings_only_for_matching_completed_historical_bid(replay):
    replay.command({"action": "accept"}, "бери", "1247", None)
    at(replay, 707)
    assert replay.stats()["earnings"] is None
    at(replay, 708)
    assert replay.stats()["earnings"] == 540
    replay.restart()
    replay.command({"action": "bid", "value": 555}, "ставь 555", "1247", None)
    at(replay, 708)
    assert replay.stats()["earnings"] is None


def test_spoken_order_id_takes_precedence_over_the_open_order_card(client):
    state = client.get("/api/state").json()
    current = state["recommendation"]["order_id"]
    reply = client.post("/api/command", json={"text": "Прими заказ 99999", "order_id": current}).json()
    assert reply["text"] == "Заказ уже недоступен."
    assert all(not order["decision"] for order in client.get("/api/state").json()["orders"])


def test_walkthrough_gives_time_to_check_each_feature(client, replay):
    first = client.get("/api/state").json()
    assert first["shift"]["shift_id"] == "102"
    assert first["playing"] is False
    assert first["recommendation"]["order_id"] == "1265"
    assert first["recommendation"]["pickup_lat"] is not None
    assert [row["order_id"] for row in first["notifications"]] == ["1268"]
    assert first["demand"][0]["zone"] == "22"

    demo = Replay(replay.store, Rules(), "walkthrough", replay.store.select_shift("demo", "102"))
    demo.command({"action": "accept"}, "бери", None, None)
    demo.command({"action": "set_filters", "min_fare": 400, "max_pickup_km": 3}, "от 400 рублей и до 3 км", None, None)
    demo.tick()
    assert demo.visible["1265"]["decision"] == "bid"
    assert not demo.visible["1266"]["eligible"]
    assert not demo.visible["1267"]["eligible"]
    assert all(not {"final_price", "status", "done_ts"} & row.keys() for row in demo.visible.values())

    at(demo, 7)
    assert "1268" in demo.visible
    at(demo, 8)
    assert "1268" not in demo.visible
    at(demo, 15)
    assert demo.demand[0]["zone"] == "15"
    assert "1269" not in demo.visible
    at(demo, 30)
    assert demo.recommendation()["order_id"] == "1269"
    at(demo, 139)
    assert demo.stats()["earnings"] is None
    at(demo, 140)
    assert demo.stats()["earnings"] == 540


def test_analytics_is_causal_and_expenses_are_scoped(client, replay):
    from backend.drive_copilot.analytics import report, save_expense

    demo = Replay(replay.store, Rules(), "analytics", replay.store.select_shift("demo", "102"))
    assert report(demo, "day")["earnings"] == 0
    assert report(demo, "week")["earnings"] == 1760
    assert report(demo, "month")["earnings"] == 3190
    assert all(row["shift_id"] == "103" for row in report(demo, "week")["orders"])
    demo.command({"action": "accept"}, "Бери", "1265", None)
    at(demo, 139)
    assert report(demo, "day")["orders"] == []
    at(demo, 140)
    assert report(demo, "day")["earnings"] == 540
    assert report(demo, "day")["estimated_days"] == 1
    save_expense(demo, 120, 30)
    result = report(demo, "day")
    assert (result["profit"], result["fuel"], result["estimated_days"]) == (390, 120, 0)
    isolated = Replay(replay.store, Rules(), "other", demo.shift)
    assert report(isolated, "day")["today_expense"] is None
    save_expense(demo, None, None)
    assert report(demo, "day")["estimated_days"] == 1

    state = client.get("/api/state").json()
    input_data = {"dataset": "demo", "shift_id": "102", "day": state["now"][:10], "fuel": 12, "other": 8}
    assert client.post("/api/analytics/expenses", json=input_data).json()["profit"] == -20
    assert client.post("/api/analytics/expenses", json=input_data | {"shift_id": "101"}).status_code == 409
    assert client.post("/api/profile", json={"earnings_goal": 1200}).json()["cockpit"]["remaining"] == 1200
    assert client.post("/api/command", json={"text": "Сколько осталось до цели?"}).json()["text"].endswith("1200 рублей.")


def test_bundle_update_keeps_existing_data_and_rolls_back_invalid_demo(tmp_path):
    source = ROOT / "data" / "demo"
    store = Store(tmp_path / "demo.sqlite")
    store.import_data(source, "Sample", demo=True)
    imported = store.import_data(source, "Imported")
    with store.connect() as db:
        db.execute("DELETE FROM demo_seed")
        db.execute('DELETE FROM d_demo_shifts WHERE shift_id=?', ("102",))
        db.execute("INSERT INTO profiles VALUES (?, ?)", ("driver", '{"min_fare": 400}'))
        db.execute("INSERT INTO events VALUES (?, ?, ?)", ("saved-log", 1, '{}'))

    broken = tmp_path / "broken"
    shutil.copytree(source, broken)
    (broken / "orders.csv").write_text("order_id\n1\n", encoding="utf-8")
    with pytest.raises(DatasetError):
        store.import_data(broken, "Broken", demo=True)
    assert store.select_shift("demo", "101")

    assert store.import_data(source, "Sample", demo=True) == "demo"
    assert store.select_shift("demo", "102")
    assert store.select_shift(imported, "101")
    assert store.import_data(source, "Sample", demo=True) == "demo"
    with store.connect() as db:
        assert db.execute("SELECT data FROM profiles WHERE session_id='driver'").fetchone()[0] == '{"min_fare": 400}'
        assert db.execute("SELECT seq FROM events WHERE run_id='saved-log'").fetchone()[0] == 1


def test_demo_demand_and_bids_use_synthetic_history_only(replay):
    store = replay.store
    before = store.demand("demo", replay.start, "12")
    bids_before = store.bid_bands("demo", replay.start)
    imported = store.import_data(ROOT / "data" / "demo", "Imported")
    with store.connect() as db:
        db.execute(f'UPDATE "d_{imported}_zone_demand" SET orders = 1000')

    assert store.history_sources("demo") == ["demo"]
    assert store.history_sources(imported) == [imported]
    assert store.demand("demo", replay.start, "12") == before
    assert store.bid_bands("demo", replay.start) == bids_before


def test_check_prevents_expired_speech_and_repeat_recommendation(replay):
    replay.playback("play", None)
    replay.tick()
    first = next(iter(replay.pending))
    assert replay.check_speech(first)
    assert replay.start_speech(first, datetime.now(UTC))
    assert not replay.check_speech(first)
    assert "1247" in replay.announced
    replay.playback("pause", None)
    at(replay, 14)
    reply = replay.command({"action": "repeat"}, "повтори заказ", "1250", None)["speech"]
    at(replay, 22)
    assert not replay.check_speech(reply["id"])


def test_command_filter_persistence_and_official_csv(client):
    assert client.get("/api/state").status_code == 200
    assert client.post("/api/profile", json={"cost_per_km": 17}).json()["profile"]["cost_per_km"] == 17
    rt = datetime.now(UTC)
    body = {"text": "только от 300 рублей и не дальше 3 км до подачи", "real_ts": rt.isoformat()}
    speech = client.post("/api/command", json=body).json()["speech"]
    key = speech["id"]
    assert client.post(f"/api/speech/{key}/check").json() == {"valid": True}
    assert client.post(f"/api/speech/{key}/start", json={"real_ts": (rt + timedelta(milliseconds=135)).isoformat()}).json() == {"recorded": True}
    assert client.post("/api/command", json={"text": "где больше заказов?"}).status_code == 200
    with client.websocket_connect("/api/ws") as ws:
        state = ws.receive_json()
    assert state["profile"]["min_fare"] == 300
    assert state["profile"]["max_pickup_km"] == 3
    assert state["stats"]["median_voice_ms"] == 135
    response = client.get("/api/log.csv")
    assert response.status_code == 200
    assert response.headers["content-disposition"] == 'attachment; filename="log.csv"'
    rows = list(csv.reader(io.StringIO(response.text)))
    assert tuple(rows[0]) == LOG_FIELDS
    assert [(row[1], row[3]) for row in rows[1:]] == [("driver", "command"), ("assistant", "info")]
    assert all(datetime.fromisoformat(row[6]) for row in rows[1:])
    restarted = client.post("/api/playback", json={"action": "restart"}).json()
    assert restarted["history"] == []
    assert restarted["profile"]["min_fare"] == 300


def test_final_archive_without_outcomes_and_unseen_shift(client):
    source = ROOT / "data" / "demo"
    buf = io.BytesIO()
    with ZipFile(buf, "w") as output:
        for fname in ("feed_snapshots", "smart_notifications", "orders"):
            with (source / f"{fname}.csv").open(encoding="utf-8", newline="") as stream:
                reader = csv.DictReader(stream)
                fields = [key for key in reader.fieldnames
                          if key not in {"reaction_ts", "status", "final_price", "cancel_ts"}]
                csv_out = io.StringIO()
                writer = csv.DictWriter(csv_out, fields, extrasaction="ignore")
                writer.writeheader()
                for row in reader:
                    if row.get("shift_id") in {"103", "104"}:
                        continue
                    if "shift_id" in row:
                        row["shift_id"] = "999"
                    writer.writerow(row)
                output.writestr(f"final/{fname}.csv", csv_out.getvalue())
    resp = client.post("/api/import", files={"file": ("final.zip", buf.getvalue(), "application/zip")})
    assert resp.status_code == 200, resp.text
    result = resp.json()
    assert [r["shift_id"] for r in result["shifts"]] == ["999"]
    state = client.post("/api/shift", json={"dataset": result["dataset"], "shift_id": "999"}).json()
    assert state["shift"]["has_bids"] is False
    assert state["recommendation"]["order_id"] == "1247"
    assert state["recommendation"]["bid_probability"] is None
    assert state["stats"]["earnings"] is None
    assert all(not {"final_price", "status", "cancel_ts"} & row.keys() for row in state["orders"])


def test_invalid_archive_rolls_back(client):
    invalid = io.BytesIO()
    with ZipFile(invalid, "w") as output:
        output.writestr("feed_snapshots.csv", "shift_id\n123\n")
        output.writestr("orders.csv", "order_id\n456\n")
    result = client.post("/api/import", files={"file": ("bad.zip", invalid.getvalue(), "application/zip")})
    assert result.status_code == 422
    assert {row["shift_id"] for row in client.get("/api/shifts").json()["shifts"]} == {"101", "102", "103", "104"}
