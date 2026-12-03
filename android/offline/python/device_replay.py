"""Python entry points used from the Android process."""

import asyncio
import json
from datetime import date
from pathlib import Path
from threading import RLock

import httpx

from backend.drive_copilot import analytics
from backend.drive_copilot.commands import parse_command
from backend.drive_copilot.data import ROOT, DatasetError, Store
from backend.drive_copilot.demo_scene import SceneError
from backend.drive_copilot.rules import Rules
from backend.drive_copilot.simulator import Replay, real_time

try:
    from .assistant_relay import AssistantRelay, RelayUnavailable, describe_failure
except ImportError:  # Chaquopy loads device_replay as a top-level module.
    from assistant_relay import AssistantRelay, RelayUnavailable, describe_failure

try:
    from .competition_replay import CompetitionReplay, PREFIX
except ImportError:
    from competition_replay import CompetitionReplay, PREFIX

SESSION_ID = "android-device"
DIAGNOSTICS = {
    "demo_only": False, "map_provider": "osm", "llm": ["gigachat"], "stt": ["vosk"],
    "tts": ["supertonic"], "languages": ["ru"], "local": True,
}
PROFILE_FIELDS = {"min_fare", "max_pickup_km", "excluded_zones", "cost_per_km", "earnings_goal", "stt_provider"}
RELAY_FAILURES = (RelayUnavailable, httpx.HTTPError, ValueError, OSError, AttributeError)


class DeviceReplay:
    def __init__(self, files):
        self.lock = RLock()
        self.selection = Path(files) / "selection.json"
        self.store = Store(Path(files) / "shift.sqlite")
        self.store.import_data(ROOT / "data" / "demo", "Учебная смена", demo=True)
        self.rules = Rules()
        self.gigachat = asyncio.Runner()
        self.relay = None
        self.relay_proxy = ""
        try:
            selection = json.loads(self.selection.read_text(encoding="utf-8"))
            selected = self.store.select_shift(selection["dataset"], selection["shift_id"])
        except (OSError, ValueError, KeyError, DatasetError):
            selected = self.store.select_shift("demo", "102")
        self.replay = Replay(self.store, self.rules, SESSION_ID, selected)
        self.contest = None

    def state(self):
        with self.lock:
            return json.dumps(self.replay.state(DIAGNOSTICS), ensure_ascii=False)

    def assistant_status(self, proxy=""):
        with self.lock:
            try:
                status = self.gigachat.run(self.assistant_relay(proxy).check())
            except RELAY_FAILURES as error:
                status = {"status": "offline", "error": describe_failure(error)}
            return json.dumps(status, ensure_ascii=False)

    def assistant_relay(self, proxy):
        if self.relay is not None and proxy != self.relay_proxy:
            self.gigachat.run(self.relay.client.aclose())
            self.relay = None
        if self.relay is None:
            self.relay = AssistantRelay(proxy=proxy)
            self.relay_proxy = proxy
        return self.relay

    def ask_assistant(self, text, online, dialogue, proxy):
        if not online:
            return None, None, 'Для ответа GigaChat нужен интернет.'
        try:
            intent, answer = self.gigachat.run(self.assistant_relay(proxy).ask(text, dialogue))
        except RELAY_FAILURES as error:
            return None, None, describe_failure(error)
        return intent, answer, 'GigaChat не смог ответить. Переформулируйте вопрос.'

    def command(self, text, order_id, real_ts, online=True, proxy=""):
        text = " ".join(text.split())
        if not text or len(text) > 240:
            raise ValueError("Введите команду до 240 символов.")
        with self.lock:
            intent = parse_command(text)
            ended_at = real_time(real_ts)
            answer, problem = None, None
            if intent is None:
                self.replay.tick()
                focus = self.replay.command_order()
                order_id = order_id or (focus["order_id"] if focus else None)
                intent, answer, problem = self.ask_assistant(text, online, self.replay.dialogue, proxy)
                if answer and self.replay.shift["demo"]:
                    self.replay.dialogue.append((text, answer))
            result = self.replay.command(intent, text, order_id, ended_at, general_answer=answer or problem)
            return json.dumps(result, ensure_ascii=False)

    def playback(self, action, speed):
        if action not in ("play", "pause", "restart", "speed"):
            raise ValueError("Неизвестная команда воспроизведения.")
        with self.lock:
            self.replay.playback(action, speed)
            return self.state()

    def scene(self, action, payload, online, proxy=""):
        data = json.loads(payload) if payload else {}
        with self.lock:
            scene = self.replay.scene
            cost = self.replay.profile.cost_per_km
            try:
                if action == 'start':
                    scene.start()
                    self.replay.playback('pause', None)
                elif action == 'accept':
                    scene.accept(data['order_id'], cost)
                elif action == 'voice':
                    scene.automatic_replies(data['automatic_replies'])
                elif action == 'command':
                    text = ' '.join(data['text'].split())
                    if not text or len(text) > 240:
                        raise SceneError('Введите вопрос или команду до 240 символов.')
                    real_time(data.get('real_ts'))
                    intent = parse_command(text)
                    answer, problem = None, None
                    if intent is None:
                        intent, answer, problem = self.ask_assistant(text, online, scene.dialogue, proxy)
                    if answer:
                        scene.dialogue.append((text, answer))
                    return json.dumps(scene.command(text, intent, answer or problem,
                                                    data.get('order_id'), cost), ensure_ascii=False)
                elif action != 'state':
                    raise SceneError('Неизвестное действие тренировки.')
            except SceneError as error:
                return json.dumps({'error': str(error)}, ensure_ascii=False)
            return json.dumps(scene.project(cost), ensure_ascii=False)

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
            scene = self.replay.scene
            self.replay = Replay(self.store, self.rules, SESSION_ID, selected, self.replay.profile)
            self.replay.scene = scene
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
            if speech_id.startswith(PREFIX):
                return self.contest is not None and self.contest.permit(speech_id)
            if speech_id.startswith('scene-'):
                return self.replay.scene.check_speech(speech_id)
            return self.replay.check_speech(speech_id)

    def mark_speech_started(self, speech_id, real_ts):
        with self.lock:
            if speech_id.startswith(PREFIX):
                if self.contest:
                    self.contest.played(speech_id, real_ts)
                return
            at = real_time(real_ts)
            if speech_id.startswith('scene-'):
                self.replay.scene.start_speech(speech_id, at.isoformat(timespec='milliseconds'))
            else:
                self.replay.start_speech(speech_id, at)

    def log(self):
        with self.lock:
            return self.replay.csv_log()

    def competition(self, action, raw):
        with self.lock:
            if self.contest is None:
                self.contest = CompetitionReplay(self.store)
            return self.contest.invoke(action, raw)

    def competition_log(self, identifier):
        with self.lock:
            if self.contest is None:
                self.contest = CompetitionReplay(self.store)
            return self.contest.export(identifier)
