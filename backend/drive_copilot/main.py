"""Local-first HTTP and WebSocket entry point for DRIVE COPILOT."""

import asyncio
import json
import os
import re
from collections import OrderedDict
from contextlib import asynccontextmanager, suppress
from datetime import date
from pathlib import Path
from threading import RLock
from typing import Literal
from uuid import uuid4

from dotenv import load_dotenv
from fastapi import FastAPI, File, Form, HTTPException, Request, Response, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field
from starlette.concurrency import run_in_threadpool

from . import ai, analytics
from .commands import normalize_command, parse_command
from .data import ROOT, DatasetError, Store
from .rules import Rules
from .simulator import Replay, real_time

load_dotenv(ROOT / ".env")
COOKIE = "drive_session"
MAX_UPLOAD = 256_000_000
DIST = ROOT / "frontend" / "dist"
DEFAULT_DEMO_SHIFT = "102"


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


class Expenses(Selection):
    day: date
    fuel: int | None = Field(default=None, ge=0, le=100000)
    other: int | None = Field(default=None, ge=0, le=100000)


class SpeechStart(BaseModel):
    real_ts: str = Field(min_length=1, max_length=50)


class Synthesis(BaseModel):
    text: str = Field(min_length=1, max_length=180)
    lang: Literal["ru"] = "ru"


def validate_real(value):
    try:
        return real_time(value)
    except ValueError as exc:
        raise HTTPException(422, "Некорректная метка фактического времени речи.") from exc


def create_app(location: Path | None = None, *, demo_only: bool = False):
    sessions: OrderedDict[str, Replay] = OrderedDict()
    lock = RLock()

    @asynccontextmanager
    async def lifespan(app):
        app.state.store = Store(location or store_path())
        app.state.store.import_data(ROOT / "data" / "demo", "Демонстрационная смена", demo=True)
        app.state.rules = Rules()
        app.state.diagnostics = ai.provider_status() | {"demo_only": demo_only}
        warmup = asyncio.create_task(ai.prewarm())
        try:
            yield
        finally:
            if not warmup.done():
                warmup.cancel()
            with suppress(asyncio.CancelledError):
                await warmup
            await ai.shutdown()

    app = FastAPI(title="Drive Copilot", lifespan=lifespan)

    def replay_for(request, response):
        key = request.cookies.get(COOKIE)
        if not key or not re.fullmatch("[0-9a-f]{32}", key):
            key = uuid4().hex
            response.set_cookie(COOKIE, key, httponly=True, samesite="strict", max_age=2592000,
                                secure=request.url.scheme == "https")
        if key not in sessions:
            shift = app.state.store.select_shift("demo", DEFAULT_DEMO_SHIFT)
            sessions[key] = Replay(app.state.store, app.state.rules, key, shift)
            if demo_only and len(sessions) > 128:
                sessions.popitem(last=False)
        elif demo_only:
            sessions.move_to_end(key)
        return sessions[key]

    def project(replay):
        return replay.state(app.state.diagnostics)

    @app.get("/api/health")
    def health():
        return {"status": "ok", "providers": app.state.diagnostics}

    @app.get("/api/model")
    async def model_connection():
        return await ai.model_connection()

    @app.get("/api/state")
    def state(request: Request, response: Response):
        with lock:
            return project(replay_for(request, response))

    @app.get("/api/shifts")
    def shifts():
        return {"shifts": app.state.store.list_shifts("demo" if demo_only else None)}

    @app.get("/api/analytics")
    def analytics_report(request: Request, response: Response, period: Literal["day", "week", "month"] = "day"):
        with lock:
            replay = replay_for(request, response)
            replay.tick()
            return analytics.report(replay, period)

    @app.post("/api/analytics/expenses")
    def update_expenses(entry: Expenses, request: Request, response: Response,
                        period: Literal["day", "week", "month"] = "day"):
        with lock:
            replay = replay_for(request, response)
            replay.tick()
            if (entry.dataset, entry.shift_id, entry.day) != (replay.shift["dataset"], replay.shift["shift_id"], replay.now.date()):
                raise HTTPException(409, "Смена или дата изменились. Откройте расходы заново.")
            analytics.save_expense(replay, entry.fuel, entry.other)
            return analytics.report(replay, period)

    @app.post("/api/shift")
    def select_shift(selection: Selection, request: Request, response: Response):
        if demo_only and selection.dataset != "demo":
            raise HTTPException(404, "Доступны демонстрационные смены.")
        try:
            shift = app.state.store.select_shift(selection.dataset, selection.shift_id)
        except DatasetError as exc:
            raise HTTPException(404, str(exc)) from exc
        with lock:
            current = replay_for(request, response)
            result = Replay(app.state.store, app.state.rules, current.session_id, shift, current.profile)
            sessions[current.session_id] = result
            return project(result)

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
        with lock:
            replay = replay_for(request, response)
            intent = parse_command(text)
            if intent:
                return replay.command(intent, text, cmd.order_id, driver_end) | {"source": "rules"}
            if driver_end and (re.search(r"\b(?:не сказал[аи]?|не (?:по)?ставь?)\b", normalize_command(text))
                               or len(text.split()) == 1 and not ai.general_questions_available()):
                return replay.command(None, text, cmd.order_id, driver_end) | {"source": "unrecognized"}
            run_id = replay.run_id
            context = replay.command_context()
            focus = replay.command_order()
            original_id = focus["order_id"] if focus else None
        intent = await ai.resolve_command(text, context)
        general_answer = await ai.answer_question(text) if intent is None else None
        with lock:
            current = sessions.get(replay.session_id)
            if current is None or current.run_id != run_id:
                raise HTTPException(409, "Смена изменилась во время обработки команды.")
            order_id = cmd.order_id or (intent or {}).get("order_id") or original_id
            return replay.command(intent, text, order_id, driver_end, focus_locked=True, general_answer=general_answer) | {
                "source": "model" if intent or general_answer else "unrecognized",
            }

    @app.post("/api/speech/{speech_id}/check")
    def speech_check(speech_id: str, request: Request, response: Response):
        with lock:
            return {"valid": replay_for(request, response).check_speech(speech_id)}

    @app.post("/api/speech/{speech_id}/start")
    def speech_start(speech_id: str, start: SpeechStart, request: Request, response: Response):
        at = validate_real(start.real_ts)
        with lock:
            return {"recorded": replay_for(request, response).start_speech(speech_id, at)}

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
                if not any(item["text"] == body.text for item in replay.pending.values()):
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
        if key not in sessions:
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
        @app.get("/app", include_in_schema=False)
        def mobile_app():
            return FileResponse(DIST / "index.html")

        app.mount("/", StaticFiles(directory=DIST, html=True), name="frontend")
    return app


app = create_app()
