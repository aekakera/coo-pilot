import asyncio
import io
import json
import time
import wave

import httpx
import pytest

from backend.drive_copilot import ai, gigachat
from backend.drive_copilot.commands import parse_command, validate_command


@pytest.mark.parametrize(('text', 'expected'), [
    ('Бери.', {'action': 'accept'}),
    ('Пропусти.', {'action': 'skip'}),
    ('Ставь 400.', {'action': 'bid', 'value': 400}),
    ('став четыреста', {'action': 'bid', 'value': 400}),
    ('не став четыреста', None),
    ('Ставь четыреста пятьдесят рублей.', {'action': 'bid', 'value': 450}),
    ('Только от 300 рублей.', {'action': 'min_fare', 'value': 300}),
    ('Не дальше трёх километров.', {'action': 'max_pickup_km', 'value': 3}),
    ('Не дальше полутора километров.', {'action': 'max_pickup_km', 'value': 1.5}),
    ('Подача до 2,5 км.', {'action': 'max_pickup_km', 'value': 2.5}),
    ('Только от 300 рублей и не дальше 3 км до подачи', {'action': 'set_filters', 'min_fare': 300, 'max_pickup_km': 3}),
    ('В область не беру.', {'action': 'exclude_zone', 'value': 'outskirts'}),
    ('В зону 12 не еду', {'action': 'exclude_zone', 'value': 12}),
    ('Сбрось фильтры.', {'action': 'reset_filters'}),
    ('Сбросить фильтры.', {'action': 'reset_filters'}),
    ('Сколько я сегодня заработал?', {'action': 'earnings'}),
    ('Где сейчас больше заказов?', {'action': 'demand'}),
    ('Сравни текущие заказы и скажи, какой выгоднее.', {'action': 'compare_orders'}),
    ('Какой заказ выгоднее?', {'action': 'compare_orders'}),
    ('Не сравнивай заказы.', None),
    ('Повтори заказ.', {'action': 'repeat'}),
    ('Помолчи пять минут.', {'action': 'mute', 'value': 5}),
    ('Почему такой заказ?', {'action': 'explain'}),
    ('Бери заказ A-1.', {'action': 'accept', 'order_id': 'A-1'}),
    ('Ставь 430 на заказ R-3', {'action': 'bid', 'value': 430, 'order_id': 'R-3'}),
    ('Не ставь 450.', None),
    ('Ставь 450 или 500', None),
    ('Ставь -400', None),
    ('Только от 300 рублей и неполное условие', None),
    ('Драйви, можешь, пожалуйста, принять этот заказ?', {'action': 'accept'}),
    ('Так, давай его пропустим.', {'action': 'skip'}),
    ('Помощник, не бери его.', {'action': 'skip'}),
    ('Можешь не брать этот заказ?', {'action': 'skip'}),
    ('Давай поставь ставку в четыреста пятьдесят.', {'action': 'bid', 'value': 450}),
    ('Ставку предлагаю в пятьсот рублей.', {'action': 'bid', 'value': 500}),
    ('Поставь минимальную цену 400 рублей.', {'action': 'min_fare', 'value': 400}),
    ('Эй, бери только заказы от 350.', {'action': 'min_fare', 'value': 350}),
    ('Можешь сказать, какой заказ лучше взять?', {'action': 'compare_orders'}),
    ('Скажи, какой из заказов сейчас выгоднее?', {'action': 'compare_orders'}),
    ('В какой зоне больше всего заказов?', {'action': 'demand'}),
    ('Скажи мне выручку за смену.', {'action': 'earnings'}),
])
def test_russian_command(text, expected):
    assert parse_command(text) == expected


def test_command_validation():
    assert validate_command({'action': 'bid', 'value': False}) is None
    assert validate_command({'action': 'earnings', 'order_id': '1'}) is None
    assert validate_command({'action': 'delete_shift'}) is None
    assert validate_command({'action': 'set_filters', 'min_fare': 300, 'max_pickup_km': -1}) is None


def test_gigachat_question_cannot_modify_shift(monkeypatch):
    monkeypatch.setenv('GIGACHAT_AUTH_KEY', 'test-key')
    monkeypatch.setenv('OLLAMA_MODEL', 'old-model')
    calls = []

    def provider(request):
        if request.url.host == 'ngw.devices.sberbank.ru':
            calls.append('oauth')
            assert request.headers['Authorization'] == 'Basic test-key'
            return httpx.Response(200, json={'access_token': 'ephemeral', 'expires_at': (time.time() + 1200) * 1000})
        assert request.headers['Authorization'] == 'Bearer ephemeral'
        body = json.loads(request.content)
        if body['function_call'] == 'none':
            calls.append('answer')
            assert 'functions' not in body and 'tools' not in body
            assert body['messages'][1]['content'] == 'Как работает навигация?'
            return httpx.Response(200, json={'choices': [{'message': {'content': 'Навигация рассчитывает путь между точками.'}}]})
        calls.append('route')
        assert body['functions'][0]['name'] == 'driver_command'
        assert json.loads(body['messages'][1]['content'])['state'] == {}
        return httpx.Response(200, json={'choices': [{'message': {'function_call': {
            'name': 'driver_command', 'arguments': {'action': 'accept'},
        }}}]})

    async def run():
        adapter = gigachat.GigaChat()
        async with httpx.AsyncClient(transport=httpx.MockTransport(provider)) as transport:
            adapter.client = transport
            monkeypatch.setattr(ai, '_gigachat', lambda: adapter)
            assert ai.provider_status()['llm'] == ['gigachat']
            text = 'Как работает навигация?'
            assert await ai.resolve_command(text, {'archive_context': True, 'active_orders': [{'order_id': 'personal'}]}) is None
            assert await ai.answer_question(text) == 'Навигация рассчитывает путь между точками.'

    asyncio.run(run())
    assert calls == ['oauth', 'route', 'answer']


