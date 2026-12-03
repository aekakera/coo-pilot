"""Optional providers. The simulator continues to run without these dependencies."""

import asyncio
import importlib.util
import io
import json
import logging
import os
import re
import shutil
import subprocess
import threading
import wave
from decimal import Decimal
from functools import lru_cache
from pathlib import Path

import httpx

from .commands import parse_command, validate_command
from .gigachat import GigaChat, configured_credentials


LOGGER = logging.getLogger(__name__)
GROQ_URL = 'https://api.groq.com/openai/v1'
PROMPTS_DIR = Path(__file__).resolve().parents[2] / 'prompts'
WARM_PHRASES = ('Заказ пропущен.', 'Заказ уже недоступен.', 'Фильтры сброшены.', 'Уведомления поставлены на паузу.')
MAX_TTS_TEXT = 350
MODEL_LOCKS = {provider: threading.Lock() for provider in ('zipformer', 'vosk', 'supertonic', 'vits', 'piper')}
ZIPFORMER_FILES = ('encoder.int8.onnx', 'decoder.int8.onnx', 'joiner.int8.onnx', 'tokens.txt')
SUPERTONIC_FILES = {
    'duration_predictor': 'duration_predictor.int8.onnx', 'text_encoder': 'text_encoder.int8.onnx',
    'vector_estimator': 'vector_estimator.int8.onnx', 'vocoder': 'vocoder.int8.onnx', 'tts_json': 'tts.json',
    'unicode_indexer': 'unicode_indexer.bin', 'voice_style': 'voice.bin',
}
SPEECH_CLIENT: httpx.AsyncClient | None = None
GIGA: GigaChat | None = None
GIGACHAT_READ_ACTIONS = {'earnings', 'demand', 'repeat', 'explain', 'compare_orders', 'goal', 'strategy', 'shift_review', 'help'}
READ_SHIFT = {
    'name': 'read_shift',
    'description': (
        'Только чтение текущей смены. earnings — заработок, demand — спрос, repeat — условия заказа, '
        'explain — причины рекомендации, compare_orders — выбор заказа, goal — цель, '
        'strategy — куда ехать, shift_review — прибыль и итоги, help — команды помощника.'
    ),
    'parameters': {
        'type': 'object', 'required': ['action'], 'properties': {
            'action': {'type': 'string', 'enum': sorted(GIGACHAT_READ_ACTIONS)},
        },
    },
}


class VoiceError(ValueError):
    def __init__(self, message: str, status_code: int):
        super().__init__(message)
        self.status_code = status_code


def _client() -> httpx.AsyncClient:
    global SPEECH_CLIENT
    if SPEECH_CLIENT is None:
        SPEECH_CLIENT = httpx.AsyncClient(timeout=httpx.Timeout(8, connect=3))
    return SPEECH_CLIENT


async def shutdown() -> None:
    global GIGA, SPEECH_CLIENT
    if GIGA is not None:
        await GIGA.close()
        GIGA = None
    if SPEECH_CLIENT is not None:
        await SPEECH_CLIENT.aclose()
        SPEECH_CLIENT = None


def _gigachat():
    global GIGA
    if GIGA is None:
        GIGA = GigaChat()
    return GIGA


def _installed(name: str) -> bool:
    return importlib.util.find_spec(name) is not None


def provider_status() -> dict:
    stt = []
    zipformer = os.getenv('ZIPFORMER_MODEL_PATH', '')
    if zipformer and _installed('sherpa_onnx') and _installed('numpy') and all((Path(zipformer) / file).is_file() for file in ZIPFORMER_FILES):
        stt.append('zipformer')
    if os.getenv('VOSK_MODEL_PATH') and _installed('vosk') and Path(os.environ['VOSK_MODEL_PATH']).is_dir():
        stt.append('vosk')
    if os.getenv('GROQ_API_KEY'):
        stt.append('groq')
    tts = []
    supertonic = os.getenv('SUPERTONIC_MODEL_DIR')
    if supertonic and _installed('sherpa_onnx') and _installed('numpy') and _installed('num2words') and all(
        (Path(supertonic) / file).is_file() for file in SUPERTONIC_FILES.values()
    ):
        tts.append('supertonic')
    vits = os.getenv('VITS_MODEL_DIR')
    if vits and all(_installed(name) for name in ('onnxruntime', 'numpy', 'num2words')) and all(
        (Path(vits) / name).is_file() for name in ('model.onnx', 'vocab.json')
    ):
        tts.append('vits')
    model_path = os.getenv('PIPER_MODEL_PATH')
    if model_path and _installed('piper') and Path(model_path).is_file() and Path(f'{model_path}.json').is_file():
        tts.append('piper')
    if shutil.which('espeak-ng'):
        tts.append('espeak')
    return {
        'llm': ['gigachat'] if general_questions_available() else [],
        'stt': stt,
        'tts': tts,
        'languages': ['ru'],
    }


