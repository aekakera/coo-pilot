import csv
import io
from datetime import datetime, timezone
from uuid import uuid4
from zipfile import ZipFile

import pytest
from fastapi.testclient import TestClient

from backend.drive_copilot import ai
from backend.drive_copilot.data import DatasetError, ROOT, Store
from backend.drive_copilot.main import create_app
from backend.drive_copilot.semifinal_case import FILES, CaseCatalog, CaseMarket
from backend.drive_copilot.semifinal_rules import Conditions, classify, recommendable
from backend.drive_copilot.semifinal_run import Journal, Reply, Run, RunError, Runs
from backend.drive_copilot.semifinal_score import describe_samples, read_labels, read_log, score


FIXTURE = ROOT / "data" / "rehearsal"
OWNER = "test-driver"
DATE = 1_767_245_400_000


def pack(files, target):
    with ZipFile(target, "w") as archive:
        for name, value in files.items():
            archive.writestr("final_shift/" + name + ".csv", value)


@pytest.fixture
def stand(tmp_path):
    store = Store(tmp_path / "semifinal.sqlite")
    catalog = CaseCatalog(store)
    sample = catalog.list(OWNER)[0]
    shift = catalog.select(OWNER, sample["dataset"], sample["shift"])
    return store, catalog, shift


class Clock:
    elapsed = 0.0

    def __call__(self):
        return self.elapsed

    @property
    def ms(self):
        return DATE + round(self.elapsed*1000)


@pytest.fixture
def replay(stand):
    store, _, shift = stand
    clock = Clock()
    journal = Journal(store)
    with store.connect() as db:
        db.execute("INSERT INTO semifinal_runs VALUES (?,?,?,?,?,?,?,0)",
                   ("attempt", OWNER, shift["dataset"], shift["shift_id"], None, DATE, 540))
    run = Run(journal, CaseMarket(store, shift), "attempt", DATE, 540, clock)
    return run, clock


def audio(run, clock, item):
    permission = run.permit(item["id"])
    assert permission["valid"]
    assert run.audio_started(item["id"], permission["lease"], clock.ms, 400, {})


def command(run, clock, text, turn=None):
    return run.command(turn or uuid4().hex, text, clock.ms, 65, 320)


def csv_rows(run):
    return list(csv.DictReader(io.StringIO(run.journal.export(OWNER, run.id))))


def test_csv_import_directory_zip_encodings_distinct_ids_and_dedup(stand):
    _, catalog, _ = stand
    source = {key: (FIXTURE / (key + ".csv")).read_bytes() for key in FILES}
    source["orders"] = source["orders"].decode("utf-8").encode("utf-16")
    source["zone_distances"] = source["zone_distances"].decode("utf-8").replace(",", ";").encode("cp1251")
    with io.BytesIO() as case:
        pack(source, case)
        imported, repeated = catalog.import_case(OWNER, case)
        assert not repeated
        assert imported[0]["shift"] == "0771"
        assert catalog.import_case(OWNER, case) == (imported, True)
        assert imported[0]["dataset"] not in {item["dataset"] for item in catalog.list("other")}
        shift = catalog.select(OWNER, imported[0]["dataset"], "0771")
        line = CaseMarket(catalog.store, shift)
        line.advance(0)
        assert list(line.feed)[:2] == ["000001", "000002"]


@pytest.mark.parametrize(("filename", "change", "error"), [
    ("orders", None, "orders.csv"),
        ("feed_snapshots", lambda value: value.replace(b"450;4100;2900", b"450;x;2900"), "feed_snapshots.csv"),
    ("orders", lambda value: value.replace(b"created_ts", b"unknown_at"), "created_ts"),
])
def test_four_file_errors_identify_the_file(stand, filename, change, error):
    _, catalog, _ = stand
    source = {key: (FIXTURE / (key + ".csv")).read_bytes() for key in FILES}
    if change:
        source[filename] = change(source[filename])
    else:
        source.pop(filename)
    with io.BytesIO() as case:
        pack(source, case)
        with pytest.raises(DatasetError, match=error):
            catalog.import_case(OWNER, case)


