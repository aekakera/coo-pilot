"""Replay observed market state and record actions in an isolated driver session."""

from __future__ import annotations

import csv
import io
import json
import statistics
import time
from collections import deque
from datetime import UTC, datetime, timedelta
from uuid import uuid4

from . import analytics
from .data import parse_time, stamp
from .demo_scene import SceneRun
from .rules import Profile

LOG_FIELDS = ("ts", "speaker", "order_id", "action", "bid", "text", "real_ts")


def real_time(value):
    if not value:
        return None
    dt = datetime.fromisoformat(value)
    if dt.tzinfo is None or abs((datetime.now(UTC) - dt).total_seconds()) > 90:
        raise ValueError("Укажите актуальное время ISO 8601 с часовым поясом.")
    return dt.astimezone(UTC)


def real_stamp(dt):
    return dt.isoformat(timespec="milliseconds") if dt else None


class Replay:
    def __init__(self, store, rules, session_id, shift, profile=None):
        self.store = store
        self.rules = rules
        self.session_id = session_id
        self.shift = shift
        self.profile = profile or self.load_profile()
        self.start = parse_time(shift["shift_start"])
        self.end = parse_time(shift["shift_end"])
        self.timeline = store.timeline(shift)
        self.evidence = store.bid_bands(shift["dataset"], self.start)
        self.scene = SceneRun()
        self.restart()

    def load_profile(self):
        with self.store.connect() as db:
            row = db.execute("SELECT data FROM profiles WHERE session_id=?", (self.session_id,)).fetchone()
        profile = Profile()
        if row is None:
            return profile
        saved = json.loads(row["data"])
        settings = {name: saved[name] for name in profile.export() if name in saved}
        if settings.get("stt_provider") == "sakha":
            settings["stt_provider"] = "auto"
        return Profile(**settings)

    def update_profile(self, patch):
        values = self.profile.export() | patch
        with self.store.connect() as db:
            db.execute("INSERT OR REPLACE INTO profiles VALUES (?,?)", (self.session_id, json.dumps(values)))
        self.profile = Profile(**values)
        self.order_dirty = True

    def restart(self):
        self.run_id = uuid4().hex
        self.dialogue: deque[tuple[str, str]] = deque(maxlen=3)
        self.speed = 1.0
        self.now = self.start
        self.anchor_sim = self.start
        self.anchor_clock = time.monotonic()
        self.anchor_real = datetime.now(UTC)
        self.playing = False
        self.cursor = 0
        self.zone = None
        self.feed = {}
        self.notices = {}
        self.order_cache = {}
        self.order_dirty = True
        self.visible = {}
        self.demand_key = None
        self.demand = []
        self.dismissed = set()
        self.decisions = {}
        self.completed = {}
        self.completed_rides = {}
        self.announced = set()
        self.last_proactive = -float("inf")
        self.last_spoken_order = None
        self.pending = {}
        self.history = []
        self.latencies = []
        self.muted_until = None
        self.tick()

    def playback(self, action, speed):
        self.tick()
        if action == "restart":
            self.restart()
            return
        self.anchor_sim = self.now
        self.anchor_clock = time.monotonic()
        self.anchor_real = datetime.now(UTC)
        if action == "play" and self.now < self.end:
            self.playing = True
        elif action == "pause":
            self.playing = False
            self.pending = {k: v for k, v in self.pending.items() if not v["proactive"]}
        elif action == "speed":
            self.speed = speed

    def tick(self):
        if self.playing:
            self.now = min(self.end, self.anchor_sim + timedelta(seconds=(time.monotonic() - self.anchor_clock) * self.speed))
        while self.cursor < len(self.timeline) and self.timeline[self.cursor][0] <= self.now:
            event_time, kind, item = self.timeline[self.cursor]
            self.cursor += 1
            if kind == "feed":
                if item["driver_zone"]:
                    self.zone = item["driver_zone"]
                ids = item["order_ids"].split(";") if item["order_ids"] else []
                self.feed = {key.strip(): int(pickup) if pickup.strip() else None
                             for key, pickup in zip(ids, item["pickup_m"].split(";"))}
            elif kind == "notice":
                if item["driver_zone"]:
                    self.zone = item["driver_zone"]
                self.notices[item["order_id"]] = (item, event_time + timedelta(seconds=self.rules.config["notification_ttl_s"]))
            elif item["bid_price"] is not None and self.decisions.get(item["order_id"]) == item["bid_price"]:
                self.completed[item["order_id"]] = item["bid_price"]
                trip = self.store.orders(self.shift["dataset"], [item["order_id"]], event_time).get(item["order_id"], {})
                self.completed_rides[item["order_id"]] = {**item, "trip_distance_m": trip.get("trip_distance_m")}
            self.order_dirty = True
        expired = [key for key, (_, expiry) in self.notices.items() if expiry <= self.now]
        for key in expired:
            del self.notices[key]
        demand_key = (self.now.date(), self.now.hour, self.now.minute // 15, self.zone)
        if self.demand_key != demand_key:
            self.demand = self.store.demand(self.shift["dataset"], self.now, self.zone)
            self.demand_key = demand_key
            self.order_dirty = True
        if self.order_dirty or expired:
            self.refresh_orders()
        if self.playing and self.now >= self.end:
            self.playing = False
        self.pending = {key: item for key, item in self.pending.items() if self.speech_valid(item)}
        self.consider_speech()

    def refresh_orders(self):
        active = list(dict.fromkeys([*self.feed, *self.notices]))
        self.order_cache.update(self.store.orders(
            self.shift["dataset"], [key for key in active if key not in self.order_cache], self.now,
        ))
        demand = {item["zone"]: item for item in self.demand}
        self.visible = {}
        for key in active:
            if key not in self.order_cache or key in self.completed:
                continue
            order = self.order_cache[key]
            notice, expiry = self.notices.get(key, ({}, None))
            result = self.rules.assess(
                order, pickup=notice["pickup_m"] if notice else self.feed.get(key),
                price=notice.get("price"), source="smartnotif" if notice else "feed", profile=self.profile,
                now=self.now, demand=demand, evidence=self.evidence, expires=stamp(expiry) if expiry else None,
            )
            if result is not None:
                result["decision"] = "bid" if key in self.decisions else "skip" if key in self.dismissed else None
                self.visible[key] = result
        self.order_dirty = False

    def ranked(self):
        return sorted(self.visible.values(), key=lambda o: (-o["score"], o["order_id"]))

    def recommendation(self):
        return next((o for o in self.ranked() if o["eligible"] and not o["decision"] and
                     o["score"] >= self.rules.config["recommend_score"]), None)

    @staticmethod
    def recommendation_text(order):
        pickup = f'{order["pickup_m"] / 1000:g}'.replace(".", ",")
        return f'Советую заказ {order["order_id"]}. Подача {pickup} километра. Ставка {order["bid"]} рублей.'

    def consider_speech(self):
        clock = time.monotonic()
        if not self.playing or self.is_muted() or clock - self.last_proactive < self.rules.config["speech_gap_s"] or self.pending:
            return
        top = self.recommendation()
        if not top or top["order_id"] in self.announced:
            return
        runner_up = next((o for o in self.ranked() if o["order_id"] != top["order_id"] and o["eligible"] and not o["decision"]), None)
        if runner_up and top["score"] - runner_up["score"] < self.rules.config["min_lead_score"] and top["score"] < 80:
            return
        self.queue_speech(self.recommendation_text(top), "recommend", order=top, bid=top["bid"], proactive=True)

    def is_muted(self):
        return self.muted_until is not None and datetime.now(UTC) < self.muted_until

    def queue_speech(self, text, action="info", *, order=None, bid=None, proactive=False, driver_end=None, order_id=None,
                     required_orders=()):
        key = uuid4().hex
        quotes = {item["order_id"]: self.quote(item) for item in required_orders}
        if order is not None:
            quotes[order["order_id"]] = self.quote(order)
        item = {
            "id": key, "text": text, "action": action, "bid": bid,
            "order_id": order["order_id"] if order else order_id,
            "expires_at": order.get("expires_at") if order else None,
            "quotes": quotes,
            "proactive": proactive, "driver_end": driver_end,
            "deadline": time.monotonic() + (4 if proactive else 15), "checked": None, "display_seq": None,
        }
        self.pending[key] = item
        return self.public_speech(item)

    @staticmethod
    def public_speech(item):
        return {k: item[k] for k in ("id", "text", "order_id", "action", "expires_at")}

    @staticmethod
    def quote(order):
        return tuple(order[field] for field in ("price", "pickup_m", "bid", "source"))

    def speech_valid(self, item):
        if time.monotonic() >= item["deadline"]:
            return False
        for order_id, quote in item["quotes"].items():
            order = self.visible.get(order_id)
            if order is None or order_id in self.decisions or order_id in self.dismissed:
                return False
            if self.quote(order) != quote:
                return False
            if order["expires_at"] and self.now >= parse_time(order["expires_at"]):
                return False
        if not item["proactive"]:
            return True
        order = self.visible.get(item["order_id"])
        return bool(order and order["eligible"] and order["score"] >= self.rules.config["recommend_score"]
                    and self.playing and self.now < self.end and not self.is_muted())

    def check_speech(self, key):
        self.tick()
        item = self.pending.get(key)
        if item is None:
            return False
        item["checked"] = time.monotonic()
        return True

    def start_speech(self, key, at):
        item = self.pending.get(key)
        if item is None or item["checked"] is None or time.monotonic() - item["checked"] > 3:
            return False
        # The client checks availability immediately before playback and returns the audio start.
        self.pending.pop(key)
        if item["proactive"]:
            self.announced.add(item["order_id"])
            self.last_proactive = time.monotonic()
        self.tick()
        self.log("assistant", item["action"], item["text"], item["order_id"], item["bid"], at,
                 replace=item["display_seq"])
        if item["order_id"] in item["quotes"]:
            self.last_spoken_order = item["order_id"]
        if item["driver_end"] is not None:
            delay = (at - item["driver_end"]).total_seconds()
            if delay >= 0:
                self.latencies.append(round(delay * 1000))
        return True

    def log(self, speaker, action, text, order_id=None, bid=None, actual=None, *, replace=None):
        now = self.now
        if self.playing and actual is not None and self.anchor_real <= actual:
            now = min(self.end, self.anchor_sim + (actual - self.anchor_real) * self.speed)
        event = dict(ts=stamp(now), speaker=speaker, order_id=order_id, action=action, bid=bid, text=text,
                     real_ts=real_stamp(actual), spoken=actual is not None)
        sequence = len(self.history) if replace is None else replace
        with self.store.connect() as db:
            db.execute("INSERT OR REPLACE INTO events VALUES (?,?,?)", (self.run_id, sequence, json.dumps(event, ensure_ascii=False)))
        if replace is None:
            self.history.append(event)
        else:
            self.history[replace] = event
        return sequence

    def csv_log(self):
        stream = io.StringIO(newline="")
        writer = csv.DictWriter(stream, fieldnames=LOG_FIELDS, extrasaction="ignore")
        writer.writeheader()
        with self.store.connect() as db:
            events = [json.loads(row["data"]) for row in db.execute(
                "SELECT data FROM events WHERE run_id=? ORDER BY seq", (self.run_id,),
            )]
            for event in sorted((e for e in events if e["spoken"]), key=lambda e: e["real_ts"]):
                writer.writerow(event)
        return stream.getvalue()

    def stats(self):
        utterances = [event for event in self.history if event["speaker"] == "assistant" and event["spoken"]]
        words = [len(e["text"].split()) for e in utterances]
        return {
            "completed": len(self.completed), "earnings": sum(self.completed.values()) if self.completed else None,
            "commands": sum(event["speaker"] == "driver" for event in self.history),
            "mean_words": round(statistics.mean(words), 1) if words else None,
            "median_voice_ms": round(statistics.median(self.latencies)) if self.latencies else None,
        }

    def state(self, diagnostics):
        self.tick()
        total = (self.end - self.start).total_seconds()
        return {
            "shift": self.shift, "now": stamp(self.now), "playing": self.playing, "speed": self.speed, "run_id": self.run_id,
            "zone": self.zone, "progress": (self.now - self.start).total_seconds() / total if total else 0,
            "orders": [o for o in self.ranked() if o["order_id"] in self.feed],
            "recommendation": self.recommendation(),
            "notifications": [o for o in self.ranked() if o["order_id"] in self.notices],
            "demand": self.demand, "profile": self.profile.export(), "history": self.history[-100:],
            "stats": self.stats(), "cockpit": analytics.shift_summary(self), "diagnostics": diagnostics,
            "speech": [self.public_speech(item) for item in self.pending.values()],
            "muted_until": real_stamp(self.muted_until) if self.is_muted() else None,
        }

    def command_context(self):
        self.tick()
        active_keys = ("order_id", "price", "score", "reasons", "bid", "from_zone", "to_zone", "pickup_m",
                       "trip_distance_m", "estimate", "net_hour", "net_km")
        return {
            "zone": self.zone, "shift_time": stamp(self.now), "shift_playing": self.playing, "stats": self.stats(),
            "profile": self.profile.export(), "cockpit": analytics.shift_summary(self),
            "archive_context": not self.shift["demo"],
            "active_orders": [{key: order[key] for key in active_keys} for order in self.ranked()[:5]],
            "recommendation_order_id": (self.recommendation() or {}).get("order_id"),
            "recent_dialogue": [{"speaker": row["speaker"], "text": row["text"][:180]} for row in self.history[-4:]],
        }

    def decide_order(self, action, order, fare=None):
        """Record a decision on the observation prepared under the session lock."""
        if order is None or order["decision"] or self.now >= self.end:
            return False, "Заказ уже недоступен."
        key = order["order_id"]
        if key in self.decisions or key in self.dismissed:
            return False, "Заказ уже недоступен."
        if action == "skip":
            self.dismissed.add(key)
            answer = "Заказ пропущен."
        elif action in {"bid", "accept"}:
            fare = order["price"] if action == "accept" else fare
            self.decisions[key] = fare
            answer = f"Ставка {fare} рублей записана."
        else:
            return False, "Действие с заказом недоступно."
        self.order_dirty = True
        return True, answer

    def command(self, intent, text, target, driver_end, *, focus_locked=False, general_answer=None, defer_reply=False,
                record=True):
        self.tick()
        action = intent.get("action", "") if intent else ""
        value = intent.get("value") if intent else None
        target = (intent or {}).get("order_id") or target
        order = self.visible.get(str(target)) if target is not None or focus_locked else self.command_order()
        self.pending = {key: item for key, item in self.pending.items() if not item["proactive"]}
        linked = order["order_id"] if order and action in {"bid", "accept", "skip", "repeat", "explain"} else None
        offer = (value if action == "bid" else order["price"] if action == "accept" else None) if linked and not order["decision"] else None
        if record:
            self.log("driver", "command", text, linked, offer, driver_end)
        detail = None
        required_orders = ()
        if action in {"bid", "accept", "skip"}:
            _, answer = self.decide_order(action, order, offer)
        elif action in {"min_fare", "max_pickup_km", "set_filters", "exclude_zone", "reset_filters"}:
            answer = self.set_filters(action, intent)
        elif action == "earnings":
            earned = self.stats()["earnings"]
            answer = f"Подтверждённый заработок {earned} рублей." if earned is not None else "Подтверждённых поездок пока нет."
        elif action == "goal":
            summary = analytics.shift_summary(self)
            if not summary["available"]:
                answer = "В этом наборе нет данных для проверки заработка."
            elif not summary["goal"]:
                answer = "Задайте цель в настройках водителя."
            elif summary["remaining"]:
                answer = f'До цели по выручке осталось {summary["remaining"]} рублей.'
            else:
                answer = f'Цель достигнута. Выручка {summary["earnings"]} рублей.'
        elif action == "strategy":
            suggestion = analytics.opportunity_zone(self.demand)
            if suggestion is None:
                answer = "Пока мало данных о спросе. Сравните заказы, которые уже есть в ленте."
            elif suggestion["historical"]:
                answer = f'По истории выделяется зона {suggestion["zone"]}. Проверьте текущие заказы перед выездом.'
            else:
                answer = f'Посмотрите заказы в зоне {suggestion["zone"]}. В последнем срезе там было {suggestion["orders"]} заказов.'
        elif action == "shift_review":
            summary = analytics.report(self, "week")
            if not summary["rides"]:
                answer = "За семь дней пока нет подтверждённых поездок для анализа."
            elif summary["estimated_days"]:
                answer = f'За семь дней {summary["earnings"]} рублей выручки. Уточните топливо и другие расходы, чтобы проверить прибыль.'
            elif summary["profit"] is not None:
                answer = f'За семь дней прибыль {summary["profit"]} рублей. При выборе заказа учитывайте время и дорогу до подачи.'
            else:
                answer = f'За семь дней {summary["earnings"]} рублей выручки. Для прибыли не хватает данных о расходах.'
        elif action == "demand":
            rows = self.demand
            best = next((r for r in rows if r["orders"] or r["average_orders"]), None)
            answer = f"Больше всего заказов в зоне {best['zone']}." if best else "Данных о спросе пока нет."
        elif action == "compare_orders":
            options = [item for item in self.ranked() if item["eligible"] and not item["decision"]]
            if not options:
                answer = "Сейчас нет подходящих заказов."
            else:
                detail = options[0]
                linked = detail["order_id"]
                if len(options) == 1:
                    answer = f"Подходит только заказ {linked}, {detail['price']} рублей."
                else:
                    alternative = options[1]
                    required_orders = (alternative,)
                    answer = f"У заказа {linked} {detail['score']} из 100, у заказа {alternative['order_id']} {alternative['score']} из 100."
        elif action in {"repeat", "explain"}:
            if order is None:
                answer = "Нет доступного заказа."
            else:
                detail = order
                estimate = order["estimate"]
                if action == "repeat":
                    answer = f'Заказ {order["order_id"]}, цена {order["price"]} рублей.'
                elif estimate is None:
                    answer = "Расстояние до подачи неизвестно. Полную выгоду пока нельзя оценить."
                else:
                    answer = (f'Около {estimate["profit"]} рублей после расчётных расходов. '
                              f'Примерно {max(1, round(estimate["duration_s"] / 60))} минут с подачей.')
        elif action == "mute":
            self.muted_until = datetime.now(UTC) + timedelta(minutes=value or 5)
            answer = "Уведомления поставлены на паузу."
        elif action == "help":
            answer = "Скажите «бери», «пропусти», «ставь 400» или «где больше заказов»."
        elif general_answer:
            answer = general_answer
        else:
            answer = "Не понял команду. Попробуйте «сравни заказы» или «какие команды»."
        if defer_reply:
            return answer, detail, linked
        return self.reply_to_command(answer, detail, linked, driver_end, required_orders=required_orders)

    def reply_to_command(self, answer, detail, linked, driver_end, *, required_orders=()):
        seq = self.log("assistant", "info", answer, linked)
        speech = self.queue_speech(answer, order=detail, order_id=linked, driver_end=driver_end,
                                   required_orders=required_orders)
        self.pending[speech["id"]]["display_seq"] = seq
        return {"text": answer, "speech": speech}

    def command_order(self):
        if self.last_spoken_order is not None:
            spoken = self.visible.get(self.last_spoken_order)
            if spoken is None or not spoken["decision"]:
                return spoken
        return self.recommendation() or next((o for o in self.ranked() if not o["decision"]), None)

    def set_filters(self, action, intent):
        value = intent.get("value")
        if action == "reset_filters":
            self.update_profile({"min_fare": 0, "max_pickup_km": None, "excluded_zones": []})
            return "Фильтры сброшены."
        if action == "exclude_zone":
            zone = "other" if value == "outskirts" else str(value)
            self.update_profile({"excluded_zones": sorted(set(self.profile.excluded_zones) | {zone})})
            return "Загородные заказы скрыты." if zone == "other" else f"Зона {zone} исключена."
        if action == "set_filters":
            patch = {key: intent[key] for key in ("min_fare", "max_pickup_km") if key in intent}
        else:
            patch = {action: value}
        self.update_profile(patch)
        if len(patch) == 2:
            return f'От {patch["min_fare"]} рублей, подача до {patch["max_pickup_km"]:g} километров.'
        if "min_fare" in patch:
            return f'Покажу заказы от {patch["min_fare"]} рублей.'
        return f'Подача до {patch["max_pickup_km"]:g} километров.'
