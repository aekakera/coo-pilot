"""Bounded planning and verified tool execution for a single driver's simulation."""

import asyncio
import json
import logging
import re
import time
from collections import OrderedDict, deque
from dataclasses import dataclass, field
from datetime import UTC, datetime
from uuid import uuid4

from pydantic import ValidationError

from .agent_policy import AgentRules
from .agent_provider import AgentProviderError, ToolCall
from .agent_tools import TOOLS
from .agent_world import AgentWorld
from .commands import normalize_command, parse_command
from .data import ROOT
from .language import fixed_text, local_command, model_instructions, response_language, sakha_finances, translation_target

LOG = logging.getLogger(__name__)
MAX_ROUNDS = 5
MAX_CALLS = 10
TURN_SECONDS = 24
CONFIRM_SECONDS = 30
HEARTBEAT_SECONDS = 45
AUTONOMY_SECONDS = 30 * 60
NOTICE_SECONDS = 15
STALE_ORDER_ADVICE = "Заказы изменились. Проверьте ленту."
STOP = {"стоп", "остановись", "отмени", "отмени запрос", "отмени действие"}
DISARM = {"отключи агента", "останови копилота", "выключи автоматизацию",
          "перестань принимать заказы автоматически", "отключи автономный режим"}
AGREE = {"да", "подтверждаю", "подтверди", "выполни", "да подтверждаю"}
REFUSE = {"нет", "нет отмена", "не надо", "отмена", "отмени последнее действие"}
LOCAL_CONTROLS = {
    "запусти симуляцию": "start_simulation", "продолжи симуляцию": "start_simulation",
    "пауза симуляции": "pause_simulation", "приостанови симуляцию": "pause_simulation",
    "останови симуляцию": "stop_simulation", "заверши симуляцию": "stop_simulation",
}
LOCAL_STATUS = {"выйди на линию": "online", "уйди с линии": "offline", "перейди в режим ожидания": "offline"}
LOCAL_NAVIGATION = {"открой ленту": "orders", "открой настройки": "profile", "покажи итоги": "history"}
SENSITIVE = re.compile(
    r"(?i)\b(?:sk-[a-z0-9_-]{12,}|[a-z0-9+/]{35,}\.[a-z0-9_.-]{24,}|"
    r"[a-z0-9+/]{64,}={0,2}|eyJ[a-z0-9_.-]{20,}|[\w.+-]+@[\w.-]+\.[a-z]{2,})\b"
    r"|(?<!\d)(?:(?:\+7|7|8)[ -]?)?\(?\d{3}\)?[ -]?\d{3}[ -]?\d{2}[ -]?\d{2}(?!\d)"
    r"|(?<!\d)(?:\d[ -]?){12,18}\d(?!\d)"
)
ORDER_CHANGE_CLAIM = re.compile(
    r"\b(?:заказ(?:\s+(?:уже|успешно))?\s+(?:принят|отклонен|отменен|пропущен)"
    r"|ставка(?:\s+уже)?\s+(?:сделана|записана)"
    r"|я\s+(?:(?:уже|успешно)\s+)?(?:принял[а]?|взял[а]?|отклонил[а]?|отменил[а]?|пропустил[а]?|записал[а]?)"
    r"\s+(?:(?:этот|текущий|подходящий)\s+)?(?:заказ|ставку))\b", re.IGNORECASE,
)


class AgentError(Exception):
    def __init__(self, status, message):
        self.status = status
        super().__init__(message)


def safe_text(value):
    return SENSITIVE.sub("[скрыто]", " ".join(value.split()))


def claims_order_change(text):
    return bool(ORDER_CHANGE_CLAIM.search(text.replace("ё", "е").replace("Ё", "Е")))


def short_answer(text):
    text = safe_text(text)
    if len(text) <= 95:
        return text
    boundary = text.rfind(" ", 0, 94)
    return text[:boundary if boundary > 55 else 94].rstrip(".,;:") + "…"


def failure(text, code="invalid_action"):
    return {"ok": False, "text": text, "code": code}


def ranked_orders(world, rules):
    orders = [order | {"policy": rules.assess(order)} for order in world.orders() if not order.get("decision")]
    return sorted(orders, key=lambda o: (not o["policy"]["eligible"], o["net_hour"] is None,
                                        -(o["net_hour"] or 0), o["pickup_m"] is None,
                                        o["pickup_m"] or 0, o["order_id"]))


def orders_unchanged(world, quotes):
    if not quotes:
        return True
    current = {order["order_id"]: order for order in world.orders()}
    return all(current.get(key) == value for key, value in quotes.items())


@dataclass
class Pending:
    id: str
    turn_id: str
    name: str
    args: dict
    scope: str
    screen: str
    token: tuple
    order: dict | None
    scene_revision: int | None
    label: str
    expiry: float
    language: str


@dataclass
class Job:
    id: str
    task: asyncio.Task
    scope: str
    screen: str
    order_id: str | None
    token: tuple
    seen_orders: dict
    scene_revision: int | None
    clipboard_requested: bool
    language: str = "ru"
    effects: list = field(default_factory=list)
    outcomes: list = field(default_factory=list)
    quoted_orders: dict = field(default_factory=dict)
    mutation_attempted: bool = False


