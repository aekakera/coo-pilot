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
ADD --checksum=sha256:82fa96f91c4ef8abaae3a14a3f4153facf88bed821d1f7331cec2700f432c427 https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2 /tmp/supertonic.tar.bz2
RUN python -c "import pathlib, tarfile; output = pathlib.Path('/models/supertonic'); output.mkdir(); archive = tarfile.open('/tmp/supertonic.tar.bz2'); archive.extractall(output, members=[member.replace(name=pathlib.PurePosixPath(member.name).name) for member in archive if member.isfile()], filter='data')"
ADD --checksum=sha256:0d944a9110fed9a9602d60e0423a272903e7bd21ab060490774efc77c2275e9f https://huggingface.co/Supertone/supertonic-3/resolve/main/LICENSE /models/supertonic/OpenRAIL-M.txt
RUN chmod 644 /models/supertonic/*

FROM python:3.13-slim
ENV PYTHONUNBUFFERED=1 DRIVE_DB_PATH=/data/drive.sqlite \
    ZIPFORMER_MODEL_PATH=/models/sherpa-onnx-small-zipformer-ru-2024-09-18 \
    SUPERTONIC_MODEL_DIR=/models/supertonic
WORKDIR /app
COPY requirements.txt ./
RUN apt-get update \
    && apt-get install -y --no-install-recommends espeak-ng \
    && apt-get clean \
    && pip install --no-cache-dir -r requirements.txt "sherpa-onnx==2.0.3" "num2words==0.5.14" "numpy>=2.1,<3" \
    && useradd --system --uid 10001 copilot \
    && mkdir -p /data \
    && chown copilot /data
COPY backend/ ./backend/
COPY android/src/ ./android/src/
COPY android/offline/java/ ./android/offline/java/
COPY config/ ./config/
COPY prompts/ ./prompts/
COPY data/demo/ ./data/demo/
COPY --from=speech-model /models/ /models/
COPY --from=frontend /app/frontend/dist ./frontend/dist
USER copilot
EXPOSE 8000
CMD ["sh", "-c", "exec python -m uvicorn backend.drive_copilot.main:app --host 0.0.0.0 --port ${PORT:-8000}"]
