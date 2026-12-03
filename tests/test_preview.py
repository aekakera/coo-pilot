import pytest
from fastapi.testclient import TestClient

from backend.drive_copilot import ai
from backend.drive_copilot.main import create_app
from backend.drive_copilot.preview import DemoAccess


def test_android_download_uses_configured_build(tmp_path, monkeypatch):
    with TestClient(create_app(tmp_path / "apk.sqlite", agent_provider=None)) as client:
        monkeypatch.delenv("DRIVE_ANDROID_APK_PATH", raising=False)
        fallback = client.get("/download/android", follow_redirects=False)
        assert fallback.status_code == 307
        assert fallback.headers["location"].endswith("/DriveCopilot.apk")
        apk = tmp_path / "DriveCopilot-current.apk"
        apk.write_bytes(b"fixture")
        monkeypatch.setenv("DRIVE_ANDROID_APK_PATH", str(apk))
        download = client.get("/download/android")
        assert download.content == b"fixture"
        assert download.headers["content-disposition"].endswith('"DriveCopilot-current.apk"')


def test_mobile_assistant_uses_isolated_session_and_caps_usage(tmp_path, monkeypatch):
    calls = []

    async def ask(text, *, read_shift, dialogue, report_errors):
        calls.append((text, dialogue))
        assert read_shift and report_errors
        return {"action": "compare_orders"}, None

    monkeypatch.setenv("GIGACHAT_AUTH_KEY", "test-only")
    monkeypatch.setattr(ai, "assistant_message", ask)
    app = create_app(tmp_path / "relay.sqlite", demo_only=True)
    with TestClient(DemoAccess(app, code=None), base_url="https://demo.test") as client:
        path = "/api/assistant/question"
        question = {"text": "Какая   поездка выгоднее?", "dialogue": [["Привет", "Здравствуйте"]]}
        assert client.post(path, json=question).status_code == 401
        assert client.get("/api/assistant/session").json() == {"configured": True}
        assert client.post(path, json=question | {"orders": []}).status_code == 422
        for _ in range(23):
            assert client.post(path, json=question).json() == {"action": "compare_orders", "answer": None}
        assert calls == [("Какая поездка выгоднее?", (("Привет", "Здравствуйте"),))] * 23
        assert client.post(path, json=question).status_code == 429


def test_public_preview_starts_independent_anonymous_sessions(tmp_path):
    address = "https://demo.test"
    preview = DemoAccess(create_app(tmp_path / "test.sqlite", demo_only=True), code=None)
    with TestClient(preview, base_url=address) as driver:
        ready = driver.get("/api/state")
        assert ready.status_code == 200
        assert ready.json()["shift"]["dataset"] == "demo"
        assert "HttpOnly" in ready.headers["set-cookie"]
        assert "Secure" in ready.headers["set-cookie"]
        assert driver.post("/api/profile", json={"min_fare": 450}).status_code == 200
        assert driver.get("/api/state").json()["profile"]["min_fare"] == 450

        visitor = TestClient(preview, base_url=address, cookies={"drive_session": "0" * 32})
        assert visitor.get("/api/state").json()["profile"]["min_fare"] == 0
        assert visitor.cookies["drive_access"] != driver.cookies["drive_access"]
        assert visitor.post("/api/import").status_code == 403
        assert visitor.post("/api/shift", json={"dataset": "0" * 32, "shift_id": "101"}).status_code == 404
        with visitor.websocket_connect("wss://demo.test/api/ws", headers={"origin": address}) as updates:
            assert updates.receive_json()["shift"]["dataset"] == "demo"


def test_protected_preview_still_requires_code(tmp_path):
    preview = DemoAccess(create_app(tmp_path / "test.sqlite", demo_only=True), code="protected-demo-test")
    with TestClient(preview, base_url="https://demo.test") as client:
        assert client.get("/api/state").status_code == 401
        assert client.post("/access", data={"code": "protected-demo-test"}, follow_redirects=False).status_code == 303
        assert client.get("/api/state").status_code == 200