@dataclass
class AgentSession:
    rules: AgentRules = field(default_factory=AgentRules)
    mode: str = "manual"
    enabled: bool = True
    remember: bool = False
    phase: str = "idle"
    pending: Pending | None = None
    job: Job | None = None
    activity: deque = field(default_factory=lambda: deque(maxlen=30))
    dialogue: deque = field(default_factory=lambda: deque(maxlen=3))
    receipts: OrderedDict = field(default_factory=OrderedDict)
    effects: dict = field(default_factory=dict)
    last_speech: tuple | None = None
    autonomy_scope: str = "replay"
    heartbeat: float = 0
    armed_until: float = 0
    armed_token: tuple | None = None
    seen_events: deque = field(default_factory=lambda: deque(maxlen=96))
    notice: dict | None = None
    notice_at: float = float("-inf")
    notice_order: tuple | None = None
    observation: tuple | None = None

    def record(self, label, status):
        self.activity.appendleft({"at": datetime.now(UTC).isoformat(timespec="seconds"),
                                  "label": label, "status": status})


class AgentCore:
    def __init__(self, provider, lock, resolve, project):
        self.provider = provider
        self.lock = lock
        self.resolve = resolve
        self.project = project
        self.sessions = OrderedDict()
        self.provider_slots = asyncio.Semaphore(4)
        self.instructions = (ROOT / "prompts" / "driver_agent.md").read_text(encoding="utf-8")

    async def complete(self, messages, tools):
        if self.provider is None:
            raise AgentProviderError("unconfigured")
        async with self.provider_slots:
            return await self.provider.complete(messages, tools, stream=self.provider.supports_streaming)

    def session(self, replay):
        key = replay.session_id
        if key not in self.sessions:
            with replay.store.connect() as db:
                row = db.execute("SELECT rules FROM agent_preferences WHERE session_id=?", (key,)).fetchone()
            state = AgentSession()
            if row:
                state.rules = AgentRules.model_validate_json(row["rules"])
                state.remember = True
            self.sessions[key] = state
            if len(self.sessions) > 256:
                for old_id, old in self.sessions.items():
                    if not old.job and old_id != key:
                        self.sessions.pop(old_id)
                        break
        return self.sessions[key]

    def save_rules(self, replay, state):
        with replay.store.connect() as db:
            if state.remember:
                db.execute("INSERT OR REPLACE INTO agent_preferences VALUES (?,?)",
                           (replay.session_id, state.rules.model_dump_json()))
            else:
                db.execute("DELETE FROM agent_preferences WHERE session_id=?", (replay.session_id,))

    def guard_demo(self, replay, scope):
        if not replay.shift["demo"]:
            raise AgentError(409, "Записи этой смены доступны в локальных инструментах.")

    @staticmethod
    def expire(state, now):
        if state.pending and state.pending.expiry <= now:
            state.record(state.pending.label, "cancelled")
            state.pending = None
            if state.phase == "awaiting_confirmation":
                state.phase = "idle"
        for key in [key for key, effect in state.effects.items() if effect["expiry"] <= now]:
            state.record(state.effects.pop(key)["label"], "cancelled")
        if state.mode == "autonomous" and (state.heartbeat + HEARTBEAT_SECONDS <= now or state.armed_until <= now):
            state.mode = "manual"
            state.record("Автономный режим завершён", "cancelled")
        if state.notice and state.notice_at + 45 <= now:
            state.notice = state.notice_order = None

    def status(self, replay, scope=None):
        state = self.session(replay)
        now = time.monotonic()
        self.expire(state, now)
        if scope and scope != state.autonomy_scope and state.mode != "autonomous":
            state.autonomy_scope, state.notice = scope, None
            state.notice_order = None
        if scope == state.autonomy_scope:
            state.heartbeat = now
        pending = state.pending
        if pending and scope and scope != pending.scope:
            pending = None
        phase = state.phase
        if phase == "awaiting_confirmation" and not pending:
            phase = "idle"
        if phase == "idle" and state.mode == "autonomous":
            phase = "autonomous"
        return {
            "configured": self.provider is not None, "model": self.provider.model if self.provider else None,
            "enabled": state.enabled, "remember": state.remember, "rules": state.rules.model_dump(),
            "mode": state.mode, "phase": phase, "activity": list(state.activity),
            "notice": state.notice if scope in (None, state.autonomy_scope) else None,
            "pending": {"id": pending.id, "summary": pending.label,
                        "expires_in": max(0, round(pending.expiry - now))} if pending else None,
        }

    def change_settings(self, replay, patch):
        state = self.session(replay)
        clear = patch.get("clear_memory", False)
        rule_patch = patch.get("rules") or {}
        rules = AgentRules.model_validate((AgentRules() if clear else state.rules).model_dump() | rule_patch)
        new_mode = patch.get("mode", "manual" if clear else state.mode)
        scope = patch.get("scope", state.autonomy_scope)
        enabled = patch.get("enabled", state.enabled)
        if new_mode == "autonomous" and enabled:
            self.guard_demo(replay, scope)
            if not rules.has_limits():
                raise AgentError(422, "Задайте хотя бы одно условие для автономного режима.")
        if not enabled:
            new_mode = "manual"
        self.cancel(replay, stop=not enabled)
        state.rules, state.mode, state.enabled = rules, new_mode, enabled
        state.remember = patch.get("remember", False if clear else state.remember)
        if clear:
            state.dialogue.clear()
        now = time.monotonic()
        if new_mode == "autonomous":
            state.autonomy_scope, state.heartbeat, state.armed_until = scope, now, now + AUTONOMY_SECONDS
            state.armed_token = AgentWorld(replay, scope, "shift").token
        else:
            state.armed_token = None
        state.phase = "idle" if enabled else "stopped"
        self.save_rules(replay, state)
        return self.status(replay)

    def cancel(self, replay, *, turn_id=None, stop=False):
        state = self.session(replay)
        job = state.job
        all_turns = stop or turn_id is None
        job_matches = job is not None and (all_turns or job.id == turn_id)
        pending_matches = state.pending is not None and (all_turns or state.pending.turn_id == turn_id)
        effect_ids = [key for key, effect in state.effects.items() if all_turns or effect["turn_id"] == turn_id]
        speech_matches = state.last_speech is not None and (all_turns or state.last_speech[2] == turn_id)
        if not (all_turns or job_matches or pending_matches or effect_ids or speech_matches):
            return self.status(replay)
        if job_matches:
            state.job = None
            job.task.get_loop().call_soon_threadsafe(job.task.cancel)
            state.record("Запрос остановлен", "cancelled")
        if pending_matches:
            state.record(state.pending.label, "cancelled")
            state.pending = None
        for key in effect_ids:
            state.record(state.effects.pop(key)["label"], "cancelled")
        if speech_matches:
            scope, key, _ = state.last_speech
            (replay.scene if scope == "scene" else replay).pending.pop(key, None)
            state.last_speech = None
        if stop:
            state.enabled, state.mode, state.notice = False, "manual", None
            state.armed_token = None
            state.notice_order = None
            state.record("Копилот выключен", "cancelled")
        if not state.job and not state.pending:
            state.phase = "idle" if state.enabled else "stopped"
        return self.status(replay)

    def world_for(self, replay, job):
        current = self.resolve(replay.session_id)
        if not current:
            raise AgentError(409, "Смена завершилась. Откройте её заново.")
        self.guard_demo(current, job.scope)
        world = AgentWorld(current, job.scope, job.screen, job.order_id)
        if world.token != job.token:
            raise AgentError(409, "Сценарий изменился. Повторите команду.")
        return world

    def available_tools(self, scope, state):
        return [tool.schema(name) for name, tool in TOOLS.items()
                if tool.scope in (None, scope) and (tool.category != "order" or state.mode != "manual")]

    def result(self, replay, state, scope, text, source, *, hearing=None, effects=(), speak=True, linked=None, bid=None,
               turn_id=None, language="ru", speech_orders=()):
        utterance, ended = hearing or (None, None)
        current = self.resolve(replay.session_id) or replay
        speak = speak and language == "ru"
        if scope == "scene":
            scene = current.scene
            if utterance:
                scene.chat.append({"speaker": "driver", "text": utterance})
            scene.chat.append({"speaker": "assistant", "text": text})
            projection = {"scene": scene.project(current.profile.cost_per_km)}
            speech = scene.say(text, required_orders=speech_orders) if speak else None
        else:
            current.tick()
            if utterance:
                current.log("driver", "command", utterance, linked, bid, ended)
            required = [current.visible.get(order_id) for order_id in speech_orders]
            if speak and all(required):
                speech = current.reply_to_command(text, None, linked, ended, required_orders=required)["speech"]
            else:
                current.log("assistant", "info", text, linked)
                speech = None
            projection = {"state": self.project(current)}
        if speech:
            state.last_speech = scope, speech["id"], turn_id
        return {"text": text, "source": source, "language": language, "speech": speech, "effects": list(effects),
                "agent": self.status(current), **projection}

    def remember_result(self, state, turn_id, world, fingerprint, result, order_quotes=None):
        state.receipts[turn_id] = (world.scope, world.token, fingerprint, result["text"], result["source"], result["language"],
                                   dict(order_quotes or {}))
        while len(state.receipts) > 24:
            state.receipts.popitem(last=False)

    def cached_result(self, world, state, turn_id, cached):
        scope, _, _, text, source, language, quotes = cached
        replay = world.replay
        agent_status = None
        if not orders_unchanged(world, quotes):
            text, source = fixed_text(STALE_ORDER_ADVICE, language), "rules"
            state.receipts[turn_id] = (*cached[:3], text, source, language, {})
            if state.pending and state.pending.turn_id == turn_id:
                agent_status = self.cancel(replay, turn_id=turn_id)
        projection = {"scene": replay.scene.project(replay.profile.cost_per_km)} if scope == "scene" else {
            "state": self.project(replay)}
        return {"text": text, "source": source, "language": language, "speech": None, "effects": [],
                "agent": agent_status if agent_status is not None else self.status(replay), **projection}

    def ack_effect(self, replay, identifier, applied):
        state = self.session(replay)
        effect = state.effects.pop(identifier, None)
        if not effect:
            raise AgentError(409, "Это действие уже завершилось.")
        if (time.monotonic() >= effect["expiry"] or not replay.shift["demo"]
                or AgentWorld(replay, effect["scope"], "assistant").token != effect["token"]):
            applied = False
        state.record(effect["label"], "verified" if applied else "failed")
        return self.status(replay)

    def add_effect(self, state, world, effect, label, turn_id):
        identifier = uuid4().hex
        while len(state.effects) >= MAX_CALLS:
            first = next(iter(state.effects))
            state.record(state.effects.pop(first)["label"], "cancelled")
        state.effects[identifier] = {"scope": world.scope, "token": world.token, "label": label, "turn_id": turn_id,
                                     "expiry": time.monotonic() + 30}
        return effect | {"id": identifier}

    def read(self, world, state, name, args):
        if name == "get_order_rules":
            return {"ok": True, "rules": state.rules.model_dump()}
        if name == "get_scene_data":
            return {"ok": True, **world.scene_details()}
        if name == "get_completed_orders":
            return {"ok": True, "orders": world.completed_orders()}
        if name == "get_financial_report":
            return {"ok": True, "report": world.financial_report(args["period"])}
        if name == "get_maintenance":
            return {"ok": True, "items": world.maintenance()}
        if name == "get_road_conditions":
            return {"ok": True, "available": False, "text": "Данных о пробках сейчас нет."}
        orders = ranked_orders(world, state.rules)
        if name in {"get_incoming_orders", "compare_orders"}:
            return {"ok": True, "orders": orders[:6]}
        if name in {"get_order_details", "analyze_order", "get_route_metrics"}:
            for order in orders:
                if order["order_id"] == args["order_id"]:
                    if name == "get_route_metrics":
                        fields = ("fare", "pickup_m", "pickup_s", "trip_m", "trip_s", "metric_kinds")
                        return {"ok": True, "traffic_available": False,
                                "route": {key: order.get(key) for key in fields}}
                    return {"ok": True, "order": order}
            return failure("Заказ уже недоступен.", "stale_order")
        context = world.snapshot()
        select = {
            "get_notifications": ("notifications",), "get_trip_status": ("trip",),
            "get_driver_status": ("zone", "stats", "simulation"),
        }
        return {"ok": True, **{key: context.get(key) for key in select[name]}} if name in select else {"ok": True, **context}

    def mutate(self, replay, state, world, name, args, order, revision):
        if name == "update_shift_filters":
            replay.update_profile(args)
            if replay.profile.excluded_zones == args["excluded_zones"]:
                return {"ok": True, "text": "Фильтры смены обновлены."}
            return failure("Не удалось проверить фильтры смены.")
        if name == "update_order_rules":
            if "auto_decline" in args or not args:
                return failure("Разрешения и пропуски меняются в настройках Копилота.")
            previous = state.rules
            state.rules = AgentRules.model_validate(state.rules.model_dump() | args)
            try:
                self.save_rules(replay, state)
            except Exception:
                state.rules = previous
                raise
            return {"ok": True, "text": "Правила заказов обновлены."}
        if TOOLS[name].category == "editor":
            if revision != world.scene_details()["revision"]:
                return failure("Сцену уже изменили. Повторите запрос.", "stale_scene")
            if name in {"update_scene", "create_scene_event"}:
                args = {key: value for key, value in args.items() if value is not None} | {"revision": revision}
        return world.execute(name, args, expected_order=order)

    def execute(self, replay, state, job, call):
        world = self.world_for(replay, job)
        tool = TOOLS.get(call.name)
        if not tool or tool.scope not in (None, job.scope):
            return self.tool_failed(state, job, "Недоступное действие", "Инструмент недоступен.", "unknown_tool")
        try:
            args = tool.arguments.model_validate(call.arguments).model_dump(exclude_unset=True)
        except ValidationError:
            return self.tool_failed(state, job, tool.label, "Проверьте параметры действия.", "invalid_arguments")
        if tool.category == "read":
            visible = world.orders()
            job.seen_orders = {order["order_id"]: order for order in visible}
            if call.name == "get_scene_data":
                job.scene_revision = world.scene_details()["revision"]
            result = self.read(world, state, call.name, args)
            quoted = ()
            if result.get("ok"):
                if call.name in {"compare_orders", "get_incoming_orders"}:
                    quoted = (order["order_id"] for order in result["orders"])
                elif call.name in {"get_order_details", "analyze_order", "get_route_metrics"}:
                    quoted = (args["order_id"],)
            job.quoted_orders.update((key, job.seen_orders[key]) for key in quoted if key in job.seen_orders)
            return result
        order_id = args.get("order_id")
        order = job.seen_orders.get(order_id)
        if order_id is not None and (not order or order.get("decision")):
            return self.tool_failed(state, job, tool.label, "Сначала проверьте доступность заказа.", "stale_order")
        if order_id is not None:
            current = world.available_order(order_id)
            if not current or (tool.category == "order" and job.scope == "replay" and replay.now >= replay.end):
                return self.tool_failed(state, job, tool.label, "Заказ уже недоступен.", "stale_order")
            if tool.category == "order" and current != order:
                return self.tool_failed(state, job, tool.label, "Условия заказа изменились. Проверьте ленту.", "stale_order")
        if tool.category == "interface":
            if call.name == "navigate_to_screen":
                effect = {"name": "navigate", "screen": args["screen"]}
            else:
                effect = {"name": "show_route" if call.name == "open_navigation" else "show_order", "order_id": order_id}
            job.effects.append(self.add_effect(state, world, effect, tool.label, job.id))
            result = {"ok": True, "text": "Открываю.", "status": "in_client"}
        elif tool.category == "clipboard":
            if not job.clipboard_requested:
                return self.tool_failed(state, job, tool.label, "Укажите, что промпт нужно скопировать.",
                                        "clipboard_permission")
            result = world.execute(call.name, args)
            for effect in world.effects:
                job.effects.append(self.add_effect(state, world, {"name": "copy_prompt", "text": effect["text"]},
                                                   tool.label, job.id))
            if job.effects and result.get("ok"):
                result = {"ok": True, "text": "Передаю промпт в буфер обмена.", "status": "in_client"}
        else:
            result = self.request_mutation(replay, state, job, world, call.name, args, order)
        job.outcomes.append(result)
        if result.get("status") != "pending":
            state.record(tool.label, "verified" if result.get("ok") and result.get("status") != "in_client"
                         else "pending" if result.get("ok") else "failed")
        return result

    @staticmethod
    def tool_failed(state, job, label, text, code):
        result = failure(text, code)
        job.outcomes.append(result)
        state.record(label, "failed")
        return result

    @staticmethod
    def confirmation_label(name, args, order):
        if order:
            order_id = order["order_id"]
            order_id = order_id if len(order_id) <= 8 else f"…{order_id[-6:]}"
            zone = order.get("to_zone")
            target = f" · зона {zone}" if zone and zone != "other" else ""
            return f"{TOOLS[name].label} №{order_id}{target} за {args.get('fare', order['fare'])} ₽"
        if name == "set_driver_status":
            return "Выйти на учебную линию" if args["status"] == "online" else "Уйти с учебной линии"
        if name == "trigger_scene_event":
            return f"Запустить событие №{args['event_id']}"
        if name == "create_scene_event":
            operation = "Создать и показать заказ" if args.get("trigger") else "Создать заказ"
            return f"{operation} за {args['fare']} ₽ · {args['from_zone']} → {args['to_zone']}"
        if name == "update_shift_filters":
            zones = ", ".join(args["excluded_zones"])
            return f"Исключить зоны {zones}" if zones else "Очистить список исключённых зон"
        if name in {"update_scene", "update_order_rules"}:
            fields = {
                "arrival_min_s": "минимальный интервал", "arrival_max_s": "максимальный интервал",
                "offer_ttl_s": "срок заказа", "trip_s": "длительность поездки в секундах",
                "duration_s": "длительность сцены в секундах", "max_offers": "заказов в ленте",
                "min_fare": "цена от", "max_pickup_km": "подача до, км", "min_net_per_hour": "доход от, ₽/ч",
                "min_net_per_km": "доход от, ₽/км", "max_trip_minutes": "поездка до, мин",
                "max_empty_km": "холостой пробег до, км", "preferred_zones": "районы",
            }
            values = [f"{fields[key]} {', '.join(value) if value else 'сбросить'}" if isinstance(value, list)
                      else f"{fields[key]} {value if value is not None else 'сбросить'}" for key, value in args.items()]
            return f"{TOOLS[name].label} · " + " · ".join(values)
        return TOOLS[name].label

    def request_mutation(self, replay, state, job, world, name, args, order):
        self.expire(state, time.monotonic())
        if state.mode == "autonomous" and job.scope == state.autonomy_scope and world.token != state.armed_token:
            state.mode, state.armed_token = "manual", None
            state.record("Сценарий изменился", "cancelled")
        if state.pending:
            return failure("Сначала решите вопрос с подтверждением.", "pending")
        if name in {"accept_order", "decline_order", "bid_order"} and state.mode == "manual":
            return failure("Сейчас ручной режим. Примите решение в карточке заказа.", "manual")
        if job.mutation_attempted:
            return failure("В одном запросе доступно одно изменение состояния.", "step_limit")
        if name == "update_order_rules" and (not args or "auto_decline" in args):
            return failure("Разрешения и пропуски меняются в настройках Копилота.")
        job.mutation_attempted = True
        if state.mode == "autonomous" and job.scope == state.autonomy_scope and self.auto_allowed(state, name, order):
            result = self.mutate(replay, state, world, name, args, order, job.scene_revision)
            if result.get("ok"):
                job.token = world.token
            return result
        label = self.confirmation_label(name, args, order)
        pending = Pending(uuid4().hex, job.id, name, args, job.scope, job.screen, world.token, order,
                          job.scene_revision, label, time.monotonic() + CONFIRM_SECONDS, job.language)
        state.pending = pending
        state.record(label, "pending")
        return {"ok": True, "text": f"{label}?", "status": "pending"}

    @staticmethod
    def auto_allowed(state, name, order):
        if not order or not state.rules.has_limits():
            return False
        assessment = state.rules.assess(order)
        if name == "accept_order":
            return assessment["eligible"]
        return name == "decline_order" and state.rules.auto_decline and bool(assessment["failed"]) and not assessment["unknown"]

    def decide(self, replay, identifier, accept, *, hearing=None):
        state = self.session(replay)
        self.expire(state, time.monotonic())
        pending = state.pending
        if not state.enabled or state.job or not pending or pending.id != identifier:
            raise AgentError(409, "Подтверждение уже недоступно.")
        state.pending = None
        state.phase = "idle"
        if not accept:
            outcome = failure("Действие отменено.", "cancelled")
            status = "rejected"
        else:
            world = AgentWorld(replay, pending.scope, pending.screen) if replay.shift["demo"] else None
            if not world or pending.token != world.token:
                outcome = failure("Сценарий изменился. Повторите команду.", "stale_scenario")
            else:
                outcome = self.mutate(replay, state, world, pending.name, pending.args, pending.order, pending.scene_revision)
            status = "verified" if outcome.get("ok") else "failed"
        state.record(pending.label, status)
        return self.result(replay, state, pending.scope, short_answer(fixed_text(outcome["text"], pending.language)),
                           "rules", hearing=hearing, linked=outcome.get("order_id"), bid=outcome.get("bid"),
                           turn_id=pending.turn_id, language=pending.language)

    def local(self, replay, state, job, world, text):
        normalized = local_command(text, normalize_command)
        if normalized in LOCAL_CONTROLS:
            return self.execute(replay, state, job, ToolCall("local", LOCAL_CONTROLS[normalized], {}))["text"]
        if normalized in LOCAL_STATUS:
            return self.execute(replay, state, job, ToolCall("local", "set_driver_status",
                                                             {"status": LOCAL_STATUS[normalized]}))["text"]
        if normalized in LOCAL_NAVIGATION:
            return self.execute(replay, state, job, ToolCall("local", "navigate_to_screen",
                                                             {"screen": LOCAL_NAVIGATION[normalized]}))["text"]
        if normalized in {"скопируй промпт", "скопируй промпт сцены"} and job.scope == "scene":
            return self.execute(replay, state, job, ToolCall("local", "generate_scene_prompt", {}))["text"]
        if normalized == "отмени последнее действие":
            return "Выполненное действие можно изменить из карточки заказа, если это разрешено."
        intent = parse_command(normalized)
        orders = ranked_orders(world, state.rules)
        action = intent["action"] if intent else None
        named = (intent or {}).get("order_id") or job.order_id
        selected = next((order for order in orders if order["order_id"] == named), None)
        if named is None and len(orders) == 1:
            selected = orders[0]
        if normalized in {"покажи маршрут", "открой маршрут", "открой навигатор", "открой карточку заказа"}:
            if not selected:
                return "Заказ уже недоступен." if named is not None else "Выберите заказ в ленте."
            name = "open_order" if normalized == "открой карточку заказа" else "open_navigation"
            return self.execute(replay, state, job, ToolCall("local", name, {"order_id": selected["order_id"]}))["text"]
        if action in {"accept", "skip", "bid"}:
            if not selected:
                if named is not None:
                    return "Заказ уже недоступен."
                return "Откройте нужный заказ." if orders else "Сейчас нет доступных заказов."
            name = {"accept": "accept_order", "skip": "decline_order", "bid": "bid_order"}[action]
            args = {"order_id": selected["order_id"]}
            if action == "bid":
                args["fare"] = intent["value"]
            return self.execute(replay, state, job, ToolCall("local", name, args))["text"]
        if action == "compare_orders":
            best = next((order for order in orders if order["policy"]["eligible"]), None)
            if not best:
                return "Сейчас нет заказов, подходящих под заданные условия."
            job.quoted_orders = {best["order_id"]: {key: value for key, value in best.items() if key != "policy"}}
            rate = best["net_hour"]
            return f"Лучший вариант — заказ за {best['fare']} ₽." if rate is None else (
                f"Лучший вариант — {best['fare']} ₽, около {rate} ₽/ч после расчётных затрат.")
        if action in {"min_fare", "max_pickup_km", "set_filters"}:
            args = {key: intent[key] for key in ("min_fare", "max_pickup_km") if key in intent}
            if action != "set_filters":
                args = {action: intent["value"]}
            return self.execute(replay, state, job, ToolCall("local", "update_order_rules", args))["text"]
        if action in {"explain", "repeat"}:
            if not selected:
                return "Заказ уже недоступен." if named is not None else "Выберите заказ в ленте."
            order = selected
            job.quoted_orders = {order["order_id"]: {key: value for key, value in order.items() if key != "policy"}}
            net = order.get("profit")
            return f"Цена {order['fare']} ₽. Прибыль уточняется." if net is None else (
                f"Около {net} ₽ после расчётных затрат. Цена {order['fare']} ₽.")
        if action == "earnings":
            stats = world.snapshot().get("stats") or {}
            amount = stats.get("earnings")
            if amount is not None and job.language == "sah":
                return f"Үлэ кэмигэр дохуот {amount} ₽."
            return f"Подтверждённая выручка — {amount} ₽." if amount is not None else "Подтверждённых поездок пока нет."
        if action in {"demand", "strategy", "shift_review", "goal", "help", "mute", "exclude_zone", "reset_filters"} and job.scope == "replay":
            # Reuse the standard safe reads and explicit, pre-existing local preferences.
            if action == "exclude_zone":
                zone = "other" if intent["value"] == "outskirts" else str(intent["value"])
                args = {"excluded_zones": sorted(set(replay.profile.excluded_zones) | {zone})}
                return self.execute(replay, state, job, ToolCall("local", "update_shift_filters", args))["text"]
            if action == "reset_filters":
                return self.execute(replay, state, job, ToolCall("local", "update_order_rules",
                    {"preferred_zones": [], "min_fare": None, "max_pickup_km": None}))["text"]
            answer, _, _ = replay.command(intent, text, None, None, focus_locked=True, defer_reply=True, record=False)
            return answer
        return None

    async def run(self, replay, command, ended, emit):
        text = safe_text(command.text)
        scope, screen = command.scope, command.screen
        if not text:
            raise AgentError(422, "Введите вопрос или команду.")
        hearing = (text, ended)
        question = re.sub(r"^копилот[\s,]+", "", text, flags=re.IGNORECASE)
        translation = translation_target(question) is not None
        language = response_language(question, command.language)
        normalized = local_command(question, normalize_command)
        fingerprint = (text, command.order_id, screen, language)
        with self.lock:
            self.guard_demo(replay, scope)
            state = self.session(replay)
            self.expire(state, time.monotonic())
            cached = state.receipts.get(command.turn_id)
            if cached:
                world = AgentWorld(replay, scope, screen, command.order_id)
                if (scope, world.token, fingerprint) != cached[:3]:
                    raise AgentError(409, "Идентификатор запроса уже использован.")
                return self.cached_result(world, state, command.turn_id, cached)
            if normalized in STOP | DISARM:
                self.cancel(replay, stop=normalized in DISARM)
                answer = "Копилот выключен." if normalized in DISARM else "Запрос остановлен."
                return self.result(replay, state, scope, fixed_text(answer, language), "rules", hearing=hearing,
                                   speak=False, language=language)
            if state.job:
                raise AgentError(409, "Дождитесь ответа или остановите запрос.")
            if state.pending:
                if scope != state.pending.scope or normalized not in AGREE | REFUSE:
                    raise AgentError(409, "Подтвердите действие или отмените его.")
                result = self.decide(replay, state.pending.id, normalized in AGREE, hearing=hearing)
                self.remember_result(state, command.turn_id, AgentWorld(replay, scope, screen), fingerprint, result)
                return result
            if normalized in AGREE | (REFUSE - {"отмени последнее действие"}):
                raise AgentError(409, "Нет действия для подтверждения.")
            if not state.enabled:
                raise AgentError(409, "Копилот остановлен. Включите его в настройках.")
            world = AgentWorld(replay, scope, screen, command.order_id)
            orders = {order["order_id"]: order for order in world.orders()}
            revision = world.scene_details()["revision"] if scope == "scene" else None
            copying = bool(re.search(r"\b(?:скопируй\w*|скопировать|в буфер обмена)\b", normalized))
            job = Job(command.turn_id, asyncio.current_task(), scope, screen, command.order_id, world.token,
                      orders, revision, copying, language)
            state.job = job
            state.phase = "planning"
            if scope == state.autonomy_scope:
                state.heartbeat = time.monotonic()
            emit("planning")
        source, terminal = "rules", "idle"
        try:
            try:
                with self.lock:
                    if state.job is not job:
                        raise asyncio.CancelledError
                    answer = None if translation else self.local(replay, state, job, world, question)
                if answer is None:
                    source = "gigachat"
                    async with asyncio.timeout(TURN_SECONDS):
                        answer = await self.plan(replay, state, job, text, emit, translation=translation)
            except AgentProviderError as exc:
                LOG.info("Driver agent provider status: %s", exc.code)
                terminal = "offline" if exc.code in {"unconfigured", "authentication", "model_unavailable", "unavailable"} else "error"
                answer, source = str(exc), "unavailable"
            except TimeoutError:
                answer, source, terminal = "Копилот не успел ответить. Повторите вопрос.", "unavailable", "error"
            with self.lock:
                if state.job is not job or not state.enabled:
                    raise asyncio.CancelledError
                world = self.world_for(replay, job)
                result_notes = [note for note in job.outcomes if note.get("text")]
                if result_notes and (source != "unavailable" or any(note.get("ok") for note in result_notes)):
                    last = next((note for note in result_notes if note.get("status") == "pending"), None)
                    last = last or next((note for note in result_notes if note.get("order_id") and note.get("ok")), result_notes[-1])
                    answer = last["text"]
                order_quotes = {}
                if state.pending and state.pending.order:
                    order_quotes = {state.pending.order["order_id"]: state.pending.order}
                elif not result_notes and job.quoted_orders and source != "unavailable":
                    if orders_unchanged(world, job.quoted_orders):
                        order_quotes = job.quoted_orders
                    else:
                        answer, source = STALE_ORDER_ADVICE, "rules"
                state.phase = "awaiting_confirmation" if state.pending else terminal
                answer = answer or "Копилот не получил ответ."
                if source != "gigachat" or result_notes:
                    answer = fixed_text(answer, language)
                answer = safe_text(answer)[:350] if translation else short_answer(answer)
                if source != "unavailable":
                    state.dialogue.append((scope, world.token, text, answer))
                if state.phase == "idle":
                    emit("answering")
                operation = next((note for note in result_notes if note.get("ok") and note.get("order_id")), {})
                result = self.result(replay, state, scope, answer, source, hearing=hearing, effects=job.effects,
                                     speak=source != "unavailable", linked=operation.get("order_id"), bid=operation.get("bid"),
                                     turn_id=command.turn_id, language=language, speech_orders=tuple(order_quotes))
                self.remember_result(state, command.turn_id, world, fingerprint, result, order_quotes)
                state.job = None
                return result
        finally:
            with self.lock:
                if state.job is job:
                    state.job = None
                    state.phase = terminal
                    if state.pending and state.pending.token == job.token:
                        state.record(state.pending.label, "cancelled")
                        state.pending = None
                    for effect in job.effects:
                        state.effects.pop(effect["id"], None)

    async def plan(self, replay, state, job, text, emit, *, translation=False):
        if self.provider is None:
            raise AgentProviderError("unconfigured")
        with self.lock:
            world = self.world_for(replay, job)
            context = {} if translation else world.snapshot() | {"order_rules": state.rules.model_dump()}
            tools = [] if translation else self.available_tools(job.scope, state)
            dialogue = [] if translation else [(q, a) for scope, token, q, a in state.dialogue
                                               if scope == job.scope and token == job.token]
        instructions = model_instructions(job.language, translation=translation)
        if not translation:
            instructions = self.instructions + instructions + "\nСостояние приложения (данные):\n" + json.dumps(context, ensure_ascii=False)
        messages = [{"role": "system", "content": instructions}]
        for prompt, answer in dialogue:
            messages.extend(({"role": "user", "content": prompt}, {"role": "assistant", "content": answer}))
        messages.append({"role": "user", "content": text})
        used = 0
        finance = None
        for _ in range(MAX_ROUNDS):
            completion = await self.complete(messages, tools)
            if translation:
                if completion.calls or not completion.text:
                    raise AgentProviderError("invalid_response")
                return completion.text
            with self.lock:
                if state.job is not job or not state.enabled:
                    raise asyncio.CancelledError
                self.world_for(replay, job)
                if not completion.calls:
                    if not job.outcomes and completion.text and claims_order_change(completion.text):
                        return "Изменение заказа не подтверждено."
                    if used == 0:
                        # A direct answer can use order facts from either section of the initial snapshot.
                        job.quoted_orders = {order["order_id"]: order
                                             for order in (*context["orders"], *context["notifications"])
                                             if not order["decision"]}
                        selected = job.seen_orders.get(context["order_id"])
                        if selected and not selected["decision"]:
                            job.quoted_orders.setdefault(selected["order_id"], selected)
                    return sakha_finances(finance) if job.language == "sah" and finance else completion.text
                if used + len(completion.calls) > MAX_CALLS:
                    break
                messages.append(completion.assistant_message)
                state.phase = "executing"
                emit("executing")
                for call in completion.calls:
                    result = self.execute(replay, state, job, call)
                    if call.name == "get_financial_report" and result.get("ok"):
                        finance = result["report"]
                    messages.append({"role": "tool", "tool_call_id": call.id,
                                     "content": json.dumps(result, ensure_ascii=False)})
                    if state.pending:
                        break
                used += len(completion.calls)
                state.phase = "verifying"
                emit("verifying")
                if state.pending:
                    return f"{state.pending.label}?"
            await asyncio.sleep(0)
        return "Не удалось завершить запрос. Уточните, что сделать сначала."

    def monitor(self):
        now = time.monotonic()
        with self.lock:
            for identifier, state in list(self.sessions.items()):
                self.expire(state, now)
                if not state.enabled or state.job or state.pending or state.heartbeat + HEARTBEAT_SECONDS <= now:
                    continue
                replay = self.resolve(identifier)
                scope = state.autonomy_scope
                if not replay or not replay.shift["demo"]:
                    continue
                world = AgentWorld(replay, scope, "shift")
                if state.mode == "autonomous" and world.token != state.armed_token:
                    state.mode, state.armed_token = "manual", None
                    state.record("Сценарий изменился", "cancelled")
                context = world.snapshot()
                simulation = context["simulation"]
                order_ids = {order["order_id"] for order in context["orders"] if not order.get("decision")}
                observation = (scope, world.token, simulation["state"], context["stats"]["completed"])
                prior = state.observation
                state.observation = observation
                paused = simulation["state"] == "paused"
                if state.notice_order and (state.notice_order[:2] != observation[:2]
                                           or (not paused and state.notice_order[2] not in order_ids)):
                    state.notice = state.notice_order = None
                if prior and prior[:2] == observation[:2] and not replay.is_muted():
                    if observation[3] > prior[3]:
                        self.notify(state, ("ride_finished", *observation), "Учебная поездка завершена.", now)
                    elif simulation["state"] == "finished" and prior[2] != "finished":
                        self.notify(state, ("finished", *observation), "Симуляция завершена.", now)
                if not simulation["running"] or context["trip"]:
                    continue
                orders = ranked_orders(world, state.rules)
                choices = [order for order in orders if order["policy"]["eligible"]]
                if choices and state.mode != "autonomous" and not replay.is_muted():
                    order = choices[0]
                    key = (scope, world.token, order["order_id"])
                    if self.notify(state, key, f"Подходящий заказ за {order['fare']} ₽.", now):
                        state.notice_order = key
                if state.mode != "autonomous":
                    continue
                if scope == "replay" and replay.decisions.keys() - replay.completed.keys():
                    continue
                if choices:
                    name, order = "accept_order", choices[0]
                else:
                    name = "decline_order"
                    order = next((item for item in orders if self.auto_allowed(state, name, item)), None)
                if not self.auto_allowed(state, name, order):
                    continue
                event = (scope, world.token, name, order["order_id"])
                if event in state.seen_events:
                    continue
                state.seen_events.append(event)
                outcome = self.mutate(replay, state, world, name, {"order_id": order["order_id"]}, order, None)
                state.record(TOOLS[name].label, "verified" if outcome.get("ok") else "failed")
                if outcome.get("ok") and not replay.is_muted():
                    self.notify(state, ("outcome", *event), short_answer(outcome["text"]), now)

    @staticmethod
    def notify(state, key, text, now):
        if now - state.notice_at < NOTICE_SECONDS or key in state.seen_events:
            return False
        state.seen_events.append(key)
        state.notice, state.notice_at, state.notice_order = {"id": uuid4().hex, "text": text}, now, None
        return True
