import json
import random
from datetime import timedelta

import pytest

from backend.drive_copilot.agent_world import AgentWorld, AgentWorldError
from backend.drive_copilot.data import ROOT, Store
from backend.drive_copilot.demo_scene import SceneRun
from backend.drive_copilot.rules import Rules
from backend.drive_copilot.simulator import Replay


@pytest.fixture
def replay(tmp_path):
    store = Store(tmp_path / "agent-world.sqlite")
    store.import_data(ROOT / "data" / "demo", "Sample", demo=True)
    return Replay(store, Rules(), "driver", store.select_shift("demo", "101"))


@pytest.fixture
def clocked_scene(replay):
    now = [0]
    replay.scene = SceneRun(clock=lambda: now[0], rng=random.Random(1))
    return AgentWorld(replay, "scene", "editor"), now


def at(replay, seconds):
    replay.now = replay.start + timedelta(seconds=seconds)


def synthetic_event(**changes):
    return {"from_zone": "12", "to_zone": "17", "fare": 515, "pickup_m": 450,
            "trip_m": 2700, "trip_s": 750, **changes}


@pytest.mark.parametrize("scope", ["scene", "replay"])
def test_real_shift_is_blocked_before_inspecting_its_context(scope):
    class PrivateReplay:
        shift = {"demo": False}

        def __getattr__(self, _):
            pytest.fail("The agent inspected a private shift")

    with pytest.raises(AgentWorldError):
        AgentWorld(PrivateReplay(), scope, "assistant")


def test_replay_context_uses_only_visible_and_trusted_fields(replay):
    world = AgentWorld(replay, "replay", "orders", "1250")
    initial = world.snapshot()
    assert initial["zone"] == "12"
    assert initial["order_id"] is None
    assert not initial["notifications"]
    assert initial["stats"]["earnings"] is None
    assert {order["order_id"] for order in initial["orders"]} == {"1247", "1248", "1249"}
    order = next(row for row in initial["orders"] if row["order_id"] == "1247")
    assert order["fare"] == 540
    assert order["metric_kinds"]["fare"] == "known"
    assert order["metric_kinds"]["net_hour"] == "estimate"
    assert set(order) == {"order_id", "fare", "pickup_m", "trip_m", "trip_s", "pickup_s", "net_km", "net_hour",
                          "profit", "to_zone", "source", "profile_eligible", "decision", "metric_kinds"}

    at(replay, 14)
    current = world.snapshot()
    assert current["order_id"] == "1250"
    assert [row["order_id"] for row in current["notifications"]] == ["1250"]
    at(replay, 22)
    assert not world.snapshot()["notifications"]
    assert world.snapshot()["order_id"] is None


def test_replay_quote_is_rechecked_and_acceptance_has_no_synthetic_log(replay):
    world = AgentWorld(replay, "replay", "orders", "1247")
    quote = next(order for order in world.orders() if order["order_id"] == "1247")
    at(replay, 15)
    assert not world.execute("accept_order", {}, expected_order=quote)["ok"]
    assert replay.decisions == {}
    quote = next(order for order in world.orders() if order["order_id"] == "1247")
    result = world.execute("accept_order", {}, expected_order=quote | {"remaining_s": 20})
    assert result["ok"] and result["fare"] == result["bid"] == 540
    assert not world.execute("accept_order", {})["ok"]
    assert replay.history == []
    at(replay, 707)
    assert world.snapshot()["stats"] == {"completed": 0, "earnings": None}
    assert world.completed_orders() == []
    at(replay, 708)
    assert world.snapshot()["stats"] == {"completed": 1, "earnings": 540}
    assert world.completed_orders()[0]["order_id"] == "1247"


def test_replay_bid_decline_and_playback_update_existing_state(replay):
    world = AgentWorld(replay, "replay", "orders")
    assert not world.execute("bid_order", {"order_id": "1247", "fare": True})["ok"]
    assert world.execute("bid_order", {"order_id": "1247", "fare": 555})["ok"]
    assert world.execute("decline_order", {"order_id": "1248"})["ok"]
    assert replay.decisions == {"1247": 555} and replay.dismissed == {"1248"}
    assert world.execute("set_driver_status", {"status": "online"})["ok"] and replay.playing
    assert world.execute("pause_simulation", {})["ok"] and not replay.playing
    assert not world.execute("stop_simulation", {})["ok"]