def general_questions_available() -> bool:
    return bool(configured_credentials())


def _gigachat_model() -> str:
    model = os.getenv('GIGACHAT_MODEL', '').strip()
    return model if model and model.lower() != 'auto' else 'GigaChat-2'


def gigachat_problem(error: Exception) -> str:
    if isinstance(error, httpx.HTTPStatusError):
        code = error.response.status_code
        if code in (401, 403):
            return 'GigaChat отклонил ключ. Проверьте авторизацию в настройках.'
        if code == 429:
            return 'Лимит GigaChat исчерпан. Попробуйте позже.'
    if isinstance(error, (httpx.TimeoutException, TimeoutError)):
        return 'GigaChat не ответил вовремя. Повторите вопрос.'
    if isinstance(error, httpx.ConnectError):
        return 'Не удалось подключиться к GigaChat. Проверьте интернет.'
    return 'GigaChat временно недоступен. Попробуйте ещё раз.'


class AssistantConnectionError(Exception):
    def __init__(self, error: Exception):
        super().__init__(gigachat_problem(error))
        code = error.response.status_code if isinstance(error, httpx.HTTPStatusError) else None
        self.status = 429 if code == 429 else 504 if isinstance(error, (httpx.TimeoutException, TimeoutError)) else 502
        self.server_message = str(self) if self.status in (429, 504) else 'GigaChat временно недоступен. Попробуйте позже.'


async def model_connection() -> dict:
    key = configured_credentials()
    if not key:
        return {'status': 'unconfigured', 'provider': None, 'model': None, 'local': False}
    model = _gigachat_model()
    result = {'status': 'offline', 'provider': 'gigachat', 'model': model, 'local': False}
    try:
        data = await asyncio.wait_for(_gigachat().request('GET', '/models', key), 6)
        if any(row['id'] == model for row in data['data']):
            result['status'] = 'ready'
        else:
            result['error'] = 'Модель GigaChat недоступна с этим ключом.'
    except (httpx.HTTPError, TimeoutError, ValueError, TypeError, KeyError, OSError) as error:
        result['error'] = gigachat_problem(error)
    return result


@lru_cache(maxsize=1)
def _question_prompt() -> str:
    return (PROMPTS_DIR / 'general_questions.md').read_text(encoding='utf-8')


async def _chat(messages, *, read_shift=False, timeout=6, max_tokens=160) -> dict:
    key = configured_credentials()
    body = {
        'model': _gigachat_model(),
        'function_call': 'auto' if read_shift else 'none',
        'messages': messages, 'temperature': 0.1, 'max_tokens': max_tokens,
    }
    if read_shift:
        body['functions'] = [READ_SHIFT]
    data = await asyncio.wait_for(_gigachat().request('POST', '/chat/completions', key, body), timeout)
    return data['choices'][0]['message']


_CHAT_FAILURES = (httpx.HTTPError, TimeoutError, OSError, ValueError, KeyError, TypeError, IndexError, AttributeError)


