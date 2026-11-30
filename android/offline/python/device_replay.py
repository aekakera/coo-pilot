"""Python entry points used from the Android process."""

import asyncio
import json
import os
import re
from datetime import date
from decimal import Decimal
from pathlib import Path
from threading import RLock

from backend.drive_copilot import ai, analytics
from backend.drive_copilot.commands import parse_command
from backend.drive_copilot.data import ROOT, DatasetError, Store
from backend.drive_copilot.rules import Rules
from backend.drive_copilot.simulator import Replay, real_time

SESSION_ID = "android-device"
DIAGNOSTICS = {
    "demo_only": False, "map_provider": "osm", "llm": [], "stt": ["vosk"],
    "tts": ["vits"], "languages": ["ru"], "local": True,
}
PROFILE_FIELDS = {"min_fare", "max_pickup_km", "excluded_zones", "cost_per_km", "earnings_goal", "stt_provider"}


def tts_words(text):
    from num2words import num2words

    words = text.casefold().replace("₽", " рублей").replace("%", " процентов").replace(" км", " километров")
    return re.sub(r"[0-9]+(?:[.,][0-9]+)?", lambda m: num2words(Decimal(m[0].replace(",", ".")), lang="ru"), words)


class DeviceReplay:
    def __init__(self, files):
        self.lock = RLock()
        self.selection = Path(files) / "selection.json"
        self.store = Store(Path(files) / "shift.sqlite")
        self.store.import_data(ROOT / "data" / "demo", "Демонстрационная смена", demo=True)
        self.rules = Rules()
        self.gigachat = asyncio.Runner()
        try:
            selection = json.loads(self.selection.read_text(encoding="utf-8"))
            selected = self.store.select_shift(selection["dataset"], selection["shift_id"])
        except (OSError, ValueError, KeyError, DatasetError):
            selected = self.store.select_shift("demo", "102")
        self.replay = Replay(self.store, self.rules, SESSION_ID, selected)

    def state(self):
        with self.lock:
            diagnostics = DIAGNOSTICS | {"llm": ["gigachat"] if ai.general_questions_available() else []}
            return json.dumps(self.replay.state(diagnostics), ensure_ascii=False)

    def configure_assistant(self, key):
        with self.lock:
            if key:
                os.environ["GIGACHAT_AUTH_KEY"] = key
            else:
                os.environ.pop("GIGACHAT_AUTH_KEY", None)

    def assistant_status(self):
        with self.lock:
            return json.dumps(self.gigachat.run(ai.model_connection()), ensure_ascii=False)

    def command(self, text, order_id, real_ts, online=True):
        text = " ".join(text.split())
        if not text or len(text) > 240:
            raise ValueError("Введите команду до 240 символов.")
        with self.lock:
            intent = parse_command(text)
            ended_at = real_time(real_ts)
            answer = None
            configured = ai.general_questions_available()
            connected = configured and online
            if connected and intent is None:
                self.replay.tick()
                focus = self.replay.command_order()
                order_id = order_id or (focus["order_id"] if focus else None)
                intent, answer = self.gigachat.run(ai.assistant_message(text, read_shift=True))
                if intent is None and not answer:
                    answer = "GigaChat сейчас недоступен. Повторите вопрос, когда будет связь."
            elif not connected and intent is None:
                answer = ("Для ответа GigaChat нужен интернет." if configured
                          else "Для общих вопросов подключите GigaChat в настройках помощника.")
            if connected and intent and self.replay.shift["demo"]:
                confirmed, order, linked = self.replay.command(intent, text, order_id, ended_at, defer_reply=True)
                spoken = self.gigachat.run(ai.confirmed_reply(intent["action"], confirmed))
                result = self.replay.reply_to_command(spoken or confirmed, order, linked, ended_at)
            else:
                result = self.replay.command(intent, text, order_id, ended_at, general_answer=answer)
            return json.dumps(result, ensure_ascii=False)

    def playback(self, action, speed):
        if action not in ("play", "pause", "restart", "speed"):
            raise ValueError("Неизвестная команда воспроизведения.")
        with self.lock:
            self.replay.playback(action, speed)
            return self.state()

    def profile(self, raw):
        data = json.loads(raw)
        with self.lock:
            self.replay.update_profile({key: val for key, val in data.items() if key in PROFILE_FIELDS})
            return self.state()

    def analytics(self, period):
        with self.lock:
            self.replay.tick()
            return json.dumps(analytics.report(self.replay, period), ensure_ascii=False)

    def expenses(self, period, raw):
        entry = json.loads(raw)
        with self.lock:
            self.replay.tick()
            scope = self.replay.shift
            if (entry["dataset"], entry["shift_id"], date.fromisoformat(entry["day"])) != (
                scope["dataset"], scope["shift_id"], self.replay.now.date(),
            ):
                raise ValueError("Смена или дата изменились. Откройте расходы заново.")
            analytics.save_expense(self.replay, entry.get("fuel"), entry.get("other"))
            return self.analytics(period)

    def shifts(self):
        with self.lock:
            return json.dumps(self.store.list_shifts(), ensure_ascii=False)

    def shift(self, dataset, shift_id):
        with self.lock:
            selected = self.store.select_shift(dataset, shift_id)
            self.replay = Replay(self.store, self.rules, SESSION_ID, selected, self.replay.profile)
            pending = self.selection.with_suffix(".tmp")
            pending.write_text(json.dumps({"dataset": dataset, "shift_id": shift_id}), encoding="utf-8")
            pending.replace(self.selection)
            return self.state()

    def import_archive(self, source, name):
        with self.lock:
            dataset = self.store.import_data(Path(source), name)
            return json.dumps({"dataset": dataset, "shifts": self.store.list_shifts(dataset)}, ensure_ascii=False)

    def validate_speech(self, speech_id):
        with self.lock:
            return self.replay.check_speech(speech_id)

    def mark_speech_started(self, speech_id, real_ts):
        with self.lock:
            self.replay.start_speech(speech_id, real_time(real_ts))

    def log(self):
        with self.lock:
            return self.replay.csv_log()
