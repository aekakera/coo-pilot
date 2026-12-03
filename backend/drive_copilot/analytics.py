"""Driver reports calculated against the replay clock."""

from collections import defaultdict
from datetime import timedelta
from decimal import Decimal, ROUND_HALF_UP

from .data import parse_time, stamp
from .finance_book import EXPENSE_FIELDS, expense_report_data, rubles
from .finance_book import maintenance as maintenance
from .finance_book import save_expense as save_expense

PERIODS = {"day": 1, "week": 7, "month": 30}


def opportunity_zone(rows):
    candidates = [r for r in rows if (r["orders"] or 0) > 0]
    historical = not candidates
    if historical:
        candidates = [r for r in rows if r["orders"] is None and (r["average_orders"] or 0) > 0]
    if not candidates:
        return None
    comparable = not historical and all(r["drivers_in_feed"] is not None for r in candidates)
    def volume(row):
        return row["average_orders"] if historical else row["orders"]
    best = max(candidates, key=lambda r: (
        volume(r) / max(1, r["drivers_in_feed"]) if comparable else volume(r),
        volume(r),
    ))
    return {"zone": best["zone"], "orders": volume(best), "historical": historical,
            "orders_per_driver": round(volume(best) / max(1, best["drivers_in_feed"]), 1) if comparable else None,
            "slot_start": best["slot_start"] if not historical else None}


def shift_summary(replay):
    earned = sum(replay.completed.values())
    goal = replay.profile.earnings_goal
    return {"earnings": earned, "goal": goal, "remaining": max(0, goal - earned),
            "elapsed_s": int((replay.now - replay.start).total_seconds()),
            "available": replay.shift["has_bids"], "zone": opportunity_zone(replay.demand)}


def range_seconds(shifts, start, end):
    intervals = sorted((max(start, parse_time(row["shift_start"])), min(end, parse_time(row["shift_end"])))
                       for row in shifts)
    seconds, previous = 0, start
    for left, right in intervals:
        left = max(left, previous)
        if right > left:
            seconds += (right - left).total_seconds()
            previous = right
    return round(seconds)


def nullable_sum(values):
    total = 0
    for value in values:
        if value is None:
            return None
        total += value
    return total


def ratio(amount, units, scale=1):
    if amount is None or not units:
        return None
    return rubles(int((Decimal(amount * scale) / units).to_integral_value(rounding=ROUND_HALF_UP)))


def completed_rides(rows, start, now):
    rides, daily = {}, defaultdict(list)
    first, last = stamp(start), stamp(now)
    for row in rows:
        if not first <= row["done_ts"] <= last or row["bid_price"] is None:
            continue
        key = (row["shift_id"], row["order_id"])
        # A completed bid already holds the road distance to pickup.
        distance = nullable_sum((row["trip_distance_m"], row["pickup_m"]))
        rides.setdefault(key, {"order_id": row["order_id"], "shift_id": row["shift_id"], "at": row["done_ts"],
                               "earnings": row["bid_price"], "distance_m": distance})
    for ride in rides.values():
        daily[ride["at"][:10]].append(ride)
    return rides, daily


def day_totals(entries, recorded, cost_per_km, available):
    distance = nullable_sum(entry["distance_m"] for entry in entries) if available else None
    earnings = sum(entry["earnings"] for entry in entries) * 100 if available else None
    if recorded is not None:
        cost = sum(value for value in recorded.values() if value is not None)
        basis = "recorded"
    elif distance is not None:
        cost = int((Decimal(distance) * cost_per_km / 10).to_integral_value(rounding=ROUND_HALF_UP))
        basis = "estimated" if entries else "recorded"
    else:
        cost, basis = None, "unknown"
    return {
        "earnings": earnings, "cost": cost, "cost_basis": basis, "entered": recorded is not None,
        "distance_m": distance, "profit": earnings - cost if earnings is not None and cost is not None else None,
    }


