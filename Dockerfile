# syntax=docker/dockerfile:1
FROM node:24-bookworm-slim AS frontend
WORKDIR /app/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM python:3.13-slim AS speech-model
WORKDIR /models
ADD --checksum=sha256:f766cea7df7e7204a5eac9edfba2d05e7546523a88e803f4a110b1865358d51a https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-small-zipformer-ru-2024-09-18.tar.bz2 /tmp/zipformer.tar.bz2
RUN python -c "import tarfile; archive = tarfile.open('/tmp/zipformer.tar.bz2'); archive.extractall(members=[archive.getmember('sherpa-onnx-small-zipformer-ru-2024-09-18/' + name) for name in ('encoder.int8.onnx', 'decoder.int8.onnx', 'joiner.int8.onnx', 'tokens.txt')], filter='data')"

FROM python:3.13-slim
ENV PYTHONUNBUFFERED=1 DRIVE_DB_PATH=/data/drive.sqlite \
    ZIPFORMER_MODEL_PATH=/models/sherpa-onnx-small-zipformer-ru-2024-09-18
WORKDIR /app
COPY requirements.txt ./
RUN apt-get update \
    && apt-get install -y --no-install-recommends espeak-ng \
    && apt-get clean \
    && pip install --no-cache-dir -r requirements.txt "sherpa-onnx==2.0.3" "numpy>=2.1,<3" \
    && useradd --system --uid 10001 copilot \
    && mkdir -p /data \
    && chown copilot /data
COPY backend/ ./backend/
COPY config/ ./config/
COPY prompts/ ./prompts/
COPY data/demo/ ./data/demo/
COPY --from=speech-model /models/ /models/
COPY --from=frontend /app/frontend/dist ./frontend/dist
USER copilot
EXPOSE 8000
CMD ["sh", "-c", "exec python -m uvicorn backend.drive_copilot.main:app --host 0.0.0.0 --port ${PORT:-8000}"]
