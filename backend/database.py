from __future__ import annotations

import json
import sqlite3
from contextlib import contextmanager
from datetime import date, datetime, timezone
from pathlib import Path
from typing import Iterator

from .config import CONFIG, ROOT

DB_FILE = (ROOT / CONFIG["database"]["path"]).resolve()
SCHEMA_FILE = Path(__file__).with_name("schema.sql")
CATEGORIES = ("Body", "Mind", "Spirit")
DEFAULT_HABITS = (
    ("starter-body-exercise", "Body", "Exercise", "workouts"),
    ("starter-body-clean", "Body", "Clean one area", "areas"),
    ("starter-body-sleep", "Body", "Sleep by 11pm", "nights"),
    ("starter-mind-ccna", "Mind", "CCNA cards done", "sessions"),
    ("starter-mind-flashcards", "Mind", "Flashcards", "sessions"),
    ("starter-mind-subnetting", "Mind", "Subnetting drill", "sessions"),
    ("starter-spirit-affirmations", "Spirit", "Affirmations", "sessions"),
    ("starter-spirit-journal", "Spirit", "Journal (3 lines)", "entries"),
    ("starter-spirit-quiet", "Spirit", "Quiet or gratitude", "sessions"),
)
SCHEMA_VERSION = 6


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def connect(path: Path = DB_FILE) -> sqlite3.Connection:
    db = sqlite3.connect(path, timeout=CONFIG["database"]["timeout_seconds"])
    db.row_factory = sqlite3.Row
    db.execute(f"PRAGMA foreign_keys = {'ON' if CONFIG['database']['foreign_keys'] else 'OFF'}")
    return db


@contextmanager
def database(path: Path = DB_FILE) -> Iterator[sqlite3.Connection]:
    db = connect(path)
    try:
        with db:
            yield db
    finally:
        db.close()


def table_has_column(db: sqlite3.Connection, table: str, column: str) -> bool:
    return any(row["name"] == column for row in db.execute(f"PRAGMA table_info({table})"))


def migrate(path: Path = DB_FILE) -> None:
    from .activity import insert_checkin_log, reconcile_active_day

    schema = SCHEMA_FILE.read_text(encoding="utf-8")
    with database(path) as db:
        db.executescript(schema)
        db.execute("DROP TABLE IF EXISTS reflections")
        if not table_has_column(db, "habits", "unit"):
            db.execute("ALTER TABLE habits ADD COLUMN unit TEXT NOT NULL DEFAULT 'sessions'")
        db.execute("DELETE FROM settings WHERE key='sync_token'")
        habit_columns = {
            "tag": "TEXT",
            "habit_type": "TEXT NOT NULL DEFAULT 'build'",
            "tracking_source": "TEXT NOT NULL DEFAULT 'manual'",
            "automatic_app": "TEXT",
            "track_by": "TEXT NOT NULL DEFAULT 'checkoff'",
            "goal": "INTEGER NOT NULL DEFAULT 1",
            "start_date": "TEXT NOT NULL DEFAULT '1970-01-01'",
            "frequency": "TEXT NOT NULL DEFAULT '{\"type\":\"daily\",\"days\":[]}'",
            "reminder": "TEXT",
            "position": "INTEGER NOT NULL DEFAULT 0",
            "step": "INTEGER NOT NULL DEFAULT 1",
            "archived_at": "TEXT",
            "revision": "INTEGER NOT NULL DEFAULT 0",
        }
        for column, definition in habit_columns.items():
            if not table_has_column(db, "habits", column):
                db.execute(f"ALTER TABLE habits ADD COLUMN {column} {definition}")
        db.execute(
            """
            INSERT OR IGNORE INTO habit_goals(habit_id, effective_from, goal)
            SELECT id, start_date, goal FROM habits
            """
        )
        if db.execute("SELECT COUNT(*) FROM habits").fetchone()[0] == 0:
            now = utc_now()
            db.executemany(
                "INSERT INTO habits(id, name, category, unit, updated_at) VALUES(?, ?, ?, ?, ?)",
                [(habit_id, name, category, unit, now) for habit_id, category, name, unit in DEFAULT_HABITS],
            )
            db.execute(
                "INSERT OR IGNORE INTO habit_goals(habit_id, effective_from, goal) "
                "SELECT id, start_date, goal FROM habits"
            )

        old_completions = db.execute(
            """
            SELECT c.habit_id, c.day, c.completed, c.updated_at,
                   h.id, h.name, h.category, h.unit
            FROM completions c JOIN habits h ON h.id=c.habit_id
            """
        ).fetchall()
        db.execute(
            """
            INSERT OR IGNORE INTO habit_values(habit_id, day, value, closed, updated_at)
            SELECT habit_id, day, completed, completed, updated_at FROM completions
            """
        )
        active_dates: set[str] = set()
        for row in old_completions:
            insert_checkin_log(db, row, row["day"], bool(row["completed"]), row["updated_at"])
            if row["completed"]:
                active_dates.add(row["day"])
        for day in sorted(active_dates):
            reconcile_active_day(db, day)
        today = date.today().isoformat()
        db.execute(
            """
            UPDATE habits
            SET start_date=COALESCE(
                (SELECT MIN(day) FROM habit_values WHERE habit_id=habits.id), ?
            )
            WHERE start_date<?
            """,
            (today, today),
        )
        db.execute(
            """
            INSERT OR IGNORE INTO habit_reward_points(day, point_index, status, earned_at, reward_id)
            SELECT day, 1, status, earned_at, reward_id FROM active_day_points
            """
        )
        db.execute(
            """
            UPDATE habits SET position=(
                SELECT COUNT(*) - 1 FROM habits AS prior WHERE prior.rowid <= habits.rowid
            ) WHERE position=0
            """
        )
        db.execute(f"PRAGMA user_version = {SCHEMA_VERSION}")


