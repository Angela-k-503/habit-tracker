package com.example.wholehabits;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

final class PhoneDatabase extends SQLiteOpenHelper {
    PhoneDatabase(Context context) {
        super(context, "phone.db", null, 5);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE habits (id TEXT PRIMARY KEY, name TEXT NOT NULL, tag TEXT, type TEXT NOT NULL, " +
            "tracking_source TEXT NOT NULL, app TEXT, track_by TEXT NOT NULL, target INTEGER NOT NULL, " +
            "unit TEXT NOT NULL, start_date TEXT NOT NULL, frequency TEXT NOT NULL, reminder TEXT, " +
            "position INTEGER NOT NULL DEFAULT 0, archived_at TEXT, deleted INTEGER NOT NULL DEFAULT 0)"
        );
        db.execSQL(
            "CREATE TABLE habit_values (habit_id TEXT NOT NULL, day TEXT NOT NULL, value INTEGER NOT NULL, " +
            "closed INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL, PRIMARY KEY(habit_id, day))"
        );
        db.execSQL(
            "CREATE TABLE timer (id INTEGER PRIMARY KEY CHECK(id=1), habit_id TEXT NOT NULL, day TEXT NOT NULL, " +
            "seconds INTEGER NOT NULL, started_at INTEGER, running INTEGER NOT NULL, paused INTEGER NOT NULL, finished INTEGER NOT NULL)"
        );
        db.execSQL(
            "CREATE TABLE sync_queue (sequence INTEGER PRIMARY KEY AUTOINCREMENT, entity TEXT NOT NULL, data TEXT NOT NULL)"
        );
        db.execSQL("CREATE TABLE rewards (id TEXT PRIMARY KEY, earned_at TEXT, status TEXT NOT NULL, taken_day TEXT)");
        db.execSQL("CREATE TABLE reward_points (day TEXT NOT NULL, point_index INTEGER NOT NULL, status TEXT NOT NULL, reward_id TEXT, PRIMARY KEY(day, point_index))");
        db.execSQL("CREATE TABLE habit_goals (habit_id TEXT NOT NULL, effective_from TEXT NOT NULL, goal INTEGER NOT NULL, PRIMARY KEY(habit_id, effective_from))");
        db.execSQL(
            "CREATE TABLE inbox_notifications (id TEXT PRIMARY KEY, kind TEXT NOT NULL, habit_id TEXT, " +
            "title TEXT NOT NULL, message TEXT NOT NULL, scheduled_for TEXT, status TEXT NOT NULL, " +
            "created_at TEXT NOT NULL, delivered_at TEXT, read_at TEXT, resolved_at TEXT, dedupe_key TEXT NOT NULL UNIQUE)"
        );
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 1) onCreate(db);
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS habit_goals (habit_id TEXT NOT NULL, effective_from TEXT NOT NULL, goal INTEGER NOT NULL, PRIMARY KEY(habit_id, effective_from))");
            db.execSQL("INSERT OR IGNORE INTO habit_goals(habit_id, effective_from, goal) SELECT id, start_date, target FROM habits");
        }
        if (oldVersion < 3) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS inbox_notifications (id TEXT PRIMARY KEY, kind TEXT NOT NULL, habit_id TEXT, " +
                "title TEXT NOT NULL, message TEXT NOT NULL, scheduled_for TEXT, status TEXT NOT NULL, " +
                "created_at TEXT NOT NULL, delivered_at TEXT, read_at TEXT, resolved_at TEXT, dedupe_key TEXT NOT NULL UNIQUE)"
            );
        }
        if (oldVersion < 4) {
            db.execSQL("UPDATE habits SET frequency='{\"type\":\"daily\",\"days\":[]}' WHERE frequency IS NULL OR TRIM(frequency)='' OR LOWER(TRIM(frequency))='null'");
            db.execSQL("UPDATE habits SET reminder=NULL WHERE LOWER(TRIM(reminder))='null'");
        }
        if (oldVersion < 5) {
            String today = java.time.LocalDate.now().toString();
            db.execSQL(
                "UPDATE habits SET start_date=COALESCE(" +
                    "(SELECT MIN(day) FROM habit_values WHERE habit_id=habits.id), ?) " +
                    "WHERE start_date<?",
                new Object[]{today, today});
        }
    }
}
