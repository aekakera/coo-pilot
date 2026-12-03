import asyncio
import json
import ssl
import time

import httpx
import pytest

from backend.drive_copilot.agent_provider import (
    MAX_OUTPUT_TOKENS, MAX_REQUEST_BYTES, OPEN_MODEL, AgentProviderError, GigaChatProvider, TokenUsage, ToolCall,
)
from backend.drive_copilot.gigachat import API, LEGACY_API, GigaChat


USER = {"role": "user", "content": "Какова цена заказа?"}
TOOL = {
    "type": "function",
    "function": {
        "name": "get_order",
        "description": "Получить цену текущего учебного заказа.",
        "parameters": {"type": "object", "properties": {}, "additionalProperties": False},
    },
}


def answer(text="Цена — 540 ₽.", *, model=OPEN_MODEL):
    return {"model": model, "choices": [{"message": {"role": "assistant", "content": text}, "finish_reason": "stop"}]}


def compatible(handler, **options):
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler), follow_redirects=True)
    provider = GigaChatProvider(model=OPEN_MODEL, base_url="https://models.example/v1/",
                               api_key="test-compatible-key", client=client, **options)
    return client, provider


@pytest.mark.parametrize("stream", [False, True])
def test_native_function_round_trip_keeps_oauth_and_internal_state(stream, monkeypatch):
    monkeypatch.setenv("AGENT_GIGACHAT_STREAM", "1")
    history = []
    model = "GigaChat-2-Pro"
    state = "77d3fb14-457a-46ba-937e-8d856156d003"
    call = {"name": "get_order", "arguments": {}}
    usage = {"prompt_tokens": 30, "completion_tokens": 5, "total_tokens": 35}

    def completion(message, reason):
        if not stream:
            return httpx.Response(200, json={"model": model + ":1", "usage": usage, "choices": [
                {"message": message, "finish_reason": reason},
            ]})
        event = {"model": model + ":1", "usage": usage, "choices": [
            {"index": 0, "delta": message, "finish_reason": reason},
        ]}
        return httpx.Response(200, content=f"data: {json.dumps(event)}\r\n\r\ndata: [DONE]\r\n\r\n",
                              headers={"Content-Type": "text/event-stream; charset=utf-8"})

    def handle(request):
        if request.url.path == "/api/v2/oauth":
            assert request.headers["Authorization"] == "Basic test-oauth-key"
            return httpx.Response(200, json={"access_token": "test-token", "expires_at": (time.time() + 300) * 1000})
        if request.url.path == "/v1/models":
            return httpx.Response(200, json={"data": [{"id": model}]})
        assert request.url == "https://api.giga.chat/v1/chat/completions"
        assert request.headers["Authorization"] == "Bearer test-token"
        body = json.loads(request.content)
        history.append(body["messages"])
        assert body["model"] == model
        assert body["function_call"] == "auto"
        assert body["functions"] == [TOOL["function"]]
        assert body["stream"] is stream
        assert body["max_tokens"] == MAX_OUTPUT_TOKENS
        if len(history) == 1:
            return completion({"role": "assistant", "content": "", "function_call": call, "functions_state_id": state},
                              "function_call")
        return completion({"role": "assistant", "content": "Цена — 540 ₽."}, "stop")

    async def run():
        transport = GigaChat()
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            transport.client = client
            provider = GigaChatProvider(model=model, transport=transport, api_key="test-oauth-key")
            turn = await provider.complete([USER], [TOOL], stream=stream)
            assert turn.text is None
            assert turn.usage == TokenUsage(30, 5, 35)
            first, = turn.calls
            assert first == ToolCall(first.id, "get_order", {})
            result = '{"fare":540}'
            final = await provider.complete([USER, turn.assistant_message, {
                "role": "tool", "tool_call_id": first.id, "content": result,
            }], [TOOL], stream=stream)
            assert final.text == "Цена — 540 ₽."
            assert final.model == model + ":1"
            assert final.calls == ()
            assert provider.supports_streaming
            assert provider.usage_totals == TokenUsage(60, 10, 70)
            assert history[1] == [
                USER, {"role": "assistant", "content": "", "function_call": call, "functions_state_id": state},
                {"role": "function", "name": "get_order", "content": result},
            ]

    asyncio.run(run())


