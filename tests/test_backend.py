import tempfile
import unittest
from datetime import date, datetime, timedelta
from pathlib import Path

from backend.app import create_app
from backend.config import CONFIG
from backend.database import DB_FILE, database


class FlaskBackendTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.db_path = Path(self.temporary.name) / "tracker.sqlite3"
        self.app = create_app(self.db_path)
        self.app.testing = True
        self.client = self.app.test_client()
        self.headers = {
            "Content-Type": "application/json",
            "X-Requested-With": "XMLHttpRequest",
        }

    def tearDown(self):
        self.temporary.cleanup()

    def create_habit(self, **overrides):
        body = {
            "id": "123e4567-e89b-42d3-a456-426614174000",
            "name": "Read",
            "tag": "Focus",
            "type": "build",
            "tracking_source": "manual",
            "track_by": "cumulative",
            "target": 3,
            "unit": "pages",
            "start_date": date.today().isoformat(),
            "frequency": {"type": "daily", "days": []},
        }
        body.update(overrides)
        return self.client.post("/api/habits", json=body, headers=self.headers)

    def test_static_frontend_and_security_headers(self):
        response = self.client.get("/")
        self.assertEqual(200, response.status_code)
        self.assertIn(b"Whole Habits", response.get_data())
        self.assertIn("Content-Security-Policy", response.headers)
        self.assertEqual("nosniff", response.headers["X-Content-Type-Options"])
        self.assertEqual("no-referrer", response.headers["Referrer-Policy"])
        self.assertEqual("no-store", self.client.get("/api/bootstrap").headers["Cache-Control"])
        static = self.client.get("/store.js")
        self.assertEqual(200, static.status_code)
        static.close()
        logo = self.client.get("/logo.svg")
        self.assertEqual(200, logo.status_code)
        self.assertEqual("image/svg+xml", logo.mimetype)
        self.assertIn(b"<svg", logo.get_data()[:500])
        logo.close()
        self.assertEqual(404, self.client.get("/README.md").status_code)
        response.close()

    def test_toml_configuration_is_loaded_for_app_database_and_security(self):
        self.assertEqual(8765, CONFIG["app"]["port"])
        self.assertEqual("habits.sqlite3", DB_FILE.name)
        self.assertEqual("Strict", self.app.config["SESSION_COOKIE_SAMESITE"])
        self.assertTrue(self.app.config["SESSION_COOKIE_HTTPONLY"])
        self.assertTrue(self.app.config["SESSION_COOKIE_SECURE"])
        response = self.client.get("/")
        try:
            self.assertEqual(CONFIG["security"]["content_security_policy"],
                             response.headers["Content-Security-Policy"])
        finally:
            response.close()

    def test_write_requires_requested_with_and_json(self):
        no_header = self.client.post("/api/habits", json={"name": "Read"})
        self.assertEqual(400, no_header.status_code)
        wrong_type = self.client.post(
            "/api/habits",
            data="{}",
            content_type="text/plain",
            headers={"X-Requested-With": "XMLHttpRequest"},
        )
        self.assertEqual(415, wrong_type.status_code)
        non_object = self.client.post("/api/habits", json=[], headers=self.headers)
        self.assertEqual(400, non_object.status_code)

    def test_cumulative_values_and_historical_frequency(self):
        created = self.create_habit()
        self.assertEqual(201, created.status_code)
        habit_id = created.json["id"]
        day = date.today().isoformat()
        added = self.client.post(
            f"/api/habits/{habit_id}/units",
            json={"date": day, "delta": 1},
            headers=self.headers,
        )
        self.assertEqual(200, added.status_code)
        self.assertEqual(1, added.json["value"])
        self.assertEqual("Focus", self.client.get(f"/api/habits?date={day}").json["habits"][-1]["tag"])
        history = self.client.get(f"/api/habits/{habit_id}/history")
        self.assertEqual(day, history.json["days"][0]["date"])

    def test_reward_points_follow_three_and_bonus_rule(self):
        day = date.today().isoformat()
        habit_ids = [
            "starter-body-exercise",
            "starter-body-clean",
            "starter-body-sleep",
            "starter-mind-ccna",
        ]
        points = []
        for habit_id in habit_ids:
            response = self.client.post(
                f"/api/habits/{habit_id}/value",
                json={"date": day, "done": True},
                headers=self.headers,
            )
            self.assertEqual(200, response.status_code)
            points.append(response.json["points"])
        self.assertEqual([0, 0, 1, 2], points)
        self.assertEqual(2, self.client.get("/api/v1/rewards").json["points"])

    def test_start_date_and_tracking_type_lock_after_history(self):
        created = self.create_habit(track_by="checkoff")
        habit_id = created.json["id"]
        day = date.today().isoformat()
        saved = self.client.post(
            f"/api/habits/{habit_id}/value",
            json={"date": day, "done": True},
            headers=self.headers,
        )
        self.assertEqual(200, saved.status_code)
        changed = self.client.put(
            f"/api/habits/{habit_id}",
            json={"track_by": "cumulative"},
            headers=self.headers,
        )
        self.assertEqual(400, changed.status_code)

    def test_start_date_cannot_be_moved_to_the_past_without_history(self):
        created = self.create_habit()
        yesterday = (date.today() - timedelta(days=1)).isoformat()
        changed = self.client.put(
            f"/api/habits/{created.json['id']}",
            json={"start_date": yesterday},
            headers=self.headers,
        )
        self.assertEqual(400, changed.status_code)
        self.assertIn("today or later", changed.json["error"])

    def test_automatic_app_type_is_unique(self):
        first = self.create_habit(
            id="123e4567-e89b-42d3-a456-426614174001",
            tracking_source="automatic",
            app="reader",
            track_by="cumulative",
        )
        self.assertEqual(201, first.status_code)
        duplicate = self.create_habit(
            id="123e4567-e89b-42d3-a456-426614174002",
            tracking_source="automatic",
            app="reader",
            track_by="cumulative",
        )
        self.assertEqual(400, duplicate.status_code)

    def test_quit_timer_grace_only_applies_when_requested(self):
        created = self.create_habit(
            id="123e4567-e89b-42d3-a456-426614174003",
            type="quit",
            track_by="timer",
            target=120,
            unit="seconds",
        )
        self.assertEqual(201, created.status_code)
        habit_id = created.json["id"]
        day = date.today().isoformat()
        regular_edit = self.client.post(
            f"/api/habits/{habit_id}/value",
            json={"date": day, "seconds": 150},
            headers=self.headers,
        )
        self.assertEqual(150, regular_edit.json["value"])
        grace_stop = self.client.post(
            f"/api/habits/{habit_id}/value",
            json={"date": day, "seconds": 150, "grace_stop": True},
            headers=self.headers,
        )
        self.assertEqual(120, grace_stop.json["value"])
        early_stop = self.client.post(
            f"/api/habits/{habit_id}/value",
            json={"date": day, "seconds": 90, "grace_stop": True},
            headers=self.headers,
        )
        self.assertEqual(90, early_stop.json["value"])

    def test_goal_history_survives_sync_and_is_date_specific(self):
        habit = {
            "id": "123e4567-e89b-42d3-a456-426614174004",
            "name": "Read",
            "type": "build",
            "tracking_source": "manual",
            "track_by": "cumulative",
            "target": 4,
            "unit": "pages",
            "start_date": "2020-01-01",
            "frequency": {"type": "daily", "days": []},
            "goal_history": [
                {"effective_from": "2020-01-01", "goal": 2},
                {"effective_from": "2023-01-01", "goal": 4},
            ],
        }
        response = self.client.post(
            "/api/sync",
            json={"since": 0, "changes": [{"entity": "habit", "data": habit}]},
            headers=self.headers,
        )
        self.assertEqual(200, response.status_code)
        old_habits = self.client.get("/api/habits?date=2022-12-31").json["habits"]
        current_habits = self.client.get("/api/habits?date=2023-01-01").json["habits"]
        old_goal = next(item["goal"] for item in old_habits if item["id"] == habit["id"])
        current_goal = next(item["goal"] for item in current_habits if item["id"] == habit["id"])
        self.assertEqual(2, old_goal)
        self.assertEqual(4, current_goal)
        synced_habit = next(
            item["data"] for item in response.json["changes"] if item["data"].get("id") == habit["id"]
        )
        self.assertEqual(habit["goal_history"], synced_habit["goal_history"])

    def test_integration_event_is_idempotent(self):
        created = self.create_habit(
            tracking_source="automatic",
            app="reader",
            track_by="cumulative",
        )
        self.assertEqual(201, created.status_code)
        body = {
            "app": "reader",
            "track_by": "cumulative",
            "external_id": "reader-session-unique",
            "date": date.today().isoformat(),
            "amount": 5,
        }
        first = self.client.post("/api/integrations/events", json=body, headers=self.headers)
        retry = self.client.post("/api/integrations/events", json=body, headers=self.headers)
        self.assertEqual(200, first.status_code)
        self.assertEqual(5, first.json["value"])
        self.assertTrue(retry.json["duplicate"])
        self.assertEqual(5, self.client.get("/api/habits").json["habits"][-1]["value"])

    def test_reminder_inbox_records_upcoming_and_delivers_due_reminders(self):
        created = self.create_habit(
            id="123e4567-e89b-42d3-a456-426614174005",
            name="Read a book",
            reminder={"enabled": True, "kind": "at", "time": "09:00"},
        )
        self.assertEqual(201, created.status_code)

        upcoming = self.client.get("/api/notifications")
        self.assertEqual(200, upcoming.status_code)
        self.assertEqual(0, upcoming.json["unread_count"])
        reminder = next(item for item in upcoming.json["upcoming"] if item["habit_id"] == created.json["id"])
        self.assertEqual("You have a scheduled task - Read a book", reminder["message"])
        self.assertEqual("upcoming", reminder["status"])

        with database(self.db_path) as db:
            db.execute(
                "UPDATE inbox_notifications SET scheduled_for=? WHERE id=?",
                ((datetime.now().astimezone() - timedelta(minutes=1)).isoformat(timespec="minutes"), reminder["id"]),
            )
        delivered = self.client.get("/api/notifications")
        self.assertEqual(1, delivered.json["unread_count"])
        self.assertEqual("unread", delivered.json["notifications"][0]["status"])
        read = self.client.post(
            f"/api/notifications/{reminder['id']}/read",
            json={},
            headers=self.headers,
        )
        self.assertEqual(200, read.status_code)
        self.assertEqual(0, self.client.get("/api/notifications").json["unread_count"])

    def test_sync_failure_inbox_can_be_read_and_resolved(self):
        first = self.client.post("/api/notifications/sync-failure", json={}, headers=self.headers)
        retry = self.client.post("/api/notifications/sync-failure", json={}, headers=self.headers)
        self.assertEqual(201, first.status_code)
        self.assertEqual(first.json["id"], retry.json["id"])
        self.assertEqual(1, self.client.get("/api/notifications").json["unread_count"])

        read_all = self.client.post("/api/notifications/read-all", json={}, headers=self.headers)
        self.assertEqual(1, read_all.json["marked_read"])
        self.assertEqual(0, self.client.get("/api/notifications").json["unread_count"])

        resolved = self.client.post("/api/notifications/sync-success", json={}, headers=self.headers)
        self.assertEqual(1, resolved.json["resolved"])
        self.assertEqual([], self.client.get("/api/notifications").json["notifications"])

    def test_delete_requires_archive_and_erases_history(self):
        habit_id = "123e4567-e89b-42d3-a456-426614174000"
        self.assertEqual(201, self.create_habit(id=habit_id, track_by="checkoff").status_code)
        day = date.today().isoformat()
        self.client.post(
            f"/api/habits/{habit_id}/value",
            json={"date": day, "done": True},
            headers=self.headers,
        )
        self.assertEqual(400, self.client.delete(f"/api/habits/{habit_id}", headers=self.headers).status_code)
        self.client.post(f"/api/habits/{habit_id}/archive", json={}, headers=self.headers)
        self.assertEqual(200, self.client.delete(f"/api/habits/{habit_id}", headers=self.headers).status_code)
        self.assertEqual([], self.client.get(f"/api/habits/{habit_id}/history").json["days"])


if __name__ == "__main__":
    unittest.main()