def test_same_prefix_different_future_has_same_historical_context_and_advice(stand, tmp_path):
    store, _, shift = stand
    alternate = tmp_path / "other-future"
    alternate.mkdir()
    for key in FILES:
        original = (FIXTURE / (key + ".csv")).read_text(encoding="utf-8")
        if key == "feed_snapshots":
            original = original.replace("000022;000023;000024,570;1730;920", "000024,99")
        if key == "orders":
            lines = original.splitlines()
            future = next(index for index, row in enumerate(lines) if row.startswith("000024,"))
            fields = lines[future].split(",")
            fields[lines[0].split(",").index("passenger_price")] = "4000"
            lines[future] = ",".join(fields)
            original = "\n".join(lines) + "\n"
        (alternate / (key + ".csv")).write_text(original, encoding="utf-8")
    different = store.import_data(alternate, "Тест другого будущего")
    left = CaseMarket(store, shift)
    right = CaseMarket(store, store.select_shift(different, shift["shift_id"]))
    for point in (0, 40, 98, 152, 300, 330, 390, 410, 520):
        assert left.advance(point) == right.advance(point)
        assert left.line() == right.line()
        assert list(left.observed) == list(right.observed)
        expected = [offer.id for offer in left.visible.values() if recommendable(offer, Conditions())]
        assert expected == [offer.id for offer in right.visible.values() if recommendable(offer, Conditions())]
    assert left.advance(521) != right.advance(521)
    assert left.line() != right.line()


def test_only_spoken_quote_can_be_accepted_and_advice_keeps_feed(replay):
    run, clock = replay
    state = run.snapshot()
    assert state["pending"][0]["proactive"]
    assert not run.decisions
    assert command(run, clock, "Бери")["reply"]["outcome"] == "no_focus"
    clock.elapsed = 14
    advice = command(run, clock, "Стоит брать?")
    assert advice["speech"]["action"] == "recommend"
    assert not run.decisions
    audio(run, clock, advice["speech"])
    clock.elapsed = 48
    turn = uuid4().hex
    result = command(run, clock, "Ну, бери заказ", turn)
    assert result["reply"]["outcome"] == "accept"
    assert run.decisions == {"000001": {"action": "accept", "bid": 540}}
    audio(run, clock, result["speech"])
    assert command(run, clock, "Ну, бери заказ", turn)["duplicate"]
    with pytest.raises(RunError):
        command(run, clock, "Пропусти", turn)
    clock.elapsed = 82
    repeat = command(run, clock, "Бери")
    assert repeat["reply"]["outcome"] == "duplicate_order"
    assert run.snapshot()["feed"] == state["feed"]
    assert run.journal.diagnostics(OWNER, run.id)[2]["outcome"] == "accept"
    assert [row["order_id"] for row in csv_rows(run) if row["text"] == "Взял."] == ["000001"]


def test_stale_before_tts_and_after_new_snapshot_cannot_fallback(replay):
    run, clock = replay
    earlier = run.snapshot()["pending"][0]
    clock.elapsed = 98
    assert run.permit(earlier["id"]) == {"valid": False}
    next_item = run.snapshot()["pending"][0]
    audio(run, clock, next_item)
    previous_id = run.last[0]
    clock.elapsed = 277
    result = command(run, clock, "Бери")
    assert result["reply"]["text"] == "Заказ уже недоступен."
    assert previous_id not in run.market.visible and run.market.visible
    assert not run.decisions
    assert csv_rows(run)[-1]["order_id"] == previous_id
    assert command(run, clock, "Ну, возьми этот заказ")["reply"]["outcome"] in {"stale", "unrecognized"}


