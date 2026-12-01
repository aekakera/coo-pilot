"""HTTPS client for the project's public GigaChat service."""

import httpx

from backend.drive_copilot.ai import GIGACHAT_READ_ACTIONS
from backend.drive_copilot.commands import validate_command

DEFAULT_ORIGIN = "https://drive-copilot.onrender.com"


class RelayUnavailable(Exception):
    pass


class AssistantRelay:
    def __init__(self, client=None, *, proxy=""):
        self.client = client if client is not None else httpx.AsyncClient(
            base_url=DEFAULT_ORIGIN, timeout=httpx.Timeout(15, connect=5), proxy=proxy or None,
            trust_env=False,
        )

    @staticmethod
    def require_success(response):
        if response.status_code == 429:
            raise RelayUnavailable("Слишком много вопросов. Попробуйте через минуту.")
        if response.status_code == 504:
            raise RelayUnavailable("GigaChat не ответил вовремя. Повторите вопрос.")
        response.raise_for_status()

    async def open_session(self):
        response = await self.client.get("/api/assistant/session")
        self.require_success(response)
        if response.json().get("configured") is not True:
            raise RelayUnavailable("GigaChat на сервере пока не настроен.")

    async def check(self):
        await self.open_session()
        response = await self.client.get("/api/model")
        self.require_success(response)
        status = response.json()
        if status.get("status") != "ready":
            raise RelayUnavailable("Сервер не смог подключиться к GigaChat. Повторите позже.")
        return status

    async def ask(self, text, dialogue):
        if not self.client.cookies.get("drive_access"):
            await self.open_session()
        payload = {"text": text, "dialogue": list(dialogue)[-3:]}
        response = await self.client.post("/api/assistant/question", json=payload)
        if response.status_code == 401:
            await self.open_session()
            response = await self.client.post("/api/assistant/question", json=payload)
        self.require_success(response)
        reply = response.json()
        action, answer = reply.get("action"), reply.get("answer")
        if isinstance(action, str) and action in GIGACHAT_READ_ACTIONS:
            return validate_command({"action": action}), None
        if isinstance(answer, str) and answer.strip() and len(answer) <= 180:
            return None, answer
        return None, None


def describe_failure(error):
    if isinstance(error, RelayUnavailable):
        return str(error)
    if isinstance(error, httpx.TimeoutException):
        return "Сервер долго отвечает. Повторите вопрос."
    if isinstance(error, httpx.ConnectError):
        return "Не удалось подключиться к серверу. Проверьте интернет."
    return "GigaChat временно недоступен. Попробуйте позже."
