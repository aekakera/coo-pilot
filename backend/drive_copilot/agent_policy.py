"""Driver-owned constraints and matching for the synthetic agent."""

from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field

Screen = Literal["shift", "orders", "history", "assistant", "profile", "scene", "editor"]
Scope = Literal["replay", "scene"]
Mode = Literal["manual", "confirm", "autonomous"]
OrderID = Annotated[str, Field(min_length=1, max_length=80, pattern=r"^[\w.-]+$")]
Zone = Annotated[str, Field(pattern=r"^(?:[0-9]{1,20}|other)$")]


class StrictInput(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, allow_inf_nan=False)


class AgentRules(StrictInput):
    min_fare: int | None = Field(default=None, ge=0, le=100_000)
    max_pickup_km: float | None = Field(default=None, gt=0, le=100)
    min_net_per_km: float | None = Field(default=None, ge=0, le=10_000)
    min_net_per_hour: float | None = Field(default=None, ge=0, le=100_000)
    max_trip_minutes: float | None = Field(default=None, gt=0, le=240)
    max_empty_km: float | None = Field(default=None, gt=0, le=100)
    preferred_zones: list[Zone] = Field(default_factory=list, max_length=32)
    auto_decline: bool = False

    def has_limits(self):
        return any((
            self.min_fare, self.max_pickup_km, self.min_net_per_km, self.min_net_per_hour,
            self.max_trip_minutes, self.max_empty_km, self.preferred_zones,
        ))

    def assess(self, order):
        """Check money in the backend and keep absent data distinct from a failed rule."""
        limits = (
            ("fare", self.min_fare, 1, True, "Цена ниже порога"),
            ("net_km", self.min_net_per_km, 1, True, "Доход за километр ниже порога"),
            ("net_hour", self.min_net_per_hour, 1, True, "Доход за час ниже порога"),
            ("pickup_m", self.max_pickup_km, 1000, False, "Дальняя подача"),
            ("trip_s", self.max_trip_minutes, 60, False, "Долгая поездка"),
            ("pickup_m", self.max_empty_km, 1000, False, "Дальний холостой пробег"),
        )
        failed, unknown = [], []
        for field, limit, scale, minimum, reason in limits:
            if limit is None:
                continue
            value = order.get(field)
            if value is None:
                unknown.append(field)
            elif (minimum and value < limit * scale) or (not minimum and value > limit * scale):
                failed.append(reason)
        if self.preferred_zones:
            zone = order.get("to_zone")
            if zone is None:
                unknown.append("to_zone")
            elif zone not in self.preferred_zones:
                failed.append("Назначение вне выбранных зон")
        if order.get("profile_eligible") is False:
            failed.append("Заказ не проходит условия смены")
        return {"eligible": not failed and not unknown, "failed": failed, "unknown": sorted(set(unknown))}
