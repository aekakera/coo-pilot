import csv
from datetime import datetime, timedelta

import pytest

from backend.drive_copilot.data import ROOT, DatasetError, Store


def test_imported_points_respect_publication_time(tmp_path):
    source = tmp_path / "csv"
    source.mkdir()
    demo = ROOT / "data" / "demo"
    (source / "feed_snapshots.csv").write_bytes((demo / "feed_snapshots.csv").read_bytes())
    for filename, extra in (("orders", {"pickup_lat": "62.0", "pickup_lon": "129.7"}),
                            ("zone_demand", {"zone_lat": "62.1", "zone_lon": "129.6"})):
        with (demo / f"{filename}.csv").open(encoding="utf-8") as src, (source / f"{filename}.csv").open("w", newline="", encoding="utf-8") as dst:
            reader = csv.DictReader(src)
            writer = csv.DictWriter(dst, fieldnames=list(dict.fromkeys([*reader.fieldnames, *extra])))
            writer.writeheader()
            writer.writerows({**row, **extra} for row in reader)
    store = Store(tmp_path / "map.sqlite")
    dataset = store.import_data(source, "maps")
    created = datetime.fromisoformat("2026-11-28 17:29:48")
    assert not store.orders(dataset, ["1247"], created - timedelta(seconds=1))
    assert store.orders(dataset, ["1247"], created)["1247"]["pickup_lat"] == 62
    assert not store.demand(dataset, datetime.fromisoformat("2026-11-25 17:14:59"), None)
    published = store.demand(dataset, datetime.fromisoformat("2026-11-25 17:15:00"), None)
    assert published and all(row["zone_lon"] == 129.6 for row in published)

    orders = source / "orders.csv"
    orders.write_text(orders.read_text(encoding="utf-8").replace("62.0,129.7", "91.0,129.7"), encoding="utf-8")
    with pytest.raises(DatasetError, match="pickup_lat"):
        store.import_data(source, "invalid coordinate")
