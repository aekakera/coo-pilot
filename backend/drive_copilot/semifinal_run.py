"""A 1× run with separate market, actions and a journal of actual utterances."""

import csv
import io
import json
import math
import time
from collections import OrderedDict
from dataclasses import dataclass, field, replace
from datetime import datetime, timedelta, timezone
from threading import RLock
from uuid import uuid4

from .data import DatasetError, stamp
from .semifinal_case import CaseMarket, DURATION
from .semifinal_rules import ADVICE, MUTATIONS, Conditions, classify, ranked, recommendable, rubles, short_order
from .simulator import LOG_FIELDS


VERSION = "semifinal-1.0"
GAP = 24
MISSING = "Заказ уже недоступен."


class RunError(ValueError):
    def __init__(self, message, status=409):
        super().__init__(message)
        self.status = status


@dataclass(frozen=True)
class Reply:
    text: str
    order_ids: tuple[str, ...] = ()
    bid: int | None = None
    quotes: dict = field(default_factory=dict)
    action: str = "info"
    anchor: str | None = None
    outcome: str = "answered"


@dataclass
class Speech:
    id: str
    reply: Reply
    deadline: float
    proactive: bool = False
    turn: str | None = None
    lease: str | None = None
    permitted_at: float | None = None

    def public(self):
        return {"id": self.id, "text": self.reply.text, "action": self.reply.action,
                "proactive": self.proactive, "turn": self.turn}


