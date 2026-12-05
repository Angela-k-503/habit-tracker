import sqlite3
import tempfile
import unittest
from pathlib import Path

from backend.database import database, migrate


class DatabaseMigrationTests(unittest.TestCase):
    def test_legacy_completion_migration_preserves_history(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            path = Path(temp_dir) / "legacy.sqlite3"
            legacy_db = sqlite3.connect(path)
            try:
                with legacy_db:
                    legacy_db.executescript(
                        """
                        CREATE TABLE habits (
                            id TEXT PRIMARY KEY, name TEXT NOT NULL, category TEXT NOT NULL,
                            deleted INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL
                        );
                        CREATE TABLE completions (
                            habit_id TEXT NOT NULL, day TEXT NOT NULL, completed INTEGER NOT NULL,
                            updated_at TEXT NOT NULL, PRIMARY KEY (habit_id, day)
                        );
                        CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
                        CREATE TABLE reflections (
                            day TEXT PRIMARY KEY, text TEXT NOT NULL, updated_at TEXT NOT NULL
                        );
                        INSERT INTO habits VALUES('old-body', 'Walk', 'Body', 0, '2026-11-01T00:00:00+00:00');
                        INSERT INTO completions VALUES('old-body', '2026-11-01', 1, '2026-11-01T00:00:00+00:00');
                        INSERT INTO reflections VALUES('2026-11-01', 'Old reflection', '2026-11-01T00:00:00+00:00');
                        """
                    )
            finally:
                legacy_db.close()

            migrate(path)
            with database(path) as db:
                migrated = db.execute(
                    """
                    SELECT a.activity_name, a.unit, a.deleted, c.completed, v.value
                    FROM activity_logs a
                    JOIN completions c ON c.habit_id=a.habit_id AND c.day=a.day
                    JOIN habit_values v ON v.habit_id=a.habit_id AND v.day=a.day
                    WHERE a.habit_id='old-body'
                    """
                ).fetchone()
                self.assertIsNone(
                    db.execute(
                        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='reflections'"
                    ).fetchone()
                )

        self.assertIsNotNone(migrated)
        self.assertEqual(("Walk", "sessions", 0, 1, 1), tuple(migrated))


if __name__ == "__main__":
    unittest.main()