def test_bid_filters_and_multi_id_csv_keep_price_semantics(replay):
    run, clock = replay
    clock.elapsed = 161
    result = command(run, clock, "Сравни заказы")
    audio(run, clock, result["speech"])
    clock.elapsed = 162
    result = command(run, clock, "Поставь ставку 570 рублей")
    assert result["reply"]["outcome"] == "bid"
    audio(run, clock, result["speech"])
    clock.elapsed = 163
    result = command(run, clock, "Подними ставку на 30 рублей")
    assert result["reply"]["outcome"] == "bid"
    audio(run, clock, result["speech"])
    key = run.last[0]
    assert run.decisions[key] == {"action": "bid", "bid": 600}
    assert command(run, clock, "Только заказы от пятисот рублей")["reply"]["outcome"] == "conditions"
    assert command(run, clock, "Не дальше двух километров")["reply"]["outcome"] == "conditions"
    assert run.conditions.min_fare == 500 and run.conditions.max_pickup_km == 2
    command(run, clock, "Сними ограничения")
    assert run.conditions == Conditions()
    item = run.enqueue(Reply('Реплика: «любой», "текст".', (key,)))
    audio(run, clock, item)
    exported = run.journal.export(OWNER, run.id)
    assert exported.splitlines()[0] == "ts,speaker,order_id,action,bid,text,real_ts"
    assert '«любой», ""текст""' in exported
    rows = csv_rows(run)
    compared = [row for row in rows if row["text"].startswith("Лучше")]
    assert len(compared) == 2
    assert len({row["order_id"] for row in compared}) == 2
    assert len({(row["ts"], row["real_ts"], row["text"]) for row in compared}) == 1
    assert [row["bid"] for row in rows if row["bid"]] == ["570", "570", "600"]
    assert all(len(row["real_ts"]) == 23 and len(row["ts"]) == 19 for row in rows)


def test_cancel_decline_stale_callback_and_partial_export(stand, monkeypatch):
    store, catalog, shift = stand
    journal = Journal(store)
    runs = Runs(journal, catalog)
    clock = Clock()
    monkeypatch.setattr("backend.drive_copilot.semifinal_run.time.monotonic", clock)
    result = runs.start(OWNER, shift["dataset"], shift["shift_id"], 540)
    run = runs.get(OWNER, result["id"])
    offer = run.permit(result["pending"][0]["id"])
    assert offer["valid"]
    assert run.journal.export(OWNER, run.id).count("\n") == 1
    run.audio_started(result["pending"][0]["id"], offer["lease"], run.start_ms, 400, {})
    assert not run.audio_started(result["pending"][0]["id"], offer["lease"], run.start_ms, 400, {})
    original = run.journal.export(OWNER, run.id)
    second = runs.start(OWNER, "", "", 0, restart=run.id)
    assert second["id"] != run.id
    assert run.closed
    assert run.journal.export(OWNER, run.id) == original
    assert len(run.journal.export(OWNER, second["id"]).splitlines()) == 1
    with pytest.raises(RunError):
        runs.start(OWNER, "", "", 0, restart=second["id"])
    with pytest.raises(RunError):
        run.journal.export("other-driver", run.id)
    after_crash = Runs(journal, catalog)
    assert after_crash.latest(OWNER)["phase"] == "saved"
    assert after_crash.journal.export(OWNER, run.id) == original


@pytest.mark.parametrize(("text", "intent"), [
    ("Стоит брать?", "advice"),
    ("А какой заказ выгоднее?", "compare_orders"),
    ("Ладно, забирай его", "accept"),
    ("Так, давай его пропустим", "skip"),
    ("Ставку предлагаю в пятьсот рублей", "bid"),
    ("Не ставь пятьсот рублей", None),
    ("Заказ надо принять?", None),
])
def test_conversational_command_intent(text, intent):
    assert (classify(text) or {}).get("action") == intent


