from __future__ import annotations

import argparse
import json
import os
from datetime import date
from pathlib import Path
from uuid import uuid4

from flask import Flask, jsonify, request, send_from_directory
from werkzeug.exceptions import HTTPException

from dotenv import load_dotenv
from .activity import take_reward
from .config import CONFIG
from .database import DB_FILE, database, habit_record, init_db, record_change, utc_now
from .integrations import receive_event
from .notifications import (
    get_notifications,
    mark_all_notifications_read,
    mark_notification_read,
    record_sync_failure,
    resolve_sync_failures,
)
from .habits import (
    archive_habit,
    create_habit,
    delete_habit,
    history_count,
    reconcile_habit_rewards,
    restore_habit,
    save_time,
    set_done,
    update_habit,
    visible_habits,
    validate_day,
)
from .security import configure_security
from .summaries import best_week, recent_summary, summary_for_range
from .sync import apply_sync, changes_since


ROOT = Path(__file__).resolve().parents[1]
FRONTEND_DIR = ROOT / "frontend"


def _json_object() -> dict:
    payload = request.get_json()
    if not isinstance(payload, dict):
        raise ValueError("Request body must be a JSON object.")
    return payload


def create_app(db_path: Path = DB_FILE) -> Flask:
    load_dotenv(ROOT / ".env", override=False)
    app = Flask(__name__)
    app.config["DATABASE"] = Path(db_path)
    configure_security(app)
    init_db(app.config["DATABASE"])

    @app.get("/")
    def index():
        return send_from_directory(FRONTEND_DIR, "index.html")

    @app.get("/<path:asset>")
    def static_frontend(asset: str):
        if asset == "logo.svg":
            return send_from_directory(ROOT, "LOGO.svg")
        allowed = {"style.css", "store.js", "script.js"}
        if asset not in allowed:
            return jsonify(error="Not found."), 404
        return send_from_directory(FRONTEND_DIR, asset)

    @app.get("/api/health")
    def health():
        return jsonify(ok=True)

    @app.get("/api/bootstrap")
    def bootstrap():
        day = validate_day(request.args.get("date", date.today().isoformat()))
        with database(app.config["DATABASE"]) as db:
            habits = [habit_record(row, db) for row in db.execute("SELECT * FROM habits ORDER BY position, rowid")]
            return jsonify(
                habits=habits,
                day_habits=visible_habits(db, day),
                date=day,
                summary=summary_for_range(db),
                recent_30_days=recent_summary(db),
                most_active_week=best_week(db),
                rewards=_rewards(db),
                revision=db.execute("SELECT COALESCE(MAX(revision), 0) FROM sync_changes").fetchone()[0],
            )

    @app.get("/api/habits")
    def habits():
        day = validate_day(request.args.get("date", date.today().isoformat()))
        with database(app.config["DATABASE"]) as db:
            return jsonify(date=day, habits=visible_habits(db, day))

    @app.post("/api/habits")
    def add_habit():
        payload = _json_object()
        payload.setdefault("id", str(uuid4()))
        with database(app.config["DATABASE"]) as db:
            result = create_habit(db, payload)
        return jsonify(result), 201

    @app.put("/api/habits/<habit_id>")
    def edit_habit(habit_id: str):
        with database(app.config["DATABASE"]) as db:
            result = update_habit(db, habit_id, _json_object())
        return jsonify(result)

    @app.post("/api/habits/<habit_id>/archive")
    def archive(habit_id: str):
        with database(app.config["DATABASE"]) as db:
            result = archive_habit(db, habit_id)
        return jsonify(result)

    @app.post("/api/habits/<habit_id>/restore")
    def restore(habit_id: str):
        with database(app.config["DATABASE"]) as db:
            result = restore_habit(db, habit_id)
        return jsonify(result)

    @app.delete("/api/habits/<habit_id>")
    def delete(habit_id: str):
        with database(app.config["DATABASE"]) as db:
            result = delete_habit(db, habit_id)
        return jsonify(result)

    @app.get("/api/habits/archived")
    def archived():
        with database(app.config["DATABASE"]) as db:
            rows = db.execute("SELECT * FROM habits WHERE deleted=0 AND archived_at IS NOT NULL ORDER BY archived_at DESC, position").fetchall()
            return jsonify(habits=[habit_record(row, db) | {"history_days": history_count(db, row["id"])} for row in rows])

    @app.post("/api/habits/<habit_id>/value")
    def value(habit_id: str):
        body = _json_object()
        day = validate_day(body.get("date"))
        with database(app.config["DATABASE"]) as db:
            result = set_done(db, habit_id, day, body.get("done")) if "done" in body else None
            if result is None:
                seconds = body.get("seconds")
                if seconds is None:
                    raise ValueError("Provide done or seconds.")
                result = save_time(db, habit_id, day, seconds, grace_stop=body.get("grace_stop", False))
            points = reconcile_habit_rewards(db, day)
            return jsonify({**result, "points": points})

    @app.post("/api/habits/<habit_id>/units")
    def units(habit_id: str):
        body = _json_object()
        day = validate_day(body.get("date"))
        delta = body.get("delta")
        if delta not in {-1, 1}:
            raise ValueError("Delta must be 1 or -1.")
        with database(app.config["DATABASE"]) as db:
            from .habits import add_unit

            result = add_unit(db, habit_id, day, delta)
            points = reconcile_habit_rewards(db, day)
            return jsonify({**result, "points": points})

    @app.get("/api/habits/<habit_id>/history")
    def history(habit_id: str):
        with database(app.config["DATABASE"]) as db:
            rows = db.execute(
                "SELECT day, value, closed FROM habit_values WHERE habit_id=? ORDER BY day",
                (habit_id,),
            ).fetchall()
            return jsonify(days=[{"date": row["day"], "value": row["value"], "closed": bool(row["closed"])} for row in rows])

    @app.post("/api/habits/reorder")
    def reorder():
        ids = _json_object().get("ids")
        if not isinstance(ids, list) or len(ids) > 10_000 or any(not isinstance(item, str) for item in ids):
            raise ValueError("Provide a list of habit IDs.")
        if len(set(ids)) != len(ids):
            raise ValueError("Provide a unique list of habit IDs.")
        with database(app.config["DATABASE"]) as db:
            active_ids = [
                row["id"] for row in db.execute(
                    "SELECT id FROM habits WHERE deleted=0 AND archived_at IS NULL ORDER BY position, rowid"
                )
            ]
            if not set(ids).issubset(active_ids):
                raise ValueError("Reorder may only include active, unarchived habits.")
            visible = set(ids)
            iterator = iter(ids)
            ordered = [next(iterator) if habit_id in visible else habit_id for habit_id in active_ids]
            for position, habit_id in enumerate(ordered):
                db.execute("UPDATE habits SET position=?, updated_at=? WHERE id=?", (position, utc_now(), habit_id))
                record_change(db, "habit", habit_id, habit_record(db.execute("SELECT * FROM habits WHERE id=?", (habit_id,)).fetchone(), db))
        return jsonify(ok=True)

    @app.get("/api/sync")
    def get_changes():
        raw = request.args.get("since", "0")
        if not raw.isdigit():
            raise ValueError("since must be a non-negative revision.")
        with database(app.config["DATABASE"]) as db:
            return jsonify(changes_since(db, int(raw)))

    @app.post("/api/sync")
    def sync():
        with database(app.config["DATABASE"]) as db:
            body = _json_object()
            result = apply_sync(db, body)
            since = body.get("since", 0) if isinstance(body, dict) else 0
            return jsonify({**result, **changes_since(db, int(since)), "rewards": _rewards(db)})

    @app.post("/api/integrations/events")
    def integration_event():
        with database(app.config["DATABASE"]) as db:
            result = receive_event(db, _json_object())
        return jsonify(result)

    @app.get("/api/notifications")
    def notifications():
        with database(app.config["DATABASE"]) as db:
            return jsonify(get_notifications(db))

    @app.post("/api/notifications/<notification_id>/read")
    def read_notification(notification_id: str):
        with database(app.config["DATABASE"]) as db:
            if not mark_notification_read(db, notification_id):
                raise ValueError("Unread notification not found.")
        return jsonify(ok=True)

    @app.post("/api/notifications/read-all")
    def read_all_notifications():
        with database(app.config["DATABASE"]) as db:
            count = mark_all_notifications_read(db)
        return jsonify(ok=True, marked_read=count)

    @app.post("/api/notifications/sync-failure")
    def sync_failure():
        with database(app.config["DATABASE"]) as db:
            result = record_sync_failure(db)
        return jsonify(result), 201

    @app.post("/api/notifications/sync-success")
    def sync_success():
        with database(app.config["DATABASE"]) as db:
            resolved = resolve_sync_failures(db)
        return jsonify(ok=True, resolved=resolved)

    @app.get("/api/v1/summary")
    def summary():
        start, end = request.args.get("start"), request.args.get("end")
        with database(app.config["DATABASE"]) as db:
            result = summary_for_range(db, start, end)
            result["most_active_week"] = best_week(db)
            result["recent_30_days"] = recent_summary(db)
            return jsonify(result)

    @app.get("/api/v1/rewards")
    def rewards():
        with database(app.config["DATABASE"]) as db:
            return jsonify(_rewards(db))

    @app.post("/api/v1/rewards/<reward_id>/take")
    def claim_reward(reward_id: str):
        day = validate_day(_json_object().get("date"))
        with database(app.config["DATABASE"]) as db:
            take_reward(db, reward_id, day)
            return jsonify(_rewards(db))

    @app.errorhandler(ValueError)
    def value_error(error: ValueError):
        return jsonify(error=str(error)), 400

    @app.errorhandler(404)
    def not_found(_error):
        return jsonify(error="Not found."), 404

    @app.errorhandler(HTTPException)
    def http_error(error):
        if request.path.startswith("/api/"):
            return jsonify(error=error.description), error.code
        return error

    @app.errorhandler(Exception)
    def unhandled(error):
        app.logger.exception("Unhandled request error", exc_info=error)
        if request.path.startswith("/api/"):
            return jsonify(error="The server could not process this request."), 500
        return "The server could not process this request.", 500

    return app


