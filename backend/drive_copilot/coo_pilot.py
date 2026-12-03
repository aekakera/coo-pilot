"""Conversational driver advice and streaming speech, using server-side credentials."""
import asyncio
import os
import re
import time
from collections import OrderedDict, deque
from functools import lru_cache

import httpx
from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from . import ai
from .agent_core import safe_text
from .agent_mobile import NativeState, question_context, respond
from .agent_provider import AgentProviderError
from .data import ROOT
from .http_access import same_origin
from .http_cancel import ClientDisconnected, connected
from .language import Language, LanguagePreference, model_instructions, response_language, translation_target

router = APIRouter(prefix="/api/coo")
ORDER_TOPIC = re.compile(
    r"\b(?:заказ\w*|поездк\w*|подач\w*|смен\w*|выручк\w*|заработ\w*|выгод\w*)\b",
    re.IGNORECASE,
)


class Question(BaseModel):
    text: str = Field(min_length=1, max_length=1000)
    facts: str = Field(default="", max_length=350)
    dialogue: list[tuple[str, str]] = Field(default_factory=list, max_length=2)
    state: NativeState | None = None
    language: LanguagePreference = "auto"


class Speech(BaseModel):
    text: str = Field(min_length=1, max_length=180)
    language: Language = "ru"


class CooRequestLimits:
    """Bound anonymous native sessions before starting any billable request."""

    def __init__(self):
        self.timestamps = OrderedDict()

    def admit(self, request, kind):
        if not same_origin(request.headers):
            raise HTTPException(403, "Источник запроса недоступен.")
        key = (request.client.host if request.client else "", kind)
        now = time.monotonic()
        entries = self.timestamps.setdefault(key, deque())
        self.timestamps.move_to_end(key)
        if len(self.timestamps) > 1024:
            self.timestamps.popitem(last=False)
        while entries and entries[0] <= now - 60:
            entries.popleft()
        if len(entries) >= 24:
            raise HTTPException(429, "Слишком много запросов. Повторите через минуту.", headers={"Retry-After": "60"})
        entries.append(now)


@lru_cache(maxsize=1)
def copilot_rules():
    return (ROOT / "prompts" / "coo_pilot.md").read_text(encoding="utf-8")


