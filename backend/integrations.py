from __future__ import annotations

import json
import sqlite3
from datetime import date

from .database import utc_now
from .dates import validate_day
from .habits import _write_value, reconcile_habit_rewards


def receive_event(db: sqlite3.Connection, payload: object) -> dict:
    if not isinstance(payload, dict):
        raise ValueError("Integration event must be a JSON object.")
    app = payload.get("app")
    external_id = payload.get("external_id")
    track_by = payload.get("track_by")
    if not isinstance(app, str) or not app.strip() or len(app.strip()) > 80:
        raise ValueError("App must be between 1 and 80 characters.")
    if not isinstance(external_id, str) or not external_id.strip() or len(external_id) > 160:
        raise ValueError("A stable external_id is required.")
    if track_by not in {"checkoff", "cumulative"}:
        raise ValueError("Automatic events support checkoff or cumulative tracking.")
    day = validate_day(payload.get("date"))
    if day > date.today().isoformat():
        raise ValueError("Future dates cannot be changed.")
    existing = db.execute(
        "SELECT payload FROM integration_events WHERE app=? AND external_id=?",
        (app.strip(), external_id),
    ).fetchone()
    if existing:
        return {**json.loads(existing["payload"]), "duplicate": True}
    habit = db.execute(
        """
        SELECT * FROM habits WHERE deleted=0 AND archived_at IS NULL
          AND tracking_source='automatic' AND automatic_app=? AND track_by=?
        """,
        (app.strip(), track_by),
    ).fetchone()
    if habit is None:
        raise ValueError("No active automatic habit matches this app and tracking type.")
    if track_by == "checkoff":
        done = payload.get("done")
        if not isinstance(done, bool):
            raise ValueError("Check-off events need a boolean done value.")
        value = int(done)
    else:
        amount = payload.get("amount")
        if isinstance(amount, bool) or not isinstance(amount, int) or amount < 0 or amount > 1_000_000:
            raise ValueError("Cumulative events need a non-negative integer amount.")
        current = db.execute(
            "SELECT value FROM habit_values WHERE habit_id=? AND day=?",
            (habit["id"], day),
        ).fetchone()
        value = (int(current["value"]) if current else 0) + amount
    result = _write_value(db, habit["id"], day, value, bool(value))
    reconcile_habit_rewards(db, day)
    result.update({"app": app.strip(), "external_id": external_id, "track_by": track_by})
    db.execute(
        """
        INSERT INTO integration_events(app, external_id, habit_id, day, track_by, payload, created_at)
        VALUES(?, ?, ?, ?, ?, ?, ?)
        """,
        (
            app.strip(), external_id, habit["id"], day, track_by,
            json.dumps(result, separators=(",", ":")), utc_now(),
        ),
    )
    return result
