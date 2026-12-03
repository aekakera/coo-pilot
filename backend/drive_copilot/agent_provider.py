"""GigaChat completion transport for Agent Core. Tool calls are returned as data."""

import asyncio
import json
import os
import re
import ssl
from collections.abc import Awaitable, Callable, Sequence
from contextlib import contextmanager
from dataclasses import dataclass, field
from time import monotonic
from uuid import uuid4

import httpx

from .gigachat import DEFAULT_SCOPE, DEFAULT_TIMEOUT, OAUTH, GigaChat, configured_credentials, configured_timeout, parse_timeout


OPEN_MODEL = "ai-sage/GigaChat4-708B-A41B"
OFFICIAL_MODELS = (
    "GigaChat-3-Lightning", "GigaChat-2-Pro", "GigaChat-2-Max", "GigaChat-2", "GigaChat-2-Lite", "GigaChat-3-Ultra",
    "GigaChat-Pro", "GigaChat-Max", "GigaChat",
)
CHAT_COMPLETIONS = "/chat/completions"
LOOPBACK = {"localhost", "127.0.0.1", "::1"}
TRANSIENT_STATUS = {502, 503, 504}
MODEL_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,119}")
MODELS_CACHE_SECONDS = 60
MODELS_ERROR_SECONDS = 10
MAX_REQUEST_BYTES = 64 * 1024
MAX_OUTPUT_TOKENS = 384
ERRORS = {
    "unconfigured": (503, "Модель Копилота ещё не подключена."),
    "timeout": (504, "Копилот не успел ответить. Повторите вопрос."),
    "unavailable": (502, "Связь с моделью Копилота прервалась. Повторите вопрос."),
    "invalid_response": (502, "Модель вернула неполный ответ. Повторите вопрос."),
    "authentication": (503, "Авторизация модели Копилота не прошла."),
    "rate_limited": (429, "Лимит запросов исчерпан. Попробуйте позже."),
    "model_unavailable": (503, "Выбранная модель Копилота недоступна."),
    "invalid_request": (502, "Не удалось отправить запрос к модели Копилота."),
    "input_too_large": (422, "Запрос слишком длинный. Сократите его и повторите."),
}


class AgentProviderError(Exception):
    """Public-safe error. Details from upstream bodies and headers stay private."""

    def __init__(self, code: str):
        self.code = code
        self.status, message = ERRORS[code]
        super().__init__(message)


@dataclass(frozen=True)
class ToolCall:
    id: str
    name: str
    arguments: dict = field(repr=False)


@dataclass(frozen=True)
class TokenUsage:
    prompt_tokens: int
    completion_tokens: int
    total_tokens: int

    @classmethod
    def from_response(cls, data: object) -> "TokenUsage | None":
        if not isinstance(data, dict):
            return None
        values = [data.get(name) for name in ("prompt_tokens", "completion_tokens", "total_tokens")]
        if any(type(value) is not int or value < 0 for value in values):
            return None
        return cls(*values)


@dataclass(frozen=True)
class AgentCompletion:
    text: str | None
    calls: tuple[ToolCall, ...]
    model: str
    # Keep server-side. Append to internal model history if continuing a tool call.
    assistant_message: dict = field(repr=False)
    usage: TokenUsage | None = None


def _endpoint(base_url: str) -> httpx.URL:
    try:
        url = httpx.URL(base_url)
    except (ValueError, httpx.InvalidURL):
        raise AgentProviderError("unconfigured") from None
    allowed = url.scheme == "https" or (url.scheme == "http" and url.host in LOOPBACK)
    if not allowed or not url.host or url.userinfo or url.query or url.fragment:
        raise AgentProviderError("unconfigured")
    if any(char.isspace() or char == "\\" for char in base_url):
        raise AgentProviderError("unconfigured")
    return url.copy_with(path=url.path.rstrip("/") or "/v1")


