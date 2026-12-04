"""Correlate the spoken test schedule, the STT decision and actual playback callbacks."""

import argparse
import json
from pathlib import Path
from statistics import median

from backend.drive_copilot.semifinal_score import describe_samples


EXPECTED = {1: "answered", 4: "bid", 5: "answered", 6: "answered", 7: "disconnected",
            8: "conditions", 9: "conditions", 10: "conditions"}
ACCEPT = {48: "accept", 49: "accept", 81: "duplicate_order", 82: "duplicate_order", 344: "stale"}


def load(folder, file):
    return json.loads((folder / file).read_text(encoding="utf-8"))


def acoustic_bounds(frames, turn, spoken):
    if not frames:
        return None
    before = [value for at, value in frames if spoken["start"]-800 <= at < spoken["start"]-100]
    signal = [(at, value) for at, value in frames if spoken["start"] <= at <= spoken["end"]+150]
    peak = max((value for _, value in signal), default=0)
    floor = max(.001, median(before)) if before else .001
    if peak < max(.02, floor*4):
        return None
    reached = max((at for at, value in signal if value >= max(floor*3, peak*.035)), default=None)
    played = turn["played_ms"]
    voice = [(at, value) for at, value in frames if played-15 <= at < played+420]
    onset = next((at for at, value in voice if value > max(.012, floor*3)), None)
    if reached is None or onset is None or onset <= reached:
        return None
    return {"speech_end_ms": reached, "acoustic_onset_ms": onset, "latency_ms": onset-reached}


def grade(folder):
    report, diagnostics, frames = (load(folder, name) for name in ("rehearsal.json", "stages.json", "acoustic.json"))
    turns = diagnostics["turns"]
    result = []
    matched = set()
    for step in report["steps"]:
        second, clip = step["second"], step["clip"]
        expected = ACCEPT.get(second) or EXPECTED[clip]
        audio = step["spoken"]
        matches = [item for item in turns if audio["start"]-50 <= item["driver_ms"] <= audio["end"]+300]
        matched.update(item["turn"] for item in matches)
        heard = next((item for item in matches if item["outcome"] == expected), None)
        played = heard and heard["played_ms"] is not None
        fault = expected == "disconnected" and not matches and "Команда не подтверждена" in step["voiceProblem"]
        result.append({"second": second, "expected": expected,
                       "actual": heard["outcome"] if heard else matches[0]["outcome"] if matches else None,
                       "confirmed_fault": bool(fault), "correct_answer": bool(played),
                       "stages": heard or None, "acoustic": acoustic_bounds(frames, heard, audio) if played else None})
    correct = [item for item in result if item["correct_answer"]]
    stats = {key: describe_samples([item["stages"][key] for item in correct if item["stages"].get(key) is not None])
             for key in ("response_ms", "upload_ms", "stt_ms", "decision_ms", "tts_ms", "permit_ms", "ready_ms")}
    stats["acoustic"] = describe_samples([item["acoustic"]["latency_ms"] for item in correct if item["acoustic"]])
    stats["short_responses"] = describe_samples([item["stages"]["response_ms"] for item in correct
                                                if item["expected"] in {"accept", "duplicate_order", "stale"}])
    stats["free_responses"] = describe_samples([item["stages"]["response_ms"] for item in correct
                                               if item["expected"] in {"answered", "conditions", "bid"}])
    return {"cold": report["cold"], "virtual": report.get("virtual", False),
            "attempted": len(result), "missed": len(result)-len(correct), "network_cut": report["cut"],
            "unexpected_recognitions": sum(turn["turn"] not in matched for turn in turns),
            "preflight_stt_after_clip_ms": report["preflight"]["micReady"]-report["preflight"]["mic"]["end"],
            "preflight_tts_including_playback_ms": report["preflight"]["soundReady"]-report["preflight"]["beforeSound"],
            "stats": stats, "events": result}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    args = parser.parse_args()
    print(json.dumps(grade(args.folder), ensure_ascii=False, indent=2))
