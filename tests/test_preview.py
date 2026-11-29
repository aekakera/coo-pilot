from fastapi.testclient import TestClient

from backend.drive_copilot.main import create_app
from backend.drive_copilot.preview import DemoAccess


def test_public_preview_starts_independent_anonymous_sessions(tmp_path):
    address = "https://demo.test"
    preview = DemoAccess(create_app(tmp_path / "test.sqlite", demo_only=True), code=None)
    with TestClient(preview, base_url=address) as driver:
        ready = driver.get("/api/state")
        assert ready.status_code == 200
        assert ready.json()["shift"]["dataset"] == "demo"
        assert "HttpOnly" in ready.headers["set-cookie"]
        assert "Secure" in ready.headers["set-cookie"]
        assert driver.post("/api/profile", json={"min_fare": 450}).status_code == 200
        assert driver.get("/api/state").json()["profile"]["min_fare"] == 450

        visitor = TestClient(preview, base_url=address, cookies={"drive_session": "0" * 32})
        assert visitor.get("/api/state").json()["profile"]["min_fare"] == 0
        assert visitor.cookies["drive_access"] != driver.cookies["drive_access"]
        assert visitor.post("/api/import").status_code == 403
        assert visitor.post("/api/shift", json={"dataset": "0" * 32, "shift_id": "101"}).status_code == 404
        with visitor.websocket_connect("wss://demo.test/api/ws", headers={"origin": address}) as updates:
            assert updates.receive_json()["shift"]["dataset"] == "demo"


def test_protected_preview_still_requires_code(tmp_path):
    preview = DemoAccess(create_app(tmp_path / "test.sqlite", demo_only=True), code="protected-demo-test")
    with TestClient(preview, base_url="https://demo.test") as client:
        assert client.get("/api/state").status_code == 401
        assert client.post("/access", data={"code": "protected-demo-test"}, follow_redirects=False).status_code == 303
        assert client.get("/api/state").status_code == 200
