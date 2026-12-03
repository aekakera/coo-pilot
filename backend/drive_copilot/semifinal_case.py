"""Observed-only projection of the four contest CSVs."""

import hashlib
import re
from dataclasses import dataclass
from datetime import timedelta
from threading import RLock

from .data import DatasetError, ROOT, csv_inputs, parse_time, stamp


FILES = ("feed_snapshots", "smart_notifications", "orders", "zone_distances")
DURATION = 600
NOTICE_TTL = 8
ZONE = re.compile(r"[\w.-]{1,48}")


def valid_zone(value):
    return value if value and ZONE.fullmatch(value) else None


@dataclass(frozen=True)
class Offer:
    id: str
    fare: int | None
    pickup_m: int | None
    trip_m: int | None
    trip_s: int | None
    reference_fare: int | None
    origin: str | None
    destination: str | None
    source: str

    @property
    def quote(self):
        return (self.fare, self.pickup_m, self.trip_m, self.trip_s, self.origin, self.destination)

    def public(self):
        return {"id": self.id, "fare": self.fare, "pickup_m": self.pickup_m, "trip_m": self.trip_m,
                "trip_s": self.trip_s, "origin": self.origin, "destination": self.destination, "source": self.source}


class CaseMarket:
    """Keep the schedule server-side. The driver and the agent see the same going rate."""

    def __init__(self, store, shift):
        self.store = store
        self.dataset = shift["dataset"]
        self.start = parse_time(shift["shift_start"])
        end = self.start + timedelta(seconds=DURATION)
        self.events = store.timeline(shift | {"shift_end": stamp(end)}, include_completed=False)
        if not self.events:
            raise DatasetError("В выбранной смене нет снимков или уведомлений за первые 10 минут.")
        self.cursor = 0
        self.now = self.start
        self.zone = None
        self.feed = {}
        self.notices = {}
        self.observed = {}
        self.visible = {}
        self.observed_notification_ids = set()

    def advance(self, second):
        now = self.start + timedelta(seconds=min(DURATION, max(0, second)))
        if now < self.now:
            raise ValueError("Перемотка недоступна.")
        dirty = self.cursor == 0
        while self.cursor < len(self.events) and self.events[self.cursor][0] <= now:
            at, kind, event = self.events[self.cursor]
            self.cursor += 1
            dirty = True
            self.zone = valid_zone(event["driver_zone"]) or self.zone
            if kind == "feed":
                keys, distances = event["order_ids"].split(";"), event["pickup_m"].split(";")
                self.feed = {key: int(distance) if distance.strip() else None
                             for key, distance in zip(keys, distances) if key}
            else:
                self.observed_notification_ids.add(event["order_id"])
                self.notices[event["order_id"]] = (event, at + timedelta(seconds=NOTICE_TTL))
        for key in list(self.notices):
            if self.notices[key][1] <= now:
                self.notices.pop(key)
                dirty = True
        self.now = now
        active = [*self.feed, *(key for key in self.notices if key not in self.feed)]
        unobserved = [key for key in active if key not in self.observed]
        # A feed may mention a new ID before its created_ts. Recheck that ID at the current clock.
        if unobserved:
            self.observed.update(self.store.orders(self.dataset, unobserved, now))
        if not dirty and not unobserved:
            return self.visible
        self.visible = {key: self._offer(key) for key in active if key in self.observed}
        return self.visible

    def _offer(self, key):
        row = self.observed[key]
        notice = self.notices[key][0] if key in self.notices else None
        fare = notice["price"] if notice and notice["price"] is not None else row["passenger_price"]
        pickup = notice["pickup_m"] if notice and notice["pickup_m"] is not None else self.feed.get(key)
        return Offer(key, fare, pickup, row["trip_distance_m"], row["trip_duration_s"], row["recommended_price"],
                     valid_zone(row["from_zone"]), valid_zone(row["to_zone"]), "notice" if notice else "feed")

    def line(self):
        return {"ts": stamp(self.now), "zone": self.zone,
                "feed": [self.visible[key].public() for key in self.feed if key in self.visible],
                "notifications": [self.visible[key].public() for key in self.notices if key in self.visible]}


class CaseCatalog:
    def __init__(self, store):
        self.store = store
        self.import_lock = RLock()
        with store.connect() as db:
            db.execute("CREATE TABLE IF NOT EXISTS semifinal_cases (owner TEXT, digest TEXT, dataset TEXT, PRIMARY KEY(owner,digest))")
        self.fixture = self.find_fixture() or store.import_data(ROOT / "data" / "rehearsal", "Тренировка Drivee")

    def find_fixture(self):
        with self.store.connect() as db:
            item = db.execute("SELECT id FROM datasets WHERE name='Тренировка Drivee' ORDER BY rowid LIMIT 1").fetchone()
            return item["id"] if item else None

    def import_case(self, owner, source):
        try:
            with csv_inputs(source) as (files, open_csv):
                missing = set(FILES) - files.keys()
                if missing:
                    raise DatasetError("Нет файлов: " + ", ".join(f"{key}.csv" for key in sorted(missing)) + ".")
                digest = hashlib.sha256()
                for key in FILES:
                    digest.update(key.encode()+b"\x00")
                    with open_csv(files[key]) as stream:
                        for chunk in iter(lambda: stream.read(65536), ""):
                            digest.update(chunk.encode("utf-8"))
            checksum = digest.hexdigest()
            with self.import_lock:
                with self.store.connect() as db:
                    earlier = db.execute("SELECT dataset FROM semifinal_cases WHERE owner=? AND digest=?", (owner, checksum)).fetchone()
                if earlier:
                    return self.shifts_for(earlier["dataset"], False), True
                dataset = self.store.import_data(source, "Импорт смены")
                with self.store.connect() as db:
                    db.execute("INSERT INTO semifinal_cases VALUES (?,?,?)", (owner, checksum, dataset))
            return self.shifts_for(dataset, False), False
        except UnicodeError as error:
            raise DatasetError("Проверьте кодировку CSV.") from error

    def shifts_for(self, dataset, training):
        return [{"dataset": dataset, "shift": row["shift_id"], "start": row["shift_start"], "training": training}
                for row in self.store.list_shifts(dataset)]

    def list(self, owner):
        result = self.shifts_for(self.fixture, True)
        with self.store.connect() as db:
            datasets = db.execute("SELECT dataset FROM semifinal_cases WHERE owner=? ORDER BY rowid", (owner,)).fetchall()
        for record in datasets:
            result.extend(self.shifts_for(record["dataset"], False))
        return result

    def select(self, owner, dataset, shift):
        if dataset != self.fixture:
            with self.store.connect() as db:
                if not db.execute("SELECT 1 FROM semifinal_cases WHERE owner=? AND dataset=?", (owner, dataset)).fetchone():
                    raise DatasetError("Набор не найден в этой сессии.")
        return self.store.select_shift(dataset, shift)