def test_http_voice_429_timeout_lost_reply_and_guard(tmp_path, monkeypatch):
    counter = 0

    async def recognition(*_):
        nonlocal counter
        counter += 1
        if counter <= 2:
            raise ai.VoiceError("ошибка", [429, 504][counter-1])
        return "Возьми заказ"

    monkeypatch.setattr(ai, "transcribe", recognition)
    monkeypatch.setenv("DRIVE_SEMIFINAL_COLD", "1")
    monkeypatch.setattr(ai, "provider_status", lambda: {"stt": ["zipformer"], "tts": [], "llm": [],
                                                       "languages": ["ru"]})
    app = create_app(tmp_path / "api.sqlite", semifinal=True, agent_provider=None)
    with TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 5500)) as client:
        assert client.get("/api/semifinal", headers={"Origin": "https://different.example"}).status_code == 403
        source = client.get("/api/semifinal").json()["sources"][0]
        json = {key: source[key] for key in ("dataset", "shift")} | {"offset_min": 540}
        run_info = client.post("/api/semifinal/start", json=json).json()
        key = run_info["id"]
        run = app.state.semifinal.get(client.cookies["drive_semifinal"], key)
        pending = run_info["pending"][0]
        permitted = client.post(f"/api/semifinal/run/{key}/permit/{pending['id']}").json()
        now = datetime.now(timezone.utc).isoformat()
        body = {"at": now, "lease": permitted["lease"]}
        assert client.post(f"/api/semifinal/run/{key}/played/{pending['id']}", json=body).json()["recorded"]
        for status in (429, 504, 200):
            now = datetime.now(timezone.utc).isoformat()
            query = {"ended": now, "turn": uuid4().hex, "provider": "zipformer"}
            response = client.post(f"/api/semifinal/run/{key}/voice", params=query, content=b"test")
            assert response.status_code == status
            if status != 200:
                assert not run.decisions
        assert response.json()["reply"]["outcome"] == "accept"
        assert client.post(f"/api/semifinal/run/{key}/voice", params=query, content=b"test").json()["duplicate"]
        assert len(run.journal.diagnostics(client.cookies["drive_semifinal"], key)) == 1
        assert "Взял." not in client.get(f"/api/semifinal/run/{key}/log.csv").text


def test_proactive_uses_observed_notification_lifetime(replay):
    run, clock = replay
    clock.elapsed = 387
    assert "000099" in {item["id"] for item in run.snapshot()["notifications"]}
    clock.elapsed = 395
    assert not run.snapshot()["notifications"]
    assert "000099" not in run.market.visible


def test_scorer_validates_actual_advice_and_gives_late_penalty(stand):
    store, _, shift = stand
    header = "ts,speaker,order_id,action,bid,text,real_ts\n"
    lines = (
        "2026-01-13 08:00:00,assistant,000001,recommend,,Выгодный заказ,2026-12-03 14:00:00.027\n"
        "2026-01-13 08:00:12,driver,,command,,Сравни заказы,2026-12-03 14:00:12.000\n"
        "2026-01-13 08:00:13,assistant,000001,info,,540 и 220,2026-12-03 14:00:13.000\n"
        "2026-01-13 08:00:13,assistant,000002,info,,540 и 220,2026-12-03 14:00:13.000\n"
        "2026-01-13 08:04:05,assistant,000004,recommend,,Выгодный заказ,2026-12-03 14:04:05.100\n"
        "2026-01-13 08:04:55,driver,,command,,Сколько я заработал?,2026-12-03 14:04:55.100\n"
    )
    phrases = read_log(io.StringIO(header+lines))
    labels = read_labels(io.StringIO("order_id,good\n000001,1\n000004,1\n000002,0\n"))
    result = score(phrases, CaseMarket(store, shift), labels)
    assert result["utterances"] == 5 and result["unanswered"] == 1
    assert result["latency"] == {"n": 1, "median_ms": 1000, "p95_ms": 1000, "max_ms": 1000, "raw_speed_points": 20}
    assert result["training_score"]["precision"] == 1
    assert result["training_score"]["recall"] == .5
    assert result["training_score"]["late_first_good"] == ["000004"]
    assert result["training_score"]["speed_points"] == 18
    assert score(phrases, CaseMarket(store, shift))["training_score"] is None
    assert describe_samples(list(range(1, 21)))["p95_ms"] == 19
    with pytest.raises(ValueError, match="точность"):
        read_log(io.StringIO(header+lines.replace("13.000", "13.000Z")))
