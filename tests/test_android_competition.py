import csv
import io
import json
from datetime import datetime, timezone
from uuid import uuid4

from android.offline.python.device_replay import DeviceReplay


def test_native_competition_uses_one_fixed_run_and_actual_playback(tmp_path, monkeypatch):
    wall = 1_796_300_000.0
    clock = [0.0]
    monkeypatch.setattr("backend.drive_copilot.semifinal_run.time.time", lambda: wall+clock[0])
    monkeypatch.setattr("backend.drive_copilot.semifinal_run.time.monotonic", lambda: clock[0])
    mobile = DeviceReplay(tmp_path)

    def call(action, **arguments):
        return json.loads(mobile.competition(action,json.dumps(arguments)))

    def timestamp():
        return datetime.fromtimestamp(wall+clock[0], timezone.utc).isoformat()

    source = call("setup")["sources"][0]
    active = call("start", dataset=source["dataset"], shift=source["shift"], offset_min=540)
    assert active["playback"] == 1 and active["duration"] == 600
    run = active["id"]
    advice = active["pending"][0]
    identifier = "semi-"+run+"-"+advice["id"]
    assert mobile.validate_speech(identifier)
    assert len(mobile.competition_log(run).splitlines()) == 1
    mobile.mark_speech_started(identifier, timestamp())
    mobile.mark_speech_started(identifier, timestamp())
    clock[0] = 45
    turn = uuid4().hex
    accepted = call("command", id=run, turn=turn, text="Бери заказ", at=timestamp(), stt_ms=80)
    assert accepted["reply"]["outcome"] == "accept"
    assert call("command", id=run, turn=turn, text="Бери заказ", at=timestamp(), stt_ms=80)["duplicate"]
    assert [item["id"] for item in call("state", id=run)["feed"]] == ["000001","000002","000003"]
    assert "error" in call("pause", id=run)
    assert "error" in call("start", dataset=source["dataset"], shift=source["shift"], offset_min=540)
    before = mobile.competition_log(run)
    rows = list(csv.DictReader(io.StringIO(before)))
    assert [row["speaker"] for row in rows] == ["assistant","driver"]
    assert [row["order_id"] for row in rows] == ["000001","000001"]
    restored = DeviceReplay(tmp_path)
    assert restored.competition_log(run) == before
    saved = json.loads(restored.competition("setup",None))["run"]
    assert saved["id"] == run and saved["phase"] == "saved" and saved["recoverable"]

    clock[0] = 605
    assert json.loads(restored.competition("setup", None))["run"]["phase"] == "saved"
    assert call("state", id=run)["phase"] == "finished"
    finished = json.loads(DeviceReplay(tmp_path).competition("setup", None))["run"]
    assert finished["id"] == run and finished["phase"] == "finished" and finished["seconds"] == 600
    assert not finished["recoverable"] and DeviceReplay(tmp_path).competition_log(run) == before