@contextmanager
def _safe_errors():
    try:
        yield
    except httpx.HTTPStatusError as error:
        status = error.response.status_code
        if status == 400 and error.request.url == OAUTH:
            raise AgentProviderError("authentication") from None
        code = {
            400: "invalid_request", 401: "authentication", 402: "rate_limited", 403: "authentication",
            404: "model_unavailable", 408: "timeout", 413: "input_too_large", 422: "invalid_request", 429: "rate_limited",
        }.get(status, "unavailable")
        raise AgentProviderError(code) from None
    except (TimeoutError, httpx.TimeoutException):
        raise AgentProviderError("timeout") from None
    except (httpx.HTTPError, OSError):
        raise AgentProviderError("unavailable") from None
    except (KeyError, ValueError, TypeError, AttributeError, RecursionError):
        raise AgentProviderError("invalid_response") from None


def _native_messages(messages: Sequence[dict]) -> list[dict]:
    result = []
    pending = None
    for message in messages:
        role = message["role"]
        content = message.get("content") or ""
        if pending is not None:
            if role != "tool" or message["tool_call_id"] != pending[0]:
                raise ValueError("Missing or unrelated tool result")
            if not isinstance(json.loads(content), dict):
                raise ValueError("Native tool results must be serialized JSON objects")
            result.append({"role": "function", "name": pending[1], "content": content})
            pending = None
        elif role == "assistant" and (calls := message.get("tool_calls")):
            call, = calls  # Native GigaChat emits one function call at a time.
            function = call["function"]
            pending = call["id"], function["name"]
            result.append({
                "role": role, "content": content,
                "function_call": {"name": function["name"], "arguments": json.loads(function["arguments"])},
                "functions_state_id": message["functions_state_id"],
            })
        elif role in {"system", "user", "assistant"}:
            result.append({"role": role, "content": content})
        else:
            raise ValueError("Invalid native conversation role")
    if pending is not None:
        raise ValueError("Incomplete function turn")
    return result


def _completion(data: dict, model: str, *, native: bool, tools_enabled: bool, usage: TokenUsage | None) -> AgentCompletion:
    actual = data["model"]
    if not isinstance(actual, str) or not MODEL_ID.fullmatch(actual):
        raise ValueError("Invalid model")
    if actual != model and not (native and actual.startswith(model + ":")):
        raise AgentProviderError("model_unavailable")
    choice, = data["choices"]
    message = choice["message"]
    if message.get("role", "assistant") != "assistant":
        raise ValueError("Invalid response role")
    reason = choice["finish_reason"]
    call_reason = "function_call" if native else "tool_calls"
    text = message.get("content")
    if text is not None and not isinstance(text, str):
        raise ValueError("Invalid answer content")
    if text and ("<think>" in text or "</think>" in text or "<|" in text):
        raise ValueError("Unparsed reasoning or chat tokens")
    raw_calls = message.get("tool_calls")
    if raw_calls is None:
        raw_calls = []
    if not isinstance(raw_calls, list):
        raise ValueError("Invalid tool calls")
    state = None
    if native:
        if raw_calls:
            raise ValueError("Expected native function call")
        if function := message.get("function_call"):
            state = message.get("functions_state_id")
            if not isinstance(state, str) or not state or len(state) > 128:
                raise ValueError("Missing function state")
            raw_calls = [{"id": uuid4().hex, "type": "function", "function": function}]
    if raw_calls:
        if reason != call_reason or not tools_enabled:
            raise ValueError("Unexpected function call")
        calls = []
        normalized = []
        seen = set()
        for item in raw_calls:
            identifier = item["id"]
            if item["type"] != "function" or not isinstance(identifier, str) or not identifier or identifier in seen:
                raise ValueError("Invalid or repeated tool identifier")
            seen.add(identifier)
            name, arguments = item["function"]["name"], item["function"]["arguments"]
            if isinstance(arguments, str):
                arguments = json.loads(arguments)
            if not isinstance(name, str) or not name or not isinstance(arguments, dict):
                raise ValueError("Invalid function arguments")
            calls.append(ToolCall(identifier, name, arguments))
            normalized.append({"id": identifier, "type": "function", "function": {
                "name": name, "arguments": json.dumps(arguments, ensure_ascii=False, allow_nan=False),
            }})
        assistant = {"role": "assistant", "content": text or "", "tool_calls": normalized}
        if state is not None:
            assistant["functions_state_id"] = state
            # Keep the originating model with the function state in internal history.
            assistant["model"] = model
        return AgentCompletion(None, tuple(calls), actual, assistant, usage)
    text = (text or "").strip()
    if reason != "stop" or not text:
        raise ValueError("Incomplete response")
    return AgentCompletion(text, (), actual, {"role": "assistant", "content": text}, usage)


