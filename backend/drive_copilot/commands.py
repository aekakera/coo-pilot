"""Parse high-frequency driver commands without a network or language model."""

import json
import math
import os
import re
from functools import lru_cache
from pathlib import Path


NUMBER_WORDS = {
    **dict.fromkeys(('ноль', 'нуля'), 0),
    **dict.fromkeys(('один', 'одна', 'одну', 'одного', 'одной'), 1),
    **dict.fromkeys(('два', 'две', 'двух'), 2),
    **dict.fromkeys(('три', 'трех'), 3),
    **dict.fromkeys(('четыре', 'четырех'), 4),
    **dict.fromkeys(('пять', 'пяти'), 5),
    **dict.fromkeys(('шесть', 'шести'), 6),
    **dict.fromkeys(('семь', 'семи'), 7),
    **dict.fromkeys(('восемь', 'восьми'), 8),
    **dict.fromkeys(('девять', 'девяти'), 9),
    'десять': 10, 'десяти': 10, 'одиннадцать': 11, 'двенадцать': 12,
    'тринадцать': 13, 'четырнадцать': 14, 'пятнадцать': 15, 'пятнадцати': 15,
    'шестнадцать': 16, 'семнадцать': 17, 'восемнадцать': 18, 'девятнадцать': 19,
    'двадцать': 20, 'двадцати': 20, 'тридцать': 30, 'тридцати': 30,
    'сорок': 40, 'пятьдесят': 50, 'шестьдесят': 60, 'семьдесят': 70,
    'восемьдесят': 80, 'девяносто': 90, 'сто': 100, 'ста': 100,
    'двести': 200, 'двухсот': 200, 'триста': 300, 'трехсот': 300,
    'четыреста': 400, 'четырехсот': 400, 'пятьсот': 500, 'пятисот': 500,
    'шестьсот': 600, 'семьсот': 700, 'восемьсот': 800, 'девятьсот': 900,
    'тысяча': 1000, 'тысячи': 1000, 'тысяч': 1000, 'тысячу': 1000,
}

ACTION_LIMITS = {
    'bid': (1, 100_000, True), 'min_fare': (0, 100_000, True),
    'max_pickup_km': (0.1, 500, False), 'mute': (1, 720, True),
}
SIMPLE_ACTIONS = {'accept', 'skip', 'reset_filters', 'earnings', 'demand', 'repeat', 'explain', 'help'}
TARGETED_ACTIONS = {'accept', 'skip', 'bid', 'repeat', 'explain'}

SIMPLE_PATTERNS = {
    'accept': r'(?:бери|беру|взять|возьми|принять|принимай|принимаю|прими|давай возьмем)(?: (?:этот )?заказ)?',
    'skip': r'(?:пропусти(?:ть)?|пропускай|отклони(?:ть)?|отклоняй|не бери(?: этот)?)(?: (?:этот )?заказ)?|дальше',
    'reset_filters': r'(?:сбрось|сбросить|сними|снять|очисти(?:ть)?|убери|убрать|отключи(?:ть)?)(?: все)? (?:фильтры|ограничения)',
    'earnings': r'сколько(?: я)?(?: сегодня| за смену| уже)? (?:заработал(?:а)?|дохода)(?: сегодня| за смену| уже)?|покажи (?:мой )?(?:доход|заработок)(?: за смену)?',
    'demand': r'где(?: сейчас)? (?:больше(?: всего)? заказов|спрос выше|высокий спрос)|покажи (?:мне )?спрос',
    'repeat': r'(?:повтори|прочитай еще раз|озвучь еще раз)(?: (?:текущий |последний )?заказ)?|что за заказ',
    'explain': r'(?:объясни|почему рекомендуешь)(?: (?:этот )?заказ)?|почему (?:такой заказ|такая ставка|этот заказ|эта рекомендация)',
    'help': r'помощь|помоги|какие команды|что ты умеешь',
}

VALUE_PATTERNS = {
    'bid': r'(?:по)?ставь(?: ставку)?(?: на| по)? (.+)|ставка(?: в)? (.+)',
    'min_fare': r'(?:(?:только )(?:заказы )?от|цена от|минимум|не дешевле|дороже|не меньше) (.+?)(?: (?:рублей|рубля|рубль|руб|р))?',
    'max_pickup_km': r'(?:не дальше|до|максимум) (.+?) (?:километр(?:ов|а)?|км)(?: до подачи)?|(?:подача|до подачи) (?:до|не дальше|максимум) (.+?)(?: (?:километр(?:ов|а)?|км))?',
    'mute': r'(?:помолчи|пауза голоса|замолчи|не говори|выключи голос)(?: на)? (.+?)(?: (?:минут(?:ы|у)?|мин))?',
}


def normalize_command(text: str) -> str:
    normalized = text.casefold().replace('ё', 'е').replace('₽', ' рублей ')
    normalized = re.sub(r'\b(?:пожалуйста|драйв копилот|драйви)\b', ' ', normalized)
    normalized = re.sub(r'(?<=\d),(?=\d)', '.', normalized)
    normalized = re.sub(r'(?<!\d)\.|\.(?!\d)|[,!?;:]', ' ', normalized)
    return ' '.join(normalized.split())


