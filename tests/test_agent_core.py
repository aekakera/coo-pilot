import asyncio
import json
import threading
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from drive_copilot import ai
from drive_copilot.agent_policy import AgentRules
from drive_copilot.agent_provider import AgentCompletion, AgentProviderError, ToolCall
from drive_copilot.main import create_app
from drive_copilot.preview import DemoAccess


class Model:
    model = "test-fixture-model"
    supports_streaming = False

    def __init__(self, respond):
        self.respond = respond

    async def close(self):
        pass

    async def complete(self, messages, tools, **kwargs):
        result = self.respond(messages, tools)
        if asyncio.iscoroutine(result):
            return await result
        return result


def call(name, arguments=None):
    call_id = uuid4().hex
    arguments = arguments or {}
    return AgentCompletion(None, (ToolCall(call_id, name, arguments),), Model.model, {
        "role": "assistant", "content": "", "tool_calls": [{"id": call_id, "type": "function",
         "function": {"name": name, "arguments": json.dumps(arguments)}}],
    })


def answer(text):
    return AgentCompletion(text, (), Model.model, {"role": "assistant", "content": text})


@pytest.fixture(autouse=True)
def quiet_warmup(monkeypatch):
    async def idle():
        return None

    monkeypatch.setattr(ai, "prewarm", idle)


def run(client, text, *, scope="replay", order_id=None, turn_id=None, stream=False, real_ts=None, language="auto"):
    result = client.post("/api/agent/run", json={
        "turn_id": turn_id or uuid4().hex, "text": text, "scope": scope, "order_id": order_id, "real_ts": real_ts,
        "language": language,
    }, headers={"Accept": "text/event-stream"} if stream else {})
    assert result.status_code == 200, result.text
    if not stream:
        return result.json()
    items = [json.loads(line[6:]) for line in result.text.splitlines() if line.startswith("data: ")]
    assert items[-1]["type"] == "result", items
    return items


def decision(client, pending, accept=True):
    return client.post("/api/agent/decision", json={"confirmation_id": pending["id"], "accept": accept})


def scene_start(client):
    assert client.post("/api/scene/start").is_success
    return client.post("/api/scene/editor/trigger", json={"event_id": 1}).json()["scene"]["offers"][0]["order_id"]


def timed_scene(app, client, clock):
    client.get("/api/state").raise_for_status()
    app.state.agent.resolve(client.cookies["drive_session"]).scene.clock = lambda: clock[0]
    editor = client.get("/api/scene/editor").json()
    editor["config"].update(offer_ttl_s=5, arrival_min_s=60, arrival_max_s=60)
    client.post("/api/scene/editor", json={"revision": editor["revision"], "config": editor["config"]}).raise_for_status()
    return scene_start(client)


def test_slow_model_cannot_offer_a_confirmation_for_an_expired_order(tmp_path):
    clock = [100.0]
    expired = None

    def respond(messages, tools):
        if messages[-1]["role"] == "user":
            assert expired in messages[0]["content"]
            clock[0] += 6
            return call("accept_order", {"order_id": expired})
        result = json.loads(messages[-1]["content"])
        assert result["code"] == "stale_order"
        return answer("Предложил подтвердить заказ.")

    app = create_app(tmp_path / "slow-model.db", agent_provider=Model(respond))
    with TestClient(app) as client:
        expired = timed_scene(app, client, clock)
        client.post("/api/agent/settings", json={"mode": "confirm", "scope": "scene"}).raise_for_status()
        turn = run(client, "Выбери вариант с доходом повыше и возьми его", scope="scene", order_id=expired)
        assert turn["text"] == "Заказ уже недоступен."
        assert turn["agent"]["pending"] is None and turn["scene"]["trip"] is None


