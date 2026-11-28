#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/.."

if [ "${1:-}" != "--skip-install" ]; then
    "${DRIVE_PYTHON:-python3}" -m venv .venv
    .venv/bin/python -m pip install -r requirements.txt
fi
if [ ! -f frontend/dist/index.html ]; then
    (cd frontend && npm ci && npm run build)
fi
exec .venv/bin/python -m uvicorn backend.drive_copilot.main:app --host 127.0.0.1 --port "${PORT:-8000}"
