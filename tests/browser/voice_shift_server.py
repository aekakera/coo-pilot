"""Serve a fresh, synthetic 12-minute replay and record what the model can see."""

import csv
import io
import json
import sys
import wave
from contextlib import asynccontextmanager
from datetime import datetime, timedelta
from pathlib import Path
from uuid import uuid4

import numpy as np
import uvicorn

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))

from backend.drive_copilot import ai
from backend.drive_copilot.agent_provider import AgentCompletion, ToolCall
from backend.drive_copilot.data import SCHEMAS, stamp
from backend.drive_copilot.main import create_app

SHIFT = "701"
DURATION = 720
START = datetime(2026, 12, 3, 18)
PHRASES = {
    21: "Где больше заказов?",
    108: "Какой заказ выгоднее?",
    186: "Сколько я заработал?",
    251: "Где больше заказов?",
    327: "Какой заказ выгоднее?",
    411: "Сколько я заработал?",
    482: "Где больше заказов?",
    559: "Какой заказ выгоднее?",
    651: "Сколько я заработал?",
}


def at(seconds):
    return stamp(START + timedelta(seconds=seconds))


def write_scenario(directory):
    directory.mkdir(exist_ok=True, parents=True)
    records = {
        "shifts": [(SHIFT, "qa-driver", at(0), at(DURATION))],
        "feed_snapshots": [
            (SHIFT, "qa-driver", at(seconds), str(zone), 5000, ids, pickups)
            for seconds, zone, ids, pickups in (
                (0, 12, "70101;70103", "300;160"),
                (75, 12, "70102;70103", "490;160"),
                (360, 24, "70102;70103", "710;160"),
                (530, 24, "70102", "900"),
                (701, 18, "", ""),
            )
        ],
        "orders": [
            (order, at(created), zone, target, distance, duration, fare, fare)
            for order, created, zone, target, distance, duration, fare in (
                ("70101", 0, "12", "24", 3600, 490, 640),
                ("70102", 75, "12", "18", 4100, 560, 530),
                ("70103", 360, "24", "12", 2300, 390, 2600),
                ("70104", 160, "18", "12", 4800, 580, 1500),
            )
        ],
        "smart_notifications": [(SHIFT, "qa-driver", "70104", at(160), "12", 1500, 180, 1)],
        "zone_demand": [("12", at(-900), 18, 12, 1, 500, 7, 5),
                        ("18", at(-900), 9, 6, 0, 580, 5, 3)],
    }
    for kind, rows in records.items():
        with (directory / (kind + ".csv")).open("w", encoding="utf-8", newline="") as stream:
            writer = csv.writer(stream)
            writer.writerow(SCHEMAS[kind])
            writer.writerows(rows)


async def write_microphone(path):
    """Write a real-time mic fixture, with actual speech samples separated by silence."""
    phrases = {}
    for text in dict.fromkeys(PHRASES.values()):
        wav = await ai.synthesize(text)
        with wave.open(io.BytesIO(wav), "rb") as source:
            assert source.getnchannels() == 1 and source.getsampwidth() == 2
            rate = source.getframerate()
            samples = np.frombuffer(source.readframes(source.getnframes()), dtype="<i2")
        resampled = np.interp(np.arange(0, len(samples), rate / 16000), np.arange(len(samples)), samples)
        phrases[text] = resampled.astype("<i2").tobytes()
    cursor = 0
    with wave.open(str(path), "wb") as target:
        target.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
        for offset, text in PHRASES.items():
            target.writeframes(b"\0" * (32000 * offset - cursor))
            samples = phrases[text]
            target.writeframes(samples)
            cursor = offset * 32000 + len(samples)
        target.writeframes(b"\0" * (32000 * DURATION - cursor))


class ObservationProbe:
    model = "local-observation-probe"
    supports_streaming = False

    def __init__(self, path):
        self.path = path

    async def close(self):
        pass

    async def complete(self, messages, tools, **kwargs):
        if messages[-1]["role"] == "user":
            context = json.loads(messages[0]["content"].rsplit("Состояние приложения (данные):\n", 1)[1])
            self.append("context", context)
            call_id = uuid4().hex
            return AgentCompletion(None, (ToolCall(call_id, "get_incoming_orders", {}),), self.model, {
                "role": "assistant", "content": "", "tool_calls": [{"id": call_id, "type": "function",
                    "function": {"name": "get_incoming_orders", "arguments": "{}"}}],
            })
        result = json.loads(messages[-1]["content"])
        self.append("tool", result)
        text = "Проверка видимости заказов выполнена."
        return AgentCompletion(text, (), self.model, {"role": "assistant", "content": text})

    def append(self, kind, value):
        with self.path.open("a", encoding="utf-8") as file:
            file.write(json.dumps({"kind": kind, "value": value}, ensure_ascii=False) + "\n")


def main(output, port):
    scenario = output / "input"
    write_scenario(scenario)
    app = create_app(output / "shift.sqlite", demo_only=True,
                     agent_provider=ObservationProbe(output / "model-observations.jsonl"))
    normal_lifespan = app.router.lifespan_context

    @asynccontextmanager
    async def test_lifespan(app):
        async with normal_lifespan(app):
            app.state.store.import_data(scenario, "Контрольная смена 701", demo=True)
            app.state.initial_shift = app.state.store.select_shift("demo", SHIFT)
            await write_microphone(output / "microphone.wav")
            yield

    app.router.lifespan_context = test_lifespan
    uvicorn.run(app, host="127.0.0.1", port=port, log_level="warning")


if __name__ == "__main__":
    main(Path(sys.argv[1]).resolve(), int(sys.argv[2]))
