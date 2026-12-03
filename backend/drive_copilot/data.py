"""Load the official CSV schema and keep observation times explicit."""

from __future__ import annotations

import csv
import codecs
import io
import math
import sqlite3
import zipfile
from contextlib import contextmanager
from datetime import datetime, timedelta
from hashlib import sha256
from pathlib import Path, PurePosixPath
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[2]
TIME_FORMAT = "%Y-%m-%d %H:%M:%S"

SCHEMAS = {
    "shifts": ("shift_id", "driver_id", "shift_start", "shift_end"),
    "feed_snapshots": ("shift_id", "driver_id", "ts", "driver_zone", "radius_m", "order_ids", "pickup_m"),
    "smart_notifications": ("shift_id", "driver_id", "order_id", "sent_ts", "driver_zone", "price", "pickup_m", "wave"),
    "orders": ("order_id", "created_ts", "from_zone", "to_zone", "trip_distance_m", "trip_duration_s", "passenger_price", "recommended_price"),
    "bids": ("order_id", "driver_id", "shift_id", "bid_ts", "source", "bid_price", "pickup_m", "pickup_s", "outcome", "accept_ts", "done_ts"),
    "zone_demand": ("zone", "slot_start", "orders", "rides", "cancelled_no_driver", "avg_passenger_price", "drivers_in_feed", "drivers_with_bids"),
    "zone_distances": ("zone_a", "zone_b", "distance_km"),
}
REQUIRED = {"feed_snapshots", "orders"}
GEO_COLUMNS = {
    "orders": ("pickup_lat", "pickup_lon", "destination_lat", "destination_lon"),
    "zone_demand": ("zone_lat", "zone_lon"),
}
TIMES = {"shift_start", "shift_end", "ts", "sent_ts", "created_ts", "bid_ts", "accept_ts", "done_ts", "slot_start"}
NUMBERS = {
    "radius_m", "price", "pickup_m", "wave", "trip_distance_m", "trip_duration_s", "passenger_price",
    "recommended_price", "bid_price", "pickup_s", "orders", "rides", "cancelled_no_driver",
    "avg_passenger_price", "drivers_in_feed", "drivers_with_bids", "distance_km",
}
INDEXES = {
    "shifts": ("shift_id",),
    "orders": ("order_id",),
    "feed_snapshots": ("shift_id", "ts"),
    "smart_notifications": ("shift_id", "sent_ts"),
    "bids": ("shift_id", "bid_ts"),
    "zone_demand": ("slot_start", "zone"),
    "zone_distances": ("zone_a", "zone_b"),
}


def stamp(dt: datetime) -> str:
    return dt.strftime(TIME_FORMAT)


def parse_time(value: str) -> datetime:
    return datetime.strptime(value, TIME_FORMAT)


def table(dataset: str, name: str) -> str:
    if dataset != "demo" and (len(dataset) != 32 or any(c not in "0123456789abcdef" for c in dataset)):
        raise ValueError("Неверный идентификатор набора данных.")
    if name not in {*SCHEMAS, "bid_evidence"}:
        raise ValueError("Неизвестная таблица.")
    return f'"d_{dataset}_{name}"'


class DatasetError(ValueError):
    pass


@contextmanager
def csv_inputs(source):
    if isinstance(source, Path) and source.is_dir():
        files = {name: source / f"{name}.csv" for name in SCHEMAS if (source / f"{name}.csv").is_file()}
        yield files, lambda file: detected_text(file.open("rb"))
        return
    with zipfile.ZipFile(source) as archive:
        files = {}
        for info in archive.infolist():
            path = PurePosixPath(info.filename.replace("\\", "/"))
            name = path.stem
            if path.suffix.lower() != ".csv" or name not in SCHEMAS or "__MACOSX" in path.parts:
                continue
            if name in files or info.flag_bits & 1:
                raise DatasetError(f"{path.name}: дубликат или защищённый файл.")
            files[name] = info
        if sum(f.file_size for f in files.values()) > 1_500_000_000:
            raise DatasetError("Объём CSV после распаковки превышает 1,5 ГБ.")
        yield files, lambda file: detected_text(archive.open(file))