def test_simulator_sends_microphone_check_to_gigachat(tmp_path, monkeypatch):
    async def answer(text, *, read_shift, dialogue):
        assert text == "Алло, меня слышно?"
        assert read_shift
        assert dialogue == ()
        return None, "Да, я вас слышу. Чем помочь?"

    monkeypatch.setenv("GIGACHAT_AUTH_KEY", "test-only")
    monkeypatch.setattr(ai, "assistant_message", answer)
    preview = DemoAccess(create_app(tmp_path / "test.sqlite", demo_only=True), code=None)
    with TestClient(preview, base_url="https://demo.test") as client:
        initial = client.get("/api/state").json()
        reply = client.post("/api/command", json={"text": "Алло, меня слышно?"}).json()
        assert reply["source"] == "gigachat"
        assert reply["speech"]["text"] == reply["text"] == "Да, я вас слышу. Чем помочь?"
        state = client.get("/api/state").json()
        assert [order["decision"] for order in state["orders"]] == [order["decision"] for order in initial["orders"]]
        monkeypatch.delenv("GIGACHAT_AUTH_KEY")
        question = client.post("/api/command", json={"text": "Почему небо голубое?"}).json()
        assert question["source"] == "unavailable"
        assert "GigaChat не подключён" in question["text"]


def test_gigachat_followups_keep_three_turns_in_the_current_demo_shift(tmp_path, monkeypatch):
    observed = []

    async def answer(text, *, read_shift, dialogue):
        observed.append(dialogue)
        return None, f"Ответ на вопрос: {text}"

    monkeypatch.setenv("GIGACHAT_AUTH_KEY", "test-only")
    monkeypatch.setattr(ai, "assistant_message", answer)
    address = "https://demo.test"
    preview = DemoAccess(create_app(tmp_path / "test.sqlite", demo_only=True), code=None)
    with TestClient(preview, base_url=address) as driver, TestClient(preview, base_url=address) as visitor:
        driver.get("/api/state")
        visitor.get("/api/state")
        questions = ["Почему небо голубое?", "А если вечером?", "И над морем?", "А в горах?", "И ночью?"]
        for question in questions:
            assert driver.post("/api/command", json={"text": question}).json()["source"] == "gigachat"
        assert observed[0] == ()
        assert observed[-1] == tuple((q, f"Ответ на вопрос: {q}") for q in questions[1:4])
        visitor.post("/api/command", json={"text": questions[0]}).raise_for_status()
        assert observed[-1] == ()
        driver.post("/api/playback", json={"action": "restart"}).raise_for_status()
        driver.post("/api/command", json={"text": questions[0]}).raise_for_status()
        assert observed[-1] == ()


def test_connected_demo_executes_standard_commands_without_a_model_request(tmp_path, monkeypatch):
    async def unexpected_provider(*args, **kwargs):
        pytest.fail("A standard command should not call GigaChat")

    monkeypatch.setenv("GIGACHAT_AUTH_KEY", "test-only")
    monkeypatch.setattr(ai, "assistant_message", unexpected_provider)
    monkeypatch.setattr(ai, "confirmed_reply", unexpected_provider)
    preview = DemoAccess(create_app(tmp_path / "test.sqlite", demo_only=True), code=None)
    with TestClient(preview, base_url="https://demo.test") as client:
        client.get("/api/state")
        reply = client.post("/api/command", json={"text": "Бери"}).json()
        assert reply["source"] == "rules"
        assert reply["speech"]["text"] == reply["text"] == "Ставка 540 рублей записана."
        state = client.get("/api/state").json()
        assert sum(order["decision"] == "bid" for order in state["orders"]) == 1


def test_public_preview_only_speaks_a_pending_reply_from_its_session(tmp_path, monkeypatch):
    async def synthesize(text, lang="ru"):
        assert lang == "ru"
        return b"test-audio"

    monkeypatch.setattr(ai, "synthesize", synthesize)
    address = "https://demo.test"
    preview = DemoAccess(create_app(tmp_path / "test.sqlite", demo_only=True), code=None)
    with TestClient(preview, base_url=address) as driver:
        driver.get("/api/state")
        assert driver.post("/api/tts", json={"text": "Произвольный текст"}).status_code == 404
        command = driver.post("/api/command", json={"text": "Где больше заказов?"}).json()
        assert command["speech"]
        phrase = {"text": command["text"]}
        reply = driver.post("/api/tts", json=phrase)
        assert reply.status_code == 200
        assert reply.headers["content-type"] == "audio/wav"
        visitor = TestClient(preview, base_url=address)
        visitor.get("/api/state")
        assert visitor.post("/api/tts", json=phrase).status_code == 404