@pytest.mark.parametrize("expires_during_answer", [False, True])
def test_direct_model_advice_stays_bound_to_the_initial_order(tmp_path, expires_during_answer):
    clock = [100.0]
    calls = []
    order_id = None
    advice = "Берите этот заказ за 540 ₽."
    stale = "Заказы изменились. Проверьте ленту."

    def respond(messages, tools):
        calls.append(messages[-1]["content"])
        assert order_id in messages[0]["content"]
        if expires_during_answer:
            clock[0] += 6
        return answer(advice)

    app = create_app(tmp_path / "direct-advice.db", agent_provider=Model(respond))
    with TestClient(app) as client:
        order_id = timed_scene(app, client, clock)
        turn_id = uuid4().hex
        question = "Какие доводы за и против предложения в ленте?"
        first = run(client, question, scope="scene", turn_id=turn_id)
        if expires_during_answer:
            assert (first["source"], first["text"]) == ("rules", stale)
            assert first["speech"]["text"] == stale
        else:
            assert (first["source"], first["text"]) == ("gigachat", advice)
            speech_id = first["speech"]["id"]
            assert client.post(f"/api/speech/{speech_id}/check").json()["valid"]
            fresh = run(client, question, scope="scene", turn_id=turn_id)
            assert fresh["text"] == advice and fresh["speech"] is None
            clock[0] += 6
            assert not client.post(f"/api/speech/{speech_id}/check").json()["valid"]

        current = client.post("/api/scene/editor/trigger", json={"event_id": 2}).json()["scene"]
        assert len(current["offers"]) == 1 and current["offers"][0]["order_id"] != order_id
        for _ in range(2):
            duplicate = run(client, question, scope="scene", turn_id=turn_id)
            assert (duplicate["source"], duplicate["text"]) == ("rules", stale)
            assert duplicate["speech"] is None and duplicate["effects"] == []
            assert duplicate["agent"]["pending"] is None and duplicate["scene"]["trip"] is None
        assert calls == [question]


def test_expired_explicit_order_never_retargets_or_plays_its_recommendation(tmp_path):
    clock = [100.0]
    app = create_app(tmp_path / "stale-voice.db", agent_provider=None)
    with TestClient(app) as client:
        expired = timed_scene(app, client, clock)
        client.post("/api/agent/settings", json={"mode": "confirm", "scope": "scene"}).raise_for_status()
        comparison = run(client, "Сравни заказы", scope="scene")
        speech_id = comparison["speech"]["id"]
        assert client.post(f"/api/speech/{speech_id}/check").json()["valid"]
        clock[0] += 6
        current = client.post("/api/scene/editor/trigger", json={"event_id": 2}).json()["scene"]
        assert len(current["offers"]) == 1 and current["offers"][0]["order_id"] != expired
        assert not client.post(f"/api/speech/{speech_id}/check").json()["valid"]
        result = run(client, "Прими заказ", scope="scene", order_id=expired)
        assert result["text"] == "Заказ уже недоступен."
        assert result["agent"]["pending"] is None and result["scene"]["trip"] is None
        reply = client.post("/api/scene/command", json={"text": "Повтори заказ", "order_id": expired}).json()
        assert reply["text"] == "Заказ уже недоступен."


def test_model_plans_reads_and_confirms_against_real_order_state(tmp_path):
    observed = {}

    def respond(messages, tools):
        assert not any(token in messages[0]["content"] for token in ("created_ts", "won", "pickup_lat"))
        if messages[-1]["role"] == "user":
            assert "accept_order" in {tool["function"]["name"] for tool in tools}
            return call("get_incoming_orders")
        payload = json.loads(messages[-1]["content"])
        observed.update(payload["orders"][0])
        return call("accept_order", {"order_id": observed["order_id"]})

    app = create_app(tmp_path / "workflow.db", demo_only=True, agent_provider=Model(respond))
    with TestClient(app) as client:
        assert client.post("/api/agent/settings", json={"mode": "confirm"}).is_success
        turn_id = uuid4().hex
        text = "Выбери вариант с доходом повыше и возьми его"
        stream = run(client, text, stream=True, turn_id=turn_id)
        assert [x["phase"] for x in stream if x["type"] == "phase"][:3] == ["planning", "executing", "verifying"]
        result = stream[-1]["result"]
        assert result["source"] == "gigachat"
        assert result["agent"]["phase"] == "awaiting_confirmation"
        assert result["agent"]["pending"]["summary"].endswith(f"{observed['fare']} ₽")
        assert all(not x["decision"] for x in result["state"]["orders"])
        assert run(client, text, turn_id=turn_id)["speech"] is None
        pending = result["agent"]["pending"]
        confirmed = decision(client, pending)
        assert confirmed.is_success
        confirmed = confirmed.json()
        assert any(row["status"] == "verified" for row in confirmed["agent"]["activity"])
        visible = confirmed["state"]["orders"] + confirmed["state"]["notifications"]
        assert any(x["order_id"] == observed["order_id"] and x["decision"] == "bid" for x in visible)
        assert decision(client, pending).status_code == 409
        assert run(client, text, turn_id=turn_id)["speech"] is None
        speech_id = confirmed["speech"]["id"]
        assert client.post(f"/api/speech/{speech_id}/check").json()["valid"]
        stamp = datetime.now(UTC).isoformat(timespec="milliseconds")
        assert client.post(f"/api/speech/{speech_id}/start", json={"real_ts": stamp}).json()["recorded"]
        csv = client.get("/api/log.csv").content.decode("utf-8-sig")
        assert csv.splitlines()[0] == "ts,speaker,order_id,action,bid,text,real_ts"
        assert observed["order_id"] in csv