def init_db(path: Path = DB_FILE) -> None:
    migrate(path)


def record_change(db: sqlite3.Connection, entity_type: str, entity_id: str, payload: dict) -> int:
    cursor = db.execute(
        "INSERT INTO sync_changes(entity_type, entity_id, payload, updated_at) VALUES(?, ?, ?, ?)",
        (entity_type, entity_id, json.dumps(payload, separators=(",", ":")), utc_now()),
    )
    if entity_type == "habit":
        db.execute("UPDATE habits SET revision=? WHERE id=?", (cursor.lastrowid, entity_id))
    return int(cursor.lastrowid)


def current_goal(db: sqlite3.Connection, habit_id: str, day: str) -> int:
    row = db.execute(
        """
        SELECT goal FROM habit_goals
        WHERE habit_id=? AND effective_from<=?
        ORDER BY effective_from DESC LIMIT 1
        """,
        (habit_id, day),
    ).fetchone()
    return int(row["goal"]) if row else 1


def history_count(db: sqlite3.Connection, habit_id: str) -> int:
    row = db.execute(
        """
        SELECT
          (SELECT COUNT(*) FROM habit_values WHERE habit_id=?) +
          (SELECT COUNT(*) FROM completions WHERE habit_id=?) +
          (SELECT COUNT(*) FROM activity_logs WHERE habit_id=? AND deleted=0) AS count
        """,
        (habit_id, habit_id, habit_id),
    ).fetchone()
    return int(row["count"])


def habit_record(row: sqlite3.Row, db: sqlite3.Connection | None = None) -> dict:
    result = {
        "id": row["id"],
        "name": row["name"],
        "tag": row["tag"],
        "type": row["habit_type"],
        "tracking_source": row["tracking_source"],
        "app": row["automatic_app"],
        "track_by": row["track_by"],
        "target": row["goal"],
        "unit": row["unit"],
        "start_date": row["start_date"],
        "frequency": json.loads(row["frequency"]),
        "reminder": json.loads(row["reminder"]) if row["reminder"] else None,
        "position": row["position"],
        "step": row["step"],
        "archived_at": row["archived_at"],
        "deleted": bool(row["deleted"]),
        "updated_at": row["updated_at"],
        "revision": row["revision"],
    }
    if db is not None:
        result["goal_history"] = [
            {"effective_from": item["effective_from"], "goal": item["goal"]}
            for item in db.execute(
                "SELECT effective_from, goal FROM habit_goals WHERE habit_id=? ORDER BY effective_from",
                (row["id"],),
            )
        ]
    return result


def migration_columns(path: Path = DB_FILE) -> set[str]:
    with database(path) as db:
        return {row["name"] for row in db.execute("PRAGMA table_info(habits)")}
