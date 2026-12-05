from __future__ import annotations

import json
from datetime import date, datetime, time, timedelta
from sqlite3 import Connection
from uuid import NAMESPACE_URL, uuid5

from .database import utc_now


def _scheduled_days(habit: dict, day: date) -> bool:
    if day.isoformat() < habit["start_date"]:
        return False
    frequency = json.loads(habit["frequency"])
    weekday = day.weekday()
    if frequency["type"] == "weekdays":
        return weekday < 5
    if frequency["type"] == "custom":
        return weekday in frequency.get("days", [])
    return True


def _next_reminder(habit: dict, now: datetime) -> datetime | None:
    reminder = json.loads(habit["reminder"]) if habit["reminder"] else None
    if not reminder or not reminder.get("enabled"):
        return None

    start_day = date.fromisoformat(habit["start_date"])
    first_day = max(now.date(), start_day)
    if reminder.get("kind") == "at":
        hour, minute = map(int, reminder.get("time", "09:00").split(":"))
        slots = [time(hour, minute)]
    elif reminder.get("kind") == "interval":
        hours = max(1, int(reminder.get("hours", 3)))
        start = time.fromisoformat(reminder.get("from", "08:00"))
        end = time.fromisoformat(reminder.get("to", "20:00"))
        slots = [start]
        current = datetime.combine(date.min, start)
        end_at = datetime.combine(date.min, end)
        if hours <= 12:
            while current + timedelta(hours=hours) <= end_at:
                current += timedelta(hours=hours)
                slots.append(current.time())
    else:
        return None

    for offset in range(3660):
        day = first_day + timedelta(days=offset)
        if not _scheduled_days(habit, day):
            continue
        for slot in slots:
            occurrence = datetime.combine(day, slot, tzinfo=now.tzinfo)
            if occurrence > now:
                return occurrence
    return None


def _notification(row) -> dict:
    return {
        "id": row["id"],
        "kind": row["kind"],
        "habit_id": row["habit_id"],
        "title": row["title"],
        "message": row["message"],
        "scheduled_for": row["scheduled_for"],
        "status": row["status"],
        "created_at": row["created_at"],
        "delivered_at": row["delivered_at"],
        "read_at": row["read_at"],
    }


def get_notifications(db: Connection) -> dict:
    now = datetime.now().astimezone()
    now_iso = now.isoformat(timespec="seconds")
    upcoming = db.execute(
        "SELECT id, scheduled_for FROM inbox_notifications WHERE status='upcoming'"
    ).fetchall()
    for row in upcoming:
        if datetime.fromisoformat(row["scheduled_for"]) <= now:
            db.execute(
                "UPDATE inbox_notifications SET status='unread', delivered_at=scheduled_for WHERE id=?",
                (row["id"],),
            )

    db.execute("DELETE FROM inbox_notifications WHERE status='upcoming'")
    for habit in db.execute(
        "SELECT id, name, start_date, frequency, reminder FROM habits "
        "WHERE deleted=0 AND archived_at IS NULL"
    ):
        occurrence = _next_reminder(dict(habit), now)
        if occurrence is None:
            continue
        scheduled = occurrence.isoformat(timespec="minutes")
        dedupe_key = f"reminder:{habit['id']}:{scheduled}"
        notification_id = str(uuid5(NAMESPACE_URL, "whole-habits:" + dedupe_key))
        db.execute(
            """
            INSERT OR IGNORE INTO inbox_notifications(
                id, kind, habit_id, title, message, scheduled_for, status, created_at, dedupe_key
            ) VALUES(?, 'reminder', ?, 'Upcoming reminder', ?, ?, 'upcoming', ?, ?)
            """,
            (
                notification_id,
                habit["id"],
                f"You have a scheduled task - {habit['name']}",
                scheduled,
                utc_now(),
                dedupe_key,
            ),
        )

    notifications = [
        _notification(row)
        for row in db.execute(
            "SELECT * FROM inbox_notifications WHERE status IN ('unread','read') "
            "ORDER BY COALESCE(delivered_at, created_at) DESC LIMIT 100"
        )
    ]
    upcoming_notifications = [
        _notification(row)
        for row in db.execute(
            "SELECT * FROM inbox_notifications WHERE status='upcoming' ORDER BY scheduled_for LIMIT 100"
        )
    ]
    unread_count = int(db.execute(
        "SELECT COUNT(*) FROM inbox_notifications WHERE status='unread'"
    ).fetchone()[0])
    return {
        "notifications": notifications,
        "upcoming": upcoming_notifications,
        "unread_count": unread_count,
        "generated_at": now_iso,
    }


def mark_notification_read(db: Connection, notification_id: str) -> bool:
    cursor = db.execute(
        "UPDATE inbox_notifications SET status='read', read_at=? WHERE id=? AND status='unread'",
        (utc_now(), notification_id),
    )
    return cursor.rowcount > 0


def mark_all_notifications_read(db: Connection) -> int:
    cursor = db.execute(
        "UPDATE inbox_notifications SET status='read', read_at=? WHERE status='unread'",
        (utc_now(),),
    )
    return cursor.rowcount


def record_sync_failure(db: Connection) -> dict:
    day = date.today().isoformat()
    dedupe_key = "sync-failure:" + day
    notification_id = str(uuid5(NAMESPACE_URL, "whole-habits:" + dedupe_key))
    db.execute(
        """
        INSERT INTO inbox_notifications(
            id, kind, title, message, status, created_at, dedupe_key
        ) VALUES(?, 'sync_failure', 'Sync needs attention',
                 'Your last entries were not synced. Retry once your other device is available.',
                 'unread', ?, ?)
        ON CONFLICT(dedupe_key) DO UPDATE SET
            status='unread', created_at=excluded.created_at, read_at=NULL, resolved_at=NULL
        """,
        (notification_id, utc_now(), dedupe_key),
    )
    return {"ok": True, "id": notification_id}


def resolve_sync_failures(db: Connection) -> int:
    cursor = db.execute(
        "UPDATE inbox_notifications SET status='resolved', resolved_at=? "
        "WHERE kind='sync_failure' AND status IN ('unread','read')",
        (utc_now(),),
    )
    return cursor.rowcount