def tool_response(action, **arguments):
    return {'choices': [{'message': {'content': None, 'tool_calls': [{
        'function': {'name': 'driver_command', 'arguments': json.dumps({'action': action, **arguments})},
    }]}}]}


def test_llm_tool_values_must_be_grounded():
    order = {'active_orders': [{'order_id': 'A-1'}]}
    assert ai._tool_result(tool_response('bid', value=450, order_id='A-1'), 'Ставь 450 на заказ A-1.', order) == {
        'action': 'bid', 'value': 450, 'order_id': 'A-1',
    }
    with pytest.raises(ValueError):
        ai._tool_result(tool_response('bid', value=451), 'Ставь 450.', order)
    with pytest.raises(ValueError):
        ai._tool_result(tool_response('bid', value=450), 'Ставь -450.', order)
    with pytest.raises(ValueError):
        ai._tool_result(tool_response('accept', order_id='A-2'), 'Бери заказ A-2.', order)


def test_llm_falls_back_on_invalid_tool_arguments(monkeypatch):
    calls = []

    def reply(request):
        host = request.url.host
        calls.append(host)
        payload = json.loads(request.content)
        state = json.loads(payload['messages'][1]['content'])['state']
        assert state == {'zone': 4, 'recent_dialogue': [{'speaker': 'driver', 'text': 'Где спрос?'}]}
        return httpx.Response(200, json=tool_response('bid', value=450 if host == 'api.groq.com' else 500))

    monkeypatch.setenv('DRIVE_LLM_PROVIDER', 'auto')
    monkeypatch.delenv('GIGACHAT_AUTH_KEY', raising=False)
    monkeypatch.setenv('GROQ_API_KEY', 'test-only')
    monkeypatch.setenv('OPENROUTER_API_KEY', 'test-only')
    monkeypatch.setenv('OPENROUTER_MODEL', 'openrouter/free')
    monkeypatch.delenv('OLLAMA_MODEL', raising=False)

    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(reply)) as client:
            monkeypatch.setattr(ai, '_client', lambda **_: client)
            result = await ai.resolve_command('Ставку предлагаю в пятьсот рублей.', {
                'zone': 4,
                'recent_dialogue': [{'speaker': 'driver', 'text': 'Где спрос?'}],
                'future_orders': [{'order_id': 'secret'}],
            })
            assert result == {'action': 'bid', 'value': 500}

    asyncio.run(run())
    assert calls == ['api.groq.com', 'openrouter.ai']


def test_local_stt_wave_validation():
    stream = io.BytesIO()
    with wave.open(stream, 'wb') as wav:
        wav.setparams((1, 2, 16000, 0, 'NONE', 'not compressed'))
        wav.writeframes(b'\x01\x00' * 1600)
    assert ai._pcm_wav(stream.getvalue()) == (16000, b'\x01\x00' * 1600)
    with pytest.raises(ai.VoiceError) as error:
        ai._pcm_wav(b'RIFF truncated WAV')
    assert error.value.status_code == 400


@pytest.mark.parametrize(('backup', 'expected'), [
    ('где больше заказов', 'где больше заказов'),
    ('ставь четыреста', 'не ставь четыреста рублей пока'),
])
def test_auto_stt_recovers_questions_without_changing_decisions(monkeypatch, backup, expected):
    monkeypatch.setattr(ai, 'provider_status', lambda: {'stt': ['zipformer', 'vosk', 'groq']})
    monkeypatch.setattr(ai, '_zipformer', lambda _: 'не ставь четыреста рублей пока')
    monkeypatch.setattr(ai, '_vosk', lambda _: backup)

    async def unexpected_cloud_call(*args):
        pytest.fail('Local audio reached the cloud after a transcript was obtained.')

    monkeypatch.setattr(ai, '_groq_stt', unexpected_cloud_call)
    assert asyncio.run(ai.transcribe(b'wav')) == expected


def test_local_router_uses_current_selection_and_utterance(monkeypatch):
    def reply(request):
        body = json.loads(request.content)
        message = json.loads(body['messages'][1]['content'])
        assert message == {'state': {'current_order_id': '1247'}, 'utterance': 'Чем выгоден предложенный вариант?'}
        return httpx.Response(200, json=tool_response('explain'))

    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(reply)) as client:
            monkeypatch.setattr(ai, '_client', lambda **_: client)
            monkeypatch.setattr(ai, '_llm_providers', lambda: [('ollama', 'http://test/v1', 'qwen3:4b-instruct', '')])
            intent = await ai.resolve_command('Чем выгоден предложенный вариант?', {
                'recommendation_order_id': '1247',
                'recent_dialogue': [{'speaker': 'driver', 'text': 'Сравни заказы.'}],
            })
            assert intent == {'action': 'explain'}

    asyncio.run(run())