def _spoken_answer(message: dict) -> str | None:
    content = message.get('content')
    if not isinstance(content, str) or message.get('function_call') or message.get('tool_calls'):
        return None
    answer = ' '.join(content.split())
    if not answer or '<' in answer or '>' in answer or re.search(
        r'\b(?:я (?:принял|отклонил|записал|сделал|изменил)|'
        r'(?:заказ|ставка|фильтр|оплата|цель) (?:принят[ао]?|записан[ао]?|измен[её]н[ао]?))\b',
        answer, re.I,
    ):
        return None
    return answer if len(answer) <= 180 else answer[:178].rsplit(' ', 1)[0] + '…'


async def assistant_message(text: str, *, read_shift: bool = False,
                            dialogue: tuple[tuple[str, str], ...] = (),
                            report_errors: bool = False) -> tuple[dict | None, str | None]:
    """Answer a question or request a safe read. No shift data is sent to the model."""
    if not general_questions_available():
        return None, None
    try:
        messages = [{'role': 'system', 'content': _question_prompt()}]
        for question, answer in dialogue[-3:]:
            messages.extend([{'role': 'user', 'content': question}, {'role': 'assistant', 'content': answer}])
        messages.append({'role': 'user', 'content': text})
        message = await _chat(messages, read_shift=read_shift, timeout=10 if report_errors else 6)
        if call := message.get('function_call'):
            if read_shift and call.get('name') == READ_SHIFT['name']:
                arguments = call.get('arguments')
                if isinstance(arguments, str):
                    arguments = json.loads(arguments)
                if isinstance(arguments, dict) and set(arguments) == {'action'}:
                    action = arguments['action']
                    if isinstance(action, str) and action in GIGACHAT_READ_ACTIONS:
                        return validate_command(arguments), None
            return None, None
        return None, _spoken_answer(message)
    except _CHAT_FAILURES as error:
        LOGGER.info('GigaChat question unavailable (%s)', type(error).__name__)
        if report_errors:
            raise AssistantConnectionError(error) from None
        return None, None


async def driver_answer(messages: list[dict], *, qwen_key: str = "") -> str | None:
    try:
        async with asyncio.timeout(10):
            if qwen_key:
                response = await _client().post(
                    "https://aeth.hvmforum.space/v1/chat/completions",
                    headers={"Authorization": f"Bearer {qwen_key}"},
                    json={"model": "Qwen-3.8-27B-uncensored", "messages": messages,
                          "max_tokens": 72, "temperature": 0.1,
                          "chat_template_kwargs": {"enable_thinking": False}},
                    follow_redirects=False,
                )
                response.raise_for_status()
                reply = response.json()["choices"][0]["message"]
            else:
                try:
                    reply = await _chat(messages, timeout=10, max_tokens=60)
                except (httpx.ConnectError, httpx.ConnectTimeout, httpx.RemoteProtocolError):
                    reply = await _chat(messages, timeout=10, max_tokens=60)
        answer = _spoken_answer(reply)
        if not answer:
            return None
        sentence = re.split(r'(?<=[.!?])\s+', answer, maxsplit=1)[0]
        if len(sentence) <= 95:
            return sentence
        return (sentence[:94].rpartition(' ')[0] or sentence[:94]) + '…'
    except _CHAT_FAILURES as error:
        raise AssistantConnectionError(error) from None


async def confirmed_reply(action: str, result: str) -> str | None:
    # The simulator detects and executes commands before this call. The model can
    # repeat the verified facts or add one permitted next step.
    advice = 'Проверьте результат в ленте.' if action in {'accept', 'bid', 'skip'} else ''
    allowed = [result] + ([f'{result} {advice}'] if advice else [])
    try:
        message = await _chat([
            {'role': 'system', 'content': (
                'Выбери один ответ из списка для водителя. Верни его дословно, без кавычек и Markdown. '
                'Если следующий шаг помогает водителю, можно выбрать ответ с этим шагом.'
            )},
            {'role': 'user', 'content': json.dumps(allowed, ensure_ascii=False)},
        ])
        content = message.get('content')
        if isinstance(content, str) and not (message.get('function_call') or message.get('tool_calls')):
            answer = ' '.join(content.split())
            if answer in allowed:
                return answer
    except _CHAT_FAILURES as error:
        LOGGER.info('GigaChat confirmation unavailable (%s)', type(error).__name__)
    return None


