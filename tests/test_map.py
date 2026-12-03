import csv
import io
import json
from datetime import datetime, timedelta
from struct import pack
from urllib.error import HTTPError, URLError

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

    monkeypatch.setattr("backend.drive_copilot.map_api._open_upstream", open_tile)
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


ROUTE_POINTS = [{"lat": 62.0284, "lon": 129.7319}, {"lat": 62.0402, "lon": 129.7453}]
ROUTE_INPUT = {"points": ROUTE_POINTS}


def vendor_route():
    return {"status": "OK", "result": [{"total_distance": 2014, "total_duration": 506, "maneuvers": [
        {"outcoming_path": {"geometry": [{"selection": "LINESTRING(129.7319 62.0284, 129.74 62.03)"}]}},
        {"outcoming_path": {"geometry": [{"selection": "LINESTRING Z (129.74 62.03 122, 129.7453 62.0402 124)"}]}},
        {"type": "finish"},
    ]}]}


def test_2gis_routing_uses_its_own_server_key_and_returns_limited_geometry(tmp_path, monkeypatch):
    monkeypatch.setenv("DRIVE_2GIS_RASTER_KEY", "private-raster-key")
    monkeypatch.setenv("DRIVE_2GIS_ROUTING_KEY", "private-routing-key")
    requested = []

    def open_route(request, timeout):
        requested.append(request)
        return io.BytesIO(json.dumps(vendor_route() | {"message": "private-routing-key"}).encode())

    monkeypatch.setattr("backend.drive_copilot.map_api._open_upstream", open_route)
    with TestClient(create_app(tmp_path / "route.sqlite", agent_provider=None)) as client:
        health = client.get("/api/health").json()["providers"]
        assert health["map_provider"] == health["route_provider"] == "2gis"
        reply = client.post("/api/map/route", json=ROUTE_INPUT)
        assert reply.status_code == 200 and reply.headers["Cache-Control"] == "no-store"
        assert reply.json() == {"provider": "2gis", "points": [[62.0284, 129.7319], [62.03, 129.74], [62.0402, 129.7453]],
                                "distance_m": 2014, "duration_s": 506}
    request, = requested
    assert request.get_method() == "POST"
    assert request.full_url == "https://routing.api.2gis.com/routing/7.0.0/global?key=private-routing-key"
    assert json.loads(request.data) == {
        "points": [point | {"type": "stop"} for point in ROUTE_POINTS], "output": "detailed", "transport": "driving",
        "route_mode": "shortest", "locale": "ru", "alternative": 0, "save_route": False,
    }


@pytest.mark.parametrize("failure, status", [
    ("permission", 502), ("timeout", 504), ("quota", 429), ("malformed", 502), ("no_route", 404), ("redirect", 502),
])
def test_2gis_route_failure_is_sanitized_and_uses_one_upstream_request(tmp_path, monkeypatch, failure, status):
    monkeypatch.setenv("DRIVE_2GIS_RASTER_KEY", "private-shared-key")
    monkeypatch.delenv("DRIVE_2GIS_ROUTING_KEY", raising=False)
    calls = []

    def open_route(request, timeout):
        calls.append(request.full_url)
        if failure in {"permission", "quota", "redirect"}:
            code = {"permission": 403, "quota": 429, "redirect": 302}[failure]
            raise HTTPError(request.full_url, code, "private-shared-key", {"Location": "https://example.test/"},
                            io.BytesIO(b"private-shared-key"))
        if failure == "timeout":
            raise URLError(TimeoutError("private-shared-key"))
        if failure == "malformed":
            return io.BytesIO(b"private-shared-key")
        return io.BytesIO(b'{"status":"ROUTE_NOT_FOUND","message":"private-shared-key"}')

    monkeypatch.setattr("backend.drive_copilot.map_api._open_upstream", open_route)
    with TestClient(create_app(tmp_path / "failure.sqlite", agent_provider=None)) as client:
        reply = client.post("/api/map/route", json=ROUTE_INPUT)
        assert reply.status_code == status
        assert "private-shared-key" not in reply.text
    assert calls == ["https://routing.api.2gis.com/routing/7.0.0/global?key=private-shared-key"]


def test_2gis_route_keeps_archive_and_invalid_coordinates_off_the_network(tmp_path, monkeypatch):
    monkeypatch.setenv("DRIVE_2GIS_ROUTING_KEY", "private-routing-key")

    def no_route(*args, **kwargs):
        pytest.fail("Route was sent to 2GIS")

    monkeypatch.setattr("backend.drive_copilot.map_api._open_upstream", no_route)
    location = tmp_path / "routes.sqlite"
    dataset = Store(location).import_data(ROOT / "data" / "demo", "Private archive")
    with TestClient(create_app(location, agent_provider=None)) as client:
        assert client.post("/api/map/route", json={"points": [ROUTE_POINTS[0]]}).status_code == 422
        assert client.post("/api/map/route", json={"points": [ROUTE_POINTS[0], {"lat": 91, "lon": 129}]}).status_code == 422
        assert client.post("/api/map/route", json={"points": [ROUTE_POINTS[0]] * 2}).status_code == 422
        nonfinite = client.post("/api/map/route", content='{"points":[{"lat":NaN,"lon":129},{"lat":62,"lon":129}]}',
                                headers={"Content-Type": "application/json"})
        assert nonfinite.status_code == 422 and "NaN" not in nonfinite.text
        origin = {"Origin": "https://other.example"}
        assert client.post("/api/map/route", json=ROUTE_INPUT, headers=origin).status_code == 403
        assert client.post("/api/shift", json={"dataset": dataset, "shift_id": "102"}).is_success
        assert client.post("/api/map/route", json=ROUTE_INPUT).status_code == 403


def test_2gis_route_rate_limit_counts_upstream_requests(tmp_path, monkeypatch):
    monkeypatch.setenv("DRIVE_2GIS_ROUTING_KEY", "private-routing-key")
    monkeypatch.setattr("backend.drive_copilot.map_api.ROUTES_PER_MINUTE", 1)
    count = 0

    def open_route(request, timeout):
        nonlocal count
        count += 1
        return io.BytesIO(json.dumps(vendor_route()).encode())

    monkeypatch.setattr("backend.drive_copilot.map_api._open_upstream", open_route)
    with TestClient(create_app(tmp_path / "limit.sqlite", agent_provider=None)) as client:
        assert client.post("/api/map/route", json=ROUTE_INPUT).status_code == 200
        limited = client.post("/api/map/route", json=ROUTE_INPUT)
        assert limited.status_code == 429 and limited.headers["Retry-After"] == "60"
    assert count == 1


def test_official_start_selection_is_ignored_in_public_demo(tmp_path, monkeypatch):
    location = tmp_path / "case.sqlite"
    store = Store(location)
    dataset = store.import_data(ROOT / "data" / "demo", "Case test")
    store.import_data(ROOT / "data" / "demo", "DEMO", demo=True)
    monkeypatch.setenv("DRIVE_CASE_DATASET", dataset)
    monkeypatch.setenv("DRIVE_CASE_SHIFT", "101")
    with TestClient(create_app(location)) as client:
        shift = client.get("/api/state").json()["shift"]
        assert (shift["dataset"], shift["shift_id"], shift["demo"]) == (dataset, "101", False)
    with TestClient(create_app(location, demo_only=True)) as client:
        shift = client.get("/api/state").json()["shift"]
        assert (shift["dataset"], shift["shift_id"], shift["demo"]) == ("demo", "102", True)
        assert shift["dataset_name"] == "Учебная смена"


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
