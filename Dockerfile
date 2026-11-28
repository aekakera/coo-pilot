FROM node:24-bookworm-slim AS frontend
WORKDIR /app/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM python:3.13-slim
ENV PYTHONUNBUFFERED=1 DRIVE_DB_PATH=/data/drive.sqlite
WORKDIR /app
COPY requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt \
    && useradd --system --uid 10001 copilot \
    && mkdir -p /data \
    && chown copilot /data
COPY backend/ ./backend/
COPY config/ ./config/
COPY prompts/ ./prompts/
COPY data/demo/ ./data/demo/
COPY --from=frontend /app/frontend/dist ./frontend/dist
USER copilot
EXPOSE 8000
CMD ["sh", "-c", "exec python -m uvicorn backend.drive_copilot.main:app --host 0.0.0.0 --port ${PORT:-8000}"]
