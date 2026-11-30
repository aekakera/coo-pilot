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


def test_gigachat_is_the_only_language_model(monkeypatch):
    monkeypatch.delenv('GIGACHAT_AUTH_KEY', raising=False)
    monkeypatch.setenv('OLLAMA_MODEL', 'old-model')
    monkeypatch.setenv('OPENROUTER_API_KEY', 'old-key')
    monkeypatch.setenv('GROQ_API_KEY', 'speech-key')
    assert ai.provider_status()['llm'] == []
    assert 'groq' in ai.provider_status()['stt']
    assert asyncio.run(ai.assistant_message('Привет')) == (None, None)


def test_gigachat_tool_has_only_verified_read_access(monkeypatch):
    monkeypatch.setenv('GIGACHAT_AUTH_KEY', 'test-key')
    calls = []

    def provider(request):
        if request.url.host == 'ngw.devices.sberbank.ru':
            calls.append('oauth')
            assert request.headers['Authorization'] == 'Basic test-key'
            return httpx.Response(200, json={'access_token': 'ephemeral', 'expires_at': (time.time() + 1200) * 1000})
        assert request.headers['Authorization'] == 'Bearer ephemeral'
        body = json.loads(request.content)
        calls.append('giga')
        assert body['function_call'] == 'auto'
        assert body['functions'] == [ai.READ_SHIFT]
        assert body['messages'][1] == {'role': 'user', 'content': 'Сколько я заработал?'}
        choice = {'name': 'read_shift', 'arguments': {'action': 'earnings'}}
        if len(calls) == 3:
            choice['arguments']['action'] = 'accept'
        elif len(calls) == 4:
            choice['arguments']['order_id'] = 'not-allowed'
        return httpx.Response(200, json={'choices': [{'message': {'function_call': choice}}]})

    async def run():
        adapter = gigachat.GigaChat()
        async with httpx.AsyncClient(transport=httpx.MockTransport(provider)) as transport:
            adapter.client = transport
            monkeypatch.setattr(ai, '_gigachat', lambda: adapter)
            assert ai.provider_status()['llm'] == ['gigachat']
            assert await ai.assistant_message('Сколько я заработал?', read_shift=True) == ({'action': 'earnings'}, None)
            assert await ai.assistant_message('Сколько я заработал?', read_shift=True) == (None, None)
            assert await ai.assistant_message('Сколько я заработал?', read_shift=True) == (None, None)

    asyncio.run(run())
    assert calls == ['oauth', 'giga', 'giga', 'giga']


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


def test_gigachat_general_and_confirmed_replies(monkeypatch):
    monkeypatch.setenv('GIGACHAT_AUTH_KEY', 'test-key')
    replies = iter([
        'Навигация рассчитывает путь между точками.',
        'Я принял заказ.',
        'Ставка 900 рублей записана.',
        'Ставка 540 рублей записана. Проверьте результат в ленте.',
    ])

    def reply(request):
        if request.url.host == 'ngw.devices.sberbank.ru':
            return httpx.Response(200, json={'access_token': 'ephemeral', 'expires_at': (time.time() + 1200) * 1000})
        body = json.loads(request.content)
        assert body['function_call'] == 'none'
        assert 'functions' not in body
        return httpx.Response(200, json={'choices': [{'message': {'content': next(replies)}}]})

    async def run():
        adapter = gigachat.GigaChat()
        async with httpx.AsyncClient(transport=httpx.MockTransport(reply)) as transport:
            adapter.client = transport
            monkeypatch.setattr(ai, '_gigachat', lambda: adapter)
            assert await ai.assistant_message('Как работает навигация?') == (
                None, 'Навигация рассчитывает путь между точками.',
            )
            assert await ai.assistant_message('Прими заказ за меня.') == (None, None)
            assert await ai.confirmed_reply('accept', 'Ставка 540 рублей записана.') is None
            assert await ai.confirmed_reply('accept', 'Ставка 540 рублей записана.') == (
                'Ставка 540 рублей записана. Проверьте результат в ленте.'
            )

    asyncio.run(run())
