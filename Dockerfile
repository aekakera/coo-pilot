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
ARG VITS_VOICE_REV=0e9a39581aac24f21487004f7e4f6c4c8c441de2
ADD --checksum=sha256:03ee7618a7c7930dde43489153a6e21f6619eec6a5497aed551ddd29b10eb15c https://huggingface.co/utrobinmv/tts_ru_free_hf_vits_low_multispeaker/resolve/${VITS_VOICE_REV}/model.onnx /models/vits/model.onnx
ADD --checksum=sha256:e7c43de47250ee869c9a37523af5ad29152c8250bf6a2658b59bfbac5b05e2d8 https://huggingface.co/utrobinmv/tts_ru_free_hf_vits_low_multispeaker/resolve/${VITS_VOICE_REV}/vocab.json /models/vits/vocab.json
ADD --checksum=sha256:247d542603fbd28202e474049548ba1e79b5e2122bf617a84d915e074f8f02e7 https://huggingface.co/utrobinmv/tts_ru_free_hf_vits_low_multispeaker/resolve/${VITS_VOICE_REV}/README.md /models/vits/MODEL_CARD
RUN chmod 644 /models/vits/*

FROM python:3.13-slim
ENV PYTHONUNBUFFERED=1 DRIVE_DB_PATH=/data/drive.sqlite \
    ZIPFORMER_MODEL_PATH=/models/sherpa-onnx-small-zipformer-ru-2024-09-18 \
    VITS_MODEL_DIR=/models/vits
WORKDIR /app
COPY requirements.txt ./
RUN apt-get update \
    && apt-get install -y --no-install-recommends espeak-ng \
    && apt-get clean \
    && pip install --no-cache-dir -r requirements.txt "sherpa-onnx==2.0.3" "onnxruntime==1.32.0" "num2words==0.5.14" "numpy>=2.1,<3" \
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