def parse_number(text: str) -> float | None:
    text = re.sub(r'\s+(?:рублей|рубля|рубль|руб|р)$', '', text.strip())
    if re.fullmatch(r'\d+(?:\.\d+)?', text):
        return float(text)
    if text in {'полтора', 'полутора', 'полторы'}:
        return 1.5
    words = text.split()
    if not words or any(word not in NUMBER_WORDS and not word.isdecimal() for word in words):
        return None
    total = group = 0
    last = 1000
    for word in words:
        value = int(word) if word.isdecimal() else NUMBER_WORDS[word]
        if value == 1000 and not word.isdecimal():
            if total or (group == 0 and word in {'тысяч', 'тысячи'}):
                return None
            total = (group or 1) * 1000
            group, last = 0, 1000
            continue
        # Values in each group descend from hundreds through tens and units.
        scale = 100 if value >= 100 else 10 if value >= 10 else 1
        if scale >= last or (11 <= group % 100 <= 19) or (not value and len(words) > 1):
            return None
        group += value
        last = scale
    return float(total + group)


def _valid_value(action: str, value: object) -> int | float | None:
    low, high, integer = ACTION_LIMITS[action]
    if type(value) not in (int, float) or not low <= value <= high or not math.isfinite(value):
        return None
    if integer:
        return int(value) if value == int(value) else None
    return round(float(value), 3)


def validate_command(command: object) -> dict | None:
    """Treat both provider output and local phrase dictionaries as untrusted."""
    if not isinstance(command, dict):
        return None
    action = command.get('action')
    if not isinstance(action, str):
        return None
    keys = set(command)
    target = {}
    if 'order_id' in command:
        order_id = command['order_id']
        if action not in TARGETED_ACTIONS or not isinstance(order_id, str) or not 1 <= len(order_id) <= 64:
            return None
        if not re.fullmatch(r'[\w.-]+', order_id):
            return None
        keys.remove('order_id')
        target['order_id'] = order_id
    if action in SIMPLE_ACTIONS and keys == {'action'}:
        return {'action': action, **target}
    if action in ACTION_LIMITS and keys == {'action', 'value'}:
        value = _valid_value(action, command['value'])
        return {'action': action, 'value': value, **target} if value is not None else None
    if action == 'exclude_zone' and keys == {'action', 'value'}:
        value = command['value']
        if value == 'outskirts' or (type(value) is int and 0 <= value <= 100_000):
            return {'action': action, 'value': value}
    if action == 'set_filters' and keys <= {'action', 'min_fare', 'max_pickup_km'} and len(keys) > 1:
        filters = {key: _valid_value(key, command[key]) for key in keys - {'action'}}
        if all(value is not None for value in filters.values()):
            return {'action': action, **filters}
    return None


def parse_command(text: str, lang: str = 'ru') -> dict | None:
    normalized = normalize_command(text)
    if len(normalized) > 240:
        return None
    if lang in {'sah', 'mixed'} and os.getenv('SAKHA_COMMANDS_PATH'):
        phrases = load_locale_dictionary(os.environ['SAKHA_COMMANDS_PATH'])
        match = validate_command(phrases.get(normalized))
        if match:
            return match
    targeted = re.fullmatch(r'(.+?)\s+(?:на\s+)?заказ\s+((?=[\w.-]*\d)\w[\w.-]{0,63})[!?.]*', text.strip(), re.I)
    if targeted:
        action = parse_command(targeted[1], lang)
        if action:
            return validate_command({**action, 'order_id': targeted[2].rstrip('.')})
    for action, pattern in SIMPLE_PATTERNS.items():
        if re.fullmatch(pattern, normalized):
            return {'action': action}
    if normalized in {'помолчи', 'замолчи', 'выключи голос'}:
        return {'action': 'mute', 'value': 5}
    if re.fullmatch(r'(?:в область|за город)(?: я)? не (?:беру|поеду|еду)|(?:не (?:бери|беру|ехать|езжу)) (?:в область|за город)', normalized):
        return {'action': 'exclude_zone', 'value': 'outskirts'}
    excluded = re.fullmatch(r'(?:исключи|убери) зону (\d{1,5})|в зону (\d{1,5}) не (?:беру|еду)', normalized)
    if excluded:
        return {'action': 'exclude_zone', 'value': int(excluded[1] or excluded[2])}

    parts = normalized.split(' и ')
    if len(parts) == 2:
        filters = [_value_command(part) for part in parts]
        if all(filters) and {item['action'] for item in filters} == {'min_fare', 'max_pickup_km'}:
            return {'action': 'set_filters', **{item['action']: item['value'] for item in filters}}
        return None
    return _value_command(normalized)


def _value_command(text: str) -> dict | None:
    for action, pattern in VALUE_PATTERNS.items():
        matched = re.fullmatch(pattern, text)
        if matched:
            amount = next(group for group in matched.groups() if group is not None)
            return validate_command({'action': action, 'value': parse_number(amount)})
    return None


@lru_cache(maxsize=4)
def load_locale_dictionary(path: str) -> dict:
    try:
        raw = json.loads(Path(path).read_text(encoding='utf-8-sig'))
    except (OSError, ValueError):
        return {}
    if not isinstance(raw, dict):
        return {}
    return {normalize_command(key): value for key, value in raw.items()}
