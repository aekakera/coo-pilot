"""HTTP interface for agent turns, driver permissions and client effects."""

import asyncio
import json
from contextlib import suppress

from fastapi import APIRouter, HTTPException, Request, Response
from fastapi.responses import StreamingResponse
from pydantic import Field

from .agent_core import AgentError
from .agent_policy import AgentRules, Mode, OrderID, Scope, Screen, StrictInput
from .http_cancel import ClientDisconnected, connected
from .http_access import same_origin
from .language import LanguagePreference

IDENTIFIER = r"^[0-9a-f]{32}$"
TURN_IDENTIFIER = r"^(?:[0-9a-f]{32}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$"


class Turn(StrictInput):
    turn_id: str = Field(pattern=TURN_IDENTIFIER)
    text: str = Field(min_length=1, max_length=240)
    order_id: OrderID | None = None
    real_ts: str | None = Field(default=None, max_length=50)
    scope: Scope = "replay"
    screen: Screen = "assistant"
    language: LanguagePreference = "auto"


class Settings(StrictInput):
    mode: Mode | None = None
    enabled: bool | None = None
    remember: bool | None = None
    clear_memory: bool | None = None
    rules: AgentRules | None = None
    scope: Scope | None = None


class Cancel(StrictInput):
    turn_id: str | None = Field(default=None, pattern=TURN_IDENTIFIER)
    stop: bool = False


class Decision(StrictInput):
    confirmation_id: str = Field(pattern=IDENTIFIER)
    accept: bool


class EffectResult(StrictInput):
    id: str = Field(pattern=IDENTIFIER)
    applied: bool


def api_error(error):
    return HTTPException(error.status, str(error))


def make_router(lock, replay_for, validate_real):
    router = APIRouter(prefix="/api/agent")

    def context(request, response):
        if not same_origin(request.headers):
            raise HTTPException(403, "Источник запроса недоступен.")
        response.headers["Cache-Control"] = "no-store"
        return request.app.state.agent, replay_for(request, response)

    @router.get("")
    def status(request: Request, response: Response, scope: Scope = "replay"):
        with lock:
            core, replay = context(request, response)
            return core.status(replay, scope)

    @router.post("/settings")
    def settings(change: Settings, request: Request, response: Response):
        patch = change.model_dump(exclude_unset=True, exclude_none=True)
        if change.rules is not None:
            patch["rules"] = change.rules.model_dump(exclude_unset=True)
        try:
            with lock:
                core, replay = context(request, response)
                return core.change_settings(replay, patch)
        except AgentError as error:
            raise api_error(error) from None

    @router.post("/decision")
    def decision(body: Decision, request: Request, response: Response):
        try:
            with lock:
                core, replay = context(request, response)
                return core.decide(replay, body.confirmation_id, body.accept)
        except AgentError as error:
            raise api_error(error) from None

    @router.post("/cancel")
    def cancel(body: Cancel, request: Request, response: Response):
        with lock:
            core, replay = context(request, response)
            return core.cancel(replay, turn_id=body.turn_id, stop=body.stop)

    @router.post("/effect")
    def effect(body: EffectResult, request: Request, response: Response):
        try:
            with lock:
                core, replay = context(request, response)
                return core.ack_effect(replay, body.id, body.applied)
        except AgentError as error:
            raise api_error(error) from None

    @router.post("/run")
    async def run(command: Turn, request: Request, response: Response):
        ended = validate_real(command.real_ts)
        with lock:
            core, replay = context(request, response)
        if "text/event-stream" not in request.headers.get("accept", ""):
            try:
                return await connected(request, core.run(replay, command, ended, lambda phase: None))
            except AgentError as error:
                raise api_error(error) from None
            except asyncio.CancelledError:
                raise HTTPException(409, "Запрос остановлен.") from None
            except ClientDisconnected:
                return Response(status_code=499)

        async def events():
            stream = asyncio.Queue()

            def emit(phase):
                stream.put_nowait({"type": "phase", "phase": phase})

            async def perform():
                try:
                    result = await core.run(replay, command, ended, emit)
                    stream.put_nowait({"type": "result", "result": result})
                except asyncio.CancelledError:
                    stream.put_nowait({"type": "error", "status": 409, "detail": "Запрос остановлен."})
                    raise
                except AgentError as error:
                    stream.put_nowait({"type": "error", "status": error.status, "detail": str(error)})
                finally:
                    stream.put_nowait(None)

            task = asyncio.create_task(perform())
            try:
                while (event := await stream.get()) is not None:
                    yield "data: " + json.dumps(event, ensure_ascii=False) + "\n\n"
            finally:
                if not task.done():
                    task.cancel()
                with suppress(asyncio.CancelledError):
                    await task

        return StreamingResponse(events(), media_type="text/event-stream",
                                 headers=dict(response.headers) | {"X-Accel-Buffering": "no"})

    return router
