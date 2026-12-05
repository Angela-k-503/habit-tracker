from __future__ import annotations

import json
import re
import sqlite3
from datetime import date
from uuid import UUID

from .activity import insert_checkin_log, reconcile_active_day
from .database import current_goal, habit_record, history_count, record_change, utc_now
from .dates import validate_day

ALLOWED_TYPES = {"build", "quit"}
ALLOWED_TRACKING = {"manual", "automatic"}
ALLOWED_TRACK_BY = {"checkoff", "cumulative", "timer"}
ALLOWED_FREQUENCIES = {"daily", "weekdays", "custom"}
MAX_NAME = 120
MAX_UNIT = 32


def _validate_habit(data: object, *, require_id: bool = True) -> dict:
    if not isinstance(data, dict):
        raise ValueError("Habit must be a JSON object.")
    habit_id = data.get("id")
    if require_id:
        try:
            habit_id = str(UUID(str(habit_id)))
        except (ValueError, TypeError, AttributeError) as exc:
            raise ValueError("Habit ID must be a UUID.") from exc
    elif habit_id is not None:
        try:
            habit_id = str(UUID(str(habit_id)))
        except (ValueError, TypeError, AttributeError) as exc:
            raise ValueError("Habit ID must be a UUID.") from exc

    name = data.get("name")
    if not isinstance(name, str) or not name.strip() or len(name.strip()) > MAX_NAME:
        raise ValueError("Habit name must be between 1 and 120 characters.")
    tag = data.get("tag")
    if tag is not None and (not isinstance(tag, str) or len(tag.strip()) > 40):
        raise ValueError("Tag must be at most 40 characters.")
    tag = tag.strip() if isinstance(tag, str) and tag.strip() else None
    habit_type = data.get("type", "build")
    tracking_source = data.get("tracking_source", "manual")
    track_by = data.get("track_by", "checkoff")
    if habit_type not in ALLOWED_TYPES:
        raise ValueError("Type must be build or quit.")
    if tracking_source not in ALLOWED_TRACKING:
        raise ValueError("Tracking source must be manual or automatic.")
    if track_by not in ALLOWED_TRACK_BY:
        raise ValueError("Track by must be checkoff, cumulative, or timer.")
    if tracking_source == "automatic" and track_by == "timer":
        raise ValueError("Automatic tracking does not support timers.")
    app = data.get("app")
    if tracking_source == "automatic" and (
        not isinstance(app, str) or not app.strip() or len(app.strip()) > 80
    ):
        raise ValueError("Automatic habits require an app name.")
    app = app.strip() if isinstance(app, str) and app.strip() else None

    unit = data.get("unit", "times")
    if not isinstance(unit, str) or not unit.strip() or len(unit.strip()) > MAX_UNIT:
        raise ValueError("Unit must be between 1 and 32 characters.")
    target = data.get("target", data.get("goal", 1))
    if isinstance(target, bool) or not isinstance(target, int) or target < 0 or target > 100_000:
        raise ValueError("Target or limit must be a non-negative integer.")
    start_date = data.get("start_date", date.today().isoformat())
    if not isinstance(start_date, str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", start_date):
        raise ValueError("Start date must use YYYY-MM-DD format.")
    try:
        if date.fromisoformat(start_date).isoformat() != start_date:
            raise ValueError
    except ValueError as exc:
        raise ValueError("Start date must use YYYY-MM-DD format.") from exc
    frequency = data.get("frequency", {"type": "daily", "days": []})
    if not isinstance(frequency, dict) or frequency.get("type") not in ALLOWED_FREQUENCIES:
        raise ValueError("Frequency must be daily, weekdays, or custom.")
    days = frequency.get("days", [])
    if not isinstance(days, list) or any(
        isinstance(day, bool) or not isinstance(day, int) or day < 0 or day > 6 for day in days
    ):
        raise ValueError("Custom frequency days must be weekday numbers from 0 to 6.")
    if frequency["type"] == "custom" and not days:
        raise ValueError("Choose at least one day for a custom frequency.")
    reminder = data.get("reminder")
    if reminder is not None and not isinstance(reminder, dict):
        raise ValueError("Reminder must be an object or null.")
    if reminder and reminder.get("enabled"):
        if reminder.get("kind") not in {"at", "interval"}:
            raise ValueError("Reminder kind must be at or interval.")
        if reminder["kind"] == "at":
            time_value = reminder.get("time")
            if not isinstance(time_value, str) or not re.fullmatch(r"(?:[01]\d|2[0-3]):[0-5]\d", time_value):
                raise ValueError("Reminder time must use HH:MM.")
        elif (
            isinstance(reminder.get("hours"), bool)
            or not isinstance(reminder.get("hours"), int)
            or reminder["hours"] < 1
        ):
            raise ValueError("Reminder interval must be a positive number of hours.")
    return {
        "id": habit_id,
        "name": name.strip(),
        "tag": tag,
        "type": habit_type,
        "tracking_source": tracking_source,
        "app": app,
        "track_by": track_by,
        "target": target,
        "unit": unit.strip(),
        "start_date": start_date,
        "frequency": {"type": frequency["type"], "days": sorted(set(days))},
        "reminder": reminder,
    }


def habit_is_scheduled(habit: dict, day: str) -> bool:
    if day < habit["start_date"]:
        return False
    weekday = date.fromisoformat(day).weekday()
    frequency = habit["frequency"]
    if frequency["type"] == "weekdays":
        return weekday < 5
    if frequency["type"] == "custom":
        return weekday in frequency["days"]
    return True


def visible_habits(db: sqlite3.Connection, day: str) -> list[dict]:
    records = []
    for row in db.execute("SELECT * FROM habits WHERE deleted=0 ORDER BY position, rowid"):
        habit = habit_record(row)
        if habit["archived_at"] and day >= habit["archived_at"]:
            continue
        if not habit_is_scheduled(habit, day):
            continue
        value_row = db.execute(
            "SELECT value, closed FROM habit_values WHERE habit_id=? AND day=?",
            (habit["id"], day),
        ).fetchone()
        habit["value"] = int(value_row["value"]) if value_row else 0
        habit["closed"] = bool(value_row["closed"]) if value_row else False
        habit["goal"] = current_goal(db, habit["id"], day)
        records.append(habit)
    return records


def _write_value(db: sqlite3.Connection, habit_id: str, day: str, value: int, closed: bool = False) -> dict:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0 or value > 1_000_000_000:
        raise ValueError("Value must be a non-negative integer.")
    row = db.execute("SELECT * FROM habits WHERE id=? AND deleted=0", (habit_id,)).fetchone()
    if row is None:
        raise ValueError("Habit not found.")
    if day > date.today().isoformat():
        raise ValueError("Future dates cannot be changed.")
    habit = habit_record(row)
    if not habit_is_scheduled(habit, day):
        raise ValueError("Habit is not scheduled for this date.")
    if habit["archived_at"] and day >= habit["archived_at"]:
        raise ValueError("Habit was archived on this date.")
    now = utc_now()
    db.execute(
        """
        INSERT INTO habit_values(habit_id, day, value, closed, updated_at) VALUES(?, ?, ?, ?, ?)
        ON CONFLICT(habit_id, day) DO UPDATE SET
          value=excluded.value, closed=excluded.closed, updated_at=excluded.updated_at
        """,
        (habit_id, day, value, int(closed), now),
    )
    if row["track_by"] == "checkoff":
        completed = bool(value)
        db.execute(
            """
            INSERT INTO completions(habit_id, day, completed, updated_at) VALUES(?, ?, ?, ?)
            ON CONFLICT(habit_id, day) DO UPDATE SET completed=excluded.completed, updated_at=excluded.updated_at
            """,
            (habit_id, day, int(completed), now),
        )
        insert_checkin_log(db, row, day, completed, now)
    data = {"habit_id": habit_id, "date": day, "value": value, "closed": bool(closed), "updated_at": now}
    record_change(db, "value", f"{habit_id}:{day}", data)
    return data


def set_done(db: sqlite3.Connection, habit_id: str, day: str, done: bool) -> dict:
    if not isinstance(done, bool):
        raise ValueError("Done must be true or false.")
    row = db.execute("SELECT track_by FROM habits WHERE id=? AND deleted=0", (habit_id,)).fetchone()
    if row is None or row["track_by"] != "checkoff":
        raise ValueError("Only check-off habits can be checked off.")
    return _write_value(db, habit_id, validate_day(day), int(done), done)


def add_unit(db: sqlite3.Connection, habit_id: str, day: str, delta: int) -> dict:
    if isinstance(delta, bool) or not isinstance(delta, int) or delta not in {-1, 1}:
        raise ValueError("Delta must be 1 or -1.")
    row = db.execute("SELECT track_by FROM habits WHERE id=? AND deleted=0", (habit_id,)).fetchone()
    if row is None or row["track_by"] != "cumulative":
        raise ValueError("Only cumulative habits accept unit changes.")
    row = db.execute("SELECT value FROM habit_values WHERE habit_id=? AND day=?", (habit_id, day)).fetchone()
    value = max(0, (int(row["value"]) if row else 0) + delta)
    return _write_value(db, habit_id, validate_day(day), value)


def save_time(
    db: sqlite3.Connection,
    habit_id: str,
    day: str,
    seconds: int,
    *,
    grace_stop: bool = False,
) -> dict:
    if isinstance(seconds, bool) or not isinstance(seconds, int) or seconds < 0 or seconds > 31_536_000:
        raise ValueError("Time must be a non-negative number of seconds.")
    if not isinstance(grace_stop, bool):
        raise ValueError("Grace stop must be true or false.")
    row = db.execute("SELECT track_by FROM habits WHERE id=? AND deleted=0", (habit_id,)).fetchone()
    if row is None or row["track_by"] != "timer":
        raise ValueError("Only timer habits accept time values.")
    habit = db.execute("SELECT habit_type FROM habits WHERE id=?", (habit_id,)).fetchone()
    goal = current_goal(db, habit_id, validate_day(day))
    if grace_stop and habit["habit_type"] == "quit" and goal <= seconds <= goal + 60:
        seconds = goal
    return _write_value(db, habit_id, validate_day(day), seconds)


def create_habit(db: sqlite3.Connection, data: object, *, allow_past_start: bool = False) -> dict:
    habit = _validate_habit(data)
    if not allow_past_start and habit["start_date"] < date.today().isoformat():
        raise ValueError("New habits must start today or later.")
    if db.execute("SELECT 1 FROM habits WHERE id=?", (habit["id"],)).fetchone():
        raise ValueError("Habit ID already exists.")
    if habit["tracking_source"] == "automatic" and db.execute(
        "SELECT 1 FROM habits WHERE deleted=0 AND tracking_source='automatic' AND automatic_app=? AND track_by=?",
        (habit["app"], habit["track_by"]),
    ).fetchone():
        raise ValueError("An automatic habit already uses this app and tracking type.")
    now = utc_now()
    legacy_category = habit["tag"] if habit["tag"] in {"Body", "Mind", "Spirit"} else "Mind"
    db.execute(
        """
        INSERT INTO habits(
          id, name, category, unit, updated_at, tag, habit_type, tracking_source,
          automatic_app, track_by, goal, start_date, frequency, reminder, position, step
        ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
        """,
        (
            habit["id"], habit["name"], legacy_category, habit["unit"], now, habit["tag"],
            habit["type"], habit["tracking_source"], habit["app"], habit["track_by"],
            habit["target"], habit["start_date"], json.dumps(habit["frequency"]),
            json.dumps(habit["reminder"]) if habit["reminder"] else None,
            db.execute("SELECT COALESCE(MAX(position), -1) + 1 FROM habits").fetchone()[0],
        ),
    )
    db.execute(
        "INSERT INTO habit_goals(habit_id, effective_from, goal) VALUES(?, ?, ?)",
        (habit["id"], habit["start_date"], habit["target"]),
    )
    row = db.execute("SELECT * FROM habits WHERE id=?", (habit["id"],)).fetchone()
    if "goal_history" in data:
        _replace_goal_history(db, habit["id"], data["goal_history"])
    result = habit_record(row, db)
    record_change(db, "habit", habit["id"], result)
    return result


def update_habit(db: sqlite3.Connection, habit_id: str, changes: object) -> dict:
    if not isinstance(changes, dict):
        raise ValueError("Changes must be a JSON object.")
    old = db.execute("SELECT * FROM habits WHERE id=? AND deleted=0", (habit_id,)).fetchone()
    if old is None:
        raise ValueError("Habit not found.")
    candidate = habit_record(old)
    for key in ("name", "tag", "type", "tracking_source", "app", "track_by", "target", "unit", "start_date", "frequency", "reminder"):
        if key in changes:
            candidate[key] = changes[key]
    has_history = history_count(db, habit_id) > 0
    if has_history and (
        candidate["start_date"] != old["start_date"] or candidate["track_by"] != old["track_by"]
    ):
        raise ValueError("Start date and tracking type are locked after the first history entry.")
    candidate.pop("id", None)
    normalized = _validate_habit(candidate, require_id=False)
    if not has_history and normalized["start_date"] < date.today().isoformat():
        raise ValueError("Habits must start today or later.")
    normalized["id"] = habit_id
    if normalized["tracking_source"] == "automatic":
        duplicate = db.execute(
            """
            SELECT 1 FROM habits WHERE id<>? AND deleted=0 AND tracking_source='automatic'
              AND automatic_app=? AND track_by=?
            """,
            (habit_id, normalized["app"], normalized["track_by"]),
        ).fetchone()
        if duplicate:
            raise ValueError("An automatic habit already uses this app and tracking type.")
    now = utc_now()
    legacy_category = normalized["tag"] if normalized["tag"] in {"Body", "Mind", "Spirit"} else old["category"]
    db.execute(
        """
        UPDATE habits SET name=?, tag=?, category=?, unit=?, habit_type=?, tracking_source=?,
          automatic_app=?, track_by=?, goal=?, start_date=?, frequency=?, reminder=?, updated_at=?,
          revision=revision+1 WHERE id=?
        """,
        (
            normalized["name"], normalized["tag"], legacy_category, normalized["unit"],
            normalized["type"], normalized["tracking_source"], normalized["app"],
            normalized["track_by"], normalized["target"], normalized["start_date"],
            json.dumps(normalized["frequency"]), json.dumps(normalized["reminder"]) if normalized["reminder"] else None,
            now, habit_id,
        ),
    )
    if candidate["target"] != old["goal"]:
        effective = date.today().isoformat()
        db.execute(
            "INSERT INTO habit_goals(habit_id, effective_from, goal) VALUES(?, ?, ?) "
            "ON CONFLICT(habit_id, effective_from) DO UPDATE SET goal=excluded.goal",
            (habit_id, effective, normalized["target"]),
        )
    row = db.execute("SELECT * FROM habits WHERE id=?", (habit_id,)).fetchone()
    if "goal_history" in changes:
        _replace_goal_history(db, habit_id, changes["goal_history"])
        row = db.execute("SELECT * FROM habits WHERE id=?", (habit_id,)).fetchone()
    result = habit_record(row, db)
    record_change(db, "habit", habit_id, result)
    return result


def archive_habit(db: sqlite3.Connection, habit_id: str, archived_at: str | None = None) -> dict:
    day = validate_day(archived_at or date.today().isoformat())
    row = db.execute("SELECT * FROM habits WHERE id=? AND deleted=0", (habit_id,)).fetchone()
    if row is None:
        raise ValueError("Habit not found.")
    db.execute("UPDATE habits SET archived_at=?, updated_at=?, revision=revision+1 WHERE id=?", (day, utc_now(), habit_id))
    data = {"id": habit_id, "archived_at": day}
    record_change(db, "archive", habit_id, data)
    return data


def restore_habit(db: sqlite3.Connection, habit_id: str) -> dict:
    row = db.execute("SELECT * FROM habits WHERE id=? AND deleted=0", (habit_id,)).fetchone()
    if row is None:
        raise ValueError("Habit not found.")
    db.execute("UPDATE habits SET archived_at=NULL, updated_at=?, revision=revision+1 WHERE id=?", (utc_now(), habit_id))
    result = habit_record(db.execute("SELECT * FROM habits WHERE id=?", (habit_id,)).fetchone(), db)
    record_change(db, "habit", habit_id, result)
    return result


def delete_habit(db: sqlite3.Connection, habit_id: str) -> dict:
    row = db.execute("SELECT * FROM habits WHERE id=? AND deleted=0", (habit_id,)).fetchone()
    if row is None:
        raise ValueError("Habit not found.")
    if row["archived_at"] is None:
        raise ValueError("Archive the habit before deleting it.")
    days = {
        item["day"]
        for item in db.execute(
            "SELECT day FROM habit_values WHERE habit_id=? UNION SELECT day FROM completions WHERE habit_id=?",
            (habit_id, habit_id),
        )
    }
    db.execute("UPDATE activity_logs SET deleted=1, updated_at=? WHERE habit_id=?", (utc_now(), habit_id))
    db.execute("DELETE FROM habit_values WHERE habit_id=?", (habit_id,))
    db.execute("DELETE FROM completions WHERE habit_id=?", (habit_id,))
    db.execute("DELETE FROM habit_goals WHERE habit_id=?", (habit_id,))
    db.execute("UPDATE habits SET deleted=1, archived_at=COALESCE(archived_at, ?), updated_at=?, revision=revision+1 WHERE id=?", (date.today().isoformat(), utc_now(), habit_id))
    for day in days:
        reconcile_active_day(db, day)
        reconcile_habit_rewards(db, day)
    data = {"id": habit_id, "deleted": True}
    record_change(db, "habit", habit_id, data)
    return data


def reconcile_habit_rewards(db: sqlite3.Connection, day: str) -> int:
    day = validate_day(day)
    passing = 0
    scheduled_habits = visible_habits(db, day)
    active_total = len(scheduled_habits)
    for habit in scheduled_habits:
        value = habit["value"]
        goal = habit["goal"]
        passes = value <= goal if habit["type"] == "quit" else value >= goal
        if passes:
            passing += 1
    points = 1 if passing == 3 else 2 if passing >= 4 and active_total >= 4 else 0
    existing = db.execute(
        "SELECT MAX(status='converted') AS converted FROM habit_reward_points WHERE day=?", (day,)
    ).fetchone()
    if existing and existing["converted"]:
        return int(db.execute(
            "SELECT COUNT(*) FROM habit_reward_points WHERE day=? AND status='converted'", (day,)
        ).fetchone()[0])
    db.execute("DELETE FROM habit_reward_points WHERE day=? AND status='pending'", (day,))
    now = utc_now()
    for index in range(1, points + 1):
        db.execute(
            "INSERT INTO habit_reward_points(day, point_index, status, earned_at) VALUES(?, ?, 'pending', ?)",
            (day, index, now),
        )
    pending = int(db.execute(
        "SELECT COUNT(*) FROM habit_reward_points WHERE status='pending'"
    ).fetchone()[0])
    while pending >= 14:
        selected = db.execute(
            """
            SELECT day, point_index FROM habit_reward_points WHERE status='pending'
            ORDER BY day, point_index LIMIT 14
            """
        ).fetchall()
        from uuid import NAMESPACE_URL, uuid5

        reward_name = ",".join(f"{row['day']}:{row['point_index']}" for row in selected)
        reward_id = str(uuid5(NAMESPACE_URL, "whole-habits:reward:" + reward_name))
        db.execute("INSERT INTO reward_credits(id, earned_at, status) VALUES(?, ?, 'available')", (reward_id, now))
        db.executemany(
            "UPDATE habit_reward_points SET status='converted', reward_id=? WHERE day=? AND point_index=?",
            [(reward_id, row["day"], row["point_index"]) for row in selected],
        )
        pending -= 14
    return points


def _replace_goal_history(db: sqlite3.Connection, habit_id: str, history: object) -> None:
    if not isinstance(history, list) or not history:
        raise ValueError("Goal history must be a non-empty list.")
    normalized = []
    for item in history:
        if not isinstance(item, dict):
            raise ValueError("Goal history entries must be objects.")
        effective_from = validate_day(item.get("effective_from"), "effective_from")
        goal = item.get("goal")
        if isinstance(goal, bool) or not isinstance(goal, int) or goal < 0 or goal > 100_000:
            raise ValueError("Historical goals must be non-negative integers.")
        normalized.append((effective_from, goal))
    normalized.sort()
    if len({day for day, _ in normalized}) != len(normalized):
        raise ValueError("Goal history dates must be unique.")
    db.execute("DELETE FROM habit_goals WHERE habit_id=?", (habit_id,))
    db.executemany(
        "INSERT INTO habit_goals(habit_id, effective_from, goal) VALUES(?, ?, ?)",
        [(habit_id, effective_from, goal) for effective_from, goal in normalized],
    )