def detected_text(stream):
    sample = stream.read(65536)
    stream.seek(0)
    if sample.startswith((codecs.BOM_UTF16_LE, codecs.BOM_UTF16_BE)):
        encoding = "utf-16"
    else:
        encoding = "utf-8-sig"
        try:
            codecs.getincrementaldecoder(encoding)().decode(sample, final=False)
        except UnicodeDecodeError:
            encoding = "cp1251"
    return io.TextIOWrapper(stream, encoding=encoding, newline="")


def csv_reader(stream, columns):
    header = stream.readline(32_768)
    stream.seek(0)
    delimiters = (",", ";", "\t")
    delimiter = max(delimiters, key=lambda mark: len(set(columns).intersection(next(csv.reader([header], delimiter=mark)))))
    return csv.DictReader(stream, delimiter=delimiter, strict=True)


def insert_rows(db, target, query, rows, identity):
    before = db.total_changes
    db.executemany(query, rows)
    if identity and db.total_changes-before != len(rows):
        for row in rows:
            previous = db.execute(f'SELECT * FROM {target} WHERE "{identity}"=?', (row[0],)).fetchone()
            if tuple(previous) != row:
                raise DatasetError("Один идентификатор содержит разные записи.")


def clean_row(name: str, row: dict) -> tuple:
    if None in row or any(row.get(key) is None for key in SCHEMAS[name]):
        raise ValueError("число значений отличается от числа колонок")
    values = {key: row[key].strip() for key in SCHEMAS[name]}
    for key in SCHEMAS[name]:
        value = values[key]
        if key in TIMES:
            if value:
                values[key] = stamp(parse_time(value))
            elif key not in {"shift_end", "accept_ts", "done_ts"}:
                raise ValueError(f"пустая дата {key}")
        elif key == "pickup_m" and name == "feed_snapshots":
            continue
        elif key in NUMBERS:
            if value:
                n = float(value) if key == "distance_km" else int(value)
                if not math.isfinite(n) or n < 0:
                    raise ValueError(f"недопустимое число {key}")
                values[key] = n
            else:
                values[key] = None
        elif key.endswith("_id") and not value:
            raise ValueError(f"пустой идентификатор {key}")
    if name == "feed_snapshots":
        ids = values["order_ids"].split(";") if values["order_ids"] else []
        distances = values["pickup_m"].split(";") if ids else []
        if len(ids) != len(distances) or len(set(ids)) != len(ids) or any(not key.strip() for key in ids):
            raise ValueError("несогласованные списки order_ids и pickup_m")
        if any(distance.strip() and not distance.strip().isdecimal() for distance in distances):
            raise ValueError("недопустимое расстояние подачи в снимке ленты")
        if any(int(d) < 0 for d in distances if d.strip()):
            raise ValueError("отрицательное расстояние подачи")
    if name == "shifts" and values["shift_end"] and values["shift_end"] < values["shift_start"]:
        raise ValueError("конец смены предшествует началу")
    for key in GEO_COLUMNS.get(name, ()):
        raw = (row.get(key) or "").strip()
        coordinate = float(raw) if raw else None
        limit = 90 if key.endswith("_lat") else 180
        if coordinate is not None and not -limit <= coordinate <= limit:
            raise ValueError(f"недопустимая координата {key}")
        values[key] = coordinate
    return tuple(values.values())


