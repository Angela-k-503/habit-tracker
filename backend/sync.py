from __future__ import annotations

import json
import sqlite3
from uuid import UUID

from .activity import take_reward
from .database import record_change
from .database import utc_now
from .habits import (
    _write_value,
    add_unit,
    archive_habit,
    create_habit,
    delete_habit,
    restore_habit,
    save_time,
    update_habit,
    validate_day,
)


def changes_since(db: sqlite3.Connection, revision: int) -> dict:
    if isinstance(revision, bool) or revision < 0:
        raise ValueError("Revision must be a non-negative integer.")
    rows = db.execute(
        "SELECT revision, entity_type, entity_id, payload, updated_at FROM sync_changes "
        "WHERE revision>? ORDER BY revision LIMIT 10000",
        (revision,),
    ).fetchall()
    current = db.execute("SELECT COALESCE(MAX(revision), 0) FROM sync_changes").fetchone()[0]
    return {
        "changes": [
            {
                "revision": row["revision"],
                "entity": row["entity_type"],
                "id": row["entity_id"],
                "data": json.loads(row["payload"]),
                "updated_at": row["updated_at"],
            }
            for row in rows
        ],
        "revision": current,
    }


def apply_sync(db: sqlite3.Connection, body: object) -> dict:
    if not isinstance(body, dict):
        raise ValueError("Sync payload must be a JSON object.")
    incoming = body.get("changes", [])
    if not isinstance(incoming, list) or len(incoming) > 10_000:
        raise ValueError("Changes must be a list of at most 10,000 records.")
    accepted = []
    for item in incoming:
        if not isinstance(item, dict):
            raise ValueError("Each sync change must be an object.")
        entity = item.get("entity")
        data = item.get("data")
        if not isinstance(data, dict):
            raise ValueError("Sync change data must be an object.")
        if entity == "habit":
            habit_id = data.get("id")
            existing = db.execute("SELECT 1 FROM habits WHERE id=?", (habit_id,)).fetchone()
            if existing:
                incoming_time = data.get("updated_at")
                stored = db.execute("SELECT updated_at FROM habits WHERE id=?", (habit_id,)).fetchone()
                if isinstance(incoming_time, str) and incoming_time < stored["updated_at"]:
                    accepted.append({"entity": "habit", "id": habit_id, "conflict": "server_wins"})
                    continue
                update_habit(db, habit_id, data)
            else:
                try:
                    UUID(str(habit_id))
                except (ValueError, TypeError, AttributeError) as exc:
                    raise ValueError("Habit ID must be a UUID.") from exc
                create_habit(db, data, allow_past_start=True)
            accepted.append({"entity": "habit", "id": habit_id})
        elif entity == "value":
            day = validate_day(data.get("date"))
            habit_id = data.get("habit_id")
            if not isinstance(habit_id, str):
                raise ValueError("Value changes require a habit ID.")
            if "seconds" in data:
                save_time(db, habit_id, day, data["seconds"])
            elif "delta" in data:
                add_unit(db, habit_id, day, data["delta"])
            else:
                value = data.get("value")
                if isinstance(value, bool) or not isinstance(value, int) or value < 0:
                    raise ValueError("Value changes require a non-negative integer.")
                existing = db.execute(
                    "SELECT updated_at FROM habit_values WHERE habit_id=? AND day=?",
                    (habit_id, day),
                ).fetchone()
                incoming_time = data.get("updated_at")
                if existing and isinstance(incoming_time, str) and incoming_time < existing["updated_at"]:
                    accepted.append({"entity": "value", "id": f"{habit_id}:{day}", "conflict": "server_wins"})
                    continue
                habit = db.execute("SELECT track_by FROM habits WHERE id=?", (habit_id,)).fetchone()
                if habit and habit["track_by"] == "timer":
                    save_time(db, habit_id, day, value)
                else:
                    _write_value(db, habit_id, day, value, bool(data.get("closed", False)))
            from .habits import reconcile_habit_rewards

            reconcile_habit_rewards(db, day)
            accepted.append({"entity": "value", "id": f"{habit_id}:{day}"})
        elif entity == "archive":
            archive_habit(db, str(data.get("id")), data.get("archived_at"))
            accepted.append({"entity": "archive", "id": str(data.get("id"))})
        elif entity == "delete":
            delete_habit(db, str(data.get("id")))
            accepted.append({"entity": "delete", "id": str(data.get("id"))})
        elif entity == "restore":
            restore_habit(db, str(data.get("id")))
            accepted.append({"entity": "restore", "id": str(data.get("id"))})
        elif entity == "reorder":
            ids = data.get("ids")
            active = {row["id"] for row in db.execute(
                "SELECT id FROM habits WHERE deleted=0 AND archived_at IS NULL"
            )}
            if not isinstance(ids, list) or set(ids) != active or len(ids) != len(active):
                raise ValueError("Reorder must include every active, unarchived habit.")
            for position, habit_id in enumerate(ids):
                db.execute("UPDATE habits SET position=?, updated_at=? WHERE id=?", (position, utc_now(), habit_id))
                record_change(db, "habit", habit_id, {"id": habit_id, "position": position})
            accepted.append({"entity": "reorder", "id": "habits"})
        elif entity == "reward":
            reward_id = data.get("id")
            if not isinstance(reward_id, str):
                raise ValueError("Reward changes require a reward ID.")
            take_reward(db, reward_id, validate_day(data.get("date")))
            accepted.append({"entity": "reward", "id": reward_id})
        else:
            raise ValueError(f"Unsupported sync entity: {entity!r}.")
    legacy = {key: body.get(key) for key in ("habit_changes", "completions", "activity_logs", "reward_takes")}
    if any(value is not None for value in legacy.values()):
        raise ValueError("Legacy sync format is no longer accepted; send a changes array.")
    latest = db.execute("SELECT COALESCE(MAX(revision), 0) FROM sync_changes").fetchone()[0]
    return {"accepted": accepted, "revision": latest}