class Journal:
    def __init__(self, store):
        self.store = store
        with store.connect() as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS semifinal_runs (
                    id TEXT PRIMARY KEY, owner TEXT NOT NULL, dataset TEXT, shift TEXT, parent TEXT,
                    start_ms INTEGER, offset_min INTEGER, aborted INTEGER DEFAULT 0);
                CREATE INDEX IF NOT EXISTS semifinal_owner ON semifinal_runs(owner,start_ms);
                CREATE TABLE IF NOT EXISTS semifinal_finished (run TEXT PRIMARY KEY);
                CREATE TABLE IF NOT EXISTS semifinal_speech (
                    run TEXT, key TEXT, wall_ms INTEGER, phrase TEXT, PRIMARY KEY(run,key));
                CREATE TABLE IF NOT EXISTS semifinal_audit (
                    run TEXT, turn TEXT, entry TEXT, PRIMARY KEY(run,turn));
            """)

    def finish(self, run_id):
        with self.store.connect() as db:
            db.execute("INSERT OR IGNORE INTO semifinal_finished (run) VALUES (?)", (run_id,))

    def export(self, owner, run_id):
        with self.store.connect() as db:
            if not db.execute("SELECT 1 FROM semifinal_runs WHERE owner=? AND id=?", (owner, run_id)).fetchone():
                raise RunError("Прогон не найден.", 404)
            rows = db.execute("SELECT phrase FROM semifinal_speech WHERE run=? ORDER BY wall_ms,rowid", (run_id,)).fetchall()
        out = io.StringIO(newline="")
        writer = csv.DictWriter(out, fieldnames=LOG_FIELDS)
        writer.writeheader()
        for line in rows:
            record = json.loads(line["phrase"])
            ids = record.pop("order_ids")
            for pointer in ids or ("",):
                writer.writerow(dict(record, order_id=pointer))
        return out.getvalue()

    def diagnostics(self, owner, run_id):
        with self.store.connect() as db:
            if not db.execute("SELECT 1 FROM semifinal_runs WHERE owner=? AND id=?", (owner, run_id)).fetchone():
                raise RunError("Прогон не найден.", 404)
            return [json.loads(row["entry"]) for row in db.execute(
                "SELECT entry FROM semifinal_audit WHERE run=? ORDER BY rowid", (run_id,))]


class Run:
    def __init__(self, journal, market, run_id, start_ms, offset_min, mono=None):
        self.journal, self.market, self.id = journal, market, run_id
        self.clock = mono or time.monotonic
        self.zero, self.start_ms = self.clock(), start_ms
        self.tz = timezone(timedelta(minutes=offset_min))
        self.conditions = Conditions()
        self.decisions = {}
        self.spoken = set()
        self.last = None
        self.last_audio_until = 0
        self.hearing_until = 0
        self.muted_until = 0
        self.last_auto = float("-inf")
        self.pending = {}
        self.turns = OrderedDict()
        self.turn_audit = {}
        self.closed = False
        self.finished = False
        self.reply = None
        self.lock = RLock()

    def elapsed(self):
        return min(DURATION, max(0, self.clock()-self.zero))

    def fresh(self, quotes):
        return all(key in self.market.visible and self.market.visible[key].quote == quote for key, quote in quotes.items())

    def tick(self):
        second = self.elapsed()
        visible = self.market.advance(second)
        expired = []
        for key, item in self.pending.items():
            if item.lease:
                # The actual start may arrive after the next market tick. Keep the receipt long enough to log what played.
                if self.clock()-item.permitted_at > 6:
                    expired.append(key)
                continue
            if second >= DURATION or self.clock() >= item.deadline or not self.fresh(item.reply.quotes):
                expired.append(key)
        for key in expired:
            self.pending.pop(key, None)
        return visible

    def snapshot(self):
        self.tick()
        elapsed = self.elapsed()
        if elapsed < DURATION and not self.closed:
            self.offer_advice()
        elif not self.closed and not self.finished:
            self.journal.finish(self.id)
            self.finished = True
        return {"id": self.id, "phase": "finished" if self.finished or self.closed else "running",
                "seconds": math.floor(elapsed), "duration": DURATION, "playback": 1,
                **self.market.line(), "pending": [item.public() for item in self.pending.values() if not item.lease],
                "conditions": {"min_fare": self.conditions.min_fare, "max_pickup_km": self.conditions.max_pickup_km,
                               "excluded_zone": self.conditions.excluded_zone},
                "decisions": dict(self.decisions), "reply": self.reply}

    def offer_advice(self):
        now = self.clock()
        if self.pending or now < max(self.last_auto+GAP, self.hearing_until, self.last_audio_until, self.muted_until):
            return
        candidate = next((order for order in ranked(self.market.visible.values(), self.conditions)
                          if order.id not in self.spoken and order.id not in self.decisions
                          and recommendable(order, self.conditions)), None)
        if candidate:
            reply = Reply(f"Бери. {short_order(candidate)}", (candidate.id,), quotes={candidate.id: candidate.quote},
                          action="recommend", anchor=candidate.id)
            self.enqueue(reply, proactive=True)

    def hearing_began(self):
        self.hearing_until = self.clock()+7
        self.reject_unplayed()

    def hearing_ended(self):
        self.hearing_until = self.clock()+1.2

    def reject_unplayed(self):
        for key, item in list(self.pending.items()):
            if not item.lease:
                self.pending.pop(key, None)

    def enqueue(self, reply, *, proactive=False, turn=None):
        if not self.fresh(reply.quotes) or self.elapsed() >= DURATION or self.closed:
            return None
        item = Speech(uuid4().hex, reply, self.clock()+(3.5 if proactive else 12), proactive, turn)
        self.pending[item.id] = item
        return item.public()

    def permit(self, speech_id):
        self.tick()
        item = self.pending.get(speech_id)
        if not item or item.lease or self.closed or self.elapsed() >= DURATION or not self.fresh(item.reply.quotes):
            return {"valid": False}
        if item.proactive:
            order = self.market.visible.get(item.reply.anchor)
            if self.clock() < max(self.hearing_until, self.muted_until) or not order or not recommendable(order, self.conditions):
                return {"valid": False}
        item.lease, item.permitted_at = uuid4().hex, self.clock()
        return {"valid": True, "lease": item.lease}

    def audio_started(self, speech_id, lease, at_ms, duration_ms, client_timing):
        item = self.pending.get(speech_id)
        if not item or item.lease != lease or self.clock()-item.permitted_at > 6 or self.closed:
            return False
        relative = self.relative(at_ms)
        if not 0 <= relative < DURATION:
            return False
        permitted_ms = self.start_ms+round((item.permitted_at-self.zero)*1000)
        if not permitted_ms-180 <= at_ms <= permitted_ms+2500:
            return False
        phrase = self.phrase("assistant", item.reply, at_ms)
        audit = self.turn_audit.get(item.turn, {})
        with self.journal.store.connect() as db:
            db.execute("INSERT INTO semifinal_speech VALUES (?,?,?,?)", (self.id, speech_id, at_ms, json.dumps(phrase, ensure_ascii=False)))
            if audit:
                audit.update(client_timing, played_ms=at_ms, response_ms=at_ms-audit["driver_ms"])
                db.execute("UPDATE semifinal_audit SET entry=? WHERE run=? AND turn=?",
                           (json.dumps(audit, ensure_ascii=False), self.id, item.turn))
        self.pending.pop(speech_id, None)
        self.last_audio_until = self.clock()+min(7, max(.3, duration_ms/1000))
        if item.reply.action in {"announce", "recommend"}:
            self.spoken.update(item.reply.order_ids)
            if item.proactive:
                self.last_auto = self.clock()
        if item.reply.anchor:
            anchor = item.reply.anchor
            self.last = (anchor, item.reply.quotes.get(anchor), at_ms)
        return True

    def relative(self, milliseconds):
        return (milliseconds-self.start_ms)/1000

    def phrase(self, speaker, reply, at_ms):
        elapsed = min(DURATION, max(0, self.relative(at_ms)))
        return {"ts": stamp(self.market.start+timedelta(seconds=elapsed)), "speaker": speaker,
                "order_ids": reply.order_ids, "action": "command" if speaker == "driver" else reply.action,
                "bid": reply.bid, "text": reply.text, "real_ts": datetime.fromtimestamp(at_ms/1000, self.tz).isoformat(
                    sep=" ", timespec="milliseconds")[:-6]}

    def command(self, turn, text, at_ms, stt_ms, upload_ms=0):
        prior = self.turns.get(turn)
        if prior:
            if (text, at_ms) != prior[0]:
                raise RunError("Этот запрос уже использован для другой фразы.")
            # A lost HTTP reply can be inspected without repeating the action or the sound.
            return dict(prior[1], duplicate=True, speech=None)
        self.tick()
        if self.closed or self.elapsed() >= DURATION or not 0 <= self.relative(at_ms) < DURATION:
            raise RunError("Прогон завершён.")
        if not -.5 <= self.elapsed()-self.relative(at_ms) <= 12:
            raise RunError("Фраза пришла слишком поздно. Проверьте текущий заказ.")
        self.hearing_ended()
        self.reject_unplayed()
        clock = self.clock()
        intent = classify(text)
        updates = dict(self.decisions)
        outcome, conditions, muted, spoken_bid = self.resolve(intent, at_ms, updates)
        action_ms = max(0, round((self.clock()-clock)*1000))
        heard = self.phrase("driver", Reply(text, outcome.order_ids, spoken_bid), at_ms)
        audit = {"turn": turn, "driver_ms": at_ms, "stt_ms": stt_ms, "decision_ms": action_ms, "upload_ms": upload_ms,
                 "intent": intent["action"] if intent else "unknown", "outcome": outcome.outcome,
                 "order_ids": list(outcome.order_ids), "played_ms": None, "response_ms": None}
        with self.journal.store.connect() as db:
            db.execute("INSERT INTO semifinal_speech VALUES (?,?,?,?)", (self.id, "driver-"+turn, at_ms, json.dumps(heard, ensure_ascii=False)))
            db.execute("INSERT INTO semifinal_audit VALUES (?,?,?)", (self.id, turn, json.dumps(audit, ensure_ascii=False)))
        self.decisions, self.conditions, self.muted_until = updates, conditions, muted
        self.reply = {"text": outcome.text, "outcome": outcome.outcome}
        self.turn_audit[turn] = audit
        result = {"speech": self.enqueue(outcome, turn=turn), "reply": self.reply, "duplicate": False,
                  "heard": text, "decision_ms": action_ms}
        self.turns[turn] = ((text, at_ms), result)
        return result

    def resolve(self, intent, at_ms, updates):
        reply, bid = Reply("Не разобрал команду. Повторите.", outcome="unrecognized"), None
        conditions, muted = self.conditions, self.muted_until
        if not intent:
            return reply, conditions, muted, bid
        mode = intent["action"]
        if mode in MUTATIONS or mode in ADVICE - {"compare_orders"}:
            reply, bid = self.order_command(mode, intent, at_ms, updates)
        elif mode == "compare_orders":
            orders = ranked(self.market.visible.values(), conditions)[:2]
            if not orders:
                reply = Reply("Подходящих заказов сейчас нет.")
            else:
                ids = tuple(order.id for order in orders)
                quotes = {order.id: order.quote for order in orders}
                if len(orders) == 1:
                    reply = Reply(short_order(orders[0]), ids, quotes=quotes, anchor=ids[0])
                else:
                    reply = Reply(f"Лучше {short_order(orders[0])} Второй заказ {rubles(orders[1].fare)}.", ids,
                                  quotes=quotes, anchor=ids[0])
        elif mode == "earnings":
            reply = Reply("Завершённых поездок в записи нет. Выручка неизвестна.")
        elif mode == "demand":
            reply = Reply(f"В текущей ленте {len(self.market.feed)} заказов. Данных о спросе по зонам нет.")
        elif mode == "mute":
            muted = self.clock()+min(DURATION, intent["value"]*60)
            reply = Reply("Подсказки на паузе.")
        elif mode in {"min_fare", "max_pickup_km", "set_filters", "reset_filters", "clear_fare", "clear_pickup", "exclude_zone"}:
            if mode == "reset_filters":
                conditions = Conditions()
                reply = Reply("Ограничения сняты.", outcome="conditions")
            else:
                patch = {
                    "min_fare": {"min_fare": intent.get("value")}, "max_pickup_km": {"max_pickup_km": intent.get("value")},
                    "clear_fare": {"min_fare": 0}, "clear_pickup": {"max_pickup_km": None},
                    "exclude_zone": {"excluded_zone": str(intent.get("value"))},
                    "set_filters": {key: intent[key] for key in ("min_fare", "max_pickup_km") if key in intent},
                }[mode]
                conditions = replace(conditions, **patch)
                limits = []
                if conditions.min_fare:
                    limits.append("от "+rubles(conditions.min_fare))
                if conditions.max_pickup_km is not None:
                    limits.append(f"подача до {conditions.max_pickup_km:g} километра")
                if conditions.excluded_zone:
                    limits.append(f"без зоны {conditions.excluded_zone}")
                reply = Reply("Условия: "+", ".join(limits)+"." if limits else "Ограничения сняты.", outcome="conditions")
        return reply, conditions, muted, bid

    def order_command(self, mode, intent, at_ms, updates):
        bid = intent.get("value") if mode == "bid" and "delta" not in intent else None
        target, quote, began = self.last or (None, None, None)
        if began and began > at_ms:
            target, quote = None, None
        if not target and mode in ADVICE:
            choices = ranked(self.market.visible.values(), self.conditions)
            if choices:
                target, quote = choices[0].id, choices[0].quote
        if not target:
            return Reply("Сначала обсудим доступный заказ.", outcome="no_focus"), bid
        if intent.get("order_id", target) != target:
            return Reply("Подтвердите последний озвученный заказ.", outcome="other_focus"), bid
        ids = (target,)
        order = self.market.visible.get(target)
        if not order:
            return Reply(MISSING, ids, outcome="stale"), bid
        if mode in MUTATIONS and quote != order.quote:
            return Reply("Условия заказа изменились.", ids, outcome="changed"), bid
        quotes = {target: order.quote}
        if mode in ADVICE:
            if mode == "suggest_bid":
                return Reply(f"Предложи {rubles(order.fare)}.", ids, order.fare, quotes, anchor=target), None
            if mode == "advice":
                if target in updates and updates[target]["action"] in {"accept", "skip"}:
                    return Reply("Решение по этому заказу уже записано.", ids), None
                yes = recommendable(order, self.conditions)
                answer = "Бери. " if yes else "Я бы пропустил. "
                return Reply(answer+short_order(order), ids, quotes=quotes, anchor=target,
                             action="recommend" if yes else "info"), None
            return Reply(short_order(order), ids, quotes=quotes, anchor=target), None
        if not self.conditions.permits(order) and mode != "skip":
            return Reply("Заказ вне ваших условий.", ids, outcome="blocked"), bid
        previous = updates.get(target)
        if previous and previous["action"] in {"accept", "skip"} and previous["action"] != mode:
            return Reply("Решение по этому заказу уже записано.", ids, outcome="conflict"), bid
        if mode == "bid":
            amount = bid if bid is not None else (previous["bid"] if previous and previous["bid"] else order.fare)+intent["delta"]
            if not 1 <= amount <= 100_000:
                return Reply("Ставка вне допустимого диапазона.", ids, outcome="blocked"), bid
            if previous and previous == {"action": "bid", "bid": amount}:
                return Reply("Эта ставка уже записана.", ids, outcome="duplicate_order"), bid
            updates[target] = {"action": "bid", "bid": amount}
            return Reply(f"Ставка {rubles(amount)}.", ids, amount, outcome="bid"), bid
        if previous and previous["action"] == mode:
            repeat = "Заказ уже принят." if mode == "accept" else "Заказ уже пропущен."
            return Reply(repeat, ids, outcome="duplicate_order"), None
        updates[target] = {"action": mode, "bid": (previous["bid"] if previous else order.fare) if mode == "accept" else None}
        return Reply("Взял." if mode == "accept" else "Пропустил.", ids, outcome=mode), None


class Runs:
    def __init__(self, journal, catalog):
        self.journal, self.catalog = journal, catalog
        self.lock = RLock()
        self.active = OrderedDict()

    def get(self, owner, identifier):
        with self.lock:
            return self.active.get((owner, identifier))

    def latest(self, owner):
        with self.journal.store.connect() as db:
            row = db.execute("""SELECT *, EXISTS(SELECT 1 FROM semifinal_finished AS f WHERE f.run=r.id) AS finished
                                FROM semifinal_runs AS r WHERE owner=? ORDER BY start_ms DESC LIMIT 1""",
                             (owner,)).fetchone()
        if not row:
            return None
        active = self.get(owner, row["id"])
        if active and not active.closed:
            with active.lock:
                return active.snapshot()
        if row["finished"]:
            return {"id": row["id"], "phase": "finished", "seconds": DURATION, "duration": DURATION,
                    "recoverable": False}
        elapsed = min(DURATION, max(0, (round(time.time()*1000)-row["start_ms"])//1000))
        return {"id": row["id"], "phase": "saved", "seconds": elapsed, "duration": DURATION,
                "recoverable": elapsed < 120 and row["parent"] is None and not row["aborted"]}

    def start(self, owner, dataset, shift, offset, restart=None):
        with self.lock:
            now = round(time.time()*1000)
            with self.journal.store.connect() as db:
                previous = db.execute("SELECT * FROM semifinal_runs WHERE owner=? ORDER BY start_ms DESC LIMIT 1", (owner,)).fetchone()
            recent = previous and not previous["aborted"] and 0 <= now-previous["start_ms"] < DURATION*1000
            if restart:
                if not recent or restart != previous["id"] or previous["parent"] or now-previous["start_ms"] >= 120_000:
                    raise RunError("Повторный запуск доступен один раз в первые две минуты после сбоя.")
                dataset, shift, offset = previous["dataset"], previous["shift"], previous["offset_min"]
            elif recent:
                raise RunError("Уже идёт прогон. Откройте его журнал.")
            try:
                market = CaseMarket(self.journal.store, self.catalog.select(owner, dataset, shift))
            except DatasetError as error:
                raise RunError(str(error), 422) from None
            identifier = uuid4().hex
            now = round(time.time()*1000)
            with self.journal.store.connect() as db:
                if restart:
                    db.execute("UPDATE semifinal_runs SET aborted=1 WHERE id=?", (restart,))
                db.execute("INSERT INTO semifinal_runs VALUES (?,?,?,?,?,?,?,0)", (identifier, owner, dataset, shift, restart, now, offset))
            if restart and (old := self.active.pop((owner, restart), None)):
                with old.lock:
                    old.closed = True
            run = Run(self.journal, market, identifier, now, offset)
            self.active[owner, identifier] = run
            while len(self.active) > 12:
                self.active.popitem(last=False)
            return run.snapshot()