def test_official_status_discovers_model_and_caches_concurrent_checks(monkeypatch):
    settings = {
        "GIGACHAT_CREDENTIALS": "test-canonical-key", "AGENT_GIGACHAT_AUTH_KEY": "test-previous-key",
        "GIGACHAT_BASE_URL": "https://api.giga.chat", "AGENT_GIGACHAT_BASE_URL": "", "AGENT_GIGACHAT_API_KEY": "",
        "GIGACHAT_SCOPE": "GIGACHAT_API_B2B", "GIGACHAT_TIMEOUT": "8.5", "AGENT_GIGACHAT_STREAM": "0",
        "GIGACHAT_MODEL": "auto", "AGENT_GIGACHAT_MODEL": "GigaChat-4",
    }
    for name, value in settings.items():
        monkeypatch.setenv(name, value)
    requests = []

    def handle(request):
        requests.append(request.url.path)
        if request.url.path == "/api/v2/oauth":
            assert request.headers["Authorization"] == "Basic test-canonical-key"
            assert request.content == b"scope=GIGACHAT_API_B2B"
            return httpx.Response(200, json={"access_token": "test-token", "expires_at": time.time() + 300})
        assert request.url == "https://api.giga.chat/v1/models"
        assert request.headers["Authorization"] == "Bearer test-token"
        return httpx.Response(200, json={"data": [
            {"id": model} for model in ("GigaChat-2-Max", "GigaChat-2-Pro", "Embeddings", "test-token", "test-canonical-key")
        ]})

    async def run():
        provider = GigaChatProvider.from_env()
        assert provider.timeout == 8.5
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            provider._gigachat.client = client
            statuses = await asyncio.gather(provider.connection_status(), provider.connection_status())
            assert await provider.available_models() == ("GigaChat-2-Max", "GigaChat-2-Pro", "Embeddings")
        assert statuses == [{"status": "ready", "provider": "GigaChat", "model": "GigaChat-2-Pro", "local": False,
                             "code": None, "functions": True, "streaming": False}] * 2
        assert requests == ["/api/v2/oauth", "/v1/models"]

    asyncio.run(run())


@pytest.mark.parametrize("stream", [False, True])
def test_official_connection_timeout_uses_the_working_endpoint_for_later_requests(stream):
    requests = []

    def handle(request):
        requests.append(str(request.url))
        if request.url.path == "/api/v2/oauth":
            return httpx.Response(200, json={"access_token": "test-token", "expires_at": time.time() + 300})
        assert request.headers["Authorization"] == "Bearer test-token"
        if str(request.url).startswith(API):
            raise httpx.ConnectTimeout("connection could not be established", request=request)
        if request.url.path.endswith("/models"):
            return httpx.Response(200, json={"data": [{"id": "GigaChat-2-Pro"}]})
        if stream:
            return httpx.Response(200, content=b"data: [DONE]\n\n")
        return httpx.Response(200, json={"model": "GigaChat-2-Pro"})

    async def run():
        transport = GigaChat(base_url=API)
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            transport.client = client
            await transport.request("GET", "/models", "test-key")
            if stream:
                async with transport.stream("/chat/completions", "test-key", {}) as response:
                    assert await response.aread() == b"data: [DONE]\n\n"
            else:
                reply = await transport.request("POST", "/chat/completions", "test-key", {})
                assert reply["model"] == "GigaChat-2-Pro"

    asyncio.run(run())
    assert requests[1:] == [API + "/models", LEGACY_API + "/models", LEGACY_API + "/chat/completions"]


@pytest.mark.parametrize("failure", [httpx.ReadTimeout, httpx.ConnectError, httpx.HTTPStatusError])
def test_official_endpoint_does_not_repeat_a_failed_completion(failure):
    completions = []

    def handle(request):
        if request.url.path == "/api/v2/oauth":
            return httpx.Response(200, json={"access_token": "test-token", "expires_at": time.time() + 300})
        completions.append(str(request.url))
        if failure is httpx.HTTPStatusError:
            return httpx.Response(429)
        raise failure("provider connection error", request=request)

    async def run():
        transport = GigaChat(base_url=API)
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            transport.client = client
            with pytest.raises(failure):
                await transport.request("POST", "/chat/completions", "test-key", {})

    asyncio.run(run())
    assert completions == [API + "/chat/completions"]


