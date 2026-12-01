import csv
import io
from datetime import datetime, timedelta
from struct import pack

import pytest
from fastapi.testclient import TestClient

from backend.drive_copilot.data import ROOT, DatasetError, Store
from backend.drive_copilot.main import create_app


def test_2gis_tile_is_served_without_exposing_key(tmp_path, monkeypatch):
    monkeypatch.setenv("DRIVE_2GIS_RASTER_KEY", "private-test-key")
    header = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR"
    tile = header + pack(">II", 256, 256)
    hd_tile = header + pack(">II", 512, 512)
    urls = []

    def open_tile(request, timeout):
        urls.append(request.full_url)
        return io.BytesIO(hd_tile if '/online_hd/' in request.full_url else tile)

    monkeypatch.setattr("backend.drive_copilot.main.urlopen", open_tile)
    with TestClient(create_app(tmp_path / "raster.sqlite")) as client:
        state = client.get("/api/state")
        assert state.json()["diagnostics"]["map_provider"] == "2gis"
        assert "private-test-key" not in state.text
        assert client.get("/api/map/tiles/13/8192/0.png").status_code == 404
        result = client.get("/api/map/tiles/13/7048/2283.png")
        hd = client.get("/api/map/tiles/13/7048/2283.png?hd=1")
    assert result.content == tile
    assert result.headers["content-type"] == "image/png"
    assert hd.content == hd_tile and hd.headers["content-type"] == "image/png"
    assert urls == [f"https://tile0.maps.2gis.com/v2/tiles/{tileset}/13/7048/2283.png?key=private-test-key"
                    for tileset in ('online_sd', 'online_hd')]


def test_official_start_selection_is_ignored_in_public_demo(tmp_path, monkeypatch):
    location = tmp_path / "case.sqlite"
    dataset = Store(location).import_data(ROOT / "data" / "demo", "Case test")
    monkeypatch.setenv("DRIVE_CASE_DATASET", dataset)
    monkeypatch.setenv("DRIVE_CASE_SHIFT", "101")
    with TestClient(create_app(location)) as client:
        shift = client.get("/api/state").json()["shift"]
        assert (shift["dataset"], shift["shift_id"], shift["demo"]) == (dataset, "101", False)
    with TestClient(create_app(location, demo_only=True)) as client:
        shift = client.get("/api/state").json()["shift"]
        assert (shift["dataset"], shift["shift_id"], shift["demo"]) == ("demo", "102", True)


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