def report(replay, period):
    days = PERIODS[period]
    today = replay.now.date()
    first_day = today - timedelta(days=days - 1)
    start = replay.now.replace(hour=0, minute=0, second=0, microsecond=0) - timedelta(days=days - 1)
    shifts, rows = replay.store.past_activity(replay.shift, replay.start, start)
    shifts.append({"shift_id": replay.shift["shift_id"], "shift_start": replay.shift["shift_start"],
                   "shift_end": stamp(replay.now)})
    rows.extend(replay.completed_rides.values())
    rides, daily = completed_rides(rows, start, replay.now)
    scope_key, revision, expenses = expense_report_data(replay, first_day.isoformat())
    available = replay.shift["has_bids"]
    cost_per_km = Decimal(str(replay.profile.cost_per_km))
    totals = []
    for offset in range(days):
        day = (first_day + timedelta(days=offset)).isoformat()
        totals.append({"day": day, **day_totals(daily[day], expenses.get(day), cost_per_km, available)})

    earnings, cost, profit, distance = (nullable_sum(row[key] for row in totals)
                                         for key in ("earnings", "cost", "profit", "distance_m"))
    elapsed = range_seconds(shifts, start, replay.now)
    estimated_days = sum(row["cost_basis"] == "estimated" for row in totals)
    cost_basis = "unknown" if cost is None else "recorded"
    if estimated_days and cost is not None:
        cost_basis = "mixed" if expenses else "estimated"

    best_day = max((day for day in totals if daily[day["day"]] and day["profit"] is not None),
                   key=lambda day: day["profit"], default=None)
    tip_code = "none"
    tip = "Для анализа нужны подтверждённые поездки."
    if estimated_days:
        tip_code = "estimated"
        tip = f"Проверьте расходы за дни с поездками. Для {estimated_days} дн. отчёт использует расчёт по километражу."
    elif best_day:
        tip_code = "best_day"
        display_day = best_day["day"][8:10] + "." + best_day["day"][5:7]
        best_profit = str(rubles(best_day["profit"])).replace(".", ",")
        tip = (f'{display_day} после введённых расходов осталось {best_profit} ₽. '
               "Сравните заказы этого дня с остальными по расстоянию до подачи.")

    breakdown, category_days = {}, {}
    for key in EXPENSE_FIELDS:
        recorded = [amounts[key] for amounts in expenses.values() if amounts[key] is not None]
        breakdown[key] = rubles(sum(recorded)) if recorded else None
        category_days[key] = len(recorded)
    current_expense = expenses.get(today.isoformat())
    series = [{**row, **{key: rubles(row[key]) for key in ("earnings", "profit", "cost")}} for row in totals]
    return {"period": period, "demo": replay.shift["demo"], "available": available,
            "dataset": replay.shift["dataset"], "driver_id": replay.shift["driver_id"], "shift_id": replay.shift["shift_id"],
            "day": today.isoformat(), "as_of": stamp(replay.now), "run_id": replay.run_id,
            "earnings": rubles(earnings), "profit": rubles(profit), "cost": rubles(cost),
            "distance_m": distance, "elapsed_s": elapsed, "cost_basis": cost_basis,
            "earnings_per_hour": ratio(earnings, elapsed, 3600) if elapsed >= 900 else None,
            "profit_per_hour": ratio(profit, elapsed, 3600) if elapsed >= 900 else None,
            "earnings_per_km": ratio(earnings, distance, 1000), "profit_per_km": ratio(profit, distance, 1000),
            "average_fare": ratio(earnings, len(rides)), "expenses": breakdown, "expense_category_days": category_days,
            "fuel": breakdown["fuel"], "expense_days": len(expenses), "estimated_days": estimated_days,
            "today_expense": {key: rubles(value) for key, value in current_expense.items()} if current_expense else None,
            "expense_revision": revision, "storage_scope": scope_key, "series": series, "rides": len(rides),
            "orders": sorted(rides.values(), key=lambda r: r["at"], reverse=True)[:50],
            "shifts": sorted(shifts, key=lambda r: r["shift_start"], reverse=True)[:50],
            "tip": tip, "tip_code": tip_code, "tip_day": best_day["day"] if tip_code == "best_day" else None,
            "tip_profit": rubles(best_day["profit"]) if tip_code == "best_day" else None}