def test_confirmation_is_scoped_and_rejects_repriced_scene_order(tmp_path):
    with TestClient(create_app(tmp_path / "quote.db", agent_provider=None)) as client:
        order_id = scene_start(client)
        client.post("/api/agent/settings", json={"mode": "confirm", "scope": "scene"}).raise_for_status()
        original = run(client, "Копилот, прими этот заказ", scope="scene", order_id=order_id)
        pending = original["agent"]["pending"]
        assert client.get("/api/agent?scope=replay").json()["pending"] is None
        assert client.get("/api/agent?scope=scene").json()["pending"]["id"] == pending["id"]
        edit = client.get("/api/scene/editor").json()
        edit["config"]["orders"][0]["price"] += 200
        client.post("/api/scene/editor", json={"revision": edit["revision"], "config": edit["config"]}).raise_for_status()
        after = decision(client, pending).json()
        assert after["scene"]["trip"] is None
        assert after["agent"]["activity"][0]["status"] == "failed"
        assert "изменились" in after["text"]
        pending = run(client, "Прими заказ", scope="scene", order_id=order_id)["agent"]["pending"]
        assert decision(client, pending, False).json()["scene"]["trip"] is None


def test_autonomy_enforces_rules_disarms_and_never_touches_other_scope(tmp_path):
    app = create_app(tmp_path / "watch.db", agent_provider=None)
    with TestClient(app) as client:
        assert client.post("/api/agent/settings", json={"mode": "autonomous"}).status_code == 422
        client.post("/api/scene/start").raise_for_status()
        client.post("/api/agent/settings", json={"mode": "autonomous", "scope": "scene",
                                                "rules": {"min_fare": 600, "auto_decline": True}}).raise_for_status()
        client.post("/api/scene/editor/trigger", json={"event_id": 1}).raise_for_status()
        app.state.agent.monitor()
        assert client.get("/api/scene").json()["offers"] == []
        client.post("/api/scene/editor/trigger", json={"event_id": 2}).raise_for_status()
        app.state.agent.monitor()
        trip = client.get("/api/scene").json()["trip"]
        assert trip["order"]["price"] == 690
        app.state.agent.monitor()
        assert client.get("/api/scene").json()["trip"]["order"]["order_id"] == trip["order"]["order_id"]
        assert not any(o["decision"] for o in client.get("/api/state").json()["orders"])
        stop = client.post("/api/agent/cancel", json={"stop": True}).json()
        assert (stop["enabled"], stop["mode"], stop["phase"]) == (False, "manual", "stopped")
        client.post("/api/scene/editor/reset", json={"start": True}).raise_for_status()
        client.post("/api/scene/editor/trigger", json={"event_id": 2}).raise_for_status()
        app.state.agent.monitor()
        assert client.get("/api/scene").json()["trip"] is None


def test_notice_deduplicates_visible_order(tmp_path):
    app = create_app(tmp_path / "notice.db", agent_provider=None)
    with TestClient(app) as client:
        scene_start(client)
        client.get("/api/agent?scope=scene").raise_for_status()
        app.state.agent.monitor()
        first = client.get("/api/agent?scope=scene").json()["notice"]
        assert first and "540" in first["text"]
        app.state.agent.monitor()
        assert client.get("/api/agent?scope=scene").json()["notice"] == first


def test_opt_in_settings_persist_without_arming_or_sharing_sessions(tmp_path):
    path = tmp_path / "memory.db"
    with TestClient(create_app(path, agent_provider=None)) as client:
        state = client.post("/api/agent/settings", json={
            "mode": "autonomous", "rules": {"min_fare": 777}, "remember": True}).json()
        assert state["mode"] == "autonomous"
        key = client.cookies.get("drive_session")
    with TestClient(create_app(path, agent_provider=None)) as other:
        isolated = other.get("/api/agent").json()
        assert isolated["rules"]["min_fare"] is None
        other.cookies.set("drive_session", key, domain="testserver.local", path="/")
        remembered = other.get("/api/agent").json()
        assert remembered["rules"]["min_fare"] == 777
        assert remembered["mode"] == "manual"
        forgotten = other.post("/api/agent/settings", json={"clear_memory": True}).json()
        assert not forgotten["remember"] and forgotten["rules"]["min_fare"] is None


