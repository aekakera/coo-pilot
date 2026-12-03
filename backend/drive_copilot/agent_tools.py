"""Typed declarations presented to the model. The registry has no ambient capabilities."""

from dataclasses import dataclass
from typing import Literal

from pydantic import Field

from .agent_policy import AgentRules, OrderID, Screen, StrictInput, Zone


class Order(StrictInput):
    order_id: OrderID


class Bid(Order):
    fare: int = Field(ge=1, le=100_000)


class Navigate(StrictInput):
    screen: Screen


class DriverStatus(StrictInput):
    status: Literal["online", "offline"]


class DriverSettings(StrictInput):
    excluded_zones: list[Zone] = Field(max_length=32)


class ReportPeriod(StrictInput):
    period: Literal["day", "week", "month"]


class ScenePatch(StrictInput):
    arrival_min_s: int | None = Field(default=None, ge=1, le=120)
    arrival_max_s: int | None = Field(default=None, ge=1, le=120)
    offer_ttl_s: int | None = Field(default=None, ge=5, le=600)
    trip_s: int | None = Field(default=None, ge=1, le=600)
    duration_s: int | None = Field(default=None, ge=60, le=3600)
    max_offers: int | None = Field(default=None, ge=1, le=12)


class SceneEvent(StrictInput):
    event_id: int = Field(ge=1, le=9999)


class NewEvent(StrictInput):
    from_zone: Zone
    to_zone: Zone
    fare: int = Field(ge=1, le=100_000)
    pickup_m: int = Field(ge=0, le=100_000)
    trip_m: int = Field(ge=1, le=500_000)
    trip_s: int = Field(ge=60, le=18_000)
    at_s: int | None = Field(default=None, ge=0, le=3599)
    trigger: bool = False


def compact_schema(value):
    if isinstance(value, dict):
        return {key: compact_schema(item) for key, item in value.items() if key not in {"title", "default"}}
    if isinstance(value, list):
        return [compact_schema(item) for item in value]
    return value


@dataclass(frozen=True)
class Tool:
    label: str
    description: str
    arguments: type[StrictInput] = StrictInput
    category: str = "read"
    scope: str | None = None

    def schema(self, name):
        return {"type": "function", "function": {
            "name": name, "description": self.description,
            "parameters": compact_schema(self.arguments.model_json_schema()),
        }}


TOOLS = {
    "get_app_state": Tool("Состояние", "Текущий экран, статус водителя, поездки, симуляции и доступные действия."),
    "get_incoming_orders": Tool("Лента", "Только текущие недавние и доступные учебные заказы с идентификаторами."),
    "get_order_details": Tool("Детали заказа", "Доступные параметры конкретного заказа из ленты.", Order),
    "analyze_order": Tool("Оценка заказа", "Цена, маршрут, оценки дохода и применимость правил по конкретному заказу.", Order),
    "compare_orders": Tool("Сравнение заказов", "Сравнить доступные предложения по расчетному доходу и правилам."),
    "get_notifications": Tool("Уведомления", "Текущие уведомления и идентификаторы предлагаемых заказов."),
    "get_trip_status": Tool("Статус поездки", "Этап, оставшееся время и цена, когда они известны."),
    "get_completed_orders": Tool("История поездок", "Подтверждённые завершённые поездки, уже видимые в этом прогоне."),
    "get_financial_report": Tool("Финансы", "Рассчитанный приложением отчёт за день, 7 или 30 дней. "
                                "Для сценария доступны итоги текущей учебной смены. "
                                "null означает, что показатель не известен.", ReportPeriod),
    "get_maintenance": Tool("Обслуживание", "Проверить даты и статусы записанных напоминаний об обслуживании.",
                            scope="replay"),
    "get_route_metrics": Tool("Параметры маршрута", "Получить оценки подачи, расстояния и длительности "
                              "видимого заказа. Живых пробок этот источник не предоставляет.", Order),
    "get_road_conditions": Tool("Дорожная обстановка", "Проверить, доступны ли сведения о дорожной обстановке."),
    "get_driver_status": Tool("Статус водителя", "Состояние симуляции и итоговые показатели текущей смены."),
    "get_order_rules": Tool("Правила заказов", "Условия, установленные водителем."),
    "navigate_to_screen": Tool("Открыть раздел", "Перейти на указанный экран приложения.", Navigate, "interface"),
    "open_order": Tool("Открыть заказ", "Открыть карточку текущего заказа.", Order, "interface"),
    "open_navigation": Tool("Показать маршрут", "Показать маршрут заказа на карте приложения.", Order, "interface"),
    "accept_order": Tool("Принять заказ", "Записать принятие конкретного учебного предложения.", Order, "order"),
    "decline_order": Tool("Пропустить заказ", "Отклонить конкретное учебное предложение.", Order, "order"),
    "bid_order": Tool("Предложить цену", "Записать ставку в архивной учебной симуляции.", Bid, "order", "replay"),
    "set_driver_status": Tool("Сменить статус", "Изменить статус в учебной смене на online/offline.", DriverStatus, "simulation"),
    "start_simulation": Tool("Запустить симуляцию", "Запустить или продолжить текущий учебный сценарий.", category="simulation"),
    "pause_simulation": Tool("Приостановить симуляцию", "Приостановить часы текущего учебного сценария.", category="simulation"),
    "stop_simulation": Tool("Остановить симуляцию", "Остановить учебную смену с сохранением итогов завершённых поездок.",
                            category="simulation", scope="scene"),
    "get_scene_data": Tool("Параметры сцены", "Редакция и параметры симуляции, уже наблюдавшиеся события.", scope="scene"),
    "update_scene": Tool("Изменить сцену", "Установить указанные числовые параметры учебной сцены.", ScenePatch, "editor", "scene"),
    "create_scene_event": Tool("Создать событие", "Добавить учебный заказ с явно заданными районами и характеристиками; trigger=true публикует его сразу.",
                               NewEvent, "editor", "scene"),
    "trigger_scene_event": Tool("Запустить событие", "Опубликовать существующее событие по известному номеру.", SceneEvent, "editor", "scene"),
    "generate_scene_prompt": Tool("Скопировать промпт", "Собрать и скопировать изменения текущей учебной сцены.", category="clipboard", scope="scene"),
    "update_order_rules": Tool("Изменить правила заказов", "Изменить указанные пороги по поручению водителя; режим автономии здесь недоступен.",
                               AgentRules, "settings"),
    "update_shift_filters": Tool("Изменить фильтры смены", "Установить указанный список исключённых зон учебной смены.",
                                 DriverSettings, "settings", "replay"),
}
