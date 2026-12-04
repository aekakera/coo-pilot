"""Native Android bridge for the same observed-only semifinal rules used on the laptop."""

import json
from datetime import datetime
from pathlib import Path
from zipfile import BadZipFile

from backend.drive_copilot.data import DatasetError
from backend.drive_copilot.semifinal_case import CaseCatalog
from backend.drive_copilot.semifinal_run import Journal, RunError, Runs


OWNER = "android-competition"
PREFIX = "semi-"


class CompetitionReplay:
    def __init__(self, store):
        self.runs = Runs(Journal(store), CaseCatalog(store))
        self.lease = {}

    def invoke(self, action, raw):
        try:
            data = json.loads(raw) if raw else {}
            if action == "setup":
                result = {"sources": self.runs.catalog.list(OWNER), "run": self.runs.latest(OWNER)}
            elif action == "import":
                sources, repeated = self.runs.catalog.import_case(OWNER, Path(data["source"]))
                result = {"sources": sources, "repeated": repeated}
            elif action == "start":
                self.lease.clear()
                result = self.runs.start(OWNER, data["dataset"], data["shift"], data["offset_min"])
            elif action == "restart":
                self.lease.clear()
                result = self.runs.start(OWNER, "", "", 0, restart=data["id"])
            else:
                run = self.runs.get(OWNER, data["id"])
                if not run:
                    raise RunError("Этот прогон завершён. Можно скачать журнал.")
                with run.lock:
                    if action == "state":
                        result = run.snapshot()
                    elif action == "hearing":
                        run.hearing_began()
                        result = {"ok": True}
                    elif action == "command":
                        utterance = data["text"].strip()
                        result = run.command(data["turn"], utterance, actual(data["at"]), data["stt_ms"])
                    else:
                        raise RunError("Неизвестный запрос.")
            return json.dumps(result, ensure_ascii=False)
        except (DatasetError, RunError, OSError, ValueError, KeyError, BadZipFile) as error:
            return json.dumps({"error": str(error)}, ensure_ascii=False)

    def export(self, identifier):
        return self.runs.journal.export(OWNER, identifier)

    def permit(self, speech_id):
        # A speech key includes the run so delayed callbacks can never target a later attempt.
        pointer, speech = speech_id.removeprefix(PREFIX).split("-", 1)
        run = self.runs.get(OWNER, pointer)
        if not run:
            return False
        with run.lock:
            gate = run.permit(speech)
            if gate["valid"]:
                self.lease[speech_id] = gate["lease"]
            return gate["valid"]

    def played(self, speech_id, real_ts, duration_ms=2500):
        pointer, speech = speech_id.removeprefix(PREFIX).split("-", 1)
        run = self.runs.get(OWNER, pointer)
        if not run:
            return
        with run.lock:
            lease = self.lease.pop(speech_id, None)
            if lease:
                run.audio_started(speech, lease, actual(real_ts), duration_ms, {})


def actual(value):
    wall = datetime.fromisoformat(value)
    if wall.tzinfo is None:
        raise ValueError("Нет часов устройства.")
    return round(wall.timestamp()*1000)
