"""Replay-scoped expense entries and maintenance reminders."""

import hmac
import json
from decimal import Decimal
from hashlib import sha256

EXPENSE_FIELDS = ("fuel", "other", "commission", "depreciation", "repair")
EMPTY_EXPENSE = dict.fromkeys(EXPENSE_FIELDS)


class FinanceError(ValueError):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


def expense_scope(replay):
    return replay.session_id, replay.shift["dataset"], replay.shift["driver_id"]


def observed_time(replay):
    return replay.now.isoformat(sep=" ", timespec="microseconds")


def storage_scope(db, replay):
    nonce = bytes.fromhex(db.execute("SELECT nonce FROM finance_metadata WHERE id=1").fetchone()["nonce"])
    scope = "\0".join(("expenses-v1", *expense_scope(replay))).encode("utf-8")
    return hmac.new(nonce, scope, sha256).hexdigest()


def verify_storage_scope(db, replay, expected):
    if expected is not None and not hmac.compare_digest(expected, storage_scope(db, replay)):
        raise FinanceError(409, "Хранилище расходов изменилось. Откройте отчёт заново.")


def minor_units(amount):
    value = Decimal(str(amount))
    cents = value * 100
    if not value.is_finite() or not 0 <= value <= 100000 or cents != cents.to_integral_value():
        raise FinanceError(422, "Проверьте сумму расходов. Допустимо до 100 000 ₽ с копейками.")
    return int(cents)


def rubles(cents):
    if cents is None:
        return None
    return cents // 100 if cents % 100 == 0 else cents / 100


def expense_report_data(replay, since):
    """Return expenses in kopecks, including only entries observed by this replay time."""
    scope = expense_scope(replay)
    today = replay.now.date().isoformat()
    with replay.store.connect() as db:
        db.execute("BEGIN")
        # Older clients saved a date only. Its entries are observable after that day ends.
        legacy = db.execute(
            """SELECT day, fuel*100 AS fuel, other*100 AS other FROM driver_expenses
               WHERE session_id=? AND dataset=? AND driver_id=? AND day>=? AND day<?""",
            (*scope, since, today),
        )
        values = {row["day"]: EMPTY_EXPENSE | {"fuel": row["fuel"], "other": row["other"]} for row in legacy}
        revision = 0
        rows = db.execute(
            """SELECT * FROM (
                   SELECT *, ROW_NUMBER() OVER (PARTITION BY day ORDER BY observed_at DESC, revision DESC) AS position
                   FROM driver_expense_versions
                   WHERE session_id=? AND dataset=? AND driver_id=? AND day BETWEEN ? AND ? AND observed_at<=?
               ) WHERE position=1""",
            (*scope, since, today, observed_time(replay)),
        )
        for row in rows:
            amounts = {key: row[key] for key in EXPENSE_FIELDS}
            values[row["day"]] = amounts
            if row["day"] == today:
                revision = row["revision"]
        return storage_scope(db, replay), revision, {
            day: amounts for day, amounts in values.items() if any(value is not None for value in amounts.values())
        }


