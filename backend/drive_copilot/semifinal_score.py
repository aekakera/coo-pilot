"""Local validator and training scorer for the Drivee semifinal journal."""

import argparse
import csv
import json
import math
import re
from collections import defaultdict
from datetime import datetime
from pathlib import Path
from statistics import median
from tempfile import TemporaryDirectory

from .data import Store, parse_time
from .semifinal_case import CaseMarket, CaseCatalog, DURATION
from .simulator import LOG_FIELDS


REAL_TS = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3}")
SHIFT_TS = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}")
ACTION = {"driver": {"command"}, "assistant": {"announce", "recommend", "info"}}
WORD = re.compile(r"[0-9A-Za-zА-Яа-яЁё]+(?:[-–][0-9A-Za-zА-Яа-яЁё]+)*")


def describe_samples(values):
    if not values:
        return {"n": 0, "median_ms": None, "p95_ms": None, "max_ms": None}
    ordered = sorted(values)
    return {"n": len(ordered), "median_ms": median(ordered),
            "p95_ms": ordered[math.ceil(.95*len(ordered))-1], "max_ms": ordered[-1]}


def read_log(stream):
    reader = csv.DictReader(stream, strict=True)
    if tuple(reader.fieldnames or ()) != LOG_FIELDS:
        raise ValueError("Шапка CSV должна совпадать с форматом полуфинала: "+",".join(LOG_FIELDS))
    grouped = []
    previous_real = previous_shift = None
    for row in reader:
        if None in row or None in row.values():
            raise ValueError(f"Строка {reader.line_num}: неверное число колонок.")
        if not SHIFT_TS.fullmatch(row["ts"]) or not REAL_TS.fullmatch(row["real_ts"]):
            raise ValueError(f"Строка {reader.line_num}: неверная точность или формат времени.")
        real = datetime.fromisoformat(row["real_ts"])
        shift = parse_time(row["ts"])
        if previous_real is not None and (real < previous_real or shift < previous_shift):
            raise ValueError(f"Строка {reader.line_num}: время идёт назад.")
        previous_real, previous_shift = real, shift
        if row["action"] not in ACTION.get(row["speaker"], ()) or not row["text"].strip():
            raise ValueError(f"Строка {reader.line_num}: неверный тип реплики или пустой текст.")
        if row["bid"] and (not re.fullmatch(r"[0-9]+", row["bid"]) or len(row["bid"]) > 9 or int(row["bid"]) < 1):
            raise ValueError(f"Строка {reader.line_num}: неверная ставка.")
        if row["action"] in {"announce", "recommend"} and not row["order_id"]:
            raise ValueError(f"Строка {reader.line_num}: совет без идентификатора заказа.")
        key = (shift, real, row["speaker"], row["action"], row["text"], row["bid"])
        if grouped and grouped[-1][0] == key:
            ids = grouped[-1][1]
            if not row["order_id"] or not all(ids) or row["order_id"] in ids:
                raise ValueError(f"Строка {reader.line_num}: повтор реплики без нового order_id.")
            ids.append(row["order_id"])
        else:
            grouped.append((key, [row["order_id"]]))
    return grouped


def read_labels(stream):
    values = {}
    for entry in csv.DictReader(stream, strict=True):
        key, value = entry.get("order_id"), entry.get("good")
        if not key or value not in {"0", "1"} or key in values:
            raise ValueError("Разметка требует уникальный order_id и good со значением 0 или 1.")
        values[key] = value == "1"
    return values


def recorded_exposure(market):
    active = ()
    start = market.start
    duration = defaultdict(float)
    first = {}
    notices = set()
    for at, kind, event in market.events:
        if kind == "feed":
            for key in active:
                duration[key] += (at-start).total_seconds()
            active = tuple(dict.fromkeys(filter(None, event["order_ids"].split(";"))))
            for key in active:
                first.setdefault(key, at)
            start = at
        else:
            notices.add(event["order_id"])
            first.setdefault(event["order_id"], at)
    for key in active:
        duration[key] += DURATION-(start-market.start).total_seconds()
    return notices | {key for key, seconds in duration.items() if seconds >= 10}, first


