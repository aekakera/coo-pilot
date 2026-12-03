"""Synthetic, editable simulation with a clock independent of archived shifts."""

import json
import math
import random
import time
from collections import deque
from dataclasses import asdict, dataclass, fields
from uuid import uuid4


class SceneError(ValueError):
    pass


PARAMETERS = {
    'arrival_min_s': (1, 120), 'arrival_max_s': (1, 120), 'offer_ttl_s': (5, 600),
    'trip_s': (1, 600), 'duration_s': (60, 3600), 'max_offers': (1, 12),
}
ORDER_VALUES = {
    'id': (1, 9999), 'price': (1, 100000), 'pickup_m': (0, 100000),
    'distance_m': (1, 500000), 'route_s': (60, 18000), 'at_s': (0, 3599),
}
COORDINATES = {'pickup_lat': 90, 'pickup_lon': 180, 'destination_lat': 90, 'destination_lon': 180}


def integer(data, key, limits):
    value = data.get(key)
    low, high = limits
    if type(value) is not int or not low <= value <= high:
        raise SceneError(f'{key}: введите целое число от {low} до {high}.')
    return value


@dataclass(frozen=True)
class OfferTemplate:
    id: int
    pickup: str
    destination: str
    price: int
    pickup_m: int
    distance_m: int
    route_s: int
    at_s: int | None = None
    pickup_lat: float | None = None
    pickup_lon: float | None = None
    destination_lat: float | None = None
    destination_lon: float | None = None

    @classmethod
    def parse(cls, raw):
        if not isinstance(raw, dict) or set(raw) - {f.name for f in fields(cls)}:
            raise SceneError('Проверьте поля заказа.')
        addresses = {}
        for key in ('pickup', 'destination'):
            value = raw.get(key)
            if not isinstance(value, str) or not 1 <= len(value.strip()) <= 60:
                raise SceneError(f'{key}: укажите от 1 до 60 символов.')
            addresses[key] = ' '.join(value.split())
        numbers = {key: integer(raw, key, limits) for key, limits in ORDER_VALUES.items()
                   if key != 'at_s' or raw.get(key) is not None}
        points = {}
        for key, limit in COORDINATES.items():
            value = raw.get(key)
            if value is not None and (type(value) not in (int, float) or not -limit <= value <= limit):
                raise SceneError(f'{key}: проверьте координаты.')
            points[key] = value
        for endpoint in ('pickup', 'destination'):
            if (points[f'{endpoint}_lat'] is None) != (points[f'{endpoint}_lon'] is None):
                raise SceneError('Укажите широту и долготу точки или оставьте обе пустыми.')
        return cls(**addresses, **numbers, **points)


@dataclass(frozen=True)
class Scene:
    arrival_min_s: int = 3
    arrival_max_s: int = 10
    offer_ttl_s: int = 50
    trip_s: int = 60
    duration_s: int = 600
    max_offers: int = 5
    automatic_replies: bool = False
    orders: tuple[OfferTemplate, ...] = (
        OfferTemplate(1, 'Зона 12', 'Зона 18', 540, 450, 1800, 600, pickup_lat=62.027, pickup_lon=129.733,
                      destination_lat=62.037, destination_lon=129.747),
        OfferTemplate(2, 'Зона 14', 'Зона 17', 690, 1300, 4200, 900, pickup_lat=62.029, pickup_lon=129.727,
                      destination_lat=62.004, destination_lon=129.713),
        OfferTemplate(3, 'Зона 11', 'Зона 16', 480, 300, 2400, 540, pickup_lat=62.023, pickup_lon=129.752,
                      destination_lat=62.031, destination_lon=129.716),
    )

    def export(self):
        return asdict(self) | {'orders': [asdict(order) for order in self.orders]}

    @classmethod
    def parse(cls, raw):
        if set(raw) - {f.name for f in fields(cls)}:
            raise SceneError('Проверьте поля учебного сценария.')
        config = {key: integer(raw, key, limits) for key, limits in PARAMETERS.items()}
        if config['arrival_min_s'] > config['arrival_max_s']:
            raise SceneError('Минимальный интервал должен быть меньше максимального или равен ему.')
        automatic = raw.get('automatic_replies')
        orders = raw.get('orders')
        if type(automatic) is not bool or not isinstance(orders, list) or len(orders) > 24:
            raise SceneError('Укажите настройку реплик и до 24 событий заказов.')
        templates = tuple(OfferTemplate.parse(order) for order in orders)
        if len({order.id for order in templates}) != len(templates):
            raise SceneError('Номера событий заказов должны различаться.')
        if any(order.at_s is not None and order.at_s >= config['duration_s'] for order in templates):
            raise SceneError('Событие должно произойти до конца симуляции.')
        return cls(**config, automatic_replies=automatic, orders=templates)