def _pcm_wav(audio: bytes) -> tuple[int, bytes]:
    try:
        with wave.open(io.BytesIO(audio), 'rb') as source:
            rate = source.getframerate()
            if rate != 16_000 or source.getnchannels() != 1 or source.getsampwidth() != 2:
                raise VoiceError('Для локального распознавания нужен WAV PCM 16 кГц, моно.', 400)
            pcm = source.readframes(source.getnframes())
    except (EOFError, wave.Error) as error:
        raise VoiceError('Некорректный WAV-файл.', 400) from error
    if not pcm:
        raise VoiceError('Аудиофайл пуст.', 400)
    return rate, pcm


@lru_cache(maxsize=1)
def _zipformer_model(path: str):
    from sherpa_onnx import OfflineRecognizer

    encoder, decoder, joiner, tokens = (str(Path(path) / name) for name in ZIPFORMER_FILES)
    return OfflineRecognizer.from_transducer(encoder, decoder, joiner, tokens, num_threads=2)


def _zipformer(audio: bytes) -> str:
    import numpy as np

    rate, pcm = _pcm_wav(audio)
    samples = np.frombuffer(pcm, dtype='<i2').astype(np.float32) / 32768
    with MODEL_LOCKS['zipformer']:
        recognizer = _zipformer_model(os.environ['ZIPFORMER_MODEL_PATH'])
        stream = recognizer.create_stream()
        stream.accept_waveform(rate, samples)
        recognizer.decode_stream(stream)
        return stream.result.text.strip()


@lru_cache(maxsize=1)
def _vosk_model(path: str):
    from vosk import Model

    return Model(path)


def _vosk(audio: bytes) -> str:
    from vosk import KaldiRecognizer

    rate, pcm = _pcm_wav(audio)
    with MODEL_LOCKS['vosk']:
        model = _vosk_model(os.environ['VOSK_MODEL_PATH'])
    recognizer = KaldiRecognizer(model, rate)
    chunks = []
    for start in range(0, len(pcm), 4000):
        if recognizer.AcceptWaveform(pcm[start:start + 4000]):
            chunks.append(json.loads(recognizer.Result()).get('text', ''))
    chunks.append(json.loads(recognizer.FinalResult()).get('text', ''))
    return ' '.join(chunk for chunk in chunks if chunk)


async def _groq_stt(audio: bytes, filename: str) -> str:
    data = {'model': os.getenv('GROQ_STT_MODEL', 'whisper-large-v3-turbo'),
            'temperature': '0', 'response_format': 'json', 'language': 'ru'}
    response = await _client().post(
        f'{GROQ_URL}/audio/transcriptions',
        headers={'Authorization': f'Bearer {os.environ["GROQ_API_KEY"]}'},
        files={'file': (Path(filename).name or 'command.wav', audio)}, data=data,
    )
    response.raise_for_status()
    return response.json()['text'].strip()


async def transcribe(audio: bytes, filename: str = 'command.wav', lang: str = 'ru', provider: str = 'auto') -> str:
    if not audio or len(audio) > 2_000_000:
        raise VoiceError('Размер аудио должен быть от 1 байта до 2 МБ.', 400)
    if lang != 'ru' or provider not in {'auto', 'zipformer', 'vosk', 'groq'}:
        raise VoiceError('Неизвестные язык или провайдер распознавания.', 400)
    candidates = [name for name in provider_status()['stt'] if provider in {'auto', name}]
    if not candidates:
        raise VoiceError('Провайдер распознавания для выбранного языка не настроен.', 503)
    primary = ''
    failed = 0
    local_models = {'zipformer': _zipformer, 'vosk': _vosk}
    for name in candidates:
        if name == 'groq' and primary:
            break
        try:
            if name == 'groq':
                result = await _groq_stt(audio, filename)
            else:
                result = await asyncio.to_thread(local_models[name], audio)
            if not result:
                continue
            intent = parse_command(result)
            if provider != 'auto' or (not primary and intent):
                return result
            # A second opinion can recover a read-only question. Keep the primary
            # transcript for acceptance, rejection, prices, and profile settings.
            if primary and (intent or {}).get('action') in {'demand', 'earnings', 'help', 'repeat', 'explain'}:
                return result
            primary = primary or result
        except VoiceError:
            raise
        except (httpx.HTTPError, RuntimeError, OSError, KeyError, ValueError, ImportError) as error:
            failed += 1
            LOGGER.info('STT provider %s unavailable (%s)', name, type(error).__name__)
    if failed == len(candidates):
        raise VoiceError('Провайдер распознавания временно недоступен.', 502)
    return primary


