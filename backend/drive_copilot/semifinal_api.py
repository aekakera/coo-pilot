"""Loopback-only controls for the fixed-speed semifinal stand."""

import re
import shutil
import time
from datetime import datetime
from tempfile import SpooledTemporaryFile
from uuid import uuid4
from zipfile import ZIP_STORED, BadZipFile, ZipFile

from fastapi import APIRouter, HTTPException, Request, Response
from pydantic import BaseModel, Field
from starlette.concurrency import run_in_threadpool
from starlette.datastructures import UploadFile

from . import ai
from .data import DatasetError
from .http_access import same_origin
from .http_cancel import ClientDisconnected, connected
from .semifinal_case import FILES
from .semifinal_run import VERSION, RunError


IDENTIFIER = r"^[0-9a-f]{32}$"
COOKIE = "drive_semifinal"
MAX_ARCHIVE = 256_000_000
MAX_AUDIO = 1_000_000
ALLOWED_CASES = set(FILES)
COMMON_REPLIES = ("Взял.", "Пропустил.", "Заказ уже недоступен.", "Заказ уже принят.", "Ограничения сняты.",
                  "Не разобрал команду. Повторите.", "Звук работает.", "Условия заказа изменились.",
                  "Завершённых поездок в записи нет. Выручка неизвестна.")


class Start(BaseModel, extra="forbid"):
    dataset: str = Field(pattern=IDENTIFIER)
    shift: str = Field(min_length=1, max_length=80)
    offset_min: int = Field(ge=-840, le=840)


class Restart(BaseModel, extra="forbid"):
    run_id: str = Field(pattern=IDENTIFIER)


class Played(BaseModel, extra="forbid"):
    lease: str = Field(pattern=IDENTIFIER)
    at: str = Field(max_length=45)
    duration_ms: int = Field(default=2500, ge=0, le=60000)
    tts_ms: int | None = Field(default=None, ge=0, le=30_000)
    permit_ms: int | None = Field(default=None, ge=0, le=30_000)
    ready_ms: int | None = Field(default=None, ge=0, le=30_000)


def local(request):
    return (request.client is not None and request.client.host in {"127.0.0.1", "::1"}
            and request.url.hostname in {"127.0.0.1", "localhost", "::1"}
            and same_origin(request.headers) and not any(key in request.headers for key in
                                                       ("forwarded", "x-forwarded-for", "x-forwarded-host")))


def owner(request, response):
    if not local(request):
        raise HTTPException(403, "Стенд полуфинала открыт на этом ноутбуке.")
    value = request.cookies.get(COOKIE, "")
    response.headers["Cache-Control"] = "no-store"
    if not re.fullmatch(IDENTIFIER, value):
        value = uuid4().hex
        response.set_cookie(COOKIE, value, httponly=True, samesite="strict", max_age=604800)
    return value


def status_error(error):
    return HTTPException(error.status, str(error))


def actual(value):
    try:
        converted = datetime.fromisoformat(value)
        if converted.tzinfo is None:
            raise ValueError
        milliseconds = round(converted.timestamp()*1000)
        if abs(milliseconds-time.time()*1000) > 15_000:
            raise ValueError
        return milliseconds
    except (ValueError, TypeError, OverflowError):
        raise HTTPException(422, "Часы браузера и стенда расходятся.") from None


def bounded_body(request, limit):
    length = request.headers.get("content-length", "")
    if not length.isascii() or not length.isdecimal() or len(length) > 10 or int(length) > limit:
        raise HTTPException(413, "Файл слишком большой или длина не указана.")


def import_files(catalog, sid, items):
    if len(items) == 1 and items[0].filename and items[0].filename.casefold().endswith(".zip"):
        return catalog.import_case(sid, items[0].file)
    files = {}
    for item in items:
        name = (item.filename or "").replace("\\", "/").rsplit("/", 1)[-1].casefold()
        if name.endswith(".csv") and name[:-4] in ALLOWED_CASES:
            if name in files:
                raise DatasetError(f"{name}: найдено больше одного файла.")
            files[name] = item.file
    if not files:
        raise DatasetError("Выберите ZIP или четыре CSV смены.")
    with SpooledTemporaryFile(max_size=4_000_000) as wrapped:
        with ZipFile(wrapped, "w", ZIP_STORED) as archive:
            for name, stream in files.items():
                with archive.open(name, "w") as target:
                    shutil.copyfileobj(stream, target)
        wrapped.seek(0)
        return catalog.import_case(sid, wrapped)


