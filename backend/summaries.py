from __future__ import annotations

import sqlite3
from datetime import date, timedelta

from .database import CATEGORIES
from .dates import validate_day


def summary_for_range(
    db: sqlite3.Connection,
    start: str | None = None,
    end: str | None = None,
) -> dict:
    if (start is None) != (end is None):
        raise ValueError("Both start and end dates are required.")
    params: list[str] = []
    where = "deleted=0"
    if start is not None and end is not None:
        start = validate_day(start, "start")
        end = validate_day(end, "end")
        if start > end:
            raise ValueError("Start date must not be after end date.")
        where += " AND day>=? AND day<=?"
        params.extend((start, end))
    rows = db.execute(
        f"SELECT * FROM activity_logs WHERE {where} ORDER BY day, rowid",
        params,
    ).fetchall()
    by_category: dict[str, dict] = {
        category: {"category": category, "sessions": 0, "hours": 0.0, "metrics": []}
        for category in CATEGORIES
    }
    metrics: dict[tuple[str, str, str], float] = {}
    for row in rows:
        result = by_category[row["category"]]
        result["sessions"] += 1
        result["hours"] += row["duration_hours"]
        key = (row["category"], row["activity_name"], row["unit"])
        metrics[key] = metrics.get(key, 0.0) + row["quantity"]
    for (category, activity, unit), quantity in metrics.items():
        by_category[category]["metrics"].append(
            {"activity": activity, "unit": unit, "quantity": round(quantity, 2)}
        )
    for result in by_category.values():
        result["hours"] = round(result["hours"], 2)
    return {"categories": list(by_category.values()), "sessions": len(rows)}


def best_week(db: sqlite3.Connection) -> dict | None:
    rows = db.execute(
        """
        SELECT day, category, COUNT(*) AS sessions
        FROM activity_logs
        WHERE deleted=0
        GROUP BY day, category
        ORDER BY day
        """
    ).fetchall()
    if not rows:
        return None
    active_days = {
        row["day"]
        for row in db.execute(
            """
            SELECT day FROM activity_logs
            WHERE source='habit_checkin' AND deleted=0
            GROUP BY day
            HAVING COUNT(DISTINCT category)=3
            """
        )
    }
    sessions_by_day: dict[str, int] = {}
    for row in rows:
        sessions_by_day[row["day"]] = sessions_by_day.get(row["day"], 0) + row["sessions"]
    weeks: dict[str, dict] = {}
    for day_value, sessions in sessions_by_day.items():
        day = date.fromisoformat(day_value)
        monday = day - timedelta(days=day.weekday())
        start = monday.isoformat()
        summary = weeks.setdefault(start, {"start": start, "active_days": 0, "sessions": 0})
        summary["sessions"] += sessions
        if day_value in active_days:
            summary["active_days"] += 1
    winner = max(
        weeks.values(),
        key=lambda week: (week["active_days"], week["sessions"], week["start"]),
    )
    winner["end"] = (date.fromisoformat(winner["start"]) + timedelta(days=6)).isoformat()
    return winner


def recent_summary(db: sqlite3.Connection, today: date | None = None) -> dict:
    end = today or date.today()
    start = end - timedelta(days=29)
    return summary_for_range(db, start.isoformat(), end.isoformat())
