import asyncio
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest
from fastapi.testclient import TestClient

from backend.drive_copilot import ai, coo_pilot
from backend.drive_copilot.agent_provider import AgentCompletion, GigaChatProvider
from backend.drive_copilot.main import create_app
from backend.drive_copilot.preview import DemoAccess, create_preview


def test_coo_pilot_addresses_new_topic_without_sending_shift_history_to_qwen(monkeypatch):
    monkeypatch.setenv("COO_QWEN_API_KEY", "fake-test-key")
    answer = AsyncMock(return_value="Всё хорошо, готов помочь.")
    monkeypatch.setattr(ai, "driver_answer", answer)
    monkeypatch.setattr(ai, "general_questions_available", lambda: True)
    facts = "300 ₽ за 13 минут"
    previous = ("Стоит ли взять этот заказ?", "Подача рядом.")
    question = coo_pilot.Question(text="что как дела", facts=facts, dialogue=[previous])

    result = asyncio.run(coo_pilot.question(question))

    messages = answer.await_args.args[0]
    assert result["provider"] == "Qwen"
    assert messages[-1] == {"role": "user", "content": question.text}
    assert all(facts not in item["content"] and previous[0] not in item["content"] for item in messages)

    result = asyncio.run(coo_pilot.question(coo_pilot.Question(text=previous[0], facts=facts)))

    assert result["provider"] == "GigaChat"
    assert facts in answer.await_args.args[0][-1]["content"]


def test_copilot_caps_answer_length(monkeypatch):
    reply = "Слишком длинная фраза " * 8 + "конец. Вторая фраза."
    monkeypatch.setattr(ai, "_chat", AsyncMock(return_value={"content": reply}))

    answer = asyncio.run(ai.driver_answer([]))

    assert len(answer) <= 95
    assert answer.endswith("…")
    assert "Вторая" not in answer


def test_public_native_chat_uses_official_gateway_without_order_context(tmp_path, monkeypatch):
    class Model:
        model = "GigaChat-3-Lightning"
        supports_streaming = False

        async def close(self):
            pass

        async def complete(self, messages, tools, **_):
            assert messages[-1]["content"] == "Назови столицу России"
            assert not tools and len(messages) == 2
            assert "available_actions" not in messages[0]["content"]
            return AgentCompletion("Столица России — Москва.", (), self.model, {})

    monkeypatch.setenv("DRIVE_DEMO_PUBLIC", "1")
    monkeypatch.setenv("DRIVE_DB_PATH", str(tmp_path / "copilot.sqlite"))
    monkeypatch.setattr(GigaChatProvider, "from_env", lambda: Model())
    with TestClient(create_preview(), base_url="https://app.test") as client:
        data = {"text": "Назови столицу России", "dialogue": [["Заказ за 1520 ₽?", "Далеко."]],
                "state": {"simulated": True, "stage": "OFFERED", "online": True, "order_id": "84", "fare": 1520}}
        assert client.post("/api/coo/question", json=data).status_code == 401
        assert client.get("/api/assistant/session").is_success
        result = client.post("/api/coo/question", json=data)
        assert result.status_code == 200 and result.json()["answer"] == "Столица России — Москва."
        assert result.json()["provider"] == "GigaChat-3-Lightning"
        assert result.json()["context_bound"] is False
        assert client.post("/api/agent/run", json={}).status_code == 403


def test_native_chat_preserves_complete_long_input_and_output(tmp_path, monkeypatch):
    text = "Детали поездки. " * 33 + "Сохрани последнюю фразу."
    previous = "Длинный контекст. " * 34
    reply = ("Проверьте адрес подачи. Затем сверьте сумму заказа и уточните способ оплаты. "
             "Перед выездом дождитесь подтверждения пассажира.")
    model = "GigaChat-3-Lightning"
    provider = SimpleNamespace(model=model, supports_streaming=False, close=AsyncMock(),
                               complete=AsyncMock(return_value=AgentCompletion(reply, (), model, {})))
    monkeypatch.setenv("DRIVE_DEMO_PUBLIC", "1")
    monkeypatch.setenv("DRIVE_DB_PATH", str(tmp_path / "complete-chat.sqlite"))
    monkeypatch.setattr(GigaChatProvider, "from_env", lambda: provider)
    with TestClient(create_preview(), base_url="https://app.test") as client:
        client.get("/api/assistant/session").raise_for_status()
        result = client.post("/api/coo/question", json={"text": text, "dialogue": [[previous, previous]]})
        assert result.status_code == 200 and result.json()["answer"] == reply
        assert provider.complete.await_args.args[0][-1]["content"] == text


@pytest.mark.parametrize(("content_type", "content", "expected"), [
    ("audio/pcm", b"\x00\x00\xf0\x00", 200),
    ("audio/pcm", b"", 502),
    ("application/json", b'{"detail":"error"}', 502),
])
def test_fish_returns_only_pcm_and_keeps_question_quota(tmp_path, monkeypatch, content_type, content, expected):
    monkeypatch.setenv("FISH_API_KEY", "fixture-not-sent")
    app = create_app(tmp_path / "voice.sqlite", demo_only=True, agent_provider=None)
    preview = DemoAccess(app, code=None)
    mock_transport = httpx.MockTransport(
        lambda req: httpx.Response(200, content=content, headers={"Content-Type": content_type})
    )
    with TestClient(preview, base_url="https://app.test") as client:
        live_http = app.state.fish_http
        client.portal.call(live_http.aclose)
        app.state.fish_http = httpx.AsyncClient(transport=mock_transport)
        assert client.get("/api/assistant/session").is_success
        for _ in range(24):
            preview.allowed(preview.assistant_posts, 24)
        assert client.post("/api/coo/question", json={"text": "Привет"}).status_code == 429
        result = client.post("/api/coo/voice", json={"text": "Добрый день."})
        assert result.status_code == expected
        if expected == 200:
            assert result.content == content
            assert result.headers["content-encoding"] == "identity"
