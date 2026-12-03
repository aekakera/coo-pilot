import shutil
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from datetime import timedelta
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from backend.drive_copilot import analytics, main
from backend.drive_copilot.data import ROOT, Store, stamp
from backend.drive_copilot.finance_book import EXPENSE_FIELDS, FinanceError, add_maintenance, complete_maintenance, write_expense
from backend.drive_copilot.rules import Rules
from backend.drive_copilot.simulator import Replay


@pytest.fixture
def driver(tmp_path):
    store = Store(tmp_path / "ledger.sqlite")
    store.import_data(ROOT / "data" / "demo", "Sample", demo=True)
    return Replay(store, Rules(), "primary-driver", store.select_shift("demo", "102"))


def seek(replay, seconds):
    replay.now = replay.start + timedelta(seconds=seconds)
    replay.tick()


def finish_ride(replay):
    replay.command({"action": "accept"}, "Бери", "1265", None)
    seek(replay, 140)


def test_finance_uses_exact_recorded_amounts_and_road_distance(driver):
    driver.command({"action": "accept"}, "Бери", "1265", None)
    seek(driver, 139)
    assert analytics.report(driver, "day")["rides"] == 0
    seek(driver, 140)
    estimated = analytics.report(driver, "day")
    assert estimated["distance_m"] == 1650
    assert estimated["earnings"] == 540
    assert estimated["cost"] == 23.1
    assert estimated["cost_basis"] == "estimated"
    assert all(value is None for value in estimated["expenses"].values())
    assert estimated["earnings_per_hour"] is None

    write_expense(driver, {"fuel": 120.15, "other": 30.1, "commission": 14.5, "depreciation": 10.2, "repair": 0})
    report = analytics.report(driver, "day")
    assert report["average_fare"] == 540
    assert report["earnings_per_km"] == 327.27
    assert report["profit_per_km"] == 221.24
    assert report["cost"] == 174.95
    assert report["profit"] == 365.05
    assert report["expenses"]["repair"] == 0
    assert report["expense_category_days"]["repair"] == 1
    assert report["series"][0]["cost_basis"] == "recorded"

    week, month = (analytics.report(driver, period) for period in ("week", "month"))
    assert (week["earnings"], month["earnings"]) == (2300, 3730)
    assert week["cost_basis"] == "mixed"
    assert week["earnings_per_hour"] > week["profit_per_hour"] > 0
    assert len(week["series"]) == 7
    assert len(month["series"]) == 30


def test_finance_preserves_unknown_metrics_and_excludes_priceless_rides(driver, tmp_path):
    with driver.store.connect() as db:
        db.execute("UPDATE d_demo_orders SET trip_distance_m=NULL WHERE order_id='1265'")
    finish_ride(driver)
    unknown = analytics.report(driver, "day")
    assert unknown["earnings"] == 540
    for metric in ("distance_m", "cost", "profit", "earnings_per_km", "profit_per_km"):
        assert unknown[metric] is None
    assert unknown["cost_basis"] == "unknown"
    write_expense(driver, {"fuel": 100})
    recorded = analytics.report(driver, "day")
    assert recorded["profit"] == 440
    assert recorded["expenses"]["commission"] is None

    with driver.store.connect() as db:
        db.execute("UPDATE d_demo_bids SET bid_price=NULL WHERE order_id='1265'")
    corrupted = Replay(driver.store, Rules(), "corrupted", driver.shift)
    seek(corrupted, 140)
    assert corrupted.completed == {}
    assert analytics.report(corrupted, "day")["earnings"] == 0

    source = tmp_path / "without_bids"
    source.mkdir()
    for name in ("orders", "shifts", "feed_snapshots"):
        shutil.copyfile(ROOT / "data" / "demo" / f"{name}.csv", source / f"{name}.csv")
    dataset = driver.store.import_data(source, "Без исходов")
    no_evidence = Replay(driver.store, Rules(), driver.session_id, driver.store.select_shift(dataset, "102"))
    empty = analytics.report(no_evidence, "month")
    assert not empty["available"]
    assert empty["storage_scope"] != recorded["storage_scope"]
    assert empty["earnings"] is empty["profit"] is empty["distance_m"] is None


