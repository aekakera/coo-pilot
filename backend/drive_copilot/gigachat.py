"""GigaChat OAuth and function-call transport."""

import asyncio
import os
import ssl
import time
from pathlib import Path
from uuid import uuid4

import httpx

API = "https://api.giga.chat/v1"
OAUTH = "https://ngw.devices.sberbank.ru:9443/api/v2/oauth"
CA = Path(__file__).resolve().parents[2] / "config" / "gigachat-root.pem"


class GigaChat:
    def __init__(self):
        self.lock = asyncio.Lock()
        self.client = None
        self.token = None
        self.expires = 0
        self.identity = None

    def transport(self):
        if self.client is None:
            tls = ssl.create_default_context()
            tls.load_verify_locations(cafile=os.getenv("GIGACHAT_CA_FILE") or CA)
            self.client = httpx.AsyncClient(verify=tls, timeout=httpx.Timeout(8, connect=3))
        return self.client

    async def access_token(self, key):
        scope = os.getenv("GIGACHAT_SCOPE", "GIGACHAT_API_PERS")
        identity = (key, scope)
        async with self.lock:
            if self.token and identity == self.identity and time.time() + 45 < self.expires:
                return self.token
            response = await self.transport().post(OAUTH, data={"scope": scope}, headers={
                "Authorization": f"Basic {key}", "RqUID": str(uuid4()), "Accept": "application/json",
            })
            response.raise_for_status()
            data = response.json()
            expires = float(data["expires_at"])
            self.expires = expires / 1000 if expires > 10**11 else expires
            self.token = data["access_token"]
            if not isinstance(self.token, str) or not self.token:
                raise ValueError("GigaChat returned no access token")
            self.identity = identity
            return self.token

    async def request(self, method, path, key, body=None):
        for _ in range(2):
            token = await self.access_token(key)
            response = await self.transport().request(method, API + path, json=body, headers={
                "Authorization": f"Bearer {token}", "Accept": "application/json",
            })
            if response.status_code != 401:
                response.raise_for_status()
                return response.json()
            async with self.lock:
                if self.token == token:
                    self.token = None
        response.raise_for_status()

    async def close(self):
        if self.client is not None:
            await self.client.aclose()
