"""Local-first HTTP and WebSocket entry point for DRIVE COPILOT."""

import asyncio
import io
import json
import logging
import os
import re
from collections import OrderedDict
from contextlib import asynccontextmanager, suppress
from pathlib import Path
from threading import RLock
from typing import Literal
from uuid import uuid4
from zipfile import ZIP_DEFLATED, ZipFile

import httpx
from dotenv import load_dotenv
from fastapi import FastAPI, File, Form, HTTPException, Request, Response, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, RedirectResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field
from starlette.concurrency import run_in_threadpool

from . import ai
from .agent_api import make_router as make_agent_router
from .agent_core import AgentCore, safe_text
from .agent_provider import AgentProviderError, GigaChatProvider
from .coo_pilot import CooRequestLimits, router as coo_router
from .commands import parse_command
from .data import ROOT, DatasetError, Store
from .demo_scene import SceneError
from .finance_api import make_router as make_finance_router
from .http_access import same_origin
from .map_api import TwoGisMaps, make_router as make_map_router
from .rules import Rules
from .semifinal_api import COMMON_REPLIES, local as semifinal_local, make_router as make_semifinal_router
from .semifinal_case import CaseCatalog
from .semifinal_run import Journal, Runs
from .simulator import Replay, real_time

load_dotenv(ROOT / ".env")
COOKIE = "drive_session"
MAX_UPLOAD = 256_000_000
DIST = ROOT / "frontend" / "dist"
DEFAULT_DEMO_SHIFT = "102"
ENV_AGENT_PROVIDER = object()
LOG = logging.getLogger(__name__)
ANDROID_DEMO_SOURCES = (
    'src/ru/drivecopilot/mobile/MainActivity.java', 'src/ru/drivecopilot/mobile/DemoSceneView.java',
    'src/ru/drivecopilot/mobile/DriveApi.java', 'src/ru/drivecopilot/mobile/DriverVoice.java',
    'src/ru/drivecopilot/mobile/DriverUi.java', 'src/ru/drivecopilot/mobile/NativeDriverMap.java',
    'src/ru/drivecopilot/mobile/NativeMapNetwork.java', 'src/ru/drivecopilot/mobile/DriverLocale.java',
    'offline/java/ru/drivecopilot/mobile/OfflineDriveApi.java', 'offline/java/ru/drivecopilot/mobile/OfflineSpeech.java',
    'res/values/driver_strings.xml', 'res/values-b+sah/driver_strings.xml',
)


def store_path():
    return Path(os.getenv("DRIVE_DB_PATH", ROOT / ".runtime" / "drive.sqlite"))


class Playback(BaseModel):
    action: Literal["play", "pause", "restart", "speed"]
    speed: float | None = Field(default=None, ge=0.25, le=20)


class Selection(BaseModel):
    shift_id: str = Field(min_length=1, max_length=80)
    dataset: str = Field(pattern=r"^(?:demo|[0-9a-f]{32})$")


class Preferences(BaseModel):
    min_fare: int | None = Field(default=None, ge=0, le=100000)
    max_pickup_km: float | None = Field(default=None, ge=0.1, le=100)
    excluded_zones: list[str] | None = Field(default=None, max_length=100)
    cost_per_km: float | None = Field(default=None, ge=0, le=200)
    earnings_goal: int | None = Field(default=None, ge=0, le=1000000)
    stt_provider: Literal["auto", "browser", "groq", "vosk", "zipformer", "server"] | None = None


class Command(BaseModel):
    text: str = Field(min_length=1, max_length=240)
    order_id: str | None = Field(default=None, max_length=80)
    real_ts: str | None = Field(default=None, max_length=50)


class AssistantQuestion(BaseModel, extra="forbid"):
    text: str = Field(min_length=1, max_length=1000)
    dialogue: list[tuple[str, str]] = Field(default_factory=list, max_length=3)


class SpeechStart(BaseModel):
    real_ts: str = Field(min_length=1, max_length=50)


