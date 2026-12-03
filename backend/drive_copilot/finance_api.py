"""HTTP routes for the replay ledger and maintenance reminders."""

from datetime import date, datetime
from decimal import Decimal
from typing import Annotated, Literal

from fastapi import APIRouter, HTTPException, Path, Request, Response
from pydantic import UUID4, BaseModel, Field, model_validator

from . import analytics
from .data import TIME_FORMAT
from .finance_book import (
    EXPENSE_FIELDS,
    FinanceError,
    add_maintenance,
    complete_maintenance,
    maintenance,
    write_expense,
)
from .http_access import same_origin

Period = Literal["day", "week", "month"]
ExpenseAmount = Annotated[Decimal, Field(ge=0, le=100000, max_digits=8, decimal_places=2)]
ReminderID = Annotated[str, Path(pattern=r"^[a-f0-9]{32}$")]


class FinanceRequest(BaseModel, extra="forbid"):
    storage_scope: str | None = Field(default=None, pattern=r"^[a-f0-9]{64}$")


class Expenses(FinanceRequest):
    dataset: str = Field(pattern=r"^(?:demo|[0-9a-f]{32})$")
    shift_id: str = Field(min_length=1, max_length=80)
    day: date
    observed_at: str | None = Field(default=None, pattern=r"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$")
    fuel: ExpenseAmount | None = None
    other: ExpenseAmount | None = None
    commission: ExpenseAmount | None = None
    depreciation: ExpenseAmount | None = None
    repair: ExpenseAmount | None = None
    operation_id: UUID4 | None = None
    expected_revision: int | None = Field(default=None, strict=True, ge=0)

    @model_validator(mode="after")
    def validate_revision(self):
        if (self.operation_id is None) != (self.expected_revision is None):
            raise ValueError("Для повторной отправки нужны номер записи и ревизия расходов.")
        return self


class Reminder(FinanceRequest):
    kind: Literal["oil", "tires", "inspection", "other"]
    due_day: date
    operation_id: UUID4


def make_router(lock, replay_for):
    router = APIRouter(prefix="/api/analytics")

    def context(request, response):
        if not same_origin(request.headers):
            raise HTTPException(403, "Источник запроса недоступен.")
        response.headers["Cache-Control"] = "private, no-store"
        replay = replay_for(request, response)
        replay.tick()
        return replay

    @router.get("")
    def analytics_report(request: Request, response: Response, period: Period = "day"):
        with lock:
            return analytics.report(context(request, response), period)

    @router.post("/expenses")
    def update_expenses(entry: Expenses, request: Request, response: Response, period: Period = "day"):
        with lock:
            replay = context(request, response)
            if (entry.dataset, entry.shift_id, entry.day) != (
                replay.shift["dataset"], replay.shift["shift_id"], replay.now.date(),
            ):
                raise HTTPException(409, "Смена или дата изменились. Откройте расходы заново.")
            if entry.observed_at:
                try:
                    observed = datetime.strptime(entry.observed_at, TIME_FORMAT)
                except ValueError:
                    raise HTTPException(422, "Некорректное время отчёта.") from None
                if observed.date() != entry.day or observed > replay.now:
                    raise HTTPException(409, "Отчёт ещё недоступен на этом времени смены.")
            amounts = entry.model_dump(include=set(EXPENSE_FIELDS), exclude_unset=True)
            try:
                write_expense(
                    replay, amounts or {"fuel": None, "other": None},
                    operation_id=entry.operation_id.hex if entry.operation_id else None,
                    expected_revision=entry.expected_revision, scope_key=entry.storage_scope,
                )
            except FinanceError as error:
                raise HTTPException(error.status, str(error)) from None
            return analytics.report(replay, period)

    @router.get("/maintenance")
    def get_maintenance(request: Request, response: Response):
        with lock:
            return {"items": maintenance(context(request, response))}

    @router.post("/maintenance")
    def create_maintenance(entry: Reminder, request: Request, response: Response):
        with lock:
            replay = context(request, response)
            try:
                add_maintenance(replay, entry.operation_id.hex, entry.kind, entry.due_day, scope_key=entry.storage_scope)
            except FinanceError as error:
                raise HTTPException(error.status, str(error)) from None
            return {"items": maintenance(replay)}

    @router.post("/maintenance/{identifier}/complete")
    def finish_maintenance(identifier: ReminderID, request: Request, response: Response,
                           entry: FinanceRequest | None = None):
        with lock:
            replay = context(request, response)
            try:
                complete_maintenance(replay, identifier, scope_key=entry.storage_scope if entry else None)
            except FinanceError as error:
                raise HTTPException(error.status, str(error)) from None
            return {"items": maintenance(replay)}

    return router