def test_auto_reselects_a_removed_model_without_reusing_its_function_state():
    models = ["GigaChat-3-Lightning", "GigaChat-2-Pro"]
    completions = []

    def handle(request):
        if request.url.path == "/api/v2/oauth":
            return httpx.Response(200, json={"access_token": "test-token", "expires_at": time.time() + 300})
        if request.url.path == "/v1/models":
            return httpx.Response(200, json={"data": [{"id": model} for model in models]})
        model = json.loads(request.content)["model"]
        completions.append(model)
        if model == "GigaChat-3-Lightning":
            return httpx.Response(200, json={"model": model, "choices": [{
                "message": {"role": "assistant", "function_call": {"name": "get_order", "arguments": {}},
                            "functions_state_id": "test-native-function-state"},
                "finish_reason": "function_call",
            }]})
        return httpx.Response(200, json=answer(model=model))

    async def run():
        transport = GigaChat()
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            transport.client = client
            provider = GigaChatProvider(transport=transport, api_key="test-previous-key")
            first = await provider.complete([USER], [TOOL])
            models.remove("GigaChat-3-Lightning")
            provider._models_expires = 0
            result = {"role": "tool", "tool_call_id": first.calls[0].id, "content": '{"fare":540}'}
            with pytest.raises(AgentProviderError) as failure:
                await provider.complete([USER, first.assistant_message, result], [TOOL])
            assert failure.value.code == "model_unavailable"
            assert completions == ["GigaChat-3-Lightning"]
            assert (await provider.complete([USER], [])).model == "GigaChat-2-Pro"

    asyncio.run(run())


def test_official_oauth_rejection_is_cached_and_does_not_expose_details():
    requests = []

    def handle(request):
        requests.append(request.url.path)
        return httpx.Response(400, json={"message": "test-previous-key"})

    async def run():
        transport = GigaChat()
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            transport.client = client
            provider = GigaChatProvider(api_key="test-previous-key", transport=transport)
            status = await provider.connection_status()
            assert status == {"status": "offline", "provider": "GigaChat", "model": None, "local": False,
                              "code": "authentication", "functions": False, "streaming": False}
            assert await provider.connection_status() == status
        assert requests == ["/api/v2/oauth"]

    asyncio.run(run())


@pytest.mark.parametrize("model", ["GigaChat-4", "Embeddings"])
def test_official_explicit_model_never_falls_back_to_another_model(model):
    def handle(request):
        if request.url.path == "/api/v2/oauth":
            return httpx.Response(200, json={"access_token": "test-token", "expires_at": time.time() + 300})
        if request.url.path == "/v1/models":
            return httpx.Response(200, json={"data": [{"id": "GigaChat-3-Lightning"}, {"id": "Embeddings"}]})
        pytest.fail("A model unavailable for chat must not be sent in a completion request")

    async def run():
        transport = GigaChat()
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            transport.client = client
            provider = GigaChatProvider(model=model, api_key="test-previous-key", transport=transport)
            status = await provider.connection_status()
            assert (status["status"], status["model"], status["code"]) == ("offline", None, "model_unavailable")
            with pytest.raises(AgentProviderError) as failure:
                await provider.complete([USER], [])
            assert failure.value.code == "model_unavailable"

    asyncio.run(run())


def test_stream_refreshes_an_expired_oauth_token_once(monkeypatch):
    monkeypatch.setenv("AGENT_GIGACHAT_STREAM", "1")
    oauth_count = 0
    requests = []

    def handle(request):
        nonlocal oauth_count
        if request.url.path == "/api/v2/oauth":
            oauth_count += 1
            return httpx.Response(200, json={"access_token": f"test-token-{oauth_count}", "expires_at": time.time() + 300})
        if request.url.path == "/v1/models":
            return httpx.Response(200, json={"data": [{"id": "GigaChat-2-Pro"}]})
        token = request.headers["Authorization"]
        requests.append(token)
        if token == "Bearer test-token-1":
            return httpx.Response(401)
        event = {"model": "GigaChat-2-Pro", "choices": [{"index": 0, "delta": {"content": "Готово."}, "finish_reason": "stop"}]}
        return httpx.Response(200, headers={"Content-Type": "text/event-stream"},
                              content=f"data: {json.dumps(event)}\n\ndata: [DONE]\n\n")

    async def run():
        transport = GigaChat()
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            transport.client = client
            provider = GigaChatProvider(model="GigaChat-2-Pro", api_key="test-previous-key", transport=transport)
            assert (await provider.complete([USER], [], stream=True)).text == "Готово."
        assert oauth_count == 2
        assert requests == ["Bearer test-token-1", "Bearer test-token-2"]

    asyncio.run(run())


def test_serializes_personal_api_generations():
    async def run():
        entered = asyncio.Event()
        release = asyncio.Event()
        generations = 0
        model = "GigaChat-3-Lightning"

        async def handler(request):
            nonlocal generations
            if request.url.path == "/api/v2/oauth":
                return httpx.Response(200, json={"access_token": "test-token", "expires_at": time.time() + 300})
            if request.url.path == "/v1/models":
                return httpx.Response(200, json={"data": [{"id": model}]})
            generations += 1
            entered.set()
            await release.wait()
            return httpx.Response(200, json=answer(model=model))

        transport = GigaChat(scope="GIGACHAT_API_PERS")
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
            transport.client = client
            provider = GigaChatProvider(model=model, api_key="test-previous-key", transport=transport)
            first = asyncio.create_task(provider.complete([USER], []))
            await entered.wait()
            second = asyncio.create_task(provider.complete([USER], []))
            try:
                await asyncio.sleep(0.01)
                assert generations == 1
            finally:
                release.set()
                await asyncio.gather(first, second)
            assert generations == 2

    asyncio.run(run())