def score(phrases, market, labels=None):
    eligible, first_recorded = recorded_exposure(market)
    advice, mentions, stale, late = set(), set(), set(), set()
    words, durations, pending = [], [], []
    seen = set()
    for (shift, real, speaker, action, text, _), ids in phrases:
        relative = (shift-market.start).total_seconds()
        if not 0 <= relative < DURATION:
            raise ValueError("В журнале есть реплика за пределами выбранных 10 минут.")
        market.advance(relative)
        if set(ids) - {"", *first_recorded}:
            raise ValueError("В журнале есть order_id вне событий выбранной смены.")
        if speaker == "driver":
            pending.append(real)
        else:
            durations.extend(round((real-end).total_seconds()*1000) for end in pending)
            pending.clear()
        if action in {"announce", "recommend"}:
            words.append(len(WORD.findall(text)))
            for key in set(ids) & eligible:
                if key not in market.visible:
                    stale.add(key)
                    if key not in seen and first_recorded[key] < shift:
                        late.add(key)
                elif action == "recommend":
                    advice.add(key)
                mentions.add(key)
                seen.add(key)
    result = {"utterances": len(phrases), "unanswered": len(pending), "latency": describe_samples(durations),
              "unique_recommendations": len(advice), "unique_mentions": len(mentions), "stale_order_ids": sorted(stale),
              "manual_command_score": None, "training_score": None}
    value = result["latency"]["median_ms"]
    speed = next((points for limit, points in ((1000, 20), (1500, 16), (2000, 12), (3000, 6))
                  if value is not None and value <= limit), 0)
    result["latency"]["raw_speed_points"] = speed
    if labels is not None:
        known = labels.keys() & eligible
        good = {key for key in known if labels[key]}
        tp, fp, fn = len(advice & good), len((advice & known)-good), len(good-advice)
        precision = tp/(tp+fp) if tp+fp else 0
        recall = tp/(tp+fn) if tp+fn else 0
        f1 = 2*tp/(2*tp+fp+fn) if tp+fp+fn else 0
        mean = sum(words)/len(words) if words else 0
        penalty = 10 if mean > 20 else 5 if mean > 12 else 0
        nuisance = max(0, 20*len(mentions & good)/len(mentions & known)-penalty) if mentions & known else 0
        result["training_score"] = {
            "eligible_labels": len(known), "eligible_unlabeled": len(eligible-known), "tp": tp, "fp": fp, "fn": fn,
            "precision": precision, "recall": recall, "f1": f1,
            "recommendation_points": 40*f1, "mean_words": mean, "nuisance_points": nuisance,
            "late_first_good": sorted(late & good), "speed_points": max(0, speed-2*len(late & good)),
        }
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path)
    parser.add_argument("--case", type=Path, required=True, help="Four-file case folder or ZIP")
    parser.add_argument("--shift", required=True)
    parser.add_argument("--labels", type=Path, help="Optional training labels with order_id,good")
    args = parser.parse_args()
    try:
        with args.log.open(encoding="utf-8-sig", newline="") as stream:
            phrases = read_log(stream)
        labels = None
        if args.labels:
            with args.labels.open(encoding="utf-8-sig", newline="") as stream:
                labels = read_labels(stream)
        with TemporaryDirectory() as work:
            store = Store(Path(work) / "case.sqlite")
            catalog = CaseCatalog(store)
            sources, _ = catalog.import_case("local-score", args.case)
            selection = next((item for item in sources if item["shift"] == args.shift), None)
            if selection is None:
                parser.error("В наборе нет указанной смены.")
            market = CaseMarket(store, catalog.select("local-score", selection["dataset"], selection["shift"]))
            report = score(phrases, market, labels)
            print(json.dumps(report, ensure_ascii=False, indent=2))
    except (ValueError, KeyError, OSError, csv.Error) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