BASE_SCENE = Scene()


def scene_changes(scene):
    original, edited = BASE_SCENE.export(), scene.export()
    changes = {key: {'было': original[key], 'стало': value} for key, value in edited.items()
               if key != 'orders' and original[key] != value}
    originals = {event['id']: event for event in original['orders']}
    current = {event['id']: event for event in edited['orders']}
    for key in sorted(originals.keys() | current.keys()):
        old, new = originals.get(key), current.get(key)
        if old is None or new is None:
            changes[f'orders[{key}]'] = {'было': old, 'стало': new}
        elif old != new:
            for name in new:
                if old[name] != new[name]:
                    changes[f'orders[{key}].{name}'] = {'было': old[name], 'стало': new[name]}
    return changes


class SceneRun:
    def __init__(self, *, clock=time.monotonic, rng=None):
        self.config = BASE_SCENE
        self.revision = 0
        self.clock = clock
        self.rng = rng if rng is not None else random.Random()
        self.run_id = uuid4().hex
        self.started_at = None
        self.paused_at = None
        self.stopped_elapsed = None
        self.next_arrival = None
        self.fired_events = set()
        self.observed_events = set()
        self.offers = {}
        self.trip = None
        self.last_trip = None
        self.completed = 0
        self.earnings = 0
        self.completed_distance_m = 0
        self.pending = {}
        self.spoken = deque(maxlen=50)
        self.last_auto = -math.inf
        self.dialogue = deque(maxlen=3)
        self.chat = deque(maxlen=36)

    def start(self):
        self.tick()
        if self.paused:
            self.resume()
            return
        if self.trip is not None or self.running:
            raise SceneError('Симуляция уже идёт.')
        self.reset(start=True)

    def pause(self):
        self.tick()
        if self.paused:
            return
        if not self.running and self.trip is None:
            raise SceneError('Сначала запустите симуляцию.')
        self.paused_at = self.clock()
        self.pending = {key: item for key, item in self.pending.items() if not item['automatic']}

    def resume(self):
        if not self.paused:
            raise SceneError('Пауза уже снята.')
        if self.elapsed() >= self.config.duration_s and self.trip is None:
            raise SceneError('Длительность сцены истекла. Увеличьте её или перезапустите прогон.')
        self.started_at += self.clock() - self.paused_at
        self.paused_at = None
        self.tick()

    def stop(self):
        self.tick()
        if self.started_at is None:
            raise SceneError('Сначала запустите симуляцию.')
        self.stopped_elapsed = self.elapsed()
        self.paused_at = None
        self.offers.clear()
        self.trip = None
        self.pending.clear()

    def reset(self, *, start=False):
        config, revision = self.config, self.revision
        self.__init__(clock=self.clock, rng=self.rng)
        self.config, self.revision = config, revision
        if start:
            self.started_at = self.clock()
            self.next_arrival = self.interval()
            self.tick()

    def elapsed(self):
        if self.stopped_elapsed is not None:
            return self.stopped_elapsed
        if self.started_at is None:
            return 0
        return (self.paused_at if self.paused else self.clock()) - self.started_at

    @property
    def paused(self):
        return self.paused_at is not None

    @property
    def running(self):
        return (self.started_at is not None and not self.paused and self.stopped_elapsed is None
                and self.elapsed() < self.config.duration_s)

    def interval(self):
        return self.rng.uniform(self.config.arrival_min_s, self.config.arrival_max_s)

    def update(self, revision, raw, *, trigger_event_id=None):
        if revision != self.revision:
            raise SceneError('Сцену уже изменили. Загрузите текущую версию.')
        updated = Scene.parse(raw)
        self.tick()
        template = self._event_to_trigger(updated, trigger_event_id) if trigger_event_id is not None else None
        if (updated.arrival_min_s, updated.arrival_max_s) != (self.config.arrival_min_s, self.config.arrival_max_s):
            self.next_arrival = self.elapsed() + self.rng.uniform(updated.arrival_min_s, updated.arrival_max_s)
        self.config = updated
        event_ids = {order.id for order in updated.orders}
        self.fired_events.intersection_update(event_ids)
        self.observed_events.intersection_update(event_ids)
        self.revision += 1
        if not updated.automatic_replies:
            self.pending = {key: item for key, item in self.pending.items() if not item['automatic']}
        offer_id = self.add_offer(template, self.elapsed()) if template is not None else None
        self.tick()
        return offer_id

    def add_offer(self, template, created):
        offer_id = uuid4().hex
        self.offers[offer_id] = (template.id, created)
        self.observed_events.add(template.id)
        return offer_id

    def trigger(self, event_id):
        self.tick()
        template = self._event_to_trigger(self.config, event_id)
        return self.add_offer(template, self.elapsed())

    def _event_to_trigger(self, config, event_id):
        now = self.elapsed()
        if not self.running or now >= config.duration_s:
            raise SceneError('Сначала запустите симуляцию.')
        templates = {order.id: order for order in config.orders}
        template = templates.get(event_id)
        if template is None:
            raise SceneError('Событие больше недоступно.')
        retained = sum(template_id in templates and created + config.offer_ttl_s > now
                       for template_id, created in self.offers.values())
        if retained >= config.max_offers:
            raise SceneError('Лента заполнена. Дождитесь окончания срока заказа или увеличьте лимит.')
        return template

    def tick(self):
        now = self.elapsed()
        if self.trip and self.trip['ends_at_s'] <= now:
            self.completed += 1
            self.earnings += self.trip['order']['price']
            self.completed_distance_m += self.trip['order']['pickup_m'] + self.trip['order']['distance_m']
            self.last_trip, self.trip = self.trip, None
        self.pending = {key: item for key, item in self.pending.items() if item['valid_until'] > self.clock()}
        if not self.running and not self.paused:
            self.offers.clear()
            return
        templates = {order.id: order for order in self.config.orders}
        self.offers = {key: (event_id, created) for key, (event_id, created) in self.offers.items()
                       if event_id in templates}
        self.offers = dict(list(self.offers.items())[-self.config.max_offers:])
        if self.paused:
            self.expire_offers(now)
            return
        events = []
        for template in templates.values():
            if template.at_s is None:
                continue
            if template.id not in self.fired_events and template.at_s <= now:
                self.fired_events.add(template.id)
                events.append((template.at_s, template))
        random_orders = [template for template in templates.values() if template.at_s is None]
        while self.next_arrival is not None and self.next_arrival <= now:
            if random_orders:
                events.append((self.next_arrival, self.rng.choice(random_orders)))
            self.next_arrival += self.interval()
        recent_offers = []
        for at, template in sorted(events, key=lambda event: (event[0], event[1].id)):
            self.expire_offers(at)
            if len(self.offers) < self.config.max_offers:
                order_id = self.add_offer(template, at)
                if now - at < 10:
                    recent_offers.append(order_id)
        self.expire_offers(now)
        newest = next((order_id for order_id in reversed(recent_offers) if order_id in self.offers), None)
        if newest and self.config.automatic_replies and now - self.last_auto >= 25:
            self.last_auto = now
            self.say('Новый заказ в ленте.', automatic=True, required_orders=(newest,))

    def expire_offers(self, at):
        self.offers = {key: value for key, value in self.offers.items() if value[1] + self.config.offer_ttl_s > at}

    def automatic_replies(self, enabled):
        self.update(self.revision, self.config.export() | {'automatic_replies': enabled})

    def visible(self, cost_per_km):
        templates = {order.id: order for order in self.config.orders}
        offers = []
        for key, (template_id, created) in self.offers.items():
            order = asdict(templates[template_id])
            del order['at_s']
            total_m = order['pickup_m'] + order['distance_m']
            pickup_s = round(order['pickup_m'] * 0.12)
            estimate_s = order['route_s'] + pickup_s
            profit = round(order['price'] - total_m * cost_per_km / 1000)
            offers.append(order | {'order_id': key, 'remaining_s': max(0, math.ceil(created + self.config.offer_ttl_s - self.elapsed())),
                                   'pickup_s': pickup_s, 'profit': profit, 'profit_hour': round(profit * 3600 / estimate_s),
                                   'profit_km': round(profit * 1000 / total_m, 1)})
        return sorted(offers, key=lambda offer: (-offer['profit_hour'], offer['pickup_m']))

    def accept(self, order_id, cost_per_km):
        self.tick()
        if self.trip:
            raise SceneError('Сначала завершите текущую поездку.')
        if not self.running:
            raise SceneError('Сначала запустите симуляцию.')
        order = next((offer for offer in self.visible(cost_per_km) if offer['order_id'] == order_id), None)
        if order is None or order['remaining_s'] <= 0:
            raise SceneError('Заказ уже недоступен.')
        started = self.elapsed()
        self.trip = {'order': order, 'started_at_s': started, 'ends_at_s': started + self.config.trip_s}
        del self.offers[order_id]
        self.pending = {key: item for key, item in self.pending.items() if not item['automatic']}

    def decline(self, order_id):
        self.tick()
        if not self.running:
            raise SceneError('Сначала запустите симуляцию.')
        if order_id not in self.offers:
            raise SceneError('Заказ уже недоступен.')
        del self.offers[order_id]

    def say(self, text, *, automatic=False, required_orders=()):
        key = 'scene-' + uuid4().hex
        speech = {'id': key, 'text': text, 'order_id': None, 'action': 'info', 'expires_at': None}
        self.pending[key] = {'speech': speech, 'valid_until': self.clock() + (10 if automatic else 30),
                             'automatic': automatic, 'orders': required_orders, 'revision': self.revision}
        return speech

    def speech_valid(self, item):
        return self.clock() < item['valid_until'] and (not item['orders'] or (
            item['revision'] == self.revision and all(order_id in self.offers for order_id in item['orders'])
        ))

    def check_speech(self, key):
        self.tick()
        item = self.pending.get(key)
        return item is not None and self.speech_valid(item)

    def start_speech(self, key, at):
        if not self.check_speech(key):
            return False
        self.spoken.append(self.pending.pop(key)['speech'] | {'real_ts': at})
        return True

    def answer(self, action, cost_per_km, order_id=None):
        self.tick()
        if action in ('compare_orders', 'explain', 'repeat'):
            offers = [row for row in self.visible(cost_per_km) if row['remaining_s'] > 0]
            if action != 'compare_orders' and order_id is not None:
                offers = [row for row in offers if row['order_id'] == order_id]
                if not offers:
                    return 'Заказ уже недоступен.', ()
            if not offers:
                return 'Сейчас доступных заказов нет.', ()
            selected = offers[:2] if action == 'compare_orders' else offers[:1]
            best, *other = selected
            result = f"Заказ {best['pickup']} → {best['destination']}: {best['price']} ₽, оценка {best['profit_hour']} ₽ в час."
            if other:
                result += f" Следующий: {other[0]['profit_hour']} ₽ в час."
            return result[:180], tuple(row['order_id'] for row in selected)
        if action in ('earnings', 'shift_review'):
            return f'Поездок завершено {self.completed}. Выручка {self.earnings} ₽.', ()
        return 'В учебной смене можно сравнить заказы или спросить о выручке.', ()

    def command(self, text, intent, answer, order_id, cost_per_km):
        action = intent['action'] if intent else None
        selection = (intent or {}).get('order_id') or order_id
        required_orders = ()
        if action == 'accept':
            self.tick()
            offers = self.visible(cost_per_km)
            selection = selection or (offers[0]['order_id'] if offers else None)
            try:
                self.accept(selection, cost_per_km)
                answer = 'Заказ принят. Учебная поездка началась.'
            except SceneError as error:
                answer = str(error)
        elif action:
            answer, required_orders = self.answer(action, cost_per_km, selection)
        self.chat.append({'speaker': 'driver', 'text': text})
        self.chat.append({'speaker': 'assistant', 'text': answer})
        return {'text': answer, 'speech': self.say(answer, required_orders=required_orders), 'scene': self.project(cost_per_km)}

    def project(self, cost_per_km):
        self.tick()
        trip = self.trip | {'remaining_s': max(0, math.ceil(self.trip['ends_at_s'] - self.elapsed()))} if self.trip else None
        return {'demo': True, 'run_id': self.run_id, 'running': self.running, 'paused': self.paused,
                'stopped': self.stopped_elapsed is not None, 'elapsed_s': int(self.elapsed()),
                'offers': self.visible(cost_per_km), 'trip': trip, 'last_trip': self.last_trip,
                'completed': self.completed, 'earnings': self.earnings, 'chat': list(self.chat),
                'automatic_replies': self.config.automatic_replies,
                'speech': [item['speech'] for item in self.pending.values() if item['automatic'] and self.speech_valid(item)]}

    def editor(self, cost_per_km):
        return {'revision': self.revision, 'config': self.config.export(), 'baseline': BASE_SCENE.export(),
                'prompt': self.prompt(), 'scene': self.project(cost_per_km)}

    def prompt(self):
        changes = scene_changes(self.config)
        if not changes:
            return ''
        return ('Обнови учебный сценарий Drive Copilot по изменениям ниже. '
                'Ключ orders[ID] обозначает событие заказа с таким ID. null в значении «стало» удаляет событие. '
                'Применяй новые значения и проверь запуск, появление заказов и завершение поездки.\n\n'
                + json.dumps(changes, ensure_ascii=False, indent=2))