def test_compatible_uses_standard_tool_messages_and_ignores_reasoning():
    requests = []
    assistant = {"role": "assistant", "content": None, "tool_calls": [
        {"id": "call_valid", "type": "function", "function": {"name": "get_order", "arguments": "{}"}},
    ]}

    def handle(request):
        assert request.url == "https://models.example/v1/chat/completions"
        assert request.headers["Authorization"] == "Bearer test-compatible-key"
        body = json.loads(request.content)
        requests.append(body)
        assert body["model"] == OPEN_MODEL
        assert body["tools"] == [TOOL]
        assert body["tool_choice"] == "auto"
        assert body["chat_template_kwargs"] == {"reasoning": False}
        assert "functions" not in body
        if len(requests) == 1:
            return httpx.Response(200, json={"model": OPEN_MODEL, "choices": [{
                "finish_reason": "tool_calls", "message": {**assistant, "reasoning_content": "private trace"},
            }]})
        return httpx.Response(200, json=answer())

    async def run():
        client, provider = compatible(handle)
        async with client:
            turn = await provider.complete([USER], [TOOL])
            assert turn.calls == (ToolCall("call_valid", "get_order", {}),)
            assert turn.text is None
            result = {"role": "tool", "tool_call_id": "call_valid", "content": '{"fare":540}'}
            final = await provider.complete([USER, turn.assistant_message, result], [TOOL])
            assert final.text == "Цена — 540 ₽."
            assert requests[-1]["messages"][1:] == [{**assistant, "content": ""}, result]

    asyncio.run(run())


@pytest.mark.parametrize("terminated", [True, False])
def test_compatible_stream_assembles_tool_arguments_only_after_terminal_event(terminated):
    def handle(request):
        assert json.loads(request.content)["stream"] is True
        assert request.headers["Accept"] == "text/event-stream"
        fragments = (
            ({"reasoning_content": "ignore"}, None),
            ({"tool_calls": [{"index": 0, "id": "call_1", "type": "function",
                              "function": {"name": "get_order", "arguments": '{"order_id":'}}]}, None),
            ({"tool_calls": [{"index": 0, "function": {"arguments": '"demo"}'}}]}, "tool_calls"),
        )
        events = "".join("data: " + json.dumps({"model": OPEN_MODEL, "choices": [{
            "index": 0, "delta": delta, "finish_reason": reason,
        }]}) + "\r\n\r\n" for delta, reason in fragments)
        if terminated:
            events += "data: [DONE]\r\n\r\n"
        return httpx.Response(200, headers={"content-type": "text/event-stream; charset=utf-8"}, content=events)

    async def run():
        client, provider = compatible(handle)
        async with client:
            if not terminated:
                with pytest.raises(AgentProviderError) as failure:
                    await provider.complete([USER], [TOOL], stream=True)
                assert failure.value.code == "invalid_response"
                return
            turn = await provider.complete([USER], [TOOL], stream=True)
        assert turn.calls == (ToolCall("call_1", "get_order", {"order_id": "demo"}),)
        assert turn.text is None
        assert "ignore" not in repr(turn)

    asyncio.run(run())


@pytest.mark.parametrize("reason, arguments", [("length", "{}"), ("tool_calls", '{"id":')])
def test_partial_or_malformed_tool_calls_fail_closed(reason, arguments):
    def handle(_request):
        return httpx.Response(200, json={"model": OPEN_MODEL, "choices": [{
            "finish_reason": reason, "message": {"tool_calls": [{
                "id": "call_1", "type": "function", "function": {"name": "get_order", "arguments": arguments},
            }]},
        }]})

    async def run():
        client, provider = compatible(handle)
        async with client:
            with pytest.raises(AgentProviderError) as failure:
                await provider.complete([USER], [TOOL])
        assert failure.value.code == "invalid_response"

    asyncio.run(run())


