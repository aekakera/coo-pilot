"""Pytest fixtures for crash_test.py and other test modules."""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backend"))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import pytest  # noqa: E402
from drive_copilot.data import ROOT as DATA_ROOT  # noqa: E402
from drive_copilot.main import create_app  # noqa: E402
from starlette.testclient import TestClient  # noqa: E402
from crash_test import CrashRunner  # noqa: E402


@pytest.fixture(scope="module")
def C():
    """Shared TestClient backed by a fresh crash-test database."""
    db_path = DATA_ROOT / ".runtime" / "crash_test.sqlite"
    if db_path.exists():
        db_path.unlink()
    for suffix in ("-wal", "-shm"):
        p = Path(str(db_path) + suffix)
        if p.exists():
            p.unlink()
    app = create_app(location=db_path, demo_only=True)
    client = TestClient(app)
    with client:
        yield client


@pytest.fixture(scope="module")
def runner(C):
    """CrashRunner wrapping the shared client."""
    return CrashRunner(C)


@pytest.fixture(scope="module")
def sid(C):
    """Session cookie obtained from the bootstrap /api/state call."""
    resp = C.get("/api/state")
    return resp.cookies.get("drive_session")
