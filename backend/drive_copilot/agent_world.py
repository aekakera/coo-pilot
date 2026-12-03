"""Observations and verified mutations for the synthetic driver assistant."""

import math
import re
from typing import get_args
from uuid import uuid4

from . import analytics
from .agent_policy import Scope, Screen
from .commands import validate_command
from .demo_scene import ORDER_VALUES, PARAMETERS, SceneError, integer


class AgentWorldError(ValueError):
    pass


ORDER_ACTIONS = {"accept_order": "accept", "decline_order": "skip", "bid_order": "bid"}
PLAYBACK_ACTIONS = {"set_driver_status", "start_simulation", "pause_simulation", "stop_simulation"}
EVENT_FIELDS = {"from_zone", "to_zone", "fare", "pickup_m", "trip_m", "trip_s", "at_s", "trigger", "revision"}
ORDER_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")
ZONE_ID = re.compile(r"[0-9]{1,3}|other")
METRIC_KINDS = {"fare": "known", "pickup_m": "known", "trip_m": "estimate", "trip_s": "estimate",
                "pickup_s": "estimate", "net_km": "estimate", "net_hour": "estimate", "profit": "estimate"}
FINANCIAL_FIELDS = (
    "available", "earnings", "profit", "cost", "distance_m", "elapsed_s", "cost_basis", "earnings_per_hour",
    "profit_per_hour", "earnings_per_km", "profit_per_km", "average_fare", "expenses", "expense_category_days", "rides",
)


def safe_zone(value):
    return value if isinstance(value, str) and ZONE_ID.fullmatch(value) else None


def zone_label(zone):
    return "Другая зона" if zone == "other" else f"Зона {zone}"


def scene_zone(value):
    if value == "Другая зона":
        return "other"
    if value.startswith("Зона "):
        return safe_zone(value.removeprefix("Зона "))
    return None


def success(text, **data):
    return {"ok": True, "text": text, **data}


def failure(text):
    return {"ok": False, "text": text}