def test_retries_transient_status_only_once_and_rejects_alternate_model():
    hits = 0

    def handle(_request):
        nonlocal hits
        hits += 1
        if hits == 1:
            return httpx.Response(503)
        return httpx.Response(200, json=answer(model="another-model"))

    async def run():
        client, provider = compatible(handle)
        async with client:
            with pytest.raises(AgentProviderError) as failure:
                await provider.complete([USER], [])
        assert failure.value.code == "model_unavailable"
        assert hits == 2

    asyncio.run(run())


@pytest.mark.parametrize("status, code", [
    (302, "unavailable"), (401, "authentication"), (402, "rate_limited"), (429, "rate_limited"),
])
def test_does_not_redirect_or_retry_permanent_failures_and_sanitizes_errors(status, code):
    hits = []

    def handle(request):
        hits.append(request.url.host)
        return httpx.Response(status, headers={"Location": "https://other.example"}, json={
            "error": {"message": "test-compatible-key"},
        })

    async def run():
        client, provider = compatible(handle)
        async with client:
            with pytest.raises(AgentProviderError) as failure:
                await provider.complete([USER], [])
        assert failure.value.code == code
        assert "test-compatible-key" not in str(failure.value)
        assert hits == ["models.example"]

    asyncio.run(run())


def test_rejects_excessive_utf8_input_before_any_provider_request():
    async def run():
        def unexpected(_request):
            pytest.fail("Large prompt should be rejected before connecting to the provider")

        client, provider = compatible(unexpected)
        async with client:
            with pytest.raises(AgentProviderError) as failure:
                await provider.complete([{"role": "user", "content": "Ө" * MAX_REQUEST_BYTES}], [])
            assert failure.value.code == "input_too_large"

    asyncio.run(run())


def test_does_not_expose_a_credential_echoed_by_the_gateway():
    async def run():
        client, provider = compatible(lambda _: httpx.Response(200, json=answer("echo test-compatible-key")))
        async with client:
            with pytest.raises(AgentProviderError) as failure:
                await provider.complete([USER], [])
        assert failure.value.code == "invalid_response"
        assert "test-compatible-key" not in str(failure.value)

    asyncio.run(run())


def test_tls_errors_do_not_retry():
    hits = 0

    def handle(request):
        nonlocal hits
        hits += 1
        raise httpx.ConnectError("untrusted", request=request) from ssl.SSLCertVerificationError("untrusted")

    async def run():
        client, provider = compatible(handle)
        async with client:
            with pytest.raises(AgentProviderError) as failure:
                await provider.complete([USER], [])
        assert failure.value.code == "unavailable"
        assert hits == 1

    asyncio.run(run())


def test_deadline_and_cancellation_stop_the_network_task():
    async def run():
        entered = asyncio.Event()
        exited = asyncio.Event()

        async def handle(_request):
            entered.set()
            try:
                await asyncio.Future()
            finally:
                exited.set()

        client, provider = compatible(handle, timeout=0.1)
        async with client:
            with pytest.raises(AgentProviderError) as failure:
                await provider.complete([USER], [])
            assert failure.value.code == "timeout"
            assert exited.is_set()
            entered.clear()
            exited.clear()
            task = asyncio.create_task(provider.complete([USER], []))
            await entered.wait()
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
            assert exited.is_set()

    asyncio.run(run())


@pytest.mark.parametrize("url", ["http://models.example/v1", "https://name:password@models.example/v1",
                                 "https://models.example/v1?key=private", "https://models.example/v1#private"])
def test_only_allows_secure_explicit_endpoints(url):
    with pytest.raises(AgentProviderError) as failure:
        GigaChatProvider(model=OPEN_MODEL, base_url=url, api_key="test-compatible-key")
    assert failure.value.code == "unconfigured"
    assert "private" not in str(failure.value)


def test_official_credentials_cannot_be_routed_to_a_compatible_host(monkeypatch):
    monkeypatch.setenv("GIGACHAT_BASE_URL", "https://different.example/v1")
    with pytest.raises(AgentProviderError) as failure:
        GigaChatProvider(api_key="test-previous-key")
    assert failure.value.code == "unconfigured"
    assert "different.example" not in str(failure.value)


def test_loopback_endpoint_does_not_reuse_the_oauth_key(monkeypatch):
    monkeypatch.setenv("GIGACHAT_AUTH_KEY", "test-oauth-key")
    monkeypatch.delenv("AGENT_GIGACHAT_API_KEY", raising=False)

    def handle(request):
        assert request.url == "http://127.0.0.1:8000/v1/chat/completions"
        assert "Authorization" not in request.headers
        return httpx.Response(200, json=answer())

    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            provider = GigaChatProvider(model=OPEN_MODEL, base_url="http://127.0.0.1:8000/v1", client=client)
            await provider.complete([USER], [])

    asyncio.run(run())
