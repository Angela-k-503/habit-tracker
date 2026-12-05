from __future__ import annotations

import sqlite3
from uuid import uuid4

from .database import CATEGORIES, utc_now
from .dates import validate_day


def insert_checkin_log(
    db: sqlite3.Connection,
    habit: sqlite3.Row,
    day: str,
    completed: bool,
    updated_at: str,
) -> None:
    log_id = f"checkin:{habit['id']}:{day}"
    external_id = f"{habit['id']}|{day}"
    db.execute(
        """
        INSERT INTO activity_logs(
            id, category, activity_name, quantity, unit, duration_hours, day,
            source, external_id, habit_id, deleted, created_at, updated_at
        ) VALUES(?, ?, ?, 1, ?, 0, ?, 'habit_checkin', ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET
            category=excluded.category,
            activity_name=excluded.activity_name,
            unit=excluded.unit,
            deleted=excluded.deleted,
            updated_at=excluded.updated_at
        """,
        (
            log_id,
            habit["category"],
            habit["name"],
            habit["unit"],
            day,
            external_id,
            habit["id"],
            int(not completed),
            updated_at,
            updated_at,
        ),
    )


def qualifying_active_day(db: sqlite3.Connection, day: str) -> bool:
    found = {
        row["category"]
        for row in db.execute(
            """
            SELECT DISTINCT category FROM activity_logs
            WHERE day=? AND source='habit_checkin' AND deleted=0
            """,
            (day,),
        )
    }
    return all(category in found for category in CATEGORIES)


def reconcile_active_day(db: sqlite3.Connection, day: str) -> None:
    point = db.execute(
        "SELECT status FROM active_day_points WHERE day=?",
        (day,),
    ).fetchone()
    qualifies = qualifying_active_day(db, day)
    if qualifies and point is None:
        db.execute(
            "INSERT INTO active_day_points(day, status, earned_at) VALUES(?, 'pending', ?)",
            (day, utc_now()),
        )
    elif not qualifies and point is not None and point["status"] == "pending":
        db.execute("DELETE FROM active_day_points WHERE day=?", (day,))

    while db.execute(
        "SELECT COUNT(*) FROM active_day_points WHERE status='pending'"
    ).fetchone()[0] >= 14:
        rows = db.execute(
            "SELECT day FROM active_day_points WHERE status='pending' ORDER BY day LIMIT 14"
        ).fetchall()
        reward_id = str(uuid4())
        db.execute(
            "INSERT INTO reward_credits(id, earned_at, status) VALUES(?, ?, 'available')",
            (reward_id, utc_now()),
        )
        db.executemany(
            "UPDATE active_day_points SET status='converted', reward_id=? WHERE day=?",
            [(reward_id, row["day"]) for row in rows],
        )


def persist_log(db: sqlite3.Connection, item: dict) -> str:
    now = utc_now()
    db.execute(
        """
        INSERT OR IGNORE INTO activity_logs(
            id, category, activity_name, quantity, unit, duration_hours, day,
            source, external_id, habit_id, deleted, created_at, updated_at
        ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
        """,
        (
            item["id"],
            item["category"],
            item["activity"],
            item["quantity"],
            item["unit"],
            item["duration_hours"],
            item["date"],
            item["source"],
            item["external_id"],
            item["habit_id"],
            now,
            now,
        ),
    )
    if item["external_id"] is not None:
        row = db.execute(
            "SELECT id FROM activity_logs WHERE source=? AND external_id=?",
            (item["source"], item["external_id"]),
        ).fetchone()
    else:
        row = db.execute("SELECT id FROM activity_logs WHERE id=?", (item["id"],)).fetchone()
    if row is None:
        raise RuntimeError("Activity log could not be persisted.")
    return row["id"]


def take_reward(db: sqlite3.Connection, reward_id: str, day: str) -> None:
    day = validate_day(day)
    row = db.execute("SELECT * FROM reward_credits WHERE id=?", (reward_id,)).fetchone()
    if row is None:
        raise ValueError("Half-Day credit not found.")
    if row["status"] == "taken":
        return
    persist_log(
        db,
        {
            "id": f"reward:{reward_id}",
            "category": "Spirit",
            "activity": "Zero-Expectation Half-Day",
            "quantity": 1,
            "unit": "half-days",
            "duration_hours": 0,
            "date": day,
            "source": "reward",
            "external_id": reward_id,
            "habit_id": None,
        },
    )
    now = utc_now()
    db.execute(
        "UPDATE reward_credits SET status='taken', taken_at=?, taken_day=? WHERE id=?",
        (now, day, reward_id),
    )