def test_expense_versions_preserve_timestamps_and_other_categories_on_legacy_updates(driver):
    seek(driver, 30)
    write_expense(driver, {"fuel": 100, "commission": 50})
    seek(driver, 55)
    analytics.save_expense(driver, 120, 10)
    assert analytics.report(driver, "day")["today_expense"] == {
        "fuel": 120, "commission": 50, "other": 10, "repair": None, "depreciation": None,
    }

    same = Replay(Store(driver.store.location), Rules(), driver.session_id, driver.shift)
    assert analytics.report(same, "day")["today_expense"] is None
    seek(same, 30)
    assert analytics.report(same, "day")["today_expense"]["fuel"] == 100
    other = Replay(driver.store, Rules(), "different-driver", driver.shift)
    seek(other, 55)
    assert analytics.report(other, "day")["today_expense"] is None
    assert analytics.report(other, "day")["storage_scope"] != analytics.report(same, "day")["storage_scope"]
    assert analytics.report(same, "day")["storage_scope"] == analytics.report(driver, "day")["storage_scope"]

    with driver.store.connect() as db:
        db.execute("INSERT INTO driver_expenses VALUES (?, 'demo', '18', '2026-11-26', 130, 10)", (driver.session_id,))
    past = Replay(driver.store, Rules(), driver.session_id, driver.store.select_shift("demo", "103"))
    assert analytics.report(past, "day")["today_expense"] is None
    assert analytics.report(same, "week")["expenses"]["fuel"] == 230
    write_expense(driver, dict.fromkeys(EXPENSE_FIELDS))
    report = analytics.report(driver, "day")
    assert report["today_expense"] is None
    assert report["expense_revision"] == 3
    assert set(report["expenses"]) == set(EXPENSE_FIELDS)


def test_offline_retry_is_idempotent_between_writers_and_protects_new_database(driver, tmp_path):
    seek(driver, 5)
    candidate = {"fuel": 82.4, "commission": 10}
    operation = uuid4().hex
    scope = analytics.report(driver, "day")["storage_scope"]

    def synchronize():
        write_expense(driver, candidate, operation_id=operation, expected_revision=0, scope_key=scope)

    with ThreadPoolExecutor(max_workers=2) as workers:
        first, second = [workers.submit(synchronize) for _ in range(2)]
        first.result(timeout=3)
        second.result(timeout=3)
    assert analytics.report(driver, "day")["expense_revision"] == 1
    with pytest.raises(FinanceError, match="другими суммами"):
        write_expense(driver, {"fuel": 4}, operation_id=operation, expected_revision=0, scope_key=scope)
    with pytest.raises(FinanceError, match="уже изменились"):
        write_expense(driver, {"fuel": 5}, operation_id=uuid4().hex, expected_revision=0, scope_key=scope)

    rewind = Replay(driver.store, Rules(), driver.session_id, driver.shift)
    with pytest.raises(FinanceError, match="более позднему моменту"):
        write_expense(rewind, candidate, operation_id=operation, expected_revision=0, scope_key=scope)
    assert analytics.report(rewind, "day")["today_expense"] is None

    store = Store(tmp_path / "replacement.sqlite")
    store.import_data(ROOT / "data" / "demo", "Sample", demo=True)
    restored = Replay(store, Rules(), driver.session_id, store.select_shift("demo", "102"))
    with pytest.raises(FinanceError, match="Хранилище"):
        write_expense(restored, candidate, operation_id=operation, expected_revision=0, scope_key=scope)
    assert analytics.report(restored, "day")["today_expense"] is None


def test_maintenance_obeys_replay_time_and_scope(driver):
    due = driver.now.date()
    seek(driver, 4)
    identifier = uuid4().hex
    add_maintenance(driver, identifier, "oil", due)
    add_maintenance(driver, identifier, "oil", due)
    add_maintenance(driver, uuid4().hex, "tires", due + timedelta(days=2))
    add_maintenance(driver, uuid4().hex, "inspection", due - timedelta(days=1))
    assert [entry["status"] for entry in analytics.maintenance(driver)] == ["overdue", "due", "scheduled"]
    seek(driver, 12)
    complete_maintenance(driver, identifier)
    complete_maintenance(driver, identifier)
    assert analytics.maintenance(driver)[-1]["status"] == "done"

    rewind = Replay(driver.store, Rules(), driver.session_id, driver.shift)
    assert analytics.maintenance(rewind) == []
    seek(rewind, 6)
    assert analytics.maintenance(rewind)[1]["status"] == "due"
    isolated = Replay(driver.store, Rules(), "new", driver.shift)
    seek(isolated, 12)
    assert analytics.maintenance(isolated) == []
    with pytest.raises(FinanceError) as missing:
        complete_maintenance(isolated, identifier)
    assert missing.value.status == 404