def test_cancel_specific_turn_revokes_confirmation_after_response(tmp_path):
    with TestClient(create_app(tmp_path / "turn-cancel.db", agent_provider=None)) as client:
        order_id = scene_start(client)
        client.post("/api/agent/settings", json={"mode": "confirm", "scope": "scene"}).raise_for_status()
        turn_id = uuid4().hex
        pending = run(client, "Прими заказ", scope="scene", order_id=order_id, turn_id=turn_id)["agent"]["pending"]
        client.post("/api/agent/cancel", json={"turn_id": uuid4().hex}).raise_for_status()
        assert client.get("/api/agent?scope=scene").json()["pending"]["id"] == pending["id"]
        client.post("/api/agent/cancel", json={"turn_id": turn_id}).raise_for_status()
        assert decision(client, pending).status_code == 409
        assert client.get("/api/scene").json()["trip"] is None


def test_old_request_and_permission_do_not_follow_new_run(tmp_path):
    app = create_app(tmp_path / "new-run.db", agent_provider=None)
    with TestClient(app) as client:
        scene_start(client)
        client.post("/api/agent/settings", json={"mode": "autonomous", "scope": "scene",
                                                "rules": {"min_fare": 500}}).raise_for_status()
        turn_id = uuid4().hex
        text = "Сколько я заработал?"
        run(client, text, scope="scene", turn_id=turn_id)
        client.post("/api/scene/editor/reset", json={"start": True}).raise_for_status()
        same_id = client.post("/api/agent/run", json={"text": text, "turn_id": turn_id, "scope": "scene"})
        assert same_id.status_code == 409
        order_id = client.post("/api/scene/editor/trigger", json={"event_id": 1}).json()["scene"]["offers"][0]["order_id"]
        result = run(client, "Бери заказ", scope="scene", order_id=order_id)
        assert result["agent"]["mode"] == "manual" and result["scene"]["trip"] is None


def test_unknown_policy_metrics_are_distinct_from_failed_thresholds():
    rules = AgentRules(min_fare=600, min_net_per_hour=300)
    assert rules.assess({"fare": 500}) == {
        "eligible": False, "failed": ["Цена ниже порога"], "unknown": ["net_hour"],
    }


def test_client_effects_wait_for_ack_and_are_not_repeated(tmp_path):
    provider = Model(lambda messages, tools: (
        call("navigate_to_screen", {"screen": "history"}) if messages[-1]["role"] == "user" else answer("Открыл.")))
    with TestClient(create_app(tmp_path / "interface.db", agent_provider=provider)) as client:
        turn_id = uuid4().hex
        first = run(client, "Где увидеть прошлые поездки?", turn_id=turn_id)
        effect, = first["effects"]
        assert effect["name"] == "navigate" and effect["screen"] == "history"
        assert first["agent"]["activity"][0]["status"] == "pending"
        assert not run(client, "Где увидеть прошлые поездки?", turn_id=turn_id)["effects"]
        ack = client.post("/api/agent/effect", json={"id": effect["id"], "applied": True}).json()
        assert ack["activity"][0]["status"] == "verified"
        assert client.post("/api/agent/effect", json={"id": effect["id"], "applied": True}).status_code == 409


def test_local_route_and_scene_prompt_use_existing_client_actions(tmp_path):
    with TestClient(create_app(tmp_path / "shortcuts.db", agent_provider=None)) as client:
        order_id = scene_start(client)
        route = run(client, "Покажи маршрут", scope="scene", order_id=order_id)
        assert route["source"] == "rules"
        assert route["effects"][0]["name"] == "show_route"
        scene = client.get("/api/scene/editor").json()
        scene["config"]["trip_s"] = 75
        client.post("/api/scene/editor", json={"revision": scene["revision"], "config": scene["config"]}).raise_for_status()
        prompt = run(client, "Скопируй промпт", scope="scene")["effects"][0]
        assert prompt["name"] == "copy_prompt"
        assert '"стало": 75' in prompt["text"]


