"""Isolated public or code-protected demonstration behind HTTPS."""
import os
import secrets
import time
from collections import OrderedDict, deque
from hmac import compare_digest
from urllib.parse import parse_qs
from uuid import uuid4

from starlette.requests import HTTPConnection, Request
from starlette.middleware.gzip import GZipMiddleware
from starlette.responses import HTMLResponse, JSONResponse, RedirectResponse, Response

from .main import create_app
from .http_access import same_origin

FORM = """<!doctype html><html lang="ru"><meta charset="utf-8"><meta name="viewport"
content="width=device-width,initial-scale=1,viewport-fit=cover"><title>Вход · Drive Copilot</title>
<style>*{box-sizing:border-box}body{font:17px system-ui,sans-serif;margin:0;color:#151916}
main{max-width:26rem;margin:12vh auto;padding:24px}label,input,button{display:block;width:100%}
h1{font-size:30px}input,button{padding:14px;border-radius:9px;font:inherit}
input{margin:8px 0 16px;border:1px solid #999}button{color:white;background:#087537;border:0}
</style><main><h1>Drive Copilot</h1><form method="post" action="/access">
<label>Код доступа<input type="password" name="code" autocomplete="current-password" required
maxlength="128"></label><button>Открыть смену</button></form></main></html>"""


class DemoAccess:
    def __init__(self, backend, code):
        if code is not None and len(code) < 16:
            raise ValueError("Set DRIVE_DEMO_CODE to at least 16 characters.")
        self.backend = backend
        self.code = code.encode() if code is not None else None
        self.sessions = OrderedDict()
        self.attempts = deque()
        self.posts = deque()
        self.assistant_posts = deque()
        self.voice_posts = deque()

    @staticmethod
    def set_access_cookie(response, ticket):
        response.set_cookie("drive_access", ticket, httponly=True, secure=True, samesite="lax",
                            max_age=7 * 24 * 3600)

    @staticmethod
    def allowed(rate, count):
        now = time.monotonic()
        while rate and rate[0] < now - 60:
            rate.popleft()
        if len(rate) >= count:
            return False
        rate.append(now)
        return True

    async def __call__(self, scope, receive, send):
        if scope["type"] == "lifespan":
            return await self.backend(scope, receive, send)
        conn = HTTPConnection(scope)
        address = conn.url.path
        method = scope.get("method")
        ws = scope["type"] == "websocket"
        ticket = conn.cookies.get("drive_access")
        session = self.sessions.get(ticket)
        public = self.code is None
        new_session = (public and not session and method == "GET"
                       and address in {"/api/state", "/api/assistant/session"})
        if public and session:
            self.sessions.move_to_end(ticket)
        cross_site = not same_origin(conn.headers)
        if ws:
            if not session or cross_site or address != "/api/ws":
                return await send({"type": "websocket.close", "code": 1008})
        elif address in ("/api/import", "/docs", "/redoc", "/openapi.json"):
            return await JSONResponse({"detail": "Доступно на личном сервере."}, 403)(scope, receive, send)
        elif public and (address == "/api/agent" or address.startswith("/api/agent/")) and not (
            method == "GET" and address == "/api/agent/status"
        ):
            return await JSONResponse({"detail": "Копилот доступен в локальной или закрытой учебной смене."}, 403)(scope, receive, send)
        elif method == "POST":
            if cross_site:
                return await JSONResponse({"detail": "Недопустимый источник."}, 403)(scope, receive, send)
            length = conn.headers.get("content-length", "")
            max_length = {
                "/api/transcribe": 600_000, "/api/scene/editor": 16_384, "/api/assistant/question": 8192,
                "/api/coo/question": 32_768,
            }.get(address, 4096) if session or (public and address == "/api/coo/question") else 4096
            if not length.isdigit() or int(length) > max_length:
                return await JSONResponse({"detail": "Слишком большой запрос."}, 413)(scope, receive, send)
            if address == "/access":
                if public:
                    return await RedirectResponse("/app", status_code=303)(scope, receive, send)
                if not self.allowed(self.attempts, 30):
                    response = HTMLResponse("Повторите вход через минуту.", 429)
                else:
                    data = await Request(scope, receive).body()
                    guess = parse_qs(data.decode(errors="replace")).get("code", [""])[0]
                    if not compare_digest(self.code, guess.encode()):
                        response = HTMLResponse(FORM.replace("<form ", "<p>Проверьте код доступа.</p><form "), 401)
                    elif len(self.sessions) >= 32 and not session:
                        response = HTMLResponse("Лимит устройств этой смены исчерпан.", 429)
                    else:
                        ticket = conn.cookies["drive_access"] if session else secrets.token_urlsafe(32)
                        self.sessions.setdefault(ticket, uuid4().hex)
                        response = RedirectResponse("/app", status_code=303)
                        self.set_access_cookie(response, ticket)
                response.headers["Cache-Control"] = "no-store"
                return await response(scope, receive, send)
            if session and not self.allowed(self.posts, 180):
                return await JSONResponse({"detail": "Повторите через минуту."}, 429)(scope, receive, send)
            if session and address == "/api/coo/voice" and not self.allowed(self.voice_posts, 24):
                return await JSONResponse({"detail": "Озвучивание занято. Повторите чуть позже."}, 429)(scope, receive, send)
            if session and address in {"/api/assistant/question", "/api/coo/question", "/api/agent/run"} and not self.allowed(self.assistant_posts, 24):
                return await JSONResponse({"detail": "Слишком много вопросов. Повторите через минуту."}, 429)(scope, receive, send)
        if new_session:
            ticket, session = secrets.token_urlsafe(32), uuid4().hex
            self.sessions[ticket] = session
            if len(self.sessions) > 128:
                self.sessions.popitem(last=False)
        if not session:
            if public and method in {"GET", "HEAD"} and not address.startswith("/api/"):
                return await self.backend(scope, receive, send)
            if address.startswith("/api/"):
                message = "Обновите страницу учебной смены." if public else "Откройте приложение и введите код доступа."
                response = JSONResponse({"detail": message}, 401)
            else:
                response = HTMLResponse(FORM, headers={"Cache-Control": "no-store"})
            return await response(scope, receive, send)
        # Each authorized device gets a server-issued replay ID. Discard incoming replay cookies.
        headers = [(k, v) for k, v in scope["headers"] if k.lower() != b"cookie"]
        headers.append((b"cookie", b"drive_session=" + session.encode()))
        async def send_session(message):
            if message["type"] == "http.response.start":
                response = Response()
                self.set_access_cookie(response, ticket)
                message["headers"] = [*message["headers"],
                                      (b"set-cookie", response.headers["set-cookie"].encode("latin1")),
                                      (b"cache-control", b"no-store")]
            await send(message)
        return await self.backend(dict(scope, headers=headers), receive, send_session if new_session else send)


def create_preview():
    public = os.getenv("DRIVE_DEMO_PUBLIC") == "1"
    code = None if public else os.environ.get("DRIVE_DEMO_CODE", "")
    backend = create_app(demo_only=True)
    return DemoAccess(GZipMiddleware(backend, minimum_size=1024), code)