def test_scene_pause_and_resume_freeze_scheduled_arrivals_and_trip(clocked_scene):
    world, now = clocked_scene
    scene = world.scene
    config = scene.config.export()
    config["orders"] = [config["orders"][0] | {"at_s": 0}, config["orders"][1] | {"at_s": 15}]
    scene.update(scene.revision, config)
    assert world.execute("start_simulation", {})["ok"]
    token = world.token
    accepted = world.orders()[0]
    assert world.execute("accept_order", {"order_id": accepted["order_id"]}, expected_order=accepted)["ok"]
    now[0] = 10
    assert world.execute("pause_simulation", {})["ok"]
    now[0] = 1000
    paused = world.snapshot()
    assert paused["simulation"] == {"state": "paused", "running": False, "paused": True, "elapsed_s": 10}
    assert paused["trip"]["remaining_s"] == 50 and paused["orders"] == []
    assert paused["stats"] == {"completed": 0, "earnings": 0}

    assert world.execute("set_driver_status", {"status": "online"})["ok"]
    assert world.token == token
    now[0] = 1005
    assert len(world.orders()) == 1
    assert world.snapshot()["trip"]["remaining_s"] == 45
    now[0] = 1050
    assert world.snapshot()["trip"] is None
    assert world.snapshot()["stats"] == {"completed": 1, "earnings": accepted["fare"]}

    order_id = world.execute("trigger_scene_event", {"event_id": 1})["order_id"]
    assert world.execute("accept_order", {"order_id": order_id})["ok"]
    assert world.execute("stop_simulation", {})["ok"]
    now[0] = 2000
    stopped = world.snapshot()
    assert stopped["simulation"]["state"] == "stopped" and not stopped["orders"]
    assert stopped["trip"] is None
    assert stopped["stats"] == {"completed": 1, "earnings": accepted["fare"]}
    assert world.execute("start_simulation", {})["ok"]
    assert world.token != token and world.snapshot()["stats"]["earnings"] == 0


def test_scene_rejects_an_edited_quote_and_keeps_a_failed_resume_paused(clocked_scene):
    world, now = clocked_scene
    assert world.execute("start_simulation", {})["ok"]
    token = world.token
    offer_id = world.execute("trigger_scene_event", {"event_id": 1})["order_id"]
    original = world.orders()[0]
    config = world.scene.config.export()
    config["orders"][0]["price"] = 650
    world.scene.update(world.scene.revision, config)
    assert not world.execute("accept_order", {"order_id": offer_id}, expected_order=original)["ok"]
    assert world.scene.trip is None and world.orders()[0]["fare"] == 650

    now[0] = 90
    assert world.execute("pause_simulation", {})["ok"]
    assert world.execute("update_scene", {"duration_s": 60})["ok"]
    assert not world.execute("start_simulation", {})["ok"]
    assert world.token == token and world.snapshot()["simulation"]["paused"]


def test_event_metadata_and_clipboard_are_separate_from_model_context(clocked_scene):
    world, now = clocked_scene
    scene = world.scene
    config = scene.config.export()
    config.update(arrival_min_s=120, arrival_max_s=120)
    config["orders"][1].update(at_s=30, pickup="Локальная метка", destination="Локальная остановка")
    scene.update(scene.revision, config)
    assert world.execute("start_simulation", {})["ok"]
    initial = world.scene_details()
    assert "event_count" not in initial and initial["observed_event_ids"] == []
    assert "orders" not in initial["config"]
    assert world.execute("generate_scene_prompt", {}) == {
        "ok": True, "text": "Промпт готов к копированию.", "clipboard_ready": True,
    }
    assert world.effects[0]["name"] == "copy_prompt"
    assert "Локальная метка" in world.effects[0]["text"]
    now[0] = 30
    assert 2 in world.scene_details()["observed_event_ids"]
    snapshot = world.snapshot()
    offer = next(row for row in snapshot["orders"] if row["fare"] == 690)
    assert offer["to_zone"] is None
    blob = json.dumps(snapshot, ensure_ascii=False)
    assert "Локальная" not in blob and "destination_lat" not in blob


def test_create_and_trigger_require_capacity_before_changing_config(clocked_scene):
    world, _ = clocked_scene
    start = world.scene_details()
    assert not world.execute("create_scene_event", synthetic_event(trigger=True))["ok"]
    assert world.scene_details() == start
    assert world.execute("start_simulation", {})["ok"]
    assert world.execute("update_scene", {"config": {"max_offers": 1}, "revision": 0})["ok"]
    assert world.execute("trigger_scene_event", {"event_id": 1})["ok"]
    full = world.scene_details()
    assert not world.execute("create_scene_event", synthetic_event(trigger=True))["ok"]
    assert world.scene_details() == full

    assert world.execute("update_scene", {"max_offers": 2, "revision": 1})["ok"]
    assert not world.execute("update_scene", {"max_offers": 3, "revision": 1})["ok"]
    added = world.execute("create_scene_event", synthetic_event(trigger=True, revision=2))
    assert added["ok"] and added["revision"] == 3
    created = next(order for order in world.orders() if order["order_id"] == added["order_id"])
    assert created["fare"] == 515 and created["to_zone"] == "17"
    assert not world.execute("bid_order", {"order_id": added["order_id"], "fare": 600})["ok"]
    assert world.execute("decline_order", {"order_id": added["order_id"]})["ok"]
    assert not world.execute("decline_order", {"order_id": added["order_id"]})["ok"]