@router.post("/question")
async def question(body: Question, request: Request = None):
    if any(len(q) > 1000 or len(a) > 1000 for q, a in body.dialogue):
        raise HTTPException(422, "Слишком длинная история.")
    core = request.app.state.agent if request is not None else None
    if request is not None:
        request.app.state.coo_limits.admit(request, "question")
    text = safe_text(body.text)
    if not text:
        raise HTTPException(422, "Введите вопрос или команду.")
    question_text = re.sub(r"^копилот[\s,]+", "", text, flags=re.IGNORECASE)
    language = response_language(question_text, body.language)
    translate = translation_target(question_text) is not None
    state = question_context(question_text, body.state)
    if core is not None and core.provider is not None:
        try:
            history = body.dialogue if state or body.state is None or not body.state.simulated else []
            answer, model, action = await connected(request, respond(core, text, history, state, language))
        except ClientDisconnected:
            raise HTTPException(499, "Соединение закрыто.") from None
        except AgentProviderError as exc:
            raise HTTPException(exc.status, str(exc), headers={"X-Drive-Error": exc.code}) from None
        except TimeoutError:
            raise HTTPException(504, "Копилот не успел ответить. Повторите вопрос.") from None
        result = {"answer": answer, "provider": model, "language": language,
                  "context_bound": state is not None,
                  "voice": language == "ru" and len(answer) <= 180 and bool(os.getenv("FISH_API_KEY", "").strip())}
        return result | ({"action": action} if action else {})
    # Keep shift facts and chat history on the existing GigaChat integration.
    qwen_key = "" if ORDER_TOPIC.search(text) else os.getenv("COO_QWEN_API_KEY", "").strip()
    if not qwen_key and not ai.general_questions_available():
        raise HTTPException(503, "Модель не подключена.")
    if qwen_key:
        messages = [
            {"role": "system", "content": "Тебя зовут Копилот. Отвечай по теме сообщения. "
             "Дай одну естественную фразу до 95 знаков, без эмодзи, списков и рассуждений. "
             "На «как дела» сразу ответь, как у тебя дела, без отдельного приветствия."
             + model_instructions(language, translation=translate)},
            {"role": "user", "content": text},
        ]
    else:
        messages = [{"role": "system", "content": copilot_rules() + model_instructions(language, translation=translate)}]
        if not translate:
            for prompt, reply in body.dialogue:
                messages.extend([{"role": "user", "content": safe_text(prompt)},
                                 {"role": "assistant", "content": safe_text(reply)}])
        facts = (safe_text(body.facts) if request is None and not translate else
                 state.model_dump_json(exclude={"order_id"}, exclude_none=True) if state else "")
        messages.append({"role": "user", "content": f"Справка о смене: {facts}\n{text}" if facts else text})
    try:
        if request is None:
            answer = await ai.driver_answer(messages, qwen_key=qwen_key)
        else:
            async def legacy_answer():
                async with asyncio.timeout(12), core.provider_slots:
                    return await ai.driver_answer(messages, qwen_key=qwen_key)

            answer = await connected(request, legacy_answer())
    except ClientDisconnected:
        raise HTTPException(499, "Соединение закрыто.") from None
    except TimeoutError:
        raise HTTPException(504, "Копилот не успел ответить. Повторите вопрос.") from None
    except ai.AssistantConnectionError as exc:
        if qwen_key:
            raise HTTPException(exc.status, "Qwen временно недоступен. Повторите вопрос.") from None
        raise HTTPException(exc.status, exc.server_message) from None
    if not answer:
        raise HTTPException(502, "Модель не вернула ответ.")
    return {"answer": safe_text(answer), "provider": "Qwen" if qwen_key else "GigaChat", "language": language,
            "context_bound": not qwen_key and state is not None,
            "voice": language == "ru" and bool(os.getenv("FISH_API_KEY", "").strip())}


@router.post("/voice")
async def voice(body: Speech, request: Request):
    if body.language != "ru":
        raise HTTPException(422, "Озвучка на саха тыла недоступна. Используйте текст.")
    key = os.getenv("FISH_API_KEY", "").strip()
    if not key:
        raise HTTPException(503, "Fish Audio не настроен.")
    limits = request.app.state.coo_limits
    limits.admit(request, "voice")
    text = safe_text(body.text)
    if not text:
        raise HTTPException(422, "Введите текст для озвучивания.")
    params = {"text": text, "format": "pcm", "sample_rate": 24000, "latency": "low",
              "reference_id": os.getenv("FISH_VOICE_ID") or "bf322df2096a46f18c579d0baa36f41d"}
    client = request.app.state.fish_http
    req = client.build_request("POST", "https://api.fish.audio/v1/tts", json=params, headers={
        "Authorization": f"Bearer {key}", "model": os.getenv("FISH_TTS_MODEL") or "s2.1-pro-free"})
    response = None
    try:
        async with asyncio.timeout(2.5):
            response = await client.send(req, stream=True)
            content_type = response.headers.get("content-type", "").split(";", 1)[0].strip().lower()
            if not response.is_success or content_type not in {"application/octet-stream", "audio/pcm", "audio/x-pcm"}:
                raise HTTPException(502, "Fish Audio не вернул звук.")
            chunks = response.aiter_bytes()
            first = await anext(chunks, b"")
            if not first:
                raise HTTPException(502, "Fish Audio не вернул звук.")
    except httpx.PoolTimeout:
        raise HTTPException(429, "Озвучивание занято. Повторите позже.") from None
    except (httpx.HTTPError, TimeoutError):
        if response is not None:
            await response.aclose()
        raise HTTPException(502, "Fish Audio недоступен.") from None
    except BaseException:
        if response is not None:
            await response.aclose()
        raise

    async def audio():
        try:
            yield first
            async for chunk in chunks:
                yield chunk
        finally:
            await response.aclose()

    return StreamingResponse(audio(), media_type="application/octet-stream",
                             headers={"Cache-Control": "no-store", "Content-Encoding": "identity", "X-Accel-Buffering": "no"})
