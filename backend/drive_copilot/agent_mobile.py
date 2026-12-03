"""Semantic context and an action proposal for the isolated native Android simulator."""

import asyncio
import json
import re
from typing import Literal

from pydantic import Field, ValidationError

from .agent_core import claims_order_change, safe_text, short_answer
from .agent_policy import OrderID, StrictInput
from .agent_provider import AgentProviderError
from .language import model_instructions, translation_target

Stage = Literal["IDLE", "OFFERED", "ACCEPTED", "TO_PICKUP", "ARRIVED", "WAITING", "IN_TRIP"]
Action = Literal["accept", "decline", "bid", "cancel", "depart", "arrive", "wait", "start", "finish", "online", "offline"]
AVAILABLE = {
    "OFFERED": {"accept", "decline", "bid"}, "ACCEPTED": {"depart", "cancel"},
    "TO_PICKUP": {"arrive", "cancel"}, "ARRIVED": {"wait", "cancel"},
    "WAITING": {"start", "cancel"}, "IN_TRIP": {"finish", "cancel"},
}
LABELS = {
    "accept": "Принять заказ", "decline": "Пропустить заказ", "bid": "Предложить",
    "cancel": "Отменить заказ", "depart": "Выехать к пассажиру", "arrive": "Отметить прибытие",
    "wait": "Начать ожидание", "start": "Начать поездку", "finish": "Завершить поездку",
    "online": "Выйти на учебную линию", "offline": "Завершить учебную смену",
}
STANDALONE = re.compile(
    r"(?:привет(?:\s+копилот)?|здравствуй(?:те)?|доброе утро|добрый (?:день|вечер)|"
    r"(?:что\s+)?как (?:у тебя )?дела|как тебя зовут|кто ты|что ты умеешь|"
    r"(?:какая столица|назови столицу)\s+(?:у\s+)?[а-яё]+(?:[ -][а-яё]+){0,3})",
    re.IGNORECASE,
)


class NativeState(StrictInput):
    simulated: bool
    stage: Stage
    online: bool
    order_id: OrderID | None = None
    fare: int | None = Field(default=None, ge=1, le=100_000)
    pickup_m: int | None = Field(default=None, ge=0, le=500_000)
    trip_m: int | None = Field(default=None, ge=0, le=1_000_000)
    pickup_s: int | None = Field(default=None, ge=0, le=86_400)
    trip_s: int | None = Field(default=None, ge=0, le=172_800)
    earnings: int | None = Field(default=None, ge=0, le=100_000_000)
    trips: int | None = Field(default=None, ge=0, le=100_000)

    def operations(self):
        if not self.simulated:
            return set()
        if self.stage == "IDLE":
            return {"offline" if self.online else "online"}
        return AVAILABLE[self.stage] if self.order_id else set()


class NativeAction(StrictInput):
    name: Action
    price: int | None = Field(default=None, ge=1, le=100_000)

def question_context(question, state):
    standalone = bool(STANDALONE.fullmatch(question.rstrip(" !?.")))
    return state if state and state.simulated and not standalone and not translation_target(question) else None


async def respond(core, text, history, state, language="ru"):
    question = safe_text(text)
    translation = translation_target(re.sub(r"^копилот[\s,]+", "", question, flags=re.IGNORECASE)) is not None
    operations = state.operations() if state else set()
    instructions = model_instructions(language, translation=translation)
    if not translation:
        if state is not None:
            context = state.model_dump(exclude={"order_id"}, exclude_none=True)
            context.update({"available_actions": sorted(operations), "screen": "assistant", "platform": "android"})
            instructions = (core.instructions + instructions + "\nAndroid выполняет действия после явного "
                            "подтверждения на устройстве. prepare_driver_action готовит одно действие.\n"
                            + json.dumps(context, ensure_ascii=False))
        else:
            instructions = ("Тебя зовут Копилот. Отвечай на вопрос по существу одной короткой фразой. "
                            "Используй только доступные факты." + instructions)
    messages = [{"role": "system", "content": instructions}]
    if not translation:
        for prompt, answer in history:
            messages.extend(({"role": "user", "content": safe_text(prompt)}, {"role": "assistant", "content": safe_text(answer)}))
    messages.append({"role": "user", "content": question})
    tools = []
    if operations:
        tools.append({"type": "function", "function": {
            "name": "prepare_driver_action", "description": "Предложить подтверждение одного разрешённого действия. "
            "Используйте только при явном поручении. Аргумент price указывается только для bid.",
            "parameters": {
                "type": "object", "additionalProperties": False, "required": ["name"],
                "properties": {"name": {"type": "string", "enum": sorted(operations)},
                               "price": {"type": "integer", "minimum": 1, "maximum": 100000}},
            },
        }})
    async with asyncio.timeout(7):
        completion = await core.complete(messages, tools)
    if completion.calls:
        if len(completion.calls) != 1 or completion.calls[0].name != "prepare_driver_action":
            raise AgentProviderError("invalid_response")
        try:
            action = NativeAction.model_validate(completion.calls[0].arguments)
        except ValidationError:
            raise AgentProviderError("invalid_response") from None
        if action.name not in operations or (action.name == "bid") != (action.price is not None):
            raise AgentProviderError("invalid_response")
        if language == "sah":
            label = {"accept": "Сакааһы ылаҕын дуо?", "decline": "Сакааһы ылбаккын дуо?"}.get(action.name)
            if label:
                return label, completion.model, action.model_dump(exclude_none=True)
        label = f"Предложить {action.price} ₽" if action.price else LABELS[action.name]
        return short_answer(f"{label}? Подтвердите."), completion.model, action.model_dump(exclude_none=True)
    answer = (completion.text or "").strip()
    if not answer:
        raise AgentProviderError("invalid_response")
    if not translation and claims_order_change(answer):
        answer = "Изменение заказа не подтверждено."
    return safe_text(answer), completion.model, None