class Synthesis(BaseModel):
    text: str = Field(min_length=1, max_length=ai.MAX_TTS_TEXT)
    lang: Literal["ru"] = "ru"


class SceneEdit(BaseModel):
    revision: int = Field(ge=0)
    config: dict


class SceneAccept(BaseModel):
    order_id: str = Field(pattern=r"^[0-9a-f]{32}$")


class SceneEvent(BaseModel):
    event_id: int = Field(ge=1, le=9999)


class SceneVoice(BaseModel):
    automatic_replies: bool


class SceneReset(BaseModel):
    start: bool = False


def validate_real(value):
    try:
        return real_time(value)
    except ValueError as exc:
        raise HTTPException(422, "Некорректная метка фактического времени речи.") from exc


def create_app(location: Path | None = None, *, demo_only: bool = False, agent_provider=ENV_AGENT_PROVIDER,
               semifinal: bool | None = None):
    sessions: OrderedDict[str, Replay] = OrderedDict()
    lock = RLock()
    semifinal = not demo_only and (semifinal if semifinal is not None else os.getenv("DRIVE_SEMIFINAL") == "1")

    async def warm_voice(app):
        if not semifinal:
            await ai.prewarm()
            return
        if os.getenv("DRIVE_SEMIFINAL_COLD") != "1":
            await ai.prewarm(COMMON_REPLIES)
            app.state.semifinal_ready = True

    async def monitor_agent(core):
        while True:
            await asyncio.sleep(.8)
            try:
                await run_in_threadpool(core.monitor)
            except Exception:
                LOG.error("Driver agent could not check simulation events")

    @asynccontextmanager
    async def lifespan(app):
        app.state.store = Store(location or store_path())
        if semifinal:
            app.state.semifinal = Runs(Journal(app.state.store), CaseCatalog(app.state.store))
            app.state.semifinal_ready = False
        app.state.store.import_data(ROOT / "data" / "demo", "Учебная смена", demo=True)
        dataset = "" if demo_only else os.getenv("DRIVE_CASE_DATASET", "").strip()
        shift_id = "" if demo_only else os.getenv("DRIVE_CASE_SHIFT", "").strip()
        if bool(dataset) != bool(shift_id):
            raise RuntimeError("DRIVE_CASE_DATASET and DRIVE_CASE_SHIFT must be set together.")
        app.state.initial_shift = app.state.store.select_shift(
            dataset or "demo", shift_id or DEFAULT_DEMO_SHIFT,
        )
        app.state.maps = TwoGisMaps()
        app.state.rules = Rules()
        app.state.diagnostics = ai.provider_status() | app.state.maps.diagnostics() | {"demo_only": demo_only}
        app.state.fish_http = httpx.AsyncClient(timeout=httpx.Timeout(12, connect=4, pool=.5),
                                                limits=httpx.Limits(max_connections=4, max_keepalive_connections=4))
        app.state.coo_limits = CooRequestLimits()
        app.state.agent_setup_error = None
        provider = agent_provider
        if provider is ENV_AGENT_PROVIDER and semifinal:
            provider = None
        if provider is ENV_AGENT_PROVIDER:
            try:
                provider = GigaChatProvider.from_env()
            except AgentProviderError as exc:
                provider = None
                app.state.agent_setup_error = exc.code
                LOG.warning("Driver agent settings: %s", exc.code)
        app.state.agent = AgentCore(provider, lock, sessions.get, project)
        monitor = asyncio.create_task(monitor_agent(app.state.agent))
        warmup = asyncio.create_task(warm_voice(app))
        try:
            yield
        finally:
            monitor.cancel()
            with suppress(asyncio.CancelledError):
                await monitor
            if not warmup.done():
                warmup.cancel()
            with suppress(asyncio.CancelledError):
                await warmup
            await app.state.fish_http.aclose()
            if provider is not None:
                await provider.close()
            await ai.shutdown()

    app = FastAPI(title="Drive Copilot", lifespan=lifespan)

    app.include_router(coo_router)
    if semifinal:
        app.include_router(make_semifinal_router())

    def replay_for(request, response):
        key = request.cookies.get(COOKIE)
        if not key or not re.fullmatch("[0-9a-f]{32}", key):
            key = uuid4().hex
            response.set_cookie(COOKIE, key, httponly=True, samesite="strict", max_age=2592000,
                                secure=request.url.scheme == "https")
        if key not in sessions:
            sessions[key] = Replay(app.state.store, app.state.rules, key, app.state.initial_shift)
            if demo_only and len(sessions) > 128:
                sessions.popitem(last=False)
        elif demo_only:
            sessions.move_to_end(key)
        return sessions[key]

    def project(replay):
        return replay.state(app.state.diagnostics)

    def map_route_allowed(request):
        with lock:
            current = sessions.get(request.cookies.get(COOKIE))
            return bool((current.shift if current else app.state.initial_shift)["demo"])

    app.include_router(make_agent_router(lock, replay_for, validate_real))
    app.include_router(make_finance_router(lock, replay_for))
    app.include_router(make_map_router(map_route_allowed))

    @app.get("/api/health")
    def health():
        return {"status": "ok", "providers": app.state.diagnostics}

    @app.get("/download/android", include_in_schema=False)
    def android_download():
        configured = os.getenv("DRIVE_ANDROID_APK_PATH", "").strip()
        if configured:
            apk = Path(configured)
            if apk.suffix.lower() != ".apk" or not apk.is_file():
                raise HTTPException(503, "Файл Android сейчас недоступен.")
            return FileResponse(apk, media_type="application/vnd.android.package-archive", filename=apk.name)
        return RedirectResponse("https://github.com/aekakera/drive-copilot/releases/latest/download/DriveCopilot.apk")

    @app.get("/api/model")
    async def model_connection():
        return await ai.model_connection()

    @app.get("/api/agent/status")
    async def agent_connection(response: Response):
        response.headers["Cache-Control"] = "no-store"
        provider = app.state.agent.provider
        if isinstance(provider, GigaChatProvider):
            return await provider.connection_status()
        return {"status": "unconfigured", "provider": "GigaChat", "model": None, "local": False,
                "code": app.state.agent_setup_error or "unconfigured", "functions": False, "streaming": False}

    @app.get("/api/assistant/session")
    def assistant_session():
        if not demo_only:
            raise HTTPException(404)
        return {"configured": ai.general_questions_available()}

    @app.post("/api/assistant/question")
    async def assistant_question(question: AssistantQuestion):
        if not demo_only:
            raise HTTPException(404)
        if not ai.general_questions_available():
            raise HTTPException(503, "GigaChat на сервере пока не настроен.")
        text = " ".join(question.text.split())
        if not text or any(len(prompt) > 240 or len(reply) > 180 for prompt, reply in question.dialogue):
            raise HTTPException(422, "Проверьте длину вопроса и сообщений.")
        try:
            dialogue = tuple((safe_text(prompt), safe_text(reply)) for prompt, reply in question.dialogue)
            intent, answer = await ai.assistant_message(safe_text(text), read_shift=True, dialogue=dialogue,
                                                        report_errors=True)
        except ai.AssistantConnectionError as error:
            raise HTTPException(error.status, error.server_message) from None
        return {"action": intent["action"] if intent else None, "answer": answer}

    @app.get("/api/state")
    def state(request: Request, response: Response):
        with lock:
            return project(replay_for(request, response))

    @app.get("/api/shifts")
    def shifts():
        return {"shifts": app.state.store.list_shifts("demo" if demo_only else None)}

    @app.post("/api/shift")
    def select_shift(selection: Selection, request: Request, response: Response):
        if demo_only and selection.dataset != "demo":
            raise HTTPException(404, "Здесь доступны учебные смены.")
        try:
            shift = app.state.store.select_shift(selection.dataset, selection.shift_id)
        except DatasetError as exc:
            raise HTTPException(404, str(exc)) from exc
        with lock:
            current = replay_for(request, response)
            result = Replay(app.state.store, app.state.rules, current.session_id, shift, current.profile)
            result.scene = current.scene
            sessions[current.session_id] = result
            return project(result)

    @app.get("/api/scene")
    def demo_scene(request: Request, response: Response):
        with lock:
            replay = replay_for(request, response)
            return replay.scene.project(replay.profile.cost_per_km)

    @app.get("/api/scene/editor")
    def scene_editor(request: Request, response: Response):
        with lock:
            replay = replay_for(request, response)
            return replay.scene.editor(replay.profile.cost_per_km)

    @app.get("/api/scene/android-source")
    def scene_android_source():
        paths = [ROOT / 'android' / name for name in ANDROID_DEMO_SOURCES]
        if not all(path.is_file() for path in paths):
            raise HTTPException(404, "Java-исходники недоступны в этой сборке.")
        with io.BytesIO() as data:
            with ZipFile(data, 'w', compression=ZIP_DEFLATED) as archive:
                for path in paths:
                    archive.write(path, path.relative_to(ROOT).as_posix())
            return Response(data.getvalue(), media_type='application/zip', headers={
                'Content-Disposition': 'attachment; filename="Drive-Copilot-Android-Java.zip"',
            })

    @app.post("/api/scene/editor")
    def edit_scene(edit: SceneEdit, request: Request, response: Response):
        with lock:
            replay = replay_for(request, response)
            scene = replay.scene
            if edit.revision != scene.revision:
                raise HTTPException(409, "Сцену уже изменили. Загрузите текущую версию.")
            try:
                scene.update(edit.revision, edit.config)
            except SceneError as exc:
                raise HTTPException(422, str(exc)) from exc
            return scene.editor(replay.profile.cost_per_km)

    @app.post("/api/scene/start")
    def start_scene(request: Request, response: Response):
        with lock:
            replay = replay_for(request, response)
            try:
                replay.scene.start()
            except SceneError as exc:
                raise HTTPException(409, str(exc)) from exc
            replay.playback("pause", None)
            return replay.scene.project(replay.profile.cost_per_km)

    @app.post("/api/scene/accept")
    def accept_scene_order(accepted: SceneAccept, request: Request, response: Response):
        with lock:
            replay = replay_for(request, response)
            try:
                replay.scene.accept(accepted.order_id, replay.profile.cost_per_km)
            except SceneError as exc:
                raise HTTPException(409, str(exc)) from exc
            return replay.scene.project(replay.profile.cost_per_km)

    @app.post("/api/scene/editor/trigger")
    def trigger_scene_event(event: SceneEvent, request: Request, response: Response):
        with lock:
            replay = replay_for(request, response)
            try:
                replay.scene.trigger(event.event_id)
            except SceneError as exc:
                raise HTTPException(409, str(exc)) from exc
            return replay.scene.editor(replay.profile.cost_per_km)

    @app.post("/api/scene/editor/reset")
    def reset_scene_run(reset: SceneReset, request: Request, response: Response):
        with lock:
            replay = replay_for(request, response)
            if reset.start:
                replay.playback("pause", None)
            replay.scene.reset(start=reset.start)
            return replay.scene.project(replay.profile.cost_per_km)

    @app.post("/api/scene/voice")
    def scene_voice(settings: SceneVoice, request: Request, response: Response):
        with lock:
            replay = replay_for(request, response)
            replay.scene.automatic_replies(settings.automatic_replies)
            return replay.scene.project(replay.profile.cost_per_km)

    @app.post("/api/scene/command")
    async def scene_command(cmd: Command, request: Request, response: Response):
        text = " ".join(cmd.text.split())
        if not text:
            raise HTTPException(422, "Введите вопрос или команду.")
        validate_real(cmd.real_ts)
        intent, answer = parse_command(text), None
        with lock:
            replay = replay_for(request, response)
            scene = replay.scene
            run = scene.run_id
            dialogue = tuple(scene.dialogue)
        if intent is None and ai.general_questions_available():
            intent, answer = await ai.assistant_message(safe_text(text), read_shift=True, dialogue=dialogue)
        with lock:
            if scene.run_id != run:
                raise HTTPException(409, "Симуляция перезапустилась. Повторите запрос.")
            if answer:
                scene.dialogue.append((safe_text(text), safe_text(answer)))
            result = scene.command(text, intent, answer or "GigaChat недоступен. Попробуйте ещё раз.", cmd.order_id,
                                   sessions.get(replay.session_id, replay).profile.cost_per_km)
            return result | {"source": "rules" if intent else "gigachat" if answer else "unavailable"}

    @app.post("/api/playback")
    def playback(change: Playback, request: Request, response: Response):
        if change.action == "speed" and change.speed is None:
            raise HTTPException(422, "Укажите скорость воспроизведения.")
        with lock:
            replay = replay_for(request, response)
            replay.playback(change.action, change.speed)
            return project(replay)

    @app.post("/api/profile")
    def profile(settings: Preferences, request: Request, response: Response):
        patch = settings.model_dump(exclude_unset=True)
        if "min_fare" in patch and patch["min_fare"] is None:
            patch["min_fare"] = 0
        if "excluded_zones" in patch:
            raw = patch["excluded_zones"] or []
            if any(not re.fullmatch(r"(?:[0-9]{1,20}|other)", zone) for zone in raw):
                raise HTTPException(422, "Укажите номера зон через запятую или other.")
            patch["excluded_zones"] = sorted(set(raw))
        patch = {k: v for k, v in patch.items() if v is not None or k == "max_pickup_km"}
        with lock:
            replay = replay_for(request, response)
            replay.update_profile(patch)
            return project(replay)

    @app.post("/api/import")
    def import_zip(file: UploadFile = File(...)):
        if not file.filename or not file.filename.lower().endswith(".zip"):
            raise HTTPException(422, "Загрузите ZIP с CSV-файлами смены.")
        if file.size is not None and file.size > MAX_UPLOAD:
            raise HTTPException(413, "Для архивов больше 256 МБ используйте локальный CLI.")
        try:
            dataset = app.state.store.import_data(file.file, Path(file.filename).stem)
        except DatasetError as exc:
            raise HTTPException(422, str(exc)) from exc
        return {"dataset": dataset, "shifts": app.state.store.list_shifts(dataset)}

    @app.post("/api/command")
    async def command(cmd: Command, request: Request, response: Response):
        text = " ".join(cmd.text.split())
        if not text:
            raise HTTPException(422, "Введите команду.")
        driver_end = validate_real(cmd.real_ts)
        connected = ai.general_questions_available()
        with lock:
            replay = replay_for(request, response)
            intent = parse_command(text)
            demo = replay.shift["demo"]
            if intent:
                return replay.command(intent, text, cmd.order_id, driver_end) | {"source": "rules"}
            if not connected:
                return replay.command(None, text, cmd.order_id, driver_end, general_answer=(
                    "GigaChat не подключён к серверу."
                )) | {"source": "unavailable"}
            run_id = replay.run_id
            dialogue = tuple(replay.dialogue)
            replay.tick()
            focus = replay.command_order()
            original_id = focus["order_id"] if focus else None
        intent, answer = await ai.assistant_message(safe_text(text), read_shift=True, dialogue=dialogue)
        with lock:
            current = sessions.get(replay.session_id)
            if current is None or current.run_id != run_id:
                raise HTTPException(409, "Смена изменилась во время обработки команды.")
            order_id = cmd.order_id or original_id
            if intent is None:
                if answer and demo:
                    replay.dialogue.append((safe_text(text), safe_text(answer)))
                return replay.command(None, text, order_id, driver_end, focus_locked=True, general_answer=(
                    answer or "GigaChat не ответил. Попробуйте ещё раз."
                )) | {"source": "gigachat" if answer else "unavailable"}
            return replay.command(intent, text, order_id, driver_end, focus_locked=True) | {"source": "rules"}

    @app.post("/api/speech/{speech_id}/check")
    def speech_check(speech_id: str, request: Request, response: Response):
        with lock:
            replay = replay_for(request, response)
            engine = replay.scene if speech_id.startswith("scene-") else replay
            return {"valid": engine.check_speech(speech_id)}

    @app.post("/api/speech/{speech_id}/start")
    def speech_start(speech_id: str, start: SpeechStart, request: Request, response: Response):
        at = validate_real(start.real_ts)
        with lock:
            replay = replay_for(request, response)
            if speech_id.startswith("scene-"):
                return {"recorded": replay.scene.start_speech(speech_id, at.isoformat(timespec="milliseconds"))}
            return {"recorded": replay.start_speech(speech_id, at)}

    @app.get("/api/log.csv")
    def log_export(request: Request, response: Response):
        with lock:
            log = replay_for(request, response).csv_log()
            response.headers["Content-Disposition"] = 'attachment; filename="log.csv"'
            response.headers["Cache-Control"] = "no-store"
            return Response(log, media_type="text/csv", headers=dict(response.headers))

    @app.post("/api/transcribe")
    async def transcribe(
        file: UploadFile = File(...), lang: Literal["ru"] = Form("ru"),
        provider: Literal["auto", "groq", "vosk", "zipformer", "server"] = Form("auto"),
    ):
        cap = 4_000_000
        audio = await file.read(cap + 1)
        if len(audio) > cap:
            raise HTTPException(413, "Фрагмент аудио слишком большой.")
        try:
            result = await ai.transcribe(audio, file.filename or "command.wav", lang,
                                         "auto" if provider == "server" else provider)
        except ai.VoiceError as exc:
            raise HTTPException(exc.status_code, str(exc)) from exc
        return {"text": result}

    @app.post("/api/tts")
    async def synthesize(body: Synthesis, request: Request, response: Response):
        if demo_only:
            with lock:
                replay = replay_for(request, response)
                replay.tick()
                replay.scene.tick()
                if not (any(item["text"] == body.text for item in replay.pending.values()) or
                        any(item["speech"]["text"] == body.text and replay.scene.speech_valid(item)
                            for item in replay.scene.pending.values())):
                    raise HTTPException(404, "Ответ завершён или недоступен в этой смене.")
        try:
            wav = await ai.synthesize(body.text, body.lang)
        except ai.VoiceError as exc:
            raise HTTPException(exc.status_code, str(exc)) from exc
        return Response(wav, media_type="audio/wav", headers={"Cache-Control": "no-store"})

    def websocket_projection(key):
        with lock:
            replay = sessions.get(key)
            return project(replay) if replay else None

    @app.websocket("/api/ws")
    async def websocket(socket: WebSocket):
        key = socket.cookies.get(COOKIE)
        if key not in sessions or not same_origin(socket.headers):
            await socket.close(code=1008)
            return
        await socket.accept()
        previous = None
        try:
            while True:
                state = await run_in_threadpool(websocket_projection, key)
                if state is None:
                    await socket.close(code=1008)
                    return
                current = json.dumps(state, ensure_ascii=False)
                if current != previous:
                    await socket.send_text(current)
                    previous = current
                try:
                    if (await asyncio.wait_for(socket.receive(), 0.25))["type"] == "websocket.disconnect":
                        return
                except TimeoutError:
                    pass
        except WebSocketDisconnect:
            return

    if DIST.is_dir():
        if semifinal:
            @app.get("/semifinal", include_in_schema=False)
            def semifinal_page(request: Request):
                if not semifinal_local(request):
                    raise HTTPException(403)
                return FileResponse(DIST / "index.html", headers={"Cache-Control": "no-store"})

        @app.get("/", include_in_schema=False)
        @app.get("/app", include_in_schema=False)
        @app.get("/app/", include_in_schema=False)
        def mobile_app():
            return FileResponse(DIST / "index.html", headers={"Cache-Control": "no-cache"})

        @app.get("/sw.js", include_in_schema=False)
        def service_worker():
            path = DIST / "sw.js"
            if not path.is_file():
                raise HTTPException(404)
            return FileResponse(path, media_type="application/javascript", headers={"Cache-Control": "no-cache"})

        app.mount("/", StaticFiles(directory=DIST, html=True), name="frontend")
    return app


app = create_app()
