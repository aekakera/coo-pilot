"""Explainable order and bid evaluation using observations available at replay time."""

import json
import math
import os
from dataclasses import asdict, dataclass, field
from pathlib import Path

from .data import ROOT


@dataclass
class Profile:
    min_fare: int = 0
    max_pickup_km: float | None = None
    excluded_zones: list[str] = field(default_factory=list)
    cost_per_km: float = 14
    earnings_goal: int = 3000
    stt_provider: str = "auto"

    def export(self):
        return asdict(self)


def clamp(value):
    return max(0.0, min(1.0, value))


class Rules:
    def __init__(self, path=None):
        default_path = ROOT / "config" / "rules.json"
        self.config = json.loads(default_path.read_text(encoding="utf-8-sig"))
        override = path or os.getenv("DRIVE_RULES_PATH")
        if override:
            changes = json.loads(Path(override).read_text(encoding="utf-8-sig"))
            self.config.update({k: v for k, v in changes.items() if k != "weights"})
            self.config["weights"].update(changes.get("weights", {}))
        for key, value in self.config.items():
            if key != "weights" and (not isinstance(value, (int, float)) or not math.isfinite(value) or value <= 0):
                raise ValueError(f"Некорректное значение в конфигурации правил: {key}.")
        weights = self.config["weights"]
        if not all(math.isfinite(w) and w >= 0 for w in weights.values()) or not sum(weights.values()):
            raise ValueError("Веса оценки должны быть неотрицательными с положительной суммой.")

    def bid(self, order, price, source, evidence):
        # Quote only amounts near the passenger/reference fare and supported by a populated band.
        baseline = order["passenger_price"] or price
        upper = min(baseline * self.config["bid_max_markup"], max(price, order["recommended_price"] or price))
        step = max(10, math.ceil((upper - price) / 250) * 10)
        candidates = {price, *range((price + step - 1) // step * step, int(upper) + 1, step)}
        zone = order["from_zone"]
        min_samples = self.config["bid_min_samples"]
        prior_n = self.config["bid_prior_strength"]
        chosen = None
        for amount in sorted(candidates):
            band = int(amount / baseline * 20 + 0.5)
            n, wins = evidence.get((source, zone, band), (0, 0))
            global_n, global_wins = evidence.get((source, None, band), (0, 0))
            if n < min_samples:
                n, wins = global_n, global_wins
            if n < min_samples:
                continue
            probability = (wins + prior_n * 0.5) / (n + prior_n)
            value = probability * amount
            if chosen is None or value > chosen[0]:
                chosen = value, amount, round(probability, 3)
        # Raising the price requires evidence at the starting price too.
        start_band = int(price / baseline * 20 + 0.5)
        if chosen is None or evidence.get((source, None, start_band), (0, 0))[0] < min_samples:
            return price, None
        return chosen[1], chosen[2]

    def assess(self, order, *, pickup, source, price, profile, now, demand, evidence, expires=None):
        price = price if price is not None else order["passenger_price"]
        if not price or not order["trip_duration_s"] or not order["trip_distance_m"]:
            return None
        ride_km = order["trip_distance_m"] / 1000
        pickup_km = (pickup or 0) / 1000
        road_km = pickup_km * self.config["pickup_road_factor"]
        total_km = ride_km + road_km
        seconds = order["trip_duration_s"] + 3600 * road_km / self.config["pickup_kmh"]
        cost = total_km * profile.cost_per_km
        net = price - cost
        net_hour = round(net * 3600 / max(seconds, 60))
        net_km = round(net / max(total_km, 0.5), 1)
        relative = price / (order["recommended_price"] or price)
        destination = demand.get(order["to_zone"], {})
        volume = destination.get("orders")
        drivers = destination.get("drivers_in_feed")
        volume = destination.get("average_orders") if volume is None else volume
        demand_score = (clamp((volume / max(drivers, 1)) / 2) if drivers is not None else clamp(volume / 20)) if volume is not None else 0.5
        commute = self.config["commute_income_multiplier"] if now.hour in {7, 8, 9, 17, 18, 19} else 1
        features = {
            "net_hour": clamp(net_hour / (self.config["net_hour_reference"] * commute)),
            "net_km": clamp(net_km / self.config["net_km_reference"]),
            "relative_price": clamp((relative - 0.65) / 0.55),
            "pickup": clamp(1 - pickup_km / 6) if pickup is not None else 0,
            "demand": demand_score,
            "fare": clamp(price / 700),
            "duration": clamp(1 - abs(seconds - 950) / 2300),
        }
        weights = self.config["weights"]
        score = round(100 * sum(v * weights[k] for k, v in features.items()) / sum(weights.values()))
        failures = []
        if price < profile.min_fare:
            failures.append("Цена ниже фильтра")
        if pickup is None:
            failures.append("Расстояние до подачи неизвестно")
        elif profile.max_pickup_km is not None and pickup_km > profile.max_pickup_km:
            failures.append("Подача дальше фильтра")
        if order["to_zone"] in profile.excluded_zones:
            failures.append("Зона назначения исключена")
        if ride_km > 100 or not 60 <= order["trip_duration_s"] <= 10800:
            failures.append("Нетипичные параметры поездки")
        if net <= 0:
            failures.append("Расчётные расходы покрывают цену")
        reasons = failures or [
            f"{net_hour} ₽/ч после расходов",
            f"Подача {pickup_km:g} км",
            "Высокий спрос в зоне назначения" if demand_score >= 0.7 else f"Около {round(cost)} ₽ расходов",
        ]
        bid, probability = self.bid(order, price, source, evidence)
        return {
            **order, "price": price, "pickup_m": pickup,
            "source": source, "expires_at": expires, "score": score, "eligible": not failures,
            "reasons": reasons, "bid": bid, "bid_probability": probability,
            "net_hour": net_hour, "net_km": net_km, "estimated_cost": round(cost),
            "estimate": {
                "pickup_road_m": round(road_km * 1000),
                "duration_s": round(seconds),
                "profit": round(net),
                "cost_per_km": profile.cost_per_km,
            } if pickup is not None else None,
        }
