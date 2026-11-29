"""Stage a copy containing only the demo, then serve it on loopback for the HTTPS tunnel."""
import os
import secrets
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
STAGE = ROOT / ".runtime" / "public-demo"


def copy_demo():
    for folder, pattern in (("backend/drive_copilot", "*.py"), ("config", "*.json"),
                            ("prompts", "*.md"), ("data/demo", "*.csv")):
        destination = STAGE / folder
        destination.mkdir(parents=True, exist_ok=True)
        for file in (ROOT / folder).glob(pattern):
            shutil.copy2(file, destination / file.name)
    build = ROOT / "frontend" / "dist"
    if not (build / "index.html").exists():
        raise SystemExit("Build the frontend first.")
    shutil.copytree(build, STAGE / "frontend" / "dist", dirs_exist_ok=True)


def main():
    copy_demo()
    if "--refresh" in sys.argv:
        return
    code_file = STAGE / "access-code.txt"
    if not code_file.exists():
        code_file.write_text(secrets.token_urlsafe(18), encoding="utf8")
    env = {name: value for name, value in os.environ.items()
           if name.upper() in {"SYSTEMROOT", "WINDIR", "PATH", "TMP", "TEMP", "LANG", "LC_ALL"}}
    env.update(DRIVE_DB_PATH=str(STAGE / "demo.sqlite"), PYTHON_DOTENV_DISABLED="1",
               DRIVE_DEMO_CODE=code_file.read_text(encoding="utf8").strip(), PYTHONUTF8="1")
    if "--local-ai" in sys.argv:
        env.update(OLLAMA_MODEL="qwen3:4b-instruct", OLLAMA_URL="http://127.0.0.1:11436",
                   OLLAMA_API_KEY_FILE=str(ROOT / ".runtime" / "llama.key"),
                   ZIPFORMER_MODEL_PATH=str(ROOT / ".runtime/models/sherpa-onnx-small-zipformer-ru-2024-09-18"))
    subprocess.run([sys.executable, "-m", "uvicorn", "backend.drive_copilot.preview:create_preview",
                    "--factory", "--host", "127.0.0.1", "--port", "18135", "--limit-concurrency", "48",
                    "--no-access-log"], cwd=STAGE, env=env, check=True)


if __name__ == "__main__":
    main()