@lru_cache(maxsize=1)
def _vits_model(directory: str):
    path = Path(directory)
    vocabulary = json.loads((path / 'vocab.json').read_text(encoding='utf-8'))
    return _speech_session(path / 'model.onnx'), vocabulary


def _speech_session(path: str | Path):
    from onnxruntime import InferenceSession, SessionOptions

    options = SessionOptions()
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    options.add_session_config_entry('session.intra_op.allow_spinning', '0')
    return InferenceSession(str(path), sess_options=options, providers=['CPUExecutionProvider'])


@lru_cache(maxsize=128)
def _vits_wav(text: str, directory: str) -> bytes:
    import numpy as np
    words = speech_text(text).casefold()
    with MODEL_LOCKS['vits'], io.BytesIO() as output:
        session, vocabulary = _vits_model(directory)
        spoken = ' '.join(''.join(char if char in vocabulary else ' ' for char in words).split())
        if not spoken:
            raise ValueError('VITS received no Russian text')
        # The upstream VITS tokenizer intersperses token ID zero.
        blank = 0
        tokens = [blank]
        for char in spoken:
            tokens.extend((vocabulary[char], blank))
        input_ids = np.array([tokens], dtype=np.int64)
        inputs = {'input_ids': input_ids, 'attention_mask': np.ones_like(input_ids), 'sid': np.array([0], dtype=np.int64)}
        samples = session.run(None, inputs)[0].reshape(-1)
        peak = float(np.max(np.abs(samples))) if samples.size else 0
        if not 0 < peak < float('inf'):
            raise ValueError('VITS returned invalid audio')
        with wave.open(output, 'wb') as target:
            target.setparams((1, 2, 16000, 0, 'NONE', 'not compressed'))
            target.writeframes(np.round(samples * (28000 / peak)).astype('<i2').tobytes())
        return output.getvalue()


def speech_text(text: str) -> str:
    from num2words import num2words

    units = {'₽': ('рубль', 'рубля', 'рублей'), '%': ('процент', 'процента', 'процентов'),
             'км': ('километр', 'километра', 'километров')}

    def say_number(match: re.Match[str]) -> str:
        value = Decimal(''.join(match[1].split()).replace(',', '.'))
        words = num2words(value, lang='ru')
        if match[2]:
            ending = int(value) % 10
            if value != int(value):
                form = 1
            elif 11 <= int(value) % 100 <= 14:
                form = 2
            else:
                form = 0 if ending == 1 else 1 if 2 <= ending <= 4 else 2
            words += ' ' + units[match[2]][form]
        return words

    text = re.sub(r'\bdrivee\b', 'Драйви', text, flags=re.I)
    return re.sub(r'([0-9]+(?:[ \u00a0\u202f][0-9]{3})*(?:[.,][0-9]+)?)(?:\s*(₽|%|км\b))?', say_number, text)


@lru_cache(maxsize=1)
def _supertonic_model(directory: str):
    import sherpa_onnx

    files = {key: str(Path(directory) / file) for key, file in SUPERTONIC_FILES.items()}
    return sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(
        model=sherpa_onnx.OfflineTtsModelConfig(
            supertonic=sherpa_onnx.OfflineTtsSupertonicModelConfig(**files), num_threads=2),
    ))


