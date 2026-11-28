"""Measure in-process HTTP round trips for deterministic text commands."""

import statistics
import tempfile
from pathlib import Path
from time import perf_counter_ns

from fastapi.testclient import TestClient

from backend.drive_copilot.main import create_app


def main():
    commands = (
        "сколько заработал?", "где больше заказов?", "сбрось фильтры",
        "только от 300 рублей и не дальше 3 км", "повтори заказ",
    )
    durations = []
    with tempfile.TemporaryDirectory() as directory:
        with TestClient(create_app(Path(directory) / "benchmark.sqlite")) as client:
            client.get("/api/state").raise_for_status()
            for i in range(110):
                started = perf_counter_ns()
                client.post("/api/command", json={"text": commands[i % len(commands)]}).raise_for_status()
                if i >= 10:
                    durations.append((perf_counter_ns() - started) / 1_000_000)
    print(f"{len(durations)} HTTP commands | median {statistics.median(durations):.2f} ms | "
          f"p95 {statistics.quantiles(durations, n=100)[94]:.2f} ms")


if __name__ == "__main__":
    main()