class Store:
    def __init__(self, location: Path):
        self.location = Path(location)
        self.location.parent.mkdir(parents=True, exist_ok=True)
        with self.connect() as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript("""
                CREATE TABLE IF NOT EXISTS datasets (id TEXT PRIMARY KEY, name TEXT, demo INTEGER, has_bids INTEGER);
                CREATE TABLE IF NOT EXISTS demo_seed (id INTEGER PRIMARY KEY CHECK (id = 1), digest TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS profiles (session_id TEXT PRIMARY KEY, data TEXT);
                CREATE TABLE IF NOT EXISTS agent_preferences (session_id TEXT PRIMARY KEY, rules TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS events (run_id TEXT, seq INTEGER, data TEXT, PRIMARY KEY(run_id, seq));
                CREATE TABLE IF NOT EXISTS driver_expenses (
                    session_id TEXT, dataset TEXT, driver_id TEXT, day TEXT, fuel INTEGER, other INTEGER,
                    PRIMARY KEY(session_id, dataset, driver_id, day)
                );
                CREATE TABLE IF NOT EXISTS finance_metadata (
                    id INTEGER PRIMARY KEY CHECK (id = 1), nonce TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS driver_expense_versions (
                    session_id TEXT NOT NULL, dataset TEXT NOT NULL, driver_id TEXT NOT NULL,
                    day TEXT NOT NULL, observed_at TEXT NOT NULL, revision INTEGER NOT NULL,
                    fuel INTEGER, other INTEGER, commission INTEGER, depreciation INTEGER, repair INTEGER,
                    operation_id TEXT, operation_hash TEXT,
                    PRIMARY KEY(session_id, dataset, driver_id, day, revision),
                    UNIQUE(session_id, dataset, driver_id, operation_id)
                );
                CREATE TABLE IF NOT EXISTS driver_maintenance (
                    session_id TEXT NOT NULL, dataset TEXT NOT NULL, driver_id TEXT NOT NULL,
                    id TEXT NOT NULL, kind TEXT NOT NULL, due_day TEXT NOT NULL,
                    created_at TEXT NOT NULL, completed_at TEXT,
                    PRIMARY KEY(session_id, dataset, driver_id, id)
                );
            """)
            db.execute("INSERT OR IGNORE INTO finance_metadata VALUES (1, ?)", (uuid4().hex,))

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.location, timeout=15)
        db.row_factory = sqlite3.Row
        try:
            with db:
                yield db
        finally:
            db.close()

    def import_data(self, source, name: str, *, demo=False) -> str:
        dataset = "demo" if demo else uuid4().hex
        try:
            with csv_inputs(source) as (files, open_csv), self.connect() as db:
                db.execute("BEGIN IMMEDIATE")
                missing = REQUIRED - files.keys()
                if missing:
                    raise DatasetError("Нет обязательных файлов: " + ", ".join(f"{f}.csv" for f in sorted(missing)))
                if demo:
                    digest = sha256()
                    for kind, file in sorted(files.items()):
                        file_digest = sha256()
                        with open_csv(file) as stream:
                            for chunk in iter(lambda: stream.read(65536), ""):
                                file_digest.update(chunk.encode("utf-8"))
                        digest.update(kind.encode("ascii") + b"\0" + file_digest.digest())
                    revision = digest.hexdigest()
                    saved = db.execute("SELECT digest FROM demo_seed WHERE id=1").fetchone()
                    if db.execute("SELECT 1 FROM datasets WHERE id='demo'").fetchone():
                        if saved and saved["digest"] == revision:
                            db.execute("UPDATE datasets SET name=? WHERE id='demo' AND name!=?", (name[:100], name[:100]))
                            return dataset
                        # Replace the bundled fixture in this transaction. Imported shifts, profiles and logs use separate tables.
                        for kind in (*SCHEMAS, "bid_evidence"):
                            db.execute(f"DROP TABLE IF EXISTS {table(dataset, kind)}")
                        db.execute("DELETE FROM datasets WHERE id='demo'")
                for kind, columns in SCHEMAS.items():
                    target = table(dataset, kind)
                    db_columns = columns + GEO_COLUMNS.get(kind, ())
                    fields = ", ".join(
                        f'"{col}" ' + ("REAL" if col == "distance_km" or col in GEO_COLUMNS.get(kind, ()) else "INTEGER" if col in NUMBERS and
                                      not (kind == "feed_snapshots" and col == "pickup_m") else "TEXT")
                        for col in db_columns
                    )
                    db.execute(f"CREATE TABLE {target} ({fields})")
                    index = f"d_{dataset}_{kind}_idx"
                    keys = ",".join(INDEXES[kind])
                    identity = columns[0] if kind in {"shifts", "orders"} else None
                    if identity:
                        db.execute(f"CREATE UNIQUE INDEX {index} ON {target} ({keys})")
                    if kind in files:
                        with open_csv(files[kind]) as stream:
                            reader = csv_reader(stream, columns)
                            absent = set(columns) - set(reader.fieldnames or ())
                            if kind == "shifts":
                                absent.discard("shift_end")
                            if absent:
                                raise DatasetError(f"{kind}.csv: нет колонок {', '.join(sorted(absent))}.")
                            query = f"INSERT INTO {target} VALUES ({','.join('?' for _ in db_columns)})"
                            if identity:
                                query += f' ON CONFLICT("{identity}") DO NOTHING'
                            batch = []
                            previous = None
                            for row in reader:
                                if kind == "shifts":
                                    row.setdefault("shift_end", "")
                                try:
                                    normalized = clean_row(kind, row)
                                except (ValueError, OverflowError) as exc:
                                    raise DatasetError(f"{kind}.csv, строка {reader.line_num}: {exc}.") from exc
                                if normalized == previous:
                                    continue
                                batch.append(normalized)
                                previous = normalized
                                if len(batch) == 4000:
                                    insert_rows(db, target, query, batch, identity)
                                    batch.clear()
                            insert_rows(db, target, query, batch, identity)
                    if not identity:
                        db.execute(f"CREATE INDEX {index} ON {target} ({keys})")
                self._infer_shifts(db, dataset)
                if not db.execute(f"SELECT 1 FROM {table(dataset, 'shifts')} LIMIT 1").fetchone():
                    raise DatasetError("В наборе нет ни одной смены.")
                self._bid_evidence(db, dataset)
                has_bids = db.execute(f"SELECT 1 FROM {table(dataset, 'bids')} LIMIT 1").fetchone() is not None
                db.execute("INSERT INTO datasets VALUES (?,?,?,?)", (dataset, name[:100], demo, has_bids))
                if demo:
                    db.execute("INSERT OR REPLACE INTO demo_seed VALUES (1, ?)", (revision,))
        except (UnicodeError, csv.Error, zipfile.BadZipFile, sqlite3.IntegrityError, OverflowError) as exc:
            raise DatasetError(f"Не удалось импортировать CSV: {exc}") from exc
        return dataset

    def _infer_shifts(self, db, dataset):
        shifts = table(dataset, "shifts")
        feed = table(dataset, "feed_snapshots")
        notices = table(dataset, "smart_notifications")
        db.execute(f"""
            CREATE TEMP TABLE inferred AS
            SELECT shift_id, MIN(driver_id) driver_id, MIN(ts) shift_start,
                   datetime(MAX(ts), '+10 seconds') shift_end
            FROM (SELECT shift_id, driver_id, ts FROM {feed}
                  UNION ALL SELECT shift_id, driver_id, sent_ts FROM {notices})
            GROUP BY shift_id
        """)
        db.execute(f"INSERT OR IGNORE INTO {shifts} SELECT * FROM inferred")
        db.execute(f"""
            UPDATE {shifts} SET shift_end = COALESCE(
                (SELECT inferred.shift_end FROM inferred WHERE inferred.shift_id = {shifts}.shift_id),
                datetime(shift_start, '+10 seconds'))
            WHERE shift_end = ''
        """)

    def _bid_evidence(self, db, dataset):
        bids = table(dataset, "bids")
        orders = table(dataset, "orders")
        evidence = table(dataset, "bid_evidence")
        # A loss without its own timestamp becomes known when the winner is chosen.
        # Exclude untimed withdrawals/cancellations and losses with no visible winner.
        db.execute(f"""
            CREATE TABLE {evidence} AS
            WITH resolutions AS (
                SELECT order_id, MIN(accept_ts) AS chosen
                FROM {bids} WHERE outcome='done' AND accept_ts != '' GROUP BY order_id
            ), resolved AS (
                SELECT b.outcome, b.source, b.bid_ts, o.from_zone,
                       CAST(b.bid_price AS REAL) / o.passenger_price AS ratio,
                       CASE WHEN b.outcome='done' THEN b.done_ts ELSE r.chosen END AS observed
                FROM {bids} b JOIN {orders} o ON o.order_id=b.order_id
                LEFT JOIN resolutions r ON r.order_id=b.order_id
                WHERE o.passenger_price>0 AND b.bid_price>0
                  AND b.outcome IN ('done','decline','outbid')
            )
            SELECT observed, source, from_zone,
                   CAST(ratio * 20 + 0.5 AS INTEGER) AS band, outcome='done' AS won
            FROM resolved WHERE observed IS NOT NULL AND observed!='' AND observed>=bid_ts
              AND ratio BETWEEN 0.5 AND 2.0
        """)
        db.execute(f"CREATE INDEX d_{dataset}_evidence_idx ON {evidence} (observed)")

    def list_shifts(self, dataset=None) -> list[dict]:
        with self.connect() as db:
            datasets = db.execute(
                "SELECT * FROM datasets WHERE (? IS NULL OR id=?) ORDER BY demo DESC, rowid DESC",
                (dataset, dataset),
            ).fetchall()
            return [
                {**dict(row), "dataset": item["id"], "dataset_name": item["name"], "demo": bool(item["demo"])}
                for item in datasets
                for row in db.execute(f"SELECT * FROM {table(item['id'], 'shifts')} ORDER BY shift_start")
            ]

    def select_shift(self, dataset, shift_id):
        with self.connect() as db:
            manifest = db.execute("SELECT * FROM datasets WHERE id=?", (dataset,)).fetchone()
            if manifest is None:
                raise DatasetError("Набор данных не найден.")
            row = db.execute(
                f"SELECT * FROM {table(dataset, 'shifts')} WHERE shift_id=?", (shift_id,),
            ).fetchone()
            if row is None:
                raise DatasetError("Смена не найдена.")
            return {**dict(row), "dataset": dataset, "dataset_name": manifest["name"], "demo": bool(manifest["demo"]),
                    "has_bids": bool(manifest["has_bids"])}

    def history_sources(self, current):
        if current == "demo":
            return ["demo"]
        with self.connect() as db:
            return [r["id"] for r in db.execute("SELECT id FROM datasets WHERE demo=0")]

    def timeline(self, shift, *, include_completed=True):
        dataset = shift["dataset"]
        with self.connect() as db:
            result = []
            for name, key, kind in (("feed_snapshots", "ts", "feed"), ("smart_notifications", "sent_ts", "notice")):
                for row in db.execute(
                    f"SELECT * FROM {table(dataset, name)} WHERE shift_id=? AND {key} BETWEEN ? AND ? ORDER BY {key},rowid",
                    (shift["shift_id"], shift["shift_start"], shift["shift_end"]),
                ):
                    result.append((parse_time(row[key]), kind, dict(row)))
            if include_completed:
                for row in db.execute(
                    f"SELECT * FROM {table(dataset, 'bids')} WHERE shift_id=? AND outcome='done' AND done_ts BETWEEN ? AND ?",
                    (shift["shift_id"], shift["shift_start"], shift["shift_end"]),
                ):
                    if row["bid_ts"] <= row["accept_ts"] <= row["done_ts"] and row["accept_ts"]:
                        result.append((parse_time(row["done_ts"]), "completed", dict(row)))
            return sorted(result, key=lambda event: event[0])

    def past_activity(self, shift, before, since):
        dataset = shift["dataset"]
        if not shift["has_bids"]:
            return [], []
        shifts, rides = {}, []
        with self.connect() as db:
            observed = db.execute(
                f"""SELECT s.shift_id, s.shift_start, s.shift_end, b.order_id, b.done_ts, b.bid_price, b.pickup_m,
                           o.trip_distance_m
                    FROM {table(dataset, 'shifts')} AS s
                    LEFT JOIN {table(dataset, 'bids')} AS b ON b.shift_id=s.shift_id AND b.driver_id=s.driver_id
                        AND b.outcome='done' AND b.bid_price IS NOT NULL AND b.bid_ts<=b.accept_ts
                        AND b.accept_ts<>'' AND b.accept_ts<=b.done_ts
                        AND b.done_ts BETWEEN s.shift_start AND s.shift_end AND b.done_ts>=:since
                    LEFT JOIN {table(dataset, 'orders')} AS o ON o.order_id=b.order_id AND o.created_ts<=b.bid_ts
                    WHERE s.driver_id=:driver AND s.shift_end BETWEEN :since AND :before AND s.shift_id<>:current
                    AND s.shift_start<s.shift_end
                    ORDER BY s.shift_start, s.rowid, b.done_ts, b.rowid""",
                {"driver": shift["driver_id"], "since": stamp(since), "before": stamp(before),
                 "current": shift["shift_id"]},
            )
            for row in observed:
                shifts.setdefault(row["shift_id"], {key: row[key] for key in ("shift_id", "shift_start", "shift_end")})
                if row["order_id"] is not None:
                    rides.append({key: row[key] for key in (
                        "order_id", "shift_id", "done_ts", "bid_price", "pickup_m", "trip_distance_m",
                    )})
        return list(shifts.values()), rides

    def orders(self, dataset, ids, now):
        if not ids:
            return {}
        result = {}
        with self.connect() as db:
            for i in range(0, len(ids), 400):
                batch = ids[i:i + 400]
                q = ",".join("?" for _ in batch)
                values = db.execute(
                    f"SELECT * FROM {table(dataset, 'orders')} WHERE order_id IN ({q}) AND created_ts<=?",
                    (*batch, stamp(now)),
                )
                result.update((row["order_id"], dict(row)) for row in values)
        return result

    def bid_bands(self, dataset, before):
        evidence = {}
        sources = self.history_sources(dataset)
        with self.connect() as db:
            for source in sources:
                rows = db.execute(
                    f"""SELECT source,from_zone,band,COUNT(*) n,SUM(won) wins FROM {table(source, 'bid_evidence')}
                        WHERE observed < ? GROUP BY source,from_zone,band""", (stamp(before),),
                )
                for row in rows:
                    for zone in {row["from_zone"], None}:
                        key = (row["source"], zone, row["band"])
                        count, wins = evidence.get(key, (0, 0))
                        evidence[key] = (count + row["n"], wins + row["wins"])
        return evidence

    def demand(self, dataset, now, zone):
        slot = now.replace(minute=now.minute // 15 * 15, second=0, microsecond=0)
        last = stamp(slot - timedelta(minutes=15))
        earliest = stamp(slot - timedelta(days=14))
        sources = self.history_sources(dataset)
        with self.connect() as db:
            distances = {}
            if zone is not None:
                for row in db.execute(
                    f"SELECT * FROM {table(dataset, 'zone_distances')} WHERE zone_a=? OR zone_b=?", (zone, zone),
                ):
                    distances[row["zone_b"] if row["zone_a"] == zone else row["zone_a"]] = row["distance_km"]
                distances[zone] = 0.0
            current = db.execute(
                f"""SELECT * FROM {table(dataset, 'zone_demand')} WHERE slot_start=(
                    SELECT MAX(slot_start) FROM {table(dataset, 'zone_demand')} WHERE slot_start<=?)""", (last,),
            ).fetchall()
            totals = {}
            for source in sources:
                rows = db.execute(
                    f"""SELECT zone,SUM(orders) total,COUNT(orders) n
                        FROM {table(source, 'zone_demand')} WHERE slot_start BETWEEN ? AND ?
                        AND substr(slot_start,12,5)=? GROUP BY zone""",
                    (earliest, last, last[11:16]),
                )
                for row in rows:
                    count, total = totals.get(row["zone"], (0, 0))
                    totals[row["zone"]] = (count + row["n"], total + (row["total"] or 0))
            latest = {row["zone"]: row for row in current}
            result = []
            for z in latest.keys() | totals.keys():
                row = latest.get(z)
                count, total = totals.get(z, (0, 0))
                result.append({
                    "zone": z, "orders": row["orders"] if row else None,
                    "drivers_in_feed": row["drivers_in_feed"] if row else None,
                    "average_orders": round(total / count, 1) if count else None,
                    "distance_km": distances.get(z), "slot_start": row["slot_start"] if row else None,
                    **{key: row[key] for key in GEO_COLUMNS["zone_demand"] if row and key in row.keys()},
                })
            return sorted(result, key=lambda r: (-(r["orders"] if r["orders"] is not None else r["average_orders"] or 0), r["zone"]))