@lru_cache(maxsize=64)
def _supertonic_wav(text: str, directory: str) -> bytes:
    import numpy as np
    import sherpa_onnx

    config = sherpa_onnx.GenerationConfig()
    config.sid, config.num_steps, config.speed = 0, 6, 1.05  # F1 in the Supertonic 3 export
    config.extra = {'lang': 'ru'}
    with MODEL_LOCKS['supertonic']:
        audio = _supertonic_model(directory).generate(speech_text(text), config)
    samples = np.asarray(audio.samples, dtype=np.float32)
    if not samples.size or not np.isfinite(samples).all() or not np.any(samples):
        raise ValueError('Supertonic returned invalid audio')
    with io.BytesIO() as output:
        with wave.open(output, 'wb') as target:
            target.setparams((1, 2, audio.sample_rate, 0, 'NONE', 'not compressed'))
            target.writeframes(np.round(np.clip(samples, -1, 1) * 32767).astype('<i2').tobytes())
        return output.getvalue()


@lru_cache(maxsize=1)
def _piper_model(path: str):
    from piper import PiperConfig, PiperVoice

    config = PiperConfig.from_dict(json.loads(Path(f'{path}.json').read_text(encoding='utf-8-sig')))
    return PiperVoice(_speech_session(path), config)


@lru_cache(maxsize=128)
def _render_wav(text: str, model_path: str) -> bytes:
    with MODEL_LOCKS['piper'], io.BytesIO() as output:
        with wave.open(output, 'wb') as target:
            _piper_model(model_path).synthesize_wav(text, target)
        audio = output.getvalue()
        if len(audio) <= 44:
            raise ValueError('Piper returned no audio')
        return audio


def _espeak_wav(text: str) -> bytes:
    audio = subprocess.run(
        ['espeak-ng', '-v', 'ru', '-s', '165', '-b', '1', '--stdin', '--stdout'],
        input=text.encode('utf-8'), capture_output=True, check=True, timeout=5,
    ).stdout
    # The CLI writes the WAV to a pipe. Rewrite its lengths for browser decoders.
    with wave.open(io.BytesIO(audio), 'rb') as source, io.BytesIO() as fixed:
        with wave.open(fixed, 'wb') as target:
            target.setparams(source.getparams())
            target.writeframes(source.readframes(source.getnframes()))
        return fixed.getvalue()


async def synthesize(text: str, lang: str = 'ru') -> bytes:
    text = text.strip()
    if not text or len(text) > MAX_TTS_TEXT or lang != 'ru':
        raise VoiceError(f'Укажите русский текст длиной до {MAX_TTS_TEXT} символов.', 400)
    providers = provider_status()['tts']
    if not providers:
        raise VoiceError('Серверное озвучивание для выбранного языка не настроено.', 503)
    for provider in providers:
        try:
            if provider == 'supertonic':
                return await asyncio.to_thread(_supertonic_wav, text, os.environ['SUPERTONIC_MODEL_DIR'])
            if provider == 'vits':
                return await asyncio.to_thread(_vits_wav, text, os.environ['VITS_MODEL_DIR'])
            if provider == 'piper':
                return await asyncio.to_thread(_render_wav, text, os.environ['PIPER_MODEL_PATH'])
            return await asyncio.to_thread(_espeak_wav, text)
        except Exception as error:
            LOGGER.info('Speech synthesis with %s unavailable (%s)', provider, type(error).__name__)
    raise VoiceError('Провайдер озвучивания временно недоступен.', 502)


async def prewarm(extra_phrases=()) -> None:
    status = provider_status()
    jobs = []
    if 'zipformer' in status['stt']:
        jobs.append(asyncio.to_thread(_warm_model, 'zipformer', _zipformer_model, os.environ['ZIPFORMER_MODEL_PATH']))
    if 'vosk' in status['stt']:
        jobs.append(asyncio.to_thread(_warm_model, 'vosk', _vosk_model, os.environ['VOSK_MODEL_PATH']))
    if {'supertonic', 'vits', 'piper'}.intersection(status['tts']):
        jobs.extend(synthesize(phrase) for phrase in dict.fromkeys((*WARM_PHRASES, *extra_phrases)))
    for result in await asyncio.gather(*jobs, return_exceptions=True):
        if isinstance(result, Exception):
            LOGGER.info('Provider warm-up failed (%s)', type(result).__name__)


def _warm_model(provider: str, loader, model: str) -> None:
    with MODEL_LOCKS[provider]:
        loader(model)
