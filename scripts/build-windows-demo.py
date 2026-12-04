"""Package the local semifinal stand using prebuilt frontend and Windows x64 wheels."""

import argparse
import hashlib
from importlib.metadata import distribution
from pathlib import Path, PurePosixPath
import subprocess
import sys
import sysconfig
from tempfile import NamedTemporaryFile
from zipfile import ZIP_DEFLATED, ZipFile

from packaging.requirements import Requirement
from packaging.utils import canonicalize_name


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts" / "windows-demo"
PREFIX = "Drive-Copilot-Demo"
PYTHON_SHA256 = "97dae5274cc54867065e8d5a3226e48c35017ed332a0fdb0e27d5b5821961297"
STT = "sherpa-onnx-small-zipformer-ru-2024-09-18"
TTS = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"
DEPENDENCIES = "fastapi uvicorn httpx python-multipart python-dotenv websockets sherpa-onnx numpy num2words".split()
SOURCE_MODELS = {
    STT: ("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"),
    TTS: ("duration_predictor.int8.onnx", "text_encoder.int8.onnx", "vector_estimator.int8.onnx",
          "vocoder.int8.onnx", "tts.json", "unicode_indexer.bin", "voice.bin"),
}
DATA = {
    "demo": ("bids.csv", "feed_snapshots.csv", "orders.csv", "shifts.csv", "smart_notifications.csv",
             "zone_demand.csv", "zone_distances.csv"),
    "rehearsal": ("feed_snapshots.csv", "orders.csv", "smart_notifications.csv", "zone_distances.csv"),
}


def copy_distributions(archive, include):
    site = Path(sysconfig.get_path("purelib")).resolve()
    pending = list(DEPENDENCIES)
    versions = {}
    archived = set()
    while pending:
        name = canonicalize_name(pending.pop())
        if name in versions:
            continue
        dist = distribution(name)
        versions[name] = dist.version
        for entry in dist.files or []:
            source = dist.locate_file(entry).resolve()
            if not source.is_relative_to(site) or not source.is_file():
                continue
            relative = source.relative_to(site)
            if source.suffix == ".pyc" or "__pycache__" in relative.parts or relative in archived:
                continue
            include(source, "runtime/Lib/site-packages/" + relative.as_posix())
            archived.add(relative)
        for entry in dist.requires or []:
            requirement = Requirement(entry)
            if requirement.marker is None or requirement.marker.evaluate({"extra": ""}):
                pending.append(requirement.name)
    listing = "\n".join(f"{name}=={version}" for name, version in sorted(versions.items()))
    archive.writestr(f"{PREFIX}/licenses/python-packages.txt", listing + "\n")


def package(output, runtime, models):
    if sys.version_info[:3] != (3, 13, 16) or sysconfig.get_platform() != "win-amd64":
        raise SystemExit("Build with CPython 3.13.16 for Windows x64 to match the redistributable runtime.")
    with runtime.open("rb") as source:
        if hashlib.file_digest(source, "sha256").hexdigest() != PYTHON_SHA256:
            raise SystemExit("The CPython 3.13.16 embedded distribution failed its SHA-256 check.")
    if not (ROOT / "frontend/dist/index.html").is_file():
        raise SystemExit("Build frontend/dist before packaging.")
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()

    output.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=output.parent, suffix=".zip", delete=False) as temporary:
        partial = Path(temporary.name)
    try:
        with ZipFile(partial, "w", ZIP_DEFLATED, compresslevel=3) as archive, ZipFile(runtime) as embedded:
            def include(source, destination):
                if not source.is_file():
                    raise FileNotFoundError(source)
                archive.write(source, f"{PREFIX}/{destination}")

            for entry in embedded.infolist():
                target = PurePosixPath(entry.filename)
                if len(target.parts) != 1 or entry.is_dir() or target.suffix == "._pth":
                    continue
                archive.writestr(f"{PREFIX}/runtime/{target.name}", embedded.read(entry))
            archive.writestr(f"{PREFIX}/runtime/python313._pth", "python313.zip\n.\nLib/site-packages\n../app\n")
            copy_distributions(archive, include)

            include(SCRIPTS / "START-DRIVE-COPILOT.cmd", "START-DRIVE-COPILOT.cmd")
            include(SCRIPTS / "start.py", "app/start.py")
            overview = (SCRIPTS / "ПРОЧИТАЙТЕ.txt").read_text(encoding="utf-8")
            archive.writestr(f"{PREFIX}/ПРОЧИТАЙТЕ.txt", overview.encode("utf-8-sig"))
            archive.writestr(f"{PREFIX}/VERSION.txt", f"Drive Copilot · semifinal-1.0\nGit source: {revision}\n")

            for directory, pattern in (("backend/drive_copilot", "*.py"), ("prompts", "*.md"),
                                       ("frontend/dist", "*")):
                for source in sorted((ROOT / directory).rglob(pattern)):
                    if source.is_file():
                        include(source, "app/" + source.relative_to(ROOT).as_posix())
            include(ROOT / "config/rules.json", "app/config/rules.json")
            for dataset, files in DATA.items():
                for name in files:
                    include(ROOT / "data" / dataset / name, f"app/data/{dataset}/{name}")

            for model, files in SOURCE_MODELS.items():
                for name in files:
                    include(models / model / name, f"models/{model}/{name}")
            include(models / "Supertonic-3-OpenRAIL-M.txt", "licenses/Supertonic-3-OpenRAIL-M.txt")
            include(models / TTS / "LICENSE", "licenses/Supertonic-export-MIT.txt")
            include(models / TTS / "README.md", "licenses/Supertonic-export-README.md")
            sherpa = Path(distribution("sherpa-onnx").locate_file(next(
                entry for entry in distribution("sherpa-onnx").files if entry.name == "LICENSE")))
            include(sherpa, "licenses/Zipformer-Apache-2.0.txt")
            include(ROOT / "frontend/src/fonts/OFL.txt", "licenses/Onest-OFL.txt")
            for frontend in ("leaflet", "react", "react-dom", "scheduler"):
                include(ROOT / "frontend/node_modules" / frontend / "LICENSE", f"licenses/{frontend}.txt")
            archive.writestr(f"{PREFIX}/licenses/models.txt", (
                "Zipformer RU small · Apache-2.0 · Alpha Cephei and sherpa-onnx\n"
                "https://huggingface.co/alphacep/vosk-model-small-ru\n"
                f"https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/{STT}.tar.bz2\n\n"
                "Supertonic 3 · Supertone · BigScience Open RAIL-M, including §5 and Attachment A.\n"
                "The sherpa-onnx int8 export is bundled without further changes.\n"
                "https://huggingface.co/Supertone/supertonic-3\n"
                f"https://huggingface.co/csukuangfj2/{TTS}\n"
            ))
        partial.replace(output)
    finally:
        partial.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", required=True, type=Path, help="official python-3.13.16-embed-amd64.zip")
    parser.add_argument("--models", required=True, type=Path, help="extracted speech models and license")
    parser.add_argument("--out", required=True, type=Path, help="destination ZIP")
    args = parser.parse_args()
    package(args.out.resolve(), args.runtime.resolve(), args.models.resolve())
    print(args.out.resolve())


if __name__ == "__main__":
    main()
