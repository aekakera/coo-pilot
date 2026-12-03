"""Short, grounded recommendations and commands for contest replay."""

import re
from dataclasses import dataclass

from .commands import normalize_command, parse_command, parse_number, validate_command


MIN_SCORE = .73
MUTATIONS = {"accept", "skip", "bid"}
ADVICE = {"advice", "compare_orders", "explain", "repeat", "suggest_bid"}


@dataclass(frozen=True)
class Conditions:
    min_fare: int = 0
    max_pickup_km: float | None = None
    excluded_zone: str | None = None

    def permits(self, order):
        return (order.fare is not None and order.fare > 0 and order.fare >= self.min_fare
                and (self.max_pickup_km is None or order.pickup_m is not None and order.pickup_m <= self.max_pickup_km*1000)
                and (self.excluded_zone is None or order.destination != self.excluded_zone))


def rate(order):
    if not order.fare or not order.trip_s:
        return None
    # Rate for the known trip time. Pickup is a separate observed-distance penalty.
    return order.fare*3600/max(60, order.trip_s)


def score(order):
    amount = rate(order)
    if amount is None or order.pickup_m is None:
        return 0
    return (.60*min(amount/1750, 1) + .26*max(0, 1-order.pickup_m/3500)
            + .14*min(order.fare/600, 1))


def recommendable(order, conditions):
    return conditions.permits(order) and score(order) >= MIN_SCORE


def ranked(orders, conditions):
    return sorted((order for order in orders if conditions.permits(order)), key=lambda o: (-score(o), o.id))


def plural(value, one, few, many):
    if 11 <= value % 100 <= 14:
        return many
    suffix = value % 10
    return one if suffix == 1 else few if 2 <= suffix <= 4 else many


def rubles(value):
    if value is None:
        return "цена неизвестна"
    return f"{value} {plural(value, 'рубль', 'рубля', 'рублей')}"


def reason_for(order):
    if order.pickup_m is not None and order.pickup_m < 1000:
        return f"подача {order.pickup_m} {plural(order.pickup_m, 'метр', 'метра', 'метров')}"
    if order.trip_s:
        minutes = max(1, round(order.trip_s/60))
        return f"поездка около {minutes} {plural(minutes, 'минуты', 'минут', 'минут')}"
    if order.pickup_m is not None:
        return f"подача {order.pickup_m} {plural(order.pickup_m, 'метр', 'метра', 'метров')}"
    return "без оценки подачи"


def short_order(order):
    return f"{rubles(order.fare)}, {reason_for(order)}."


def classify(transcript):
    raw = re.sub(r"^\s*(?:копилот|помощник)[,:]?\s+", "", transcript.strip(), flags=re.IGNORECASE)
    raw = re.sub(r"^(?:(?:а|ну|да|ладно|хорошо|тогда)[,:]?\s+)+", "", raw, flags=re.IGNORECASE)
    text = normalize_command(raw)
    if re.fullmatch(r"(?:(?:это|его|этот заказ) )?(?:(?:стоит|можно|лучше|есть смысл) (?:брать|взять|принимать)|брать ли|выгодно ли)(?: (?:этот )?заказ| его)?", text):
        return {"action": "advice"}
    if re.fullmatch(r"(?:какую ставку (?:дать|поставить|посоветуешь)|посоветуй ставку|по какой цене брать|сколько поставить)", text):
        return {"action": "suggest_bid"}
    if re.fullmatch(r"(?:(?:все|оба) )?(?:ограничения|фильтры) (?:отмени|отключи|убери)", text):
        return {"action": "reset_filters"}
    if re.fullmatch(r"(?:отмени|убери|сними|сбрось|отключи) (?:все )?(?:условия|ограничение|лимит)", text):
        return {"action": "reset_filters"}
    if re.fullmatch(r"(?:отмени|убери|сними|отключи) (?:лимит|фильтр|ограничение) (?:по цене|цены)", text):
        return {"action": "clear_fare"}
    if re.fullmatch(r"(?:отмени|убери|сними|отключи) (?:лимит|фильтр|ограничение) (?:по подаче|подачи)", text):
        return {"action": "clear_pickup"}
    if re.fullmatch(r"(?:да )?(?:забирай|взяли|заберем)(?: этот заказ| заказ| его)?", text):
        return {"action": "advice" if "?" in raw else "accept"}
    changed = re.fullmatch(r"(?:измени|поменяй|подними|увеличь|снизь|уменьши) (?:мою |цену |ставку |цену заказа |ставку заказа )?(?:до|на) (.+)", text)
    if changed:
        amount = parse_number(changed[1])
        parsed = validate_command({"action": "bid", "value": amount})
        if parsed and "?" not in raw:
            relative = bool(re.fullmatch(r"(?:подними|увеличь|снизь|уменьши) (?:цену |ставку )?на .+", text))
            if relative:
                parsed["delta"] = -parsed["value"] if text.startswith(("снизь", "уменьши")) else parsed["value"]
            return parsed
        return {"action": "suggest_bid"} if "?" in raw else None
    command = parse_command(raw)
    courteous_request = re.match(r"^можешь (?:принять|взять|отклонить|пропустить|поставить) ", text)
    if command and command["action"] in MUTATIONS and (
        ("?" in raw and not courteous_request) or text.startswith(("можно ", "стоит ", "как "))
    ):
        return {"action": "suggest_bid" if command["action"] == "bid" else "advice"}
    return command
