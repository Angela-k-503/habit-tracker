# Whole Habits repository guidance

## Commands

- Install PC dependencies:
  ```powershell
  python -m pip install -r requirements.txt
  ```
- Create the local sync token:
  ```powershell
  python -c "from pathlib import Path; import secrets; Path('.env').write_text('HABIT_TRACKER_TOKEN=' + secrets.token_urlsafe(32) + '\n', encoding='utf-8')"
  ```
- Run the desktop application on loopback:
  ```powershell
  python -m backend.app
  ```
- Run the LAN sync service:
  ```powershell
  python -m backend.app --host 0.0.0.0
  ```
- Run the Python test suite:
  ```powershell
  python -m unittest discover -s tests -p "test_*.py"
  ```
- Run one test:
  ```powershell
  python -m unittest discover -s tests -p "test_backend.py" -k test_static_frontend_and_security_headers
  ```
- Android: open `android/` in Android Studio with Android SDK 35 and JDK 17 or newer, then build/install the `app` module. From the repository root, build with `android\gradlew.bat assembleDebug`.

## Architecture

- `backend/app.py` is the Flask command-line entry point and application factory.
- The PC server uses Flask and SQLite. `backend/schema.sql` contains table and index DDL; `backend/database.py` owns connections and `migrate()` applies schema creation and upgrades. Activity and reward helpers live in `backend/activity.py`, summaries in `backend/summaries.py`, and strict date validation in `backend/dates.py`. The runtime database is `habits.sqlite3`; tests always use temporary database paths.
- `frontend/index.html` is the shared UI asset for desktop and Android. Flask serves it at `/`, while Android wraps the same asset in a WebView and exposes native bridges as `window.Android`.
- The Android app is in `android/app/src/main`. `MainActivity.java` provides sync, year-summary, reminder, and activity-notification bridges; `SecureTokenStore.java` keeps the sync token encrypted under Android Keystore.
- Desktop and Android share one data model: habits, completion state, activity logs, active-day points, and reward credits are synchronized through `/api/sync` and read or written through versioned `/api/v1` routes where appropriate. Android opens to the weekly calendar and uses a speed-dial menu for habit management, settings, and progress; offline habit changes are queued for sync.
- `habits.sqlite3` and `.env` are runtime secrets/state and must remain ignored. Never add the database or token to source control.

## Repository conventions

- Keep the category set limited to `Body`, `Mind`, and `Spirit`. Their exact spelling is enforced by SQLite checks and Python validation.
- Activity and check-in dates use strict local-calendar `YYYY-MM-DD` strings. Validate dates with `validate_day()` rather than accepting locale-dependent formats.
- Preserve soft deletion: archived habits remain in snapshots and history. Do not hard-delete habit records or existing activity history.
- Habit check-ins are stored as `activity_logs` with `source="habit_checkin"` and idempotent external IDs. Completion changes must update both `completions` and the mirrored log, then call `reconcile_active_day()` for changed dates.
- Non-manual activity logs require a stable `source` and a unique `external_id`. Idempotency is the `(source, external_id)` pair; the versioned batch route can receive new local IDs for the same external pair.
- An active day qualifies only when that date has an active habit check-in or mirrored log in all three categories. Fourteen pending qualifying days convert to one reward credit; correcting a check-in recalculates pending points but not already earned credits.
- Taking a reward creates a Spirit activity log for `Zero-Expectation Half-Day` and marks the reward credit taken.
- Loopback browsers may use the server without a bearer token. Non-loopback requests require `Authorization: Bearer <HABIT_TRACKER_TOKEN>`; preserve the loopback origin/host checks in `backend/security.py`.
- Sync request limits and validation apply consistently to all batch types. Preserve the JSON 400 behavior and the 10,000-record maximum for sync/versioned activity payloads.
- The UI stores offline Android state in WebView `localStorage`. Android-only secret storage uses `SecureTokenStore`, not `localStorage`; desktop browser requests use loopback authorization rather than a stored PC token.
- Add or adjust server behavior in `backend/app.py` and related backend modules. Cover API behavior in `tests/test_backend.py` and schema upgrades in `tests/test_migrations.py`, using temporary SQLite databases.