async def _stream_data(response: httpx.Response, *, native: bool) -> dict:
    """Assemble the entire stream before returning a tool call."""
    events = []
    content = []
    tools = {}
    model = None
    reason = None
    function = None
    state = None
    usage = None
    size = 0
    async for line in response.aiter_lines():
        size += len(line) + 1
        if size > 1_000_000:
            raise ValueError("Stream too large")
        if line.startswith("data:"):
            events.append(line[5:].lstrip(" "))
        if line or not events:
            continue
        raw = "\n".join(events)
        events.clear()
        if raw == "[DONE]":
            ordered = [tools[index] for index in range(len(tools))]
            message = {"role": "assistant", "content": "".join(content), "tool_calls": ordered}
            if function is not None:
                message.update(function_call=function, functions_state_id=state)
            return {"model": model, "choices": [{"message": message, "finish_reason": reason}], "usage": usage}
        event = json.loads(raw)
        if event.get("usage") is not None:
            usage = event["usage"]
        event_model = event.get("model")
        if event_model and model and model != event_model:
            raise ValueError("Conflicting models in stream")
        model = event_model or model
        choices = event["choices"]
        if not choices:  # Usage-only event.
            continue
        choice, = choices
        if reason is not None or choice["index"] != 0:
            raise ValueError("Unexpected stream choice")
        reason = choice.get("finish_reason")
        delta = choice["delta"]
        text = delta.get("content")
        if text is not None:
            if not isinstance(text, str):
                raise ValueError("Invalid streaming content")
            content.append(text)
        if native and delta.get("function_call") is not None:
            if function is not None or reason != "function_call":
                raise ValueError("Invalid native function event")
            function, state = delta["function_call"], delta.get("functions_state_id")
        for fragment in delta.get("tool_calls") or ():
            if native:
                raise ValueError("Unexpected compatible tool event")
            index = fragment["index"]
            if type(index) is not int or index < 0:
                raise ValueError("Invalid tool index")
            tool = tools.setdefault(index, {
                "id": "", "type": "function", "function": {"name": "", "arguments": ""},
            })
            if fragment.get("type", "function") != "function":
                raise ValueError("Unsupported streaming tool type")
            tool["id"] += fragment.get("id") or ""
            for name in ("name", "arguments"):
                tool["function"][name] += (fragment.get("function") or {}).get(name) or ""
    raise ValueError("Missing stream terminator")


async def _read_stream(response: httpx.Response, *, native: bool) -> dict:
    content_type = response.headers.get("content-type", "").split(";", 1)[0].strip().lower()
    if content_type != "text/event-stream":
        raise AgentProviderError("invalid_response")
    try:
        return await _stream_data(response, native=native)
    except httpx.TimeoutException:
        raise AgentProviderError("timeout") from None
    except httpx.HTTPError:
        # A partially received completion must not start another generation.
        raise AgentProviderError("unavailable") from None