class AgentWorld:
    """Use under the existing session lock; the caller owns permissions and logs."""

    def __init__(self, replay, scope, screen, order_id=None):
        if replay.shift.get("demo") is not True:
            raise AgentWorldError("Действия Копилота доступны в учебной смене.")
        if scope not in get_args(Scope) or screen not in get_args(Screen):
            raise AgentWorldError("Откройте экран учебной смены.")
        self.replay = replay
        self.scope = scope
        self.screen = screen
        self.order_id = order_id
        self.effects = []

    @property
    def scene(self):
        return self.replay.scene

    @property
    def token(self):
        return self.replay.run_id, self.scene.run_id if self.scope == "scene" else None

    def orders(self):
        if self.scope == "scene":
            self.scene.tick()
            visible = self.scene.visible(self.replay.profile.cost_per_km)
            observations = [self._scene_order(row) for row in visible if row["remaining_s"] > 0]
        else:
            self.replay.tick()
            observations = [self._replay_order(row) for row in self.replay.ranked() if ORDER_ID.fullmatch(row["order_id"])]
        for order in observations:
            order["metric_kinds"] = {key: label if order[key] is not None else "unknown"
                                     for key, label in METRIC_KINDS.items()}
        return observations

    def available_order(self, order_id):
        return next((order for order in self.orders() if order["order_id"] == order_id and not order["decision"]), None)

    def _scene_order(self, row):
        profile = self.replay.profile
        zone = scene_zone(row["destination"])
        eligible = (
            row["price"] >= profile.min_fare and row["profit"] > 0
            and (profile.max_pickup_km is None or row["pickup_m"] <= profile.max_pickup_km * 1000)
            and (not profile.excluded_zones or (zone is not None and zone not in profile.excluded_zones))
        )
        return {"order_id": row["order_id"], "fare": row["price"], "pickup_m": row["pickup_m"],
                "trip_m": row["distance_m"], "trip_s": row["route_s"], "pickup_s": row["pickup_s"],
                "net_km": row["profit_km"], "net_hour": row["profit_hour"], "profit": row["profit"],
                "to_zone": zone, "source": "scene", "profile_eligible": eligible, "decision": None}

    @staticmethod
    def _replay_order(row):
        estimate = row["estimate"]
        return {"order_id": row["order_id"], "fare": row["price"], "pickup_m": row["pickup_m"],
                "trip_m": row["trip_distance_m"], "trip_s": row["trip_duration_s"],
                "pickup_s": estimate["duration_s"] - row["trip_duration_s"] if estimate else None,
                "net_km": row["net_km"] if estimate else None, "net_hour": row["net_hour"] if estimate else None,
                "profit": estimate["profit"] if estimate else None, "to_zone": safe_zone(row["to_zone"]),
                "source": row["source"], "profile_eligible": row["eligible"], "decision": row["decision"]}

    def snapshot(self):
        orders = self.orders()
        trip = None
        if self.scope == "scene":
            scene = self.scene
            if scene.trip:
                order = scene.trip["order"]
                trip = {"state": "active", "order_id": order["order_id"], "fare": order["price"],
                        "remaining_s": max(0, math.ceil(scene.trip["ends_at_s"] - scene.elapsed())),
                        "to_zone": scene_zone(order["destination"]), "paused": scene.paused}
            zone = scene_zone(scene.last_trip["order"]["destination"]) if scene.last_trip else None
            stats = {"completed": scene.completed, "earnings": scene.earnings}
        else:
            zone = safe_zone(self.replay.zone)
            stats = {"completed": len(self.replay.completed),
                     "earnings": sum(self.replay.completed.values()) if self.replay.completed else None}
        selected = self.order_id if any(row["order_id"] == self.order_id for row in orders) else None
        if trip and trip["order_id"] == self.order_id:
            selected = trip["order_id"]
        return {"screen": self.screen, "scope": self.scope, "zone": zone, "order_id": selected,
                "orders": orders[:6], "stats": stats, "notifications": [o for o in orders if o["source"] == "smartnotif"][:6],
                "trip": trip, "simulation": self._simulation()}

    def scene_details(self):
        scene = self.scene
        scene.tick()
        config = {key: getattr(scene.config, key) for key in (*PARAMETERS, "automatic_replies")}
        return {"revision": scene.revision, "config": config,
                "observed_event_ids": sorted(scene.observed_events)}

    def financial_report(self, period):
        if self.scope == "replay":
            self.replay.tick()
            report = analytics.report(self.replay, period)
            return {"period": period, **{key: report[key] for key in FINANCIAL_FIELDS}}
        self.scene.tick()
        scene = self.scene
        elapsed = min(scene.elapsed(), scene.config.duration_s)
        distance = scene.completed_distance_m
        return {
            "period": "scene_run", "available": True, "simulated": True, "rides": scene.completed,
            "earnings": scene.earnings, "profit": None, "cost": None, "distance_m": distance,
            "elapsed_s": round(elapsed), "cost_basis": "unknown", "expenses": None,
            "average_fare": round(scene.earnings / scene.completed, 2) if scene.completed else None,
            "earnings_per_hour": round(3600 * scene.earnings / elapsed, 2) if elapsed >= 900 else None,
            "earnings_per_km": round(1000 * scene.earnings / distance, 2) if distance else None,
            "profit_per_hour": None, "profit_per_km": None,
        }

    def maintenance(self):
        self.replay.tick()
        return [{key: value for key, value in item.items() if key in {"kind", "due_day", "status"}}
                for item in analytics.maintenance(self.replay)[:12]]

    def completed_orders(self):
        if self.scope == "scene":
            self.scene.tick()
            last = self.scene.last_trip
            if not last:
                return []
            order = last["order"]
            return [{"order_id": order["order_id"], "fare": order["price"], "trip_m": order["distance_m"]}]
        self.replay.tick()
        complete = reversed(list(self.replay.completed_rides.items())[-6:])
        return [{"order_id": key, "fare": self.replay.completed[key], "trip_m": ride.get("trip_distance_m")}
                for key, ride in complete if ORDER_ID.fullmatch(key)]

    def _simulation(self):
        if self.scope == "replay":
            replay = self.replay
            state = "finished" if replay.now >= replay.end else "running" if replay.playing else "paused"
            return {"state": state, "running": replay.playing, "paused": state == "paused",
                    "elapsed_s": int((replay.now - replay.start).total_seconds())}
        scene = self.scene
        if scene.paused:
            state = "paused"
        elif scene.stopped_elapsed is not None:
            state = "stopped"
        elif scene.running:
            state = "running"
        elif scene.trip is not None:
            state = "finishing_trip"
        else:
            state = "ready" if scene.started_at is None else "finished"
        return {"state": state, "running": state in {"running", "finishing_trip"}, "paused": scene.paused,
                "elapsed_s": int(scene.elapsed())}

    def execute(self, name, args, *, expected_order=None):
        if not isinstance(args, dict) or not isinstance(name, str):
            return failure("Проверьте параметры действия.")
        try:
            if name in ORDER_ACTIONS:
                return self._execute_order(name, args, expected_order)
            if name in PLAYBACK_ACTIONS:
                return self._playback(name, args)
            if self.scope == "scene":
                if name == "update_scene":
                    return self._update_scene(args)
                if name == "create_scene_event":
                    return self._create_scene_event(args)
                if name == "trigger_scene_event":
                    return self._trigger_scene_event(args)
                if name == "generate_scene_prompt" and not args:
                    return self._generate_scene_prompt()
        except SceneError as exc:
            return failure(str(exc))
        return failure("Действие недоступно на этом экране.")

    def _execute_order(self, name, args, expected_order):
        action = ORDER_ACTIONS[name]
        is_bid = action == "bid"
        if set(args) - ({"order_id", "fare"} if is_bid else {"order_id"}):
            return failure("Проверьте параметры заказа.")
        fare = args.get("fare")
        if is_bid and not validate_command({"action": "bid", "value": fare}):
            return failure("Укажите ставку от 1 до 100 000 рублей.")
        if self.scope == "scene" and is_bid:
            return failure("В учебной смене можно принять заказ по указанной цене или пропустить его.")
        order_id = args.get("order_id", self.order_id)
        if not isinstance(order_id, str) or not ORDER_ID.fullmatch(order_id):
            return failure("Укажите заказ.")
        order = self.available_order(order_id)
        if order is None:
            return failure("Заказ уже недоступен.")
        if expected_order is not None and (not isinstance(expected_order, dict)
                                           or any(expected_order.get(k) != v for k, v in order.items())):
            return failure("Условия заказа изменились. Проверьте ленту.")
        if self.scope == "scene":
            if action == "skip":
                self.scene.decline(order_id)
                ok = order_id not in self.scene.offers
                answer = "Учебный заказ пропущен."
            else:
                self.scene.accept(order_id, self.replay.profile.cost_per_km)
                accepted = (self.scene.trip or {}).get("order")
                ok = accepted is not None and accepted["order_id"] == order_id and accepted["price"] == order["fare"]
                answer = "Учебный заказ принят. Поездка началась."
        else:
            replay = self.replay
            ok, answer = replay.decide_order(action, replay.visible.get(order_id), int(fare) if is_bid else None)
            if not ok:
                return failure(answer)
            ok = (order_id in replay.dismissed if action == "skip"
                  else replay.decisions.get(order_id) == (fare if is_bid else order["fare"]))
        if not ok:
            return failure("Действие с заказом не подтверждено.")
        details = {"order_id": order_id, "action": action}
        if action != "skip":
            effective_fare = int(fare) if is_bid else order["fare"]
            details["fare"] = effective_fare
            if self.scope == "replay":
                details["bid"] = effective_fare
        return success(answer, **details)

    def _playback(self, name, args):
        if name == "set_driver_status":
            if set(args) != {"status"} or args["status"] not in ("online", "offline"):
                return failure("Укажите статус «На линии» или «Не на линии».")
            action = "play" if args["status"] == "online" else "pause"
        elif args:
            return failure("Проверьте параметры симуляции.")
        else:
            action = {"start_simulation": "play", "pause_simulation": "pause", "stop_simulation": "stop"}[name]
        if self.scope == "replay":
            if action == "stop":
                return failure("Для учебной смены из архива доступна пауза.")
            self.replay.playback(action, None)
            if self.replay.now >= self.replay.end and (name != "set_driver_status" or action == "play"):
                return failure("Учебная смена завершилась. Начните её заново в настройках.")
        else:
            self.scene.tick()
            if action == "play":
                if not self._simulation()["running"]:
                    self.scene.start()
                self.replay.playback("pause", None)
            elif action == "stop":
                self.scene.stop()
            elif name == "pause_simulation" or self._simulation()["running"]:
                self.scene.pause()
        state = self._simulation()
        if (state["running"] != (action == "play") or (action == "stop" and state["state"] != "stopped")
                or (name == "pause_simulation" and not state["paused"])):
            return failure("Состояние симуляции не подтверждено. Проверьте смену.")
        if name == "set_driver_status":
            text = "Учебная смена на линии." if action == "play" else "Учебная смена не на линии."
        else:
            text = {"play": "Симуляция идёт.", "pause": "Симуляция на паузе.", "stop": "Симуляция остановлена."}[action]
        return success(text, simulation=state)

    def _revision(self, args):
        revision = args.get("revision", self.scene.revision)
        if type(revision) is not int or revision != self.scene.revision:
            raise SceneError("Сцену уже изменили. Загрузите текущую версию.")
        return revision

    def _update_scene(self, args):
        revision = self._revision(args)
        changes = {key: value for key, value in args.items() if key != "revision"}
        if set(changes) == {"config"} and isinstance(changes["config"], dict):
            changes = changes["config"]
        if not changes or set(changes) - PARAMETERS.keys():
            return failure("Укажите числовые настройки сценария.")
        self.scene.update(revision, self.scene.config.export() | changes)
        if self.scene.revision != revision + 1 or any(getattr(self.scene.config, k) != v for k, v in changes.items()):
            return failure("Изменения сцены не подтверждены.")
        return success("Настройки сценария обновлены.", revision=self.scene.revision)

    def _create_scene_event(self, args):
        if set(args) - EVENT_FIELDS:
            return failure("Проверьте параметры события.")
        from_zone, to_zone = safe_zone(args.get("from_zone")), safe_zone(args.get("to_zone"))
        if from_zone is None or to_zone is None:
            return failure("Укажите номера зон подачи и назначения.")
        trigger = args.get("trigger", False)
        if type(trigger) is not bool:
            return failure("Укажите, нужно ли показать заказ сразу.")
        at_s = args.get("at_s")
        if trigger and at_s is not None:
            return failure("Выберите запуск сразу или появление по таймеру.")
        revision = self._revision(args)
        config = self.scene.config.export()
        used = {order["id"] for order in config["orders"]}
        event_id = next(number for number in range(1, ORDER_VALUES["id"][1] + 1) if number not in used)
        config["orders"].append({"id": event_id, "pickup": zone_label(from_zone), "destination": zone_label(to_zone),
                                 "price": args.get("fare"), "pickup_m": args.get("pickup_m"),
                                 "distance_m": args.get("trip_m"), "route_s": args.get("trip_s"), "at_s": at_s})
        order_id = self.scene.update(revision, config, trigger_event_id=event_id if trigger else None)
        if (self.scene.revision != revision + 1 or not any(order.id == event_id for order in self.scene.config.orders)
                or (trigger and not self._is_triggered(order_id, event_id))):
            return failure("Состояние события не подтверждено. Проверьте редактор.")
        if trigger:
            return success("Событие добавлено. Заказ в ленте.", event_id=event_id, order_id=order_id,
                           revision=self.scene.revision)
        return success("Событие добавлено в учебный сценарий.", event_id=event_id, revision=self.scene.revision)

    def _is_triggered(self, order_id, event_id):
        offer = self.scene.offers.get(order_id)
        return offer is not None and offer[0] == event_id

    def _trigger_scene_event(self, args):
        if set(args) != {"event_id"}:
            return failure("Укажите номер события.")
        event_id = integer(args, "event_id", ORDER_VALUES["id"])
        order_id = self.scene.trigger(event_id)
        if not self._is_triggered(order_id, event_id):
            return failure("Появление заказа не подтверждено. Проверьте ленту.")
        return success("Учебный заказ в ленте.", event_id=event_id, order_id=order_id)

    def _generate_scene_prompt(self):
        prompt = self.scene.prompt()
        if not prompt:
            return failure("Сначала измените параметры сценария.")
        self.effects.append({"id": uuid4().hex, "name": "copy_prompt", "text": prompt})
        return success("Промпт готов к копированию.", clipboard_ready=True)