def make_router():
    router = APIRouter(prefix="/api/semifinal")

    def run_for(request, response, run_id):
        sid = owner(request, response)
        run = request.app.state.semifinal.get(sid, run_id)
        if not run:
            raise HTTPException(404, "Активный прогон недоступен. Записанные фразы можно скачать.")
        return run

    @router.get("")
    def config(request: Request, response: Response):
        sid = owner(request, response)
        registry = request.app.state.semifinal
        health = ai.provider_status()
        return {"version": VERSION, "sources": registry.catalog.list(sid), "run": registry.latest(sid),
                "voice": {"stt": [key for key in health["stt"] if key in {"zipformer", "vosk"}],
                          "tts": health["tts"]}, "ready": request.app.state.semifinal_ready}

    @router.post("/import")
    async def upload(request: Request, response: Response):
        sid = owner(request, response)
        bounded_body(request, MAX_ARCHIVE)
        async with request.form(max_files=6, max_fields=0) as form:
            files = [value for _, value in form.multi_items() if isinstance(value, UploadFile)]
            try:
                shifts, repeated = await run_in_threadpool(import_files, request.app.state.semifinal.catalog, sid, files)
            except (DatasetError, BadZipFile) as error:
                raise HTTPException(422, str(error)) from None
        return {"sources": shifts, "repeated": repeated}

    @router.post("/start")
    def start(body: Start, request: Request, response: Response):
        sid = owner(request, response)
        try:
            return request.app.state.semifinal.start(sid, body.dataset, body.shift, body.offset_min)
        except RunError as error:
            raise status_error(error) from None

    @router.post("/restart")
    def restart(body: Restart, request: Request, response: Response):
        sid = owner(request, response)
        try:
            return request.app.state.semifinal.start(sid, "", "", 0, restart=body.run_id)
        except RunError as error:
            raise status_error(error) from None

    @router.get("/run/{run_id}")
    def state(run_id: str, request: Request, response: Response):
        run = run_for(request, response, run_id)
        with run.lock:
            return run.snapshot()

    @router.post("/run/{run_id}/hearing")
    def hearing(run_id: str, request: Request, response: Response):
        run = run_for(request, response, run_id)
        with run.lock:
            if not run.closed:
                run.hearing_began()
            return {"ok": not run.closed}

    async def transcribe(request, provider, audio):
        if provider not in {"zipformer", "vosk"} or provider not in ai.provider_status()["stt"]:
            raise HTTPException(503, "Локальное распознавание не настроено. Проверьте запуск стенда.")
        try:
            spoken = await ai.transcribe(audio, "utterance.wav", "ru", provider)
        except ai.VoiceError as error:
            raise HTTPException(error.status_code, str(error)) from None
        text = spoken.strip()
        return text if sum(character.isalnum() for character in text) > 1 else ""

    @router.post("/mic-check")
    async def check_mic(request: Request, response: Response, provider: str):
        owner(request, response)
        bounded_body(request, MAX_AUDIO)
        return {"heard": await transcribe(request, provider, await request.body())}

    @router.get("/sound-check")
    async def check_sound(request: Request, response: Response):
        owner(request, response)
        try:
            wav = await ai.synthesize("Звук работает.")
        except ai.VoiceError as error:
            raise HTTPException(error.status_code, str(error)) from None
        return Response(wav, media_type="audio/wav", headers={"Cache-Control": "no-store"})

    @router.post("/run/{run_id}/voice")
    async def voice(run_id: str, request: Request, response: Response, turn: str, ended: str, provider: str):
        run = run_for(request, response, run_id)
        if not re.fullmatch(IDENTIFIER, turn):
            raise HTTPException(422, "Команда без идентификатора.")
        at = actual(ended)
        bounded_body(request, MAX_AUDIO)
        with run.lock:
            if prior := run.turns.get(turn):
                if prior[0][1] != at:
                    raise HTTPException(409, "Идентификатор уже использован для другой фразы.")
                return dict(prior[1], duplicate=True, speech=None)
            if run.closed or run.elapsed() >= 600:
                raise HTTPException(409, "Прогон завершён.")
            run.hearing_began()
        audio = await request.body()
        start = time.monotonic()
        upload_ms = max(0, min(30_000, round(time.time()*1000)-at))
        try:
            text = await connected(request, transcribe(request, provider, audio))
        except ClientDisconnected:
            with run.lock:
                run.hearing_ended()
            raise HTTPException(499, "Соединение прервано. Команда не применена.") from None
        stt_ms = round((time.monotonic()-start)*1000)
        with run.lock:
            if not text:
                run.hearing_ended()
                return {"heard": "", "speech": None}
            try:
                return run.command(turn, text, at, stt_ms, upload_ms)
            except RunError as error:
                raise status_error(error) from None

    @router.get("/run/{run_id}/audio/{speech_id}")
    async def audio(run_id: str, speech_id: str, request: Request, response: Response):
        run = run_for(request, response, run_id)
        with run.lock:
            run.tick()
            item = run.pending.get(speech_id)
            if not item or item.lease or run.closed:
                raise HTTPException(404, "Реплика больше не актуальна.")
            text = item.reply.text
        try:
            wav = await ai.synthesize(text)
        except ai.VoiceError as error:
            raise HTTPException(error.status_code, str(error)) from None
        return Response(wav, media_type="audio/wav", headers={"Cache-Control": "no-store"})

    @router.post("/run/{run_id}/permit/{speech_id}")
    def permit(run_id: str, speech_id: str, request: Request, response: Response):
        run = run_for(request, response, run_id)
        with run.lock:
            return run.permit(speech_id)

    @router.post("/run/{run_id}/played/{speech_id}")
    def played(run_id: str, speech_id: str, body: Played, request: Request, response: Response):
        run = run_for(request, response, run_id)
        at = actual(body.at)
        timing = {key: value for key, value in body.model_dump().items() if key in {"tts_ms", "permit_ms", "ready_ms"} and value is not None}
        with run.lock:
            return {"recorded": run.audio_started(speech_id, body.lease, at, body.duration_ms, timing)}

    @router.get("/run/{run_id}/log.csv")
    def download(run_id: str, request: Request, response: Response):
        sid = owner(request, response)
        try:
            text = request.app.state.semifinal.journal.export(sid, run_id)
        except RunError as error:
            raise status_error(error) from None
        return Response(text, media_type="text/csv", headers={"Cache-Control": "no-store",
                        "Content-Disposition": 'attachment; filename="log.csv"'})

    @router.get("/run/{run_id}/diagnostics")
    def diagnostics(run_id: str, request: Request, response: Response):
        sid = owner(request, response)
        try:
            return {"turns": request.app.state.semifinal.journal.diagnostics(sid, run_id)}
        except RunError as error:
            raise status_error(error) from None

    return router