def write_expense(replay, patch, *, operation_id=None, expected_revision=None, scope_key=None):
    try:
        changes = {key: minor_units(amount) if amount is not None else None for key, amount in patch.items()}
    except ArithmeticError as error:
        raise FinanceError(422, "Проверьте сумму расходов.") from error
    scope = expense_scope(replay)
    today = replay.now.date().isoformat()
    now = observed_time(replay)
    operation_hash = None
    if operation_id:
        payload = json.dumps([replay.shift["shift_id"], today, expected_revision, changes], sort_keys=True)
        operation_hash = sha256(payload.encode("utf-8")).hexdigest()
    with replay.store.connect() as db:
        db.execute("BEGIN IMMEDIATE")
        verify_storage_scope(db, replay, scope_key)
        if operation_id:
            original = db.execute(
                """SELECT operation_hash, observed_at FROM driver_expense_versions
                   WHERE session_id=? AND dataset=? AND driver_id=? AND operation_id=?""", (*scope, operation_id),
            ).fetchone()
            if original:
                if original["operation_hash"] != operation_hash:
                    raise FinanceError(409, "Эта запись уже отправлена с другими суммами. Откройте отчёт заново.")
                if original["observed_at"] > now:
                    raise FinanceError(409, "Эта запись относится к более позднему моменту смены.")
                return
        current = db.execute(
            """SELECT * FROM driver_expense_versions WHERE session_id=? AND dataset=? AND driver_id=? AND day=?
               AND observed_at<=? ORDER BY observed_at DESC, revision DESC LIMIT 1""", (*scope, today, now),
        ).fetchone()
        revision = current["revision"] if current else 0
        if expected_revision is not None and expected_revision != revision:
            raise FinanceError(409, "Расходы уже изменились. Откройте отчёт заново.")
        previous = {key: current[key] for key in EXPENSE_FIELDS} if current else EMPTY_EXPENSE
        amounts = previous | changes
        if amounts == previous and operation_id is None:
            return
        next_revision = db.execute(
            """SELECT COALESCE(MAX(revision), 0)+1 FROM driver_expense_versions
               WHERE session_id=? AND dataset=? AND driver_id=? AND day=?""", (*scope, today),
        ).fetchone()[0]
        db.execute(
            """INSERT INTO driver_expense_versions
                 (session_id, dataset, driver_id, day, observed_at, revision, fuel, other, commission,
                  depreciation, repair, operation_id, operation_hash)
               VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            (*scope, today, now, next_revision, *(amounts[key] for key in EXPENSE_FIELDS), operation_id, operation_hash),
        )


def save_expense(replay, fuel, other):
    """Original local Android replay interface."""
    write_expense(replay, {"fuel": fuel, "other": other})


def maintenance(replay):
    today = replay.now.date().isoformat()
    now = observed_time(replay)
    with replay.store.connect() as db:
        entries = db.execute(
            """SELECT id, kind, due_day,
                   CASE
                       WHEN completed_at<=? THEN 'done'
                       WHEN due_day<? THEN 'overdue'
                       WHEN due_day=? THEN 'due'
                       ELSE 'scheduled'
                   END AS status FROM driver_maintenance
               WHERE session_id=? AND dataset=? AND driver_id=? AND created_at<=?
               ORDER BY status='done', due_day, id""", (now, today, today, *expense_scope(replay), now),
        )
        return [dict(row) for row in entries]


def add_maintenance(replay, identifier, kind, due_day, *, scope_key=None):
    scope = expense_scope(replay)
    due = due_day.isoformat()
    with replay.store.connect() as db:
        db.execute("BEGIN IMMEDIATE")
        verify_storage_scope(db, replay, scope_key)
        previous = db.execute(
            """SELECT kind, due_day FROM driver_maintenance
               WHERE session_id=? AND dataset=? AND driver_id=? AND id=?""", (*scope, identifier),
        ).fetchone()
        if previous is None:
            db.execute(
                """INSERT INTO driver_maintenance
                     (session_id, dataset, driver_id, id, kind, due_day, created_at)
                   VALUES (?,?,?,?,?,?,?)""",
                (*scope, identifier, kind, due, observed_time(replay)),
            )
        elif (previous["kind"], previous["due_day"]) != (kind, due):
            raise FinanceError(409, "Напоминание уже создано с другими данными. Обновите список.")


def complete_maintenance(replay, identifier, *, scope_key=None):
    now = observed_time(replay)
    scope = expense_scope(replay)
    with replay.store.connect() as db:
        db.execute("BEGIN IMMEDIATE")
        verify_storage_scope(db, replay, scope_key)
        row = db.execute(
            """SELECT completed_at FROM driver_maintenance
               WHERE session_id=? AND dataset=? AND driver_id=? AND id=? AND created_at<=?""",
            (*scope, identifier, now),
        ).fetchone()
        if not row:
            raise FinanceError(404, "Напоминание недоступно. Обновите список.")
        if row["completed_at"] is None or row["completed_at"] > now:
            db.execute(
                """UPDATE driver_maintenance SET completed_at=?
                   WHERE session_id=? AND dataset=? AND driver_id=? AND id=?""",
                (now, *scope, identifier),
            )