class GigaChatProvider:
    """Official OAuth gateway with an optional Chat Completions adapter."""

    def __init__(
        self, *, model: str | None = None, transport: GigaChat | None = None, timeout: float = DEFAULT_TIMEOUT,
        base_url: str | None = None, api_key: str | None = None, client: httpx.AsyncClient | None = None,
    ):
        try:
            self.timeout = parse_timeout(timeout)
        except (ValueError, TypeError):
            raise AgentProviderError("unconfigured") from None
        self._url = _endpoint(base_url) if base_url else None
        configured_key = os.getenv("AGENT_GIGACHAT_API_KEY", "") if self._url else configured_credentials(agent=True)
        self._key = (configured_key if api_key is None else api_key).strip()
        self._local = self._url is not None and self._url.host in LOOPBACK
        if (not self._key and not self._local) or any(not 33 <= ord(char) <= 126 for char in self._key):
            raise AgentProviderError("unconfigured")
        model = (model or "").strip()
        automatic = not model or model.lower() == "auto"
        self._configured_model = (OPEN_MODEL if self._url else None) if automatic else model
        if self._configured_model and (not MODEL_ID.fullmatch(self._configured_model)
                                       or self._is_secret(self._configured_model)):
            raise AgentProviderError("unconfigured")
        try:
            self._gigachat = None if self._url else (transport or GigaChat(timeout=self.timeout))
        except ValueError:
            raise AgentProviderError("unconfigured") from None
        self._client = None if not self._url else (
            client or httpx.AsyncClient(trust_env=False, timeout=httpx.Timeout(self.timeout, connect=min(3, self.timeout)))
        )
        self._owns_client = client is None
        self._owns_gigachat = transport is None
        personal_cloud = self._gigachat is not None and self._gigachat.scope == DEFAULT_SCOPE
        self._completion_slots = asyncio.Semaphore(1 if personal_cloud else 4)
        self.model: str | None = None
        self.usage_totals = TokenUsage(0, 0, 0)
        self._models_lock = asyncio.Lock()
        self._model_ids: tuple[str, ...] = ()
        self._models_expires = 0.0
        self._models_error: str | None = None

    @classmethod
    def from_env(cls) -> "GigaChatProvider | None":
        compatible_url = os.getenv("AGENT_GIGACHAT_BASE_URL", "").strip()
        agent_model = os.getenv("AGENT_GIGACHAT_MODEL", "").strip()
        if not compatible_url:
            if os.getenv("AGENT_GIGACHAT_API_KEY", "").strip():
                raise AgentProviderError("unconfigured")
            if not configured_credentials(agent=True):
                return None
            model = os.getenv("GIGACHAT_MODEL", "").strip() or agent_model
        else:
            model = agent_model
        try:
            timeout = configured_timeout()
        except ValueError:
            raise AgentProviderError("unconfigured") from None
        return cls(base_url=compatible_url or None, model=model, timeout=timeout)

    @property
    def supports_streaming(self) -> bool:
        return os.getenv("AGENT_GIGACHAT_STREAM", "1") != "0"

    async def close(self):
        if self._client is not None and self._owns_client:
            await self._client.aclose()
        if self._gigachat is not None and self._owns_gigachat:
            await self._gigachat.close()

    def _is_secret(self, value: str, token: str | None = None) -> bool:
        return any(secret and secret in value for secret in (self._key, token))

    def _compatible_url(self, path: str) -> httpx.URL:
        return self._url.copy_with(path=self._url.path + path)

    def _compatible_headers(self) -> dict:
        return {"Authorization": f"Bearer {self._key}"} if self._key else {}

    async def _get_models(self) -> dict:
        if self._gigachat is not None:
            return await self._gigachat.request("GET", "/models", self._key)
        response = await self._client.get(self._compatible_url("/models"), headers=self._compatible_headers(),
                                          follow_redirects=False)
        response.raise_for_status()
        return response.json()

    async def available_models(self) -> tuple[str, ...]:
        """Refresh model discovery without generating a completion or consuming tokens."""
        async with self._models_lock:
            if monotonic() < self._models_expires:
                if self._models_error is not None:
                    raise AgentProviderError(self._models_error)
                return self._model_ids
            try:
                with _safe_errors():
                    async with asyncio.timeout(self.timeout):
                        payload = await self._request_with_retry(self._get_models)
                    rows = payload["data"]
                    if not isinstance(rows, list):
                        raise ValueError("Invalid model list")
                    token = self._gigachat.token if self._gigachat else None
                    model_ids = []
                    for row in rows:
                        model = row.get("id") if isinstance(row, dict) else None
                        if isinstance(model, str) and MODEL_ID.fullmatch(model) and not self._is_secret(model, token):
                            model_ids.append(model)
                    self._model_ids = tuple(dict.fromkeys(model_ids))
            except AgentProviderError as error:
                self._models_error = error.code
                self._models_expires = monotonic() + MODELS_ERROR_SECONDS
                raise
            self._models_error = None
            self._models_expires = monotonic() + MODELS_CACHE_SECONDS
            return self._model_ids

    def _select_model(self, available: tuple[str, ...]) -> str:
        wanted = self._configured_model
        if wanted is None and self.model and self.model in available:
            return self.model
        candidates = (wanted,) if wanted else OFFICIAL_MODELS
        for model in candidates:
            chat_model = self._gigachat is None or model == "GigaChat" or model.startswith(("GigaChat-", "GigaChat:"))
            if chat_model and model in available:
                self.model = model
                return model
        raise AgentProviderError("model_unavailable")

    async def connection_status(self) -> dict:
        """Return settings-safe status based on authentication and model discovery."""
        try:
            self._select_model(await self.available_models())
        except AgentProviderError as error:
            status, code = "offline", error.code
        else:
            status, code = "ready", None
        return {"status": status, "provider": "GigaChat", "model": self.model, "local": self._local, "code": code,
                "functions": status == "ready", "streaming": status == "ready" and self.supports_streaming}

    async def _request(self, body: dict, stream: bool) -> dict:
        if self._gigachat is not None:
            if stream:
                async with self._gigachat.stream(CHAT_COMPLETIONS, self._key, body) as response:
                    return await _read_stream(response, native=True)
            return await self._gigachat.request("POST", CHAT_COMPLETIONS, self._key, body)
        url = self._compatible_url(CHAT_COMPLETIONS)
        headers = self._compatible_headers()
        if not stream:
            response = await self._client.post(url, headers=headers, json=body, follow_redirects=False)
            response.raise_for_status()
            return response.json()
        headers["Accept"] = "text/event-stream"
        async with self._client.stream("POST", url, headers=headers, json=body, follow_redirects=False) as response:
            response.raise_for_status()
            return await _read_stream(response, native=False)

    @staticmethod
    async def _request_with_retry(request: Callable[[], Awaitable[dict]]) -> dict:
        try:
            return await request()
        except (httpx.ConnectError, httpx.ConnectTimeout) as error:
            while error is not None:
                if isinstance(error, ssl.SSLError):
                    raise AgentProviderError("unavailable") from None
                error = error.__cause__
        except httpx.HTTPStatusError as error:
            if error.response.status_code not in TRANSIENT_STATUS or "retry-after" in error.response.headers:
                raise
        await asyncio.sleep(0.15)
        return await request()

    async def complete(self, messages: Sequence[dict], tools: Sequence[dict], *, stream: bool = False) -> AgentCompletion:
        native = self._gigachat is not None
        stream = stream and self.supports_streaming
        try:
            body = {"messages": _native_messages(messages) if native else list(messages),
                    "temperature": 0.1, "max_tokens": MAX_OUTPUT_TOKENS, "stream": stream}
            if native:
                body["function_call"] = "auto" if tools else "none"
                if tools:
                    body["functions"] = [
                        {key: value for key, value in tool["function"].items() if key != "strict"} for tool in tools
                    ]
            else:
                body["chat_template_kwargs"] = {"reasoning": False}
                if tools:
                    body["tools"] = list(tools)
                    body["tool_choice"] = "auto"
            size = len(json.dumps(body, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode("utf-8"))
            if size > MAX_REQUEST_BYTES:
                raise AgentProviderError("input_too_large")
        except (ValueError, KeyError, TypeError, RecursionError):
            raise AgentProviderError("invalid_request") from None
        with _safe_errors():
            async with asyncio.timeout(self.timeout), self._completion_slots:
                if native:
                    model = self._select_model(await self.available_models())
                    state_model = next((message.get("model") for message in reversed(messages)
                                        if message.get("tool_calls")), None)
                    if state_model is not None and state_model != model:
                        raise AgentProviderError("model_unavailable")
                else:
                    model = self._configured_model
                body["model"] = model
                try:
                    data = await self._request_with_retry(lambda: self._request(body, stream))
                except httpx.HTTPStatusError as failure:
                    if native and not self._configured_model and failure.response.status_code == 404:
                        self._models_expires = 0.0
                    raise
            usage = TokenUsage.from_response(data.get("usage"))
            if usage is not None:
                previous = self.usage_totals
                self.usage_totals = TokenUsage(previous.prompt_tokens + usage.prompt_tokens,
                                               previous.completion_tokens + usage.completion_tokens,
                                               previous.total_tokens + usage.total_tokens)
            completion = _completion(data, model, native=native, tools_enabled=bool(tools), usage=usage)
            token = self._gigachat.token if native else None
            serialized = json.dumps(completion.assistant_message, ensure_ascii=False)
            if self._is_secret(serialized, token) or self._is_secret(completion.model, token):
                raise AgentProviderError("invalid_response")
            if not native:
                self.model = model
            return completion
