"""Start the portable semifinal stand on a persistent loopback origin."""

import argparse
import os
import socket
import subprocess
import threading
import time
import urllib.request
import webbrowser
from pathlib import Path


APP = Path(__file__).resolve().parent
BUNDLE = APP.parent
HOST = "127.0.0.1"
PORT = 8828
STT = "sherpa-onnx-small-zipformer-ru-2024-09-18"
TTS = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"


def open_when_ready(origin, browser):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    for _ in range(90):
        try:
            with opener.open(origin + "/semifinal", timeout=1):
                break
        except OSError:
            time.sleep(.5)
    else:
        print("Не удалось открыть стенд. Проверьте сообщения в этом окне.", flush=True)
        return

    url = origin + "/semifinal"
    if not browser:
        return
    for folder in filter(None, (os.environ.get("ProgramFiles(x86)"), os.environ.get("ProgramFiles"),
                                os.environ.get("LOCALAPPDATA"))):
        for name in ("Microsoft/Edge/Application/msedge.exe", "Google/Chrome/Application/chrome.exe"):
            executable = Path(folder) / name
            if executable.is_file():
                subprocess.Popen([str(executable), url])
                return
    webbrowser.open(url)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=PORT)
    parser.add_argument("--no-browser", action="store_true")
    args = parser.parse_args()
    if not 1024 <= args.port <= 65535:
        parser.error("--port must be between 1024 and 65535")

    state = BUNDLE / "state"
    state.mkdir(exist_ok=True)
    os.chdir(APP)
    for key in tuple(os.environ):
        if key.startswith(("DRIVE_", "AGENT_GIGACHAT_", "GIGACHAT_", "COO_", "GROQ_", "FISH_",
                           "VOSK_", "PIPER_", "VITS_")):
            del os.environ[key]
    os.environ.update(PYTHON_DOTENV_DISABLED="1", DRIVE_SEMIFINAL="1", DRIVE_SEMIFINAL_COLD="0",
                      DRIVE_DB_PATH=str(state / "drive.sqlite"), ZIPFORMER_MODEL_PATH=str(BUNDLE / "models" / STT),
                      SUPERTONIC_MODEL_DIR=str(BUNDLE / "models" / TTS))

    import uvicorn

    from backend.drive_copilot import ai
    from backend.drive_copilot.main import app

    voice = ai.provider_status()
    if "zipformer" not in voice["stt"] or "supertonic" not in voice["tts"]:
        raise SystemExit("Голосовые модели отсутствуют. Распакуйте весь архив в новую папку.")

    with socket.socket() as listener:
        if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        try:
            listener.bind((HOST, args.port))
        except OSError as error:
            raise SystemExit(f"Порт {args.port} занят или недоступен. Закройте прошлый стенд и запустите снова.") from error
        origin = f"http://{HOST}:{args.port}"
        (state / "address.txt").write_text(origin + "\n", encoding="ascii")
        print(f"Drive Copilot · {origin}/semifinal", flush=True)
        print("Supertonic 3: terms in licenses/Supertonic-3-OpenRAIL-M.txt, including §5 and Attachment A.", flush=True)
        threading.Thread(target=open_when_ready, args=(origin, not args.no_browser), daemon=True).start()
        config = uvicorn.Config(app, host=HOST, port=args.port, proxy_headers=False, access_log=False)
        server = uvicorn.Server(config)
        server.run(sockets=[listener])
        return 0 if server.started else 1


if __name__ == "__main__":
    raise SystemExit(main())
