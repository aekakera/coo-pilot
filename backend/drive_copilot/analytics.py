"""Driver reports calculated against the replay clock."""

from collections import defaultdict
from datetime import timedelta

from .data import parse_time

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


def expense_scope(replay):
    return (replay.session_id, replay.shift["dataset"], replay.shift["driver_id"])


def save_expense(replay, fuel, other):
    day = replay.now.date().isoformat()
    with replay.store.connect() as db:
        if fuel is None and other is None:
            db.execute("DELETE FROM driver_expenses WHERE session_id=? AND dataset=? AND driver_id=? AND day=?",
                       (*expense_scope(replay), day))
        else:
            db.execute("INSERT OR REPLACE INTO driver_expenses VALUES (?,?,?,?,?,?)",
                       (*expense_scope(replay), day, fuel or 0, other or 0))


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


def report(replay, period):
    today = replay.now.date()
    first_day = today - timedelta(days=PERIODS[period] - 1)
    start = replay.now.replace(hour=0, minute=0, second=0, microsecond=0) - timedelta(days=PERIODS[period] - 1)
    shifts, rows = replay.store.past_activity(replay.shift, replay.start, start)
    current = {**replay.shift, "shift_end": replay.now.strftime("%Y-%m-%d %H:%M:%S")}
    shifts.append({k: current[k] for k in ("shift_id", "shift_start", "shift_end")})
    rows.extend(replay.completed_rides.values())
    with replay.store.connect() as db:
        expenses = {r["day"]: {"fuel": r["fuel"], "other": r["other"]} for r in db.execute(
            """SELECT day, fuel, other FROM driver_expenses WHERE session_id=? AND dataset=? AND driver_id=?
               AND day BETWEEN ? AND ?""", (*expense_scope(replay), first_day.isoformat(), today.isoformat()),
        )}

    rides, daily = {}, defaultdict(list)
    for row in rows:
        if row["done_ts"] < start.strftime("%Y-%m-%d %H:%M:%S"):
            continue
        distance = row["trip_distance_m"]
        if distance is not None and row["pickup_m"] is not None:
            distance += round(row["pickup_m"] * replay.rules.config["pickup_road_factor"])
        else:
            distance = None
        key = (row["shift_id"], row["order_id"])
        rides.setdefault(key, {"order_id": row["order_id"], "shift_id": row["shift_id"], "at": row["done_ts"],
                               "earnings": row["bid_price"], "distance_m": distance})
    for ride in rides.values():
        daily[ride["at"][:10]].append(ride)

    available = replay.shift["has_bids"]
    series = []
    for offset in range(PERIODS[period]):
        day = (first_day + timedelta(days=offset)).isoformat()
        entries = daily[day]
        entered = expenses.get(day)
        distance = sum(r["distance_m"] or 0 for r in entries)
        complete_distance = all(r["distance_m"] is not None for r in entries)
        cost = entered["fuel"] + entered["other"] if entered else (
            round(distance * replay.profile.cost_per_km / 1000) if complete_distance and available else None
        )
        earnings = sum(r["earnings"] for r in entries) if available else None
        series.append({"day": day, "earnings": earnings, "profit": earnings - cost if cost is not None and earnings is not None else None,
                       "cost": cost, "entered": entered is not None, "distance_m": distance if complete_distance else None})

    earnings = sum(d["earnings"] for d in series) if available else None
    cost = sum(d["cost"] for d in series) if all(d["cost"] is not None for d in series) else None
    distance = (sum(d["distance_m"] for d in series)
                if available and all(d["distance_m"] is not None for d in series) else None)
    elapsed = range_seconds(shifts, start, replay.now)
    rate = round(earnings * 3600 / elapsed) if earnings is not None and elapsed >= 900 else None
    estimated_days = sum(not d["entered"] and bool(daily[d["day"]]) for d in series)
    best_day = max((day for day in series if daily[day["day"]] and day["profit"] is not None),
                   key=lambda day: day["profit"], default=None)
    tip = "Для анализа нужны подтверждённые поездки."
    if estimated_days:
        tip = f"Проверьте расходы за дни с поездками. Для {estimated_days} дн. отчёт использует расчёт по километражу."
    elif best_day:
        display_day = best_day["day"][8:10] + "." + best_day["day"][5:7]
        tip = (f'{display_day} после введённых расходов осталось {best_day["profit"]} ₽. '
               "Сравните заказы этого дня с остальными по расстоянию до подачи.")
    return {"period": period, "demo": replay.shift["demo"], "available": available,
            "dataset": replay.shift["dataset"], "driver_id": replay.shift["driver_id"], "shift_id": replay.shift["shift_id"],
            "day": today.isoformat(), "earnings": earnings, "profit": earnings - cost if earnings is not None and cost is not None else None,
            "cost": cost, "distance_m": distance, "elapsed_s": elapsed, "earnings_per_hour": rate,
            "fuel": sum(d["fuel"] for d in expenses.values()) if expenses else None,
            "expense_days": len(expenses), "estimated_days": estimated_days,
            "today_expense": expenses.get(today.isoformat()), "series": series, "rides": len(rides),
            "orders": sorted(rides.values(), key=lambda r: r["at"], reverse=True)[:50],
            "shifts": sorted(shifts, key=lambda r: r["shift_start"], reverse=True)[:50],
            "tip": tip}