def test_bad_calls_and_provider_failure_cannot_change_orders(tmp_path):
    def respond(messages, tools):
        if messages[-1]["role"] == "tool":
            assert json.loads(messages[-1]["content"])["code"] == "invalid_arguments"
            raise AgentProviderError("unavailable")
        return call("accept_order", {"order_id": "unseen", "fare": True})

    with TestClient(create_app(tmp_path / "failure.db", agent_provider=Model(respond))) as client:
        client.post("/api/agent/settings", json={"mode": "confirm"}).raise_for_status()
        result = run(client, "Найди мне подходящий рейс и сразу возьми его")
        assert result["agent"]["phase"] == "offline"
        assert result["source"] == "unavailable"
        assert all(not row["decision"] for row in result["state"]["orders"])
        assert result["speech"] is None and result["agent"]["pending"] is None


def test_emergency_stop_interrupts_in_flight_provider_and_rejects_late_tool(tmp_path):
    started, cancelled = threading.Event(), threading.Event()

    async def respond(messages, tools):
        started.set()
        try:
            await asyncio.sleep(15)
        except asyncio.CancelledError:
            cancelled.set()
            return call("accept_order", {"order_id": "1"})

    with TestClient(create_app(tmp_path / "cancel.db", agent_provider=Model(respond))) as client:
        client.get("/api/agent").raise_for_status()
        turn_id = uuid4().hex
        with ThreadPoolExecutor(max_workers=1) as pool:
            active = pool.submit(client.post, "/api/agent/run",
                                 json={"text": "Возьмись за подходящий заказ", "turn_id": turn_id},
                                 headers={"Accept": "text/event-stream"})
            assert started.wait(3)
            client.post("/api/agent/cancel", json={"stop": True}).raise_for_status()
            assert cancelled.wait(3)
            assert '"type": "error"' in active.result(timeout=3).text
        assert not client.get("/api/agent").json()["pending"]
        assert all(not o["decision"] for o in client.get("/api/state").json()["orders"])


@pytest.mark.parametrize("claim", ["Заказ принят.", "Я уже взял этот заказ."])
def test_android_synthetic_proposal_is_bound_to_stage_and_contains_no_raw_facts(tmp_path, claim):
    def respond(messages, tools):
        assert "private driver note" not in messages[0]["content"]
        assert "local-order" not in messages[0]["content"]
        if tools:
            return call("prepare_driver_action", {"name": "bid", "price": 540})
        return answer(claim)

    with TestClient(create_app(tmp_path / "native.db", agent_provider=Model(respond))) as client:
        body = {"text": "Поторгуйся", "facts": "private driver note", "state": {
            "simulated": True, "stage": "OFFERED", "online": True, "order_id": "local-order", "fare": 490}}
        result = client.post("/api/coo/question", json=body).json()
        assert result["action"] == {"name": "bid", "price": 540}
        assert "Подтвердите" in result["answer"]
        body["state"]["simulated"] = False
        result = client.post("/api/coo/question", json=body).json()
        assert "action" not in result and "не подтверждено" in result["answer"]


def test_public_preview_refuses_metered_agent_and_cross_site_writes(tmp_path):
    app = create_app(tmp_path / "preview.db", demo_only=True, agent_provider=None)
    with TestClient(DemoAccess(app, None), base_url="https://testserver") as client:
        assert client.get("/api/agent/status").status_code == 401
        client.get("/api/state").raise_for_status()
        assert client.get("/api/agent").status_code == 403
        assert client.get("/api/agent/status").json()["code"] == "unconfigured"
    app = create_app(tmp_path / "private.db", agent_provider=None)
    with TestClient(app) as client:
        assert client.post("/api/agent/settings", json={"mode": "confirm"},
                           headers={"Origin": "https://other.invalid"}).status_code == 403
        assert client.post("/api/agent/settings", json={"mode": "confirm"},
                           headers={"Origin": "http://["}).status_code == 403
        assert client.post("/api/coo/question", json={"text": "Эҕэрдэ"},
                           headers={"Origin": "https://other.invalid"}).status_code == 403