def _rewards(db) -> dict:
    credits = [
        {
            "id": row["id"],
            "earned_at": row["earned_at"],
            "status": row["status"],
            "taken_at": row["taken_at"],
            "taken_day": row["taken_day"],
        }
        for row in db.execute("SELECT * FROM reward_credits ORDER BY earned_at, rowid")
    ]
    points = int(db.execute(
        "SELECT COUNT(*) FROM habit_reward_points WHERE status='pending'"
    ).fetchone()[0])
    pending_days = [
        {"date": row["day"], "point_index": row["point_index"]}
        for row in db.execute(
            "SELECT day, point_index FROM habit_reward_points WHERE status='pending' ORDER BY day, point_index"
        )
    ]
    return {"credits": credits, "points": points, "pending_days": pending_days}


def main() -> None:
    parser = argparse.ArgumentParser(description="Run the Whole Habits Flask server.")
    parser.add_argument("--host", default=CONFIG["app"]["host"])
    parser.add_argument("--port", type=int, default=CONFIG["app"]["port"])
    parser.add_argument("--database", type=Path, default=DB_FILE)
    args = parser.parse_args()
    app = create_app(args.database)
    app.run(host=args.host, port=args.port, debug=CONFIG["app"]["debug"], threaded=True)


if __name__ == "__main__":
    main()
