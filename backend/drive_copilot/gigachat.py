"""Verified HTTPS transport for the official GigaChat API."""

import asyncio
import math
import os
import ssl
import time
from contextlib import AsyncExitStack, asynccontextmanager
from pathlib import Path
from uuid import uuid4

import httpx

API = "https://api.giga.chat/v1"
LEGACY_API = "https://gigachat.devices.sberbank.ru/api/v1"
OAUTH = "https://ngw.devices.sberbank.ru:9443/api/v2/oauth"
CA = Path(__file__).resolve().parents[2] / "config" / "gigachat-root.pem"
DEFAULT_TIMEOUT = 10.0
LEGACY_PREFERENCE_SECONDS = 300
DEFAULT_SCOPE = "GIGACHAT_API_PERS"
SCOPES = (DEFAULT_SCOPE, "GIGACHAT_API_B2B", "GIGACHAT_API_CORP")
OFFICIAL_PATHS = {"api.giga.chat": "/v1", "gigachat.devices.sberbank.ru": "/api/v1"}


def configured_credentials(*, agent: bool = False) -> str:
    primary = os.getenv("GIGACHAT_CREDENTIALS", "").strip()
    agent_key = os.getenv("AGENT_GIGACHAT_AUTH_KEY", "").strip() if agent else ""
    return primary or agent_key or os.getenv("GIGACHAT_AUTH_KEY", "").strip()


def configured_timeout() -> float:
    return parse_timeout(os.getenv("GIGACHAT_TIMEOUT", "").strip() or DEFAULT_TIMEOUT)


def parse_timeout(value: str | float) -> float:
    timeout = float(value)
    if not math.isfinite(timeout) or timeout <= 0:
        raise ValueError("Invalid GigaChat timeout")
    return timeout


def _official_url(value: str) -> str:
    try:
        url = httpx.URL(value)
    except (ValueError, httpx.InvalidURL):
        raise ValueError("Invalid official GigaChat URL") from None
    api_path = OFFICIAL_PATHS.get(url.host)
    if (url.scheme != "https" or api_path is None or url.port is not None
            or url.userinfo or url.query or url.fragment or url.path.rstrip("/") not in {"", api_path}
            or any(char.isspace() or char == "\\" for char in value)):
        raise ValueError("Invalid official GigaChat URL")
    return f"https://{url.host}{api_path}"


class GigaChat:
    def __init__(self, *, base_url: str | None = None, scope: str | None = None, timeout: float | None = None):
        self.base_url = _official_url(base_url or os.getenv("GIGACHAT_BASE_URL", "").strip() or API)
        self.scope = scope or os.getenv("GIGACHAT_SCOPE", "").strip() or DEFAULT_SCOPE
        if self.scope not in SCOPES:
            raise ValueError("Invalid GigaChat scope")
        self.timeout = configured_timeout() if timeout is None else parse_timeout(timeout)
        self.lock = asyncio.Lock()
        self.client = None
        self.token = None
        self.expires = 0
        self.identity = None
        self._legacy_until = 0.0

    def transport(self):
        if self.client is None:
            tls = ssl.create_default_context()
            tls.load_verify_locations(cafile=os.getenv("GIGACHAT_CA_FILE", "").strip() or CA)
            self.client = httpx.AsyncClient(
                verify=tls, timeout=httpx.Timeout(self.timeout, connect=min(3, self.timeout)), follow_redirects=False,
            )
        return self.client

    async def access_token(self, key):
        async with self.lock:
            if self.token and key == self.identity and time.time() + 45 < self.expires:
                return self.token
            response = await self.transport().post(
                OAUTH, data={"scope": self.scope}, follow_redirects=False, headers={
                    "Authorization": f"Basic {key}", "RqUID": str(uuid4()), "Accept": "application/json",
                },
            )
            response.raise_for_status()
            data = response.json()
            token = data["access_token"]
            expires_at = float(data["expires_at"])
            expires = expires_at / 1000 if expires_at > 10**11 else expires_at
            if (not isinstance(token, str) or not token or not token.isascii()
                    or any(char.isspace() for char in token) or not math.isfinite(expires) or expires <= time.time()):
                raise ValueError("GigaChat returned an invalid access token")
            self.token, self.expires, self.identity = token, expires, key
            return token

    async def _invalidate(self, token: str):
        async with self.lock:
            if self.token == token:
                self.token = None

    @asynccontextmanager
    async def _open_response(self, method, path, body, token, accept):
        endpoints = (self.base_url,)
        if self.base_url == API:
            endpoints = (LEGACY_API, API) if time.monotonic() < self._legacy_until else (API, LEGACY_API)
        client = self.transport()
        headers = {"Authorization": f"Bearer {token}", "Accept": accept}
        for index, endpoint in enumerate(endpoints):
            async with AsyncExitStack() as stack:
                try:
                    response = await stack.enter_async_context(client.stream(
                        method, endpoint + path, json=body, headers=headers, follow_redirects=False,
                    ))
                except httpx.ConnectTimeout:
                    if index + 1 == len(endpoints):
                        raise
                    continue
                if response.is_success and endpoint == API:
                    self._legacy_until = 0.0
                elif response.is_success and index > 0:
                    self._legacy_until = time.monotonic() + LEGACY_PREFERENCE_SECONDS
                yield response
                return

    async def request(self, method, path, key, body=None):
        for attempt in range(2):
            token = await self.access_token(key)
            async with self._open_response(method, path, body, token, "application/json") as response:
                if response.status_code == 401:
                    await self._invalidate(token)
                    if attempt == 0:
                        continue
                response.raise_for_status()
                await response.aread()
                return response.json()

    @asynccontextmanager
    async def stream(self, path: str, key: str, body: dict):
        for attempt in range(2):
            token = await self.access_token(key)
            async with self._open_response("POST", path, body, token, "text/event-stream") as response:
                if response.status_code == 401:
                    await self._invalidate(token)
                    if attempt == 0:
                        continue
                response.raise_for_status()
                yield response
                return

    async def close(self):
        if self.client is not None:
            await self.client.aclose()
