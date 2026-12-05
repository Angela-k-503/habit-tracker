CREATE TABLE IF NOT EXISTS habits (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    category TEXT NOT NULL CHECK(category IN ('Body', 'Mind', 'Spirit')),
    unit TEXT NOT NULL DEFAULT 'sessions',
    deleted INTEGER NOT NULL DEFAULT 0,
    updated_at TEXT NOT NULL,
    tag TEXT,
    habit_type TEXT NOT NULL DEFAULT 'build',
    tracking_source TEXT NOT NULL DEFAULT 'manual',
    automatic_app TEXT,
    track_by TEXT NOT NULL DEFAULT 'checkoff',
    goal INTEGER NOT NULL DEFAULT 1,
    start_date TEXT NOT NULL DEFAULT '1970-01-01',
    frequency TEXT NOT NULL DEFAULT '{"type":"daily","days":[]}',
    reminder TEXT,
    position INTEGER NOT NULL DEFAULT 0,
    step INTEGER NOT NULL DEFAULT 1,
    archived_at TEXT,
    revision INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS completions (
    habit_id TEXT NOT NULL,
    day TEXT NOT NULL,
    completed INTEGER NOT NULL CHECK(completed IN (0, 1)),
    updated_at TEXT NOT NULL,
    PRIMARY KEY (habit_id, day)
);

CREATE TABLE IF NOT EXISTS settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS activity_logs (
    id TEXT PRIMARY KEY,
    category TEXT NOT NULL CHECK(category IN ('Body', 'Mind', 'Spirit')),
    activity_name TEXT NOT NULL,
    quantity REAL NOT NULL DEFAULT 1 CHECK(quantity >= 0),
    unit TEXT NOT NULL DEFAULT 'sessions',
    duration_hours REAL NOT NULL DEFAULT 0 CHECK(duration_hours >= 0),
    day TEXT NOT NULL,
    source TEXT NOT NULL,
    external_id TEXT,
    habit_id TEXT,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK(deleted IN (0, 1)),
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    UNIQUE(source, external_id)
);

CREATE TABLE IF NOT EXISTS active_day_points (
    day TEXT PRIMARY KEY,
    status TEXT NOT NULL CHECK(status IN ('pending', 'converted')),
    earned_at TEXT NOT NULL,
    reward_id TEXT
);

CREATE TABLE IF NOT EXISTS reward_credits (
    id TEXT PRIMARY KEY,
    earned_at TEXT NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('available', 'taken')),
    taken_at TEXT,
    taken_day TEXT
);

CREATE TABLE IF NOT EXISTS habit_values (
    habit_id TEXT NOT NULL REFERENCES habits(id),
    day TEXT NOT NULL,
    value INTEGER NOT NULL DEFAULT 0 CHECK(value >= 0),
    closed INTEGER NOT NULL DEFAULT 0 CHECK(closed IN (0, 1)),
    updated_at TEXT NOT NULL,
    PRIMARY KEY (habit_id, day)
);

CREATE TABLE IF NOT EXISTS habit_goals (
    habit_id TEXT NOT NULL REFERENCES habits(id),
    effective_from TEXT NOT NULL,
    goal INTEGER NOT NULL CHECK(goal >= 0),
    PRIMARY KEY (habit_id, effective_from)
);

CREATE TABLE IF NOT EXISTS sync_changes (
    revision INTEGER PRIMARY KEY AUTOINCREMENT,
    entity_type TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    payload TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS habit_reward_points (
    day TEXT NOT NULL,
    point_index INTEGER NOT NULL CHECK(point_index IN (1, 2)),
    status TEXT NOT NULL CHECK(status IN ('pending', 'converted')),
    earned_at TEXT NOT NULL,
    reward_id TEXT,
    PRIMARY KEY (day, point_index)
);

CREATE TABLE IF NOT EXISTS integration_events (
    app TEXT NOT NULL,
    external_id TEXT NOT NULL,
    habit_id TEXT NOT NULL,
    day TEXT NOT NULL,
    track_by TEXT NOT NULL,
    payload TEXT NOT NULL,
    created_at TEXT NOT NULL,
    PRIMARY KEY (app, external_id)
);

CREATE TABLE IF NOT EXISTS inbox_notifications (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL CHECK(kind IN ('reminder', 'sync_failure')),
    habit_id TEXT,
    title TEXT NOT NULL,
    message TEXT NOT NULL,
    scheduled_for TEXT,
    status TEXT NOT NULL CHECK(status IN ('upcoming', 'unread', 'read', 'resolved')),
    created_at TEXT NOT NULL,
    delivered_at TEXT,
    read_at TEXT,
    resolved_at TEXT,
    dedupe_key TEXT NOT NULL UNIQUE
);

CREATE INDEX IF NOT EXISTS idx_inbox_notifications_status
    ON inbox_notifications(status, scheduled_for);
CREATE INDEX IF NOT EXISTS idx_sync_changes_revision ON sync_changes(revision);