def test_past_activity_uses_one_read_with_history_boundaries_and_order(driver, monkeypatch):
    before = driver.start
    since = before - timedelta(days=1)
    minute, second = timedelta(minutes=1), timedelta(seconds=1)
    historical = [
        ("too_old", since - minute, since - second, "18"),
        ("window_start", since - minute, since, "18"),
        ("without_rides", since + minute, since + 2 * minute, "18"),
        ("window_end", before - minute, before, "18"),
        ("too_new", before - minute, before + second, "18"),
        ("other_driver", before - minute, before, "17"),
    ]
    with driver.store.connect() as db:
        db.executemany("INSERT INTO d_demo_shifts VALUES (?, ?, ?, ?)", [
            (key, owner, stamp(started), stamp(ended)) for key, started, ended, owner in reversed(historical)
        ])

        def historical_bid(key, owner, instant, fare=200, outcome="done", *, order=None):
            db.execute("INSERT INTO d_demo_bids VALUES (?, ?, ?, ?, 'feed', ?, 100, 40, ?, ?, ?)", (
                order or key, owner, key, stamp(instant - 10 * second), fare, outcome,
                stamp(instant - second), stamp(instant),
            ))

        for key, _, completed, owner in historical:
            if key != "without_rides":
                historical_bid(key, owner, completed)
        historical_bid("window_end", "18", before - 12 * second, order="earlier_ride")
        historical_bid("window_end", "18", before + second, order="future_ride")
        historical_bid("window_end", "17", before - second, order="wrong_driver")
        historical_bid("window_end", "18", before, fare=None, order="without_price")
        historical_bid("window_end", "18", before, outcome="cancel", order="unfinished")
        historical_bid("window_start", "18", since - second, order="before_period")
        historical_bid("without_rides", "18", since + minute - second, order="before_shift")

    connect = driver.store.connect
    queries = []

    @contextmanager
    def trace():
        with connect() as db:
            db.set_trace_callback(queries.append)
            yield db

    monkeypatch.setattr(driver.store, "connect", trace)
    shifts, rides = driver.store.past_activity(driver.shift, before, since)
    assert len(queries) == 1
    assert [row["shift_id"] for row in shifts] == ["window_start", "without_rides", "window_end"]
    assert [row["order_id"] for row in rides] == ["window_start", "earlier_ride", "window_end"]
    assert all(row["trip_distance_m"] is None for row in rides)


def test_finance_api_validates_and_replays_queued_requests(tmp_path, monkeypatch):
    async def skip_models():
        pass

    monkeypatch.setattr(main.ai, "prewarm", skip_models)
    monkeypatch.setattr(main.ai, "shutdown", skip_models)
    with TestClient(main.create_app(tmp_path / "api.sqlite", demo_only=True, agent_provider=None)) as client:
        first = client.get("/api/analytics")
        assert first.headers["cache-control"] == "private, no-store"
        report = first.json()
        entry = {
            "dataset": report["dataset"], "shift_id": report["shift_id"], "day": report["day"],
            "operation_id": str(uuid4()), "expected_revision": report["expense_revision"],
            "storage_scope": report["storage_scope"], "fuel": "60.04", "repair": 15.03,
        }
        route = "/api/analytics/expenses"
        assert client.post(route, json=entry | {"fuel": 60.004}).status_code == 422
        assert client.post(route, json=entry | {"fuel": -1}).status_code == 422
        assert client.post(route, json=entry | {"expected_revision": None}).status_code == 422
        assert client.post(route, json=entry | {"shift_id": "101"}).status_code == 409
        assert client.post(route, json=entry | {"observed_at": report["day"] + " 23:59:59"}).status_code == 409
        entry["observed_at"] = report["as_of"]
        assert client.post(route, json=entry, headers={"Origin": "https://example.test"}).status_code == 403
        assert client.post(route, json=entry, headers={"Origin": "http://["}).status_code == 403
        saved = client.post(route, json=entry)
        assert saved.status_code == 200
        assert saved.json()["profit"] == -75.07
        retry = client.post(route, json=entry)
        assert retry.json()["expense_revision"] == 1
        assert client.post(route, json=entry | {"repair": 15.04}).status_code == 409
        legacy = client.post(route, json={
            "dataset": report["dataset"], "shift_id": report["shift_id"], "day": report["day"],
            "fuel": 100, "other": None,
        })
        assert legacy.json()["today_expense"]["repair"] == 15.03
        assert legacy.json()["cost"] == 115.03
        cleared = client.post(route, json=entry | {
            "operation_id": str(uuid4()), "expected_revision": legacy.json()["expense_revision"],
            **dict.fromkeys(EXPENSE_FIELDS),
        })
        assert cleared.json()["today_expense"] is None
        assert cleared.json()["expense_revision"] == 3

        reminder_uri = "/api/analytics/maintenance"
        reminder_id = uuid4()
        reminder = {"kind": "oil", "operation_id": str(reminder_id), "due_day": report["day"],
                    "storage_scope": report["storage_scope"]}
        assert client.post(reminder_uri, json=reminder | {"kind": "custom payload"}).status_code == 422
        added = client.post(reminder_uri, json=reminder)
        assert added.json() == {"items": [{"id": reminder_id.hex, "kind": "oil",
                                         "due_day": report["day"], "status": "due"}]}
        assert client.post(reminder_uri, json=reminder).json() == added.json()
        url = f"{reminder_uri}/{reminder_id.hex}/complete"
        assert client.post(url, json={"storage_scope": "0" * 64}).status_code == 409
        assert client.post(url).json()["items"][0]["status"] == "done"
        assert client.post(route, json=entry | {"operation_id": str(uuid4()), "expected_revision": 3}).status_code == 200
        client.cookies.clear()
        assert client.get(reminder_uri).json()["items"] == []
        assert client.get("/api/analytics").json()["today_expense"] is None