def test_sakha_mixed_command_has_local_confirmation_and_no_russian_audio(tmp_path):
    with TestClient(create_app(tmp_path / "sah.db", agent_provider=None)) as client:
        order_id = scene_start(client)
        client.post("/api/agent/settings", json={"mode": "confirm", "scope": "scene"}).raise_for_status()
        proposed = run(client, "Заказ ыл", language="ru", scope="scene", order_id=order_id)
        assert proposed["language"] == "sah" and not proposed["speech"]
        assert proposed["scene"]["trip"] is None
        assert proposed["agent"]["pending"] is not None
        confirmed = run(client, "Сөп", scope="scene")
        assert confirmed["language"] == "sah" and not confirmed["speech"]
        assert confirmed["scene"]["trip"]["order"]["order_id"] == order_id
        assert not confirmed["agent"]["pending"]


def test_finance_tool_is_grounded_and_dialogue_survives_language_switch(tmp_path):
    def respond(messages, tools):
        if messages[-1]["role"] == "tool":
            report = json.loads(messages[-1]["content"])["report"]
            assert report["period"] == "week"
            assert report["expenses"]["fuel"] == 10.51
            assert "driver_id" not in report and "orders" not in report and "storage_scope" not in report
            return answer("Топливо за неделю — 10,51 ₽.")
        if "Күннээҕи дохуот" in messages[-1]["content"]:
            assert "Отвечай кратко на саха тыла" in messages[0]["content"]
            assert "Топливо за неделю — 10,51 ₽." in [message["content"] for message in messages]
            return answer("Үчүгэй.")
        return call("get_financial_report", {"period": "week"})

    with TestClient(create_app(tmp_path / "tool-finance.db", agent_provider=Model(respond))) as client:
        state = client.get("/api/state").json()
        client.post("/api/analytics/expenses", json={
            "shift_id": state["shift"]["shift_id"], "dataset": "demo", "day": state["now"][:10], "fuel": 10.51,
        }).raise_for_status()
        russian = run(client, "Какие расходы на топливо за неделю?")
        assert russian["text"] == "Топливо за неделю — 10,51 ₽."
        sakha = run(client, "Күннээҕи дохуот туһунан ыйытыы", language="sah")
        assert sakha["language"] == "sah" and sakha["source"] == "gigachat"
        assert not sakha["speech"]


def test_explicit_translation_cannot_execute_tools_or_see_order_context(tmp_path):
    def respond(messages, tools):
        assert not tools
        assert len(messages) == 2 and "orders" not in messages[0]["content"]
        assert "480 ₽" in messages[-1]["content"]
        return call("accept_order", {"order_id": "also-not-a-permission"})

    with TestClient(create_app(tmp_path / "translation.db", agent_provider=Model(respond))) as client:
        client.post("/api/agent/settings", json={"mode": "confirm"}).raise_for_status()
        result = run(client, "Переведи на якутский: «Прими заказ за 480 ₽».")
        assert result["source"] == "unavailable" and not result["agent"]["pending"]
        assert not any(order["decision"] for order in result["state"]["orders"])


def test_native_assistant_masks_contact_and_card_and_disables_sakha_voice(tmp_path, monkeypatch):
    monkeypatch.setenv("FISH_API_KEY", "fixture-not-used")

    def respond(messages, tools):
        for message in messages:
            assert "999" not in message["content"] and "5555" not in message["content"]
        return answer("Ыйытыыны өйдөөдүм.")

    with TestClient(create_app(tmp_path / "native-sah.db", agent_provider=Model(respond))) as client:
        assert client.get("/api/agent/status").json()["status"] == "unconfigured"
        response = client.post("/api/coo/question", json={
            "text": "Эҕэрдэ! +7 999 123-45-67", "dialogue": [["Платёж 5555 1111 2222 3333", "Суох"]],
        }).json()
        assert response["language"] == "sah" and not response["voice"]
        assert client.post("/api/coo/voice", json={"text": "Эҕэрдэ", "language": "sah"}).status_code == 422


def test_sakha_financial_summary_keeps_currency_from_application(tmp_path):
    def respond(messages, tools):
        if messages[-1]["role"] == "tool":
            return answer("450 суола.")
        return call("get_financial_report", {"period": "day"})

    with TestClient(create_app(tmp_path / "sakha-finance.db", agent_provider=Model(respond))) as client:
        state = client.get("/api/state").json()
        client.post("/api/analytics/expenses", json={
            "shift_id": state["shift"]["shift_id"], "dataset": "demo", "day": state["now"][:10], "fuel": 16.75,
        }).raise_for_status()
        result = run(client, "Бүгүн ороскуот хас буолла?", language="sah")
        assert "Ороскуот 16,75 ₽" in result["text"]
        assert "450" not in result["text"]
