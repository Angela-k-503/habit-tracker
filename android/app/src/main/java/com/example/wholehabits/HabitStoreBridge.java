package com.example.wholehabits;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.util.Log;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

final class HabitStoreBridge {
    private static final String PREFERENCES = "whole-habits";
    private static final String TAG = "HabitStoreBridge";
    private final Context context;
    private final Activity activity;
    private final PhoneDatabase helper;
    private volatile boolean requestingNotifications;

    HabitStoreBridge(Context context) {
        this.context = context.getApplicationContext();
        this.activity = (Activity) context;
        helper = new PhoneDatabase(context);
    }

    private void validateStartDate(String value, boolean allowHistorical) {
        LocalDate startDate;
        try {
            startDate = LocalDate.parse(value);
        } catch (java.time.format.DateTimeParseException exception) {
            throw new IllegalArgumentException("Start date must use YYYY-MM-DD format.");
        }
        if (!allowHistorical && startDate.isBefore(LocalDate.now())) {
            throw new IllegalArgumentException("Start date must be today or later.");
        }
    }

    private String oldStartDate(SQLiteDatabase db, String id) {
        Cursor cursor = db.rawQuery("SELECT start_date FROM habits WHERE id=?", new String[]{id});
        String value = cursor.moveToFirst() ? cursor.getString(0) : today();
        cursor.close();
        return value;
    }

    private interface Operation {
        Object run() throws Exception;
    }

    private String safe(Operation operation) {
        try {
            Object value = operation.run();
            return value == null ? "null" : value.toString();
        } catch (Exception exception) {
            Log.e(TAG, "Native store bridge operation failed.", exception);
            JSONObject error = new JSONObject();
            try {
                error.put("error", exception.getMessage() == null ? "Phone database operation failed." : exception.getMessage());
            } catch (JSONException ignored) {
                return "{\"error\":\"Phone database operation failed.\"}";
            }
            return error.toString();
        }
    }

    private String legacyStartDate(JSONObject completions, String habitId) throws JSONException {
        if (completions == null) return today();
        JSONArray keys = completions.names();
        if (keys == null) return today();
        String prefix = habitId + "|";
        LocalDate earliest = null;
        for (int i = 0; i < keys.length(); i++) {
            String key = keys.optString(i);
            if (!key.startsWith(prefix)) continue;
            try {
                LocalDate day = LocalDate.parse(key.substring(prefix.length()));
                if (earliest == null || day.isBefore(earliest)) earliest = day;
            } catch (java.time.format.DateTimeParseException ignored) {
                continue;
            }
        }
        return earliest == null ? today() : earliest.toString();
    }

    private static JSONObject input(String json) throws JSONException {
        JSONObject object = objectFromJson(json, new JSONObject(), "bridge payload");
        return object;
    }

    private static JSONObject objectFromJson(String json, JSONObject fallback, String field) throws JSONException {
        if (json == null || json.trim().isEmpty() || "null".equalsIgnoreCase(json.trim())) return fallback;
        Object value = new JSONTokener(json).nextValue();
        if (value instanceof JSONObject) return (JSONObject) value;
        throw new JSONException(field + " must be a JSON object.");
    }

    private SQLiteDatabase db() {
        return helper.getWritableDatabase();
    }

    private static String today() {
        return LocalDate.now().toString();
    }

    private void queue(SQLiteDatabase db, String entity, JSONObject data) {
        ContentValues values = new ContentValues();
        values.put("entity", entity);
        values.put("data", data.toString());
        db.insert("sync_queue", null, values);
    }

    private JSONObject row(Cursor cursor, String day) throws JSONException {
        JSONObject result = new JSONObject();
        String id = cursor.getString(cursor.getColumnIndexOrThrow("id"));
        result.put("id", id);
        result.put("name", cursor.getString(cursor.getColumnIndexOrThrow("name")));
        putNullable(result, "tag", cursor.getString(cursor.getColumnIndexOrThrow("tag")));
        result.put("type", cursor.getString(cursor.getColumnIndexOrThrow("type")));
        result.put("tracking_source", cursor.getString(cursor.getColumnIndexOrThrow("tracking_source")));
        putNullable(result, "app", cursor.getString(cursor.getColumnIndexOrThrow("app")));
        result.put("track_by", cursor.getString(cursor.getColumnIndexOrThrow("track_by")));
        long target = cursor.getLong(cursor.getColumnIndexOrThrow("target"));
        if (day != null) {
            Cursor goalCursor = db().rawQuery(
                "SELECT goal FROM habit_goals WHERE habit_id=? AND effective_from<=? ORDER BY effective_from DESC LIMIT 1",
                new String[]{id, day});
            if (goalCursor.moveToFirst()) target = goalCursor.getLong(0);
            goalCursor.close();
        }
        result.put("target", target);
        result.put("goal", target);
        result.put("unit", cursor.getString(cursor.getColumnIndexOrThrow("unit")));
        result.put("start_date", cursor.getString(cursor.getColumnIndexOrThrow("start_date")));
        result.put("frequency", objectFromJson(
            cursor.getString(cursor.getColumnIndexOrThrow("frequency")),
            new JSONObject("{\"type\":\"daily\",\"days\":[]}"),
            "frequency"));
        String reminder = cursor.getString(cursor.getColumnIndexOrThrow("reminder"));
        result.put("reminder", reminder == null || "null".equalsIgnoreCase(reminder.trim())
            ? JSONObject.NULL
            : objectFromJson(reminder, new JSONObject(), "reminder"));
        result.put("position", cursor.getInt(cursor.getColumnIndexOrThrow("position")));
        putNullable(result, "archived_at", cursor.getString(cursor.getColumnIndexOrThrow("archived_at")));
        result.put("deleted", cursor.getInt(cursor.getColumnIndexOrThrow("deleted")) != 0);
        if (day != null) {
            Cursor values = db().rawQuery(
                "SELECT value, closed FROM habit_values WHERE habit_id=? AND day=?",
                new String[]{id, day});
            int value = 0;
            boolean closed = false;
            if (values.moveToFirst()) {
                value = values.getInt(0);
                closed = values.getInt(1) != 0;
            }
            values.close();
            result.put("value", value);
            result.put("closed", closed);
        }
        return result;
    }

    private boolean scheduled(JSONObject habit, String day) throws Exception {
        if (day.compareTo(habit.getString("start_date")) < 0) return false;
        if (!habit.isNull("archived_at") && day.compareTo(habit.getString("archived_at")) >= 0) return false;
        LocalDate date = LocalDate.parse(day);
        JSONObject frequency = habit.optJSONObject("frequency");
        if (frequency == null) frequency = new JSONObject("{\"type\":\"daily\",\"days\":[]}");
        String type = frequency.optString("type", "daily");
        if ("weekdays".equals(type)) return date.getDayOfWeek().getValue() <= 5;
        if ("custom".equals(type)) {
            JSONArray days = frequency.optJSONArray("days");
            if (days == null) return false;
            for (int i = 0; i < days.length(); i++) {
                if (days.optInt(i, -1) == date.getDayOfWeek().getValue() - 1) return true;
            }
            return false;
        }
        return true;
    }

    private JSONObject saveHabit(SQLiteDatabase db, JSONObject data, boolean update) throws Exception {
        String id = data.optString("id", "");
        if (id.isEmpty()) throw new IllegalArgumentException("Habit ID is required.");
        String name = data.optString("name", "").trim();
        if (name.isEmpty() || name.length() > 120) throw new IllegalArgumentException("Habit name must be 1–120 characters.");
        String trackBy = data.optString("track_by", "checkoff");
        String source = data.optString("tracking_source", "manual");
        String type = data.optString("type", "build");
        if (!"checkoff".equals(trackBy) && !"cumulative".equals(trackBy) && !"timer".equals(trackBy)) {
            throw new IllegalArgumentException("Track by must be checkoff, cumulative, or timer.");
        }
        if (!"manual".equals(source) && !"automatic".equals(source)) {
            throw new IllegalArgumentException("Tracking source must be manual or automatic.");
        }
        if (!"build".equals(type) && !"quit".equals(type)) {
            throw new IllegalArgumentException("Type must be build or quit.");
        }
        if ("automatic".equals(source) && "timer".equals(trackBy)) throw new IllegalArgumentException("Automatic tracking cannot use a timer.");
        if ("automatic".equals(source)) {
            Cursor duplicate = db.rawQuery(
                "SELECT 1 FROM habits WHERE id<>? AND deleted=0 AND tracking_source='automatic' AND app=? AND track_by=?",
                new String[]{id, data.optString("app"), trackBy});
            boolean exists = duplicate.moveToFirst();
            duplicate.close();
            if (exists) throw new IllegalArgumentException("An automatic habit already uses this app and tracking type.");
        }
        long previousTarget = -1;
        Object rawTarget = data.has("target") ? data.opt("target") : 1;
        if (!(rawTarget instanceof Number) || ((Number) rawTarget).doubleValue() != ((Number) rawTarget).longValue()) {
            throw new IllegalArgumentException("Target or limit must be a non-negative integer.");
        }
        long target = ((Number) rawTarget).longValue();
        if (target < 0 || target > 100_000) {
            throw new IllegalArgumentException("Target or limit must be a non-negative integer.");
        }
        String unit = data.optString("unit", "times").trim();
        if (unit.isEmpty() || unit.length() > 32) throw new IllegalArgumentException("Unit must be between 1 and 32 characters.");
        if (update) {
            Cursor previous = db.rawQuery("SELECT target FROM habits WHERE id=?", new String[]{id});
            if (previous.moveToFirst()) previousTarget = previous.getLong(0);
            previous.close();
        }
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("name", name);
        putNullable(values, "tag", data.optString("tag", null));
        values.put("type", type);
        values.put("tracking_source", source);
        putNullable(values, "app", data.optString("app", null));
        values.put("track_by", trackBy);
        values.put("target", target);
        values.put("unit", unit);
        values.put("start_date", data.optString("start_date", today()));
        values.put("frequency", data.optJSONObject("frequency") == null
            ? "{\"type\":\"daily\",\"days\":[]}" : data.optJSONObject("frequency").toString());
        putNullable(values, "reminder", data.isNull("reminder") ? null : data.optJSONObject("reminder") == null ? null : data.optJSONObject("reminder").toString());
        values.put("position", data.optInt("position", maxPosition(db) + 1));
        putNullable(values, "archived_at", data.optString("archived_at", null));
        values.put("deleted", data.optBoolean("deleted", false));
        if (update) {
            db.update("habits", values, "id=?", new String[]{id});
        } else {
            db.insertOrThrow("habits", null, values);
        }
        JSONArray goalHistory = data.optJSONArray("goal_history");
        if (goalHistory != null) {
            db.delete("habit_goals", "habit_id=?", new String[]{id});
            for (int i = 0; i < goalHistory.length(); i++) {
                JSONObject item = goalHistory.optJSONObject(i);
                if (item == null) {
                    throw new IllegalArgumentException("Habit goal history entries must be objects.");
                }
                ContentValues goal = new ContentValues();
                goal.put("habit_id", id);
                goal.put("effective_from", item.getString("effective_from"));
                goal.put("goal", item.getLong("goal"));
                db.insertOrThrow("habit_goals", null, goal);
            }
        } else if (!update) {
            ContentValues goal = new ContentValues();
            goal.put("habit_id", id);
            goal.put("effective_from", data.optString("start_date", today()));
            goal.put("goal", data.optLong("target", 1));
            db.insertOrThrow("habit_goals", null, goal);
        } else if (previousTarget != data.optLong("target", 1)) {
            ContentValues goal = new ContentValues();
            goal.put("habit_id", id);
            goal.put("effective_from", today());
            goal.put("goal", data.optLong("target", 1));
            db.insertWithOnConflict("habit_goals", null, goal, SQLiteDatabase.CONFLICT_REPLACE);
        }
        JSONObject saved = data;
        Cursor query = db.rawQuery("SELECT * FROM habits WHERE id=?", new String[]{id});
        if (query.moveToFirst()) saved = row(query, null);
        query.close();
        scheduleReminder(id, name, data.optJSONObject("reminder"));
        return saved;
    }

    private static int maxPosition(SQLiteDatabase db) {
        Cursor cursor = db.rawQuery("SELECT COALESCE(MAX(position),-1) FROM habits", null);
        int result = cursor.moveToFirst() ? cursor.getInt(0) : -1;
        cursor.close();
        return result;
    }

    private static void putNullable(ContentValues values, String key, String value) {
        if (value == null || value.isEmpty() || "null".equals(value)) values.putNull(key);
        else values.put(key, value);
    }

    private static void putNullable(JSONObject object, String key, String value) throws JSONException {
        object.put(key, value == null ? JSONObject.NULL : value);
    }

    private JSONObject valueChange(SQLiteDatabase db, String id, String day, int value, boolean closed) throws Exception {
        if (day.compareTo(today()) > 0) throw new IllegalArgumentException("Future dates cannot be changed.");
        ContentValues values = new ContentValues();
        values.put("habit_id", id);
        values.put("day", day);
        values.put("value", value);
        values.put("closed", closed);
        values.put("updated_at", java.time.Instant.now().toString());
        db.insertWithOnConflict("habit_values", null, values, SQLiteDatabase.CONFLICT_REPLACE);
        JSONObject data = new JSONObject();
        data.put("habit_id", id);
        data.put("date", day);
        data.put("value", value);
        data.put("closed", closed);
        data.put("updated_at", values.getAsString("updated_at"));
        queue(db, "value", data);
        reconcilePoints(db, day);
        return data;
    }

    private void reconcilePoints(SQLiteDatabase db, String day) throws Exception {
        Cursor converted = db.rawQuery(
            "SELECT 1 FROM reward_points WHERE day=? AND status='converted' LIMIT 1", new String[]{day});
        boolean alreadyConverted = converted.moveToFirst();
        converted.close();
        if (alreadyConverted) return;
        int activeTotal = 0, passing = 0;
        Cursor all = db.rawQuery("SELECT * FROM habits WHERE deleted=0 AND (archived_at IS NULL OR archived_at>?)", new String[]{day});
        while (all.moveToNext()) {
            JSONObject habit = row(all, day);
            if (!scheduled(habit, day)) continue;
            activeTotal++;
            int value = habit.optInt("value", 0);
            int goal = habit.optInt("goal", 1);
            boolean passes = "quit".equals(habit.optString("type")) ? value <= goal : value >= goal;
            if (passes) passing++;
        }
        all.close();
        int earned = passing == 3 ? 1 : passing >= 4 && activeTotal >= 4 ? 2 : 0;
        db.delete("reward_points", "day=? AND status='pending'", new String[]{day});
        for (int i = 1; i <= earned; i++) {
            ContentValues point = new ContentValues();
            point.put("day", day);
            point.put("point_index", i);
            point.put("status", "pending");
            db.insertWithOnConflict("reward_points", null, point, SQLiteDatabase.CONFLICT_REPLACE);
        }
        while (true) {
            Cursor pending = db.rawQuery(
                "SELECT day, point_index FROM reward_points WHERE status='pending' ORDER BY day, point_index LIMIT 14", null);
            if (pending.getCount() < 14) {
                pending.close();
                return;
            }
            StringBuilder name = new StringBuilder();
            java.util.ArrayList<String[]> selected = new java.util.ArrayList<>();
            while (pending.moveToNext()) {
                String pointDay = pending.getString(0);
                int pointIndex = pending.getInt(1);
                if (name.length() > 0) name.append(',');
                name.append(pointDay).append(':').append(pointIndex);
                selected.add(new String[]{pointDay, Integer.toString(pointIndex)});
            }
            pending.close();
            String rewardId = uuid5("whole-habits:reward:" + name);
            ContentValues reward = new ContentValues();
            reward.put("id", rewardId);
            reward.put("earned_at", java.time.Instant.now().toString());
            reward.put("status", "available");
            db.insertWithOnConflict("rewards", null, reward, SQLiteDatabase.CONFLICT_IGNORE);
            for (String[] point : selected) {
                ContentValues update = new ContentValues();
                update.put("status", "converted");
                update.put("reward_id", rewardId);
                db.update("reward_points", update, "day=? AND point_index=?", point);
            }
        }
    }

    private static String uuid5(String name) throws Exception {
        byte[] namespace = new byte[]{
            (byte) 0x6b, (byte) 0xa7, (byte) 0xb8, (byte) 0x11, (byte) 0x9d, (byte) 0xad,
            0x11, (byte) 0xd1, (byte) 0x80, (byte) 0xb4, 0x00, (byte) 0xc0, 0x4f, (byte) 0xd4, 0x30, (byte) 0xc8
        };
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        sha1.update(namespace);
        byte[] hash = sha1.digest(name.getBytes(StandardCharsets.UTF_8));
        hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
        hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
        ByteBuffer bytes = ByteBuffer.wrap(hash);
        return new UUID(bytes.getLong(), bytes.getLong()).toString();
    }

    @JavascriptInterface
    public String init(String payload) {
        return safe(() -> {
            JSONObject data = input(payload);
            Object legacyValue = data.opt("legacy");
            if (legacyValue instanceof String) {
                String legacy = ((String) legacyValue).trim();
                if (!legacy.isEmpty() && !"null".equalsIgnoreCase(legacy)) {
                    migrateLegacy(objectFromJson(legacy, new JSONObject(), "legacy state"));
                }
            }
            String server = data.optString("server", "").trim().replaceAll("/+$", "");
            if (!server.isEmpty()) {
                validateServerUrl(server);
                context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putString("serverUrl", server).apply();
            }
            JSONObject result = new JSONObject();
            result.put("ok", true);
            return result;
        });
    }

    private void migrateLegacy(JSONObject old) throws Exception {
        SQLiteDatabase db = db();
        JSONArray habits = old.optJSONArray("habits");
        if (habits != null) {
            db.beginTransaction();
            try {
                JSONObject completions = old.optJSONObject("completions");
                for (int i = 0; i < habits.length(); i++) {
                    JSONObject habit = habits.optJSONObject(i);
                    if (habit == null) continue;
                    String id = habit.optString("id");
                    if (id.isEmpty()) continue;
                    Cursor existing = db.rawQuery("SELECT 1 FROM habits WHERE id=?", new String[]{id});
                    boolean found = existing.moveToFirst();
                    existing.close();
                    if (found) continue;
                    JSONObject migrated = new JSONObject();
                    migrated.put("id", id);
                    migrated.put("name", habit.optString("name", "Habit"));
                    migrated.put("tag", habit.optString("category", ""));
                    migrated.put("type", "build");
                    migrated.put("tracking_source", "manual");
                    migrated.put("track_by", "checkoff");
                    migrated.put("target", 1);
                    migrated.put("unit", habit.optString("unit", "times"));
                    migrated.put("start_date", legacyStartDate(completions, id));
                    migrated.put("frequency", new JSONObject("{\"type\":\"daily\",\"days\":[]}"));
                    if (habit.optBoolean("deleted")) migrated.put("archived_at", today());
                    JSONObject saved = saveHabit(db, migrated, false);
                    queue(db, "habit", saved);
                }
                if (completions != null) {
                    JSONArray keys = completions.names();
                    if (keys != null) {
                        for (int i = 0; i < keys.length(); i++) {
                            String key = keys.getString(i);
                            int split = key.lastIndexOf('|');
                            if (split < 1) continue;
                            Object item = completions.get(key);
                            boolean completed = item instanceof JSONObject
                                ? ((JSONObject) item).optBoolean("completed") : item instanceof Boolean && (Boolean) item;
                            valueChange(db, key.substring(0, split), key.substring(split + 1), completed ? 1 : 0, completed);
                        }
                        JSONArray rewards = old.optJSONArray("rewards");
                        if (rewards != null) {
                            for (int i = 0; i < rewards.length(); i++) {
                                JSONObject reward = rewards.optJSONObject(i);
                                if (reward == null) continue;
                                ContentValues credit = new ContentValues();
                                credit.put("id", reward.optString("id"));
                                credit.put("earned_at", reward.optString("earned_at"));
                                credit.put("status", reward.optString("status", "available"));
                                putNullable(credit, "taken_day", reward.optString("taken_day", null));
                                db.insertWithOnConflict("rewards", null, credit, SQLiteDatabase.CONFLICT_IGNORE);
                            }
                        }
                        JSONArray points = old.optJSONArray("active_day_points");
                        if (points != null) {
                            for (int i = 0; i < points.length(); i++) {
                                JSONObject point = points.optJSONObject(i);
                                if (point == null) continue;
                                ContentValues credit = new ContentValues();
                                credit.put("day", point.optString("date"));
                                credit.put("point_index", 1);
                                credit.put("status", point.optString("status", "pending"));
                                db.insertWithOnConflict("reward_points", null, credit, SQLiteDatabase.CONFLICT_IGNORE);
                            }
                        }
                    }
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
    }

    @JavascriptInterface
    public String getHabits(String payload) {
        return safe(() -> {
            String day = input(payload).optString("date", today());
            JSONArray result = new JSONArray();
            Cursor cursor = db().rawQuery("SELECT * FROM habits WHERE deleted=0 ORDER BY position, rowid", null);
            while (cursor.moveToNext()) {
                JSONObject habit = row(cursor, day);
                if (scheduled(habit, day)) result.put(habit);
            }
            cursor.close();
            return result;
        });
    }

    @JavascriptInterface
    public String setDone(String payload) {
        return safe(() -> {
            JSONObject data = input(payload);
            String id = data.getString("id"), day = data.getString("date");
            boolean done = data.getBoolean("done");
            Cursor cursor = db().rawQuery("SELECT track_by FROM habits WHERE id=?", new String[]{id});
            boolean allowed = cursor.moveToFirst() && "checkoff".equals(cursor.getString(0));
            cursor.close();
            if (!allowed) throw new IllegalArgumentException("Only check-off habits can be checked off.");
            return valueChange(db(), id, day, done ? 1 : 0, done);
        });
    }

    @JavascriptInterface
    public String addUnit(String payload) {
        return safe(() -> {
            JSONObject data = input(payload);
            int delta = data.getInt("delta");
            if (delta != 1 && delta != -1) throw new IllegalArgumentException("Delta must be 1 or -1.");
            SQLiteDatabase db = db();
            Cursor cursor = db.rawQuery("SELECT v.value FROM habits h LEFT JOIN habit_values v ON v.habit_id=h.id AND v.day=? WHERE h.id=? AND h.track_by='cumulative'", new String[]{data.getString("date"), data.getString("id")});
            if (!cursor.moveToFirst()) throw new IllegalArgumentException("Only cumulative habits accept unit changes.");
            int value = Math.max(0, cursor.isNull(0) ? 0 : cursor.getInt(0)) + delta;
            cursor.close();
            return valueChange(db, data.getString("id"), data.getString("date"), Math.max(0, value), false);
        });
    }

    @JavascriptInterface
    public String saveTime(String payload) {
        return safe(() -> {
            JSONObject data = input(payload);
            String id = data.getString("id"), day = data.getString("date");
            long seconds = data.getLong("seconds");
            if (seconds < 0 || seconds > 31536000) throw new IllegalArgumentException("Invalid timer value.");
            Cursor cursor = db().rawQuery("SELECT track_by, type, target FROM habits WHERE id=?", new String[]{id});
            boolean allowed = cursor.moveToFirst() && "timer".equals(cursor.getString(0));
            if (allowed && data.optBoolean("grace_stop") && "quit".equals(cursor.getString(1))) {
                long limit = cursor.getLong(2);
                if (seconds >= limit && seconds <= limit + 60) seconds = limit;
            }
            cursor.close();
            if (!allowed) throw new IllegalArgumentException("Only timer habits accept time values.");
            JSONObject result = valueChange(db(), id, day, (int) seconds, false);
            if (seconds == 0) db().delete("timer", "habit_id=? AND day=? AND finished=1", new String[]{id, day});
            return result;
        });
    }

    @JavascriptInterface
    public String getTimer(String ignored) {
        return safe(() -> timerObject(db()));
    }

    private JSONObject timerObject(SQLiteDatabase db) throws Exception {
        Cursor cursor = db.rawQuery("SELECT * FROM timer WHERE id=1", null);
        if (!cursor.moveToFirst()) { cursor.close(); return null; }
        JSONObject result = new JSONObject();
        result.put("id", cursor.getString(cursor.getColumnIndexOrThrow("habit_id")));
        result.put("date", cursor.getString(cursor.getColumnIndexOrThrow("day")));
        result.put("seconds", elapsed(cursor));
        result.put("startedAt", cursor.getLong(cursor.getColumnIndexOrThrow("started_at")));
        result.put("running", cursor.getInt(cursor.getColumnIndexOrThrow("running")) == 1);
        result.put("paused", cursor.getInt(cursor.getColumnIndexOrThrow("paused")) == 1);
        result.put("finished", cursor.getInt(cursor.getColumnIndexOrThrow("finished")) == 1);
        cursor.close();
        return result;
    }

    private long elapsed(Cursor cursor) {
        long seconds = cursor.getLong(cursor.getColumnIndexOrThrow("seconds"));
        if (cursor.getInt(cursor.getColumnIndexOrThrow("running")) == 1) {
            seconds += Math.max(0, (System.currentTimeMillis() - cursor.getLong(cursor.getColumnIndexOrThrow("started_at"))) / 1000);
        }
        return seconds;
    }

    private void saveTimer(SQLiteDatabase db, String habitId, String day, long seconds, long startedAt, boolean running, boolean paused, boolean finished) {
        ContentValues values = new ContentValues();
        values.put("id", 1);
        values.put("habit_id", habitId);
        values.put("day", day);
        values.put("seconds", seconds);
        if (startedAt == 0) values.putNull("started_at"); else values.put("started_at", startedAt);
        values.put("running", running);
        values.put("paused", paused);
        values.put("finished", finished);
        db.insertWithOnConflict("timer", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @JavascriptInterface
    public String startTimer(String payload) {
        return safe(() -> {
            String id = input(payload).getString("id");
            SQLiteDatabase db = db();
            Cursor tracked = db.rawQuery("SELECT track_by FROM habits WHERE id=?", new String[]{id});
            boolean isTimer = tracked.moveToFirst() && "timer".equals(tracked.getString(0));
            tracked.close();
            if (!isTimer) throw new IllegalArgumentException("Only timer habits can be started.");
            Cursor savedValue = db.rawQuery("SELECT value FROM habit_values WHERE habit_id=? AND day=?", new String[]{id, today()});
            boolean alreadySaved = savedValue.moveToFirst() && savedValue.getInt(0) > 0;
            savedValue.close();
            Cursor active = db.rawQuery("SELECT * FROM timer WHERE id=1", null);
            if (active.moveToFirst()) {
                String other = active.getString(active.getColumnIndexOrThrow("habit_id"));
                boolean running = active.getInt(active.getColumnIndexOrThrow("running")) == 1;
                boolean finished = active.getInt(active.getColumnIndexOrThrow("finished")) == 1;
                if (finished && id.equals(other)) {
                    active.close();
                    throw new IllegalArgumentException("This timer session is already saved.");
                }
                if (!id.equals(other) && !finished) {
                    long elapsed = elapsed(active);
                    String day = active.getString(active.getColumnIndexOrThrow("day"));
                    valueChange(db, other, day, (int) elapsed, false);
                    db.delete("timer", "id=1", null);
                } else if (id.equals(other)) {
                    long seconds = elapsed(active);
                    String day = active.getString(active.getColumnIndexOrThrow("day"));
                    active.close();
                    saveTimer(db, id, day, seconds, System.currentTimeMillis(), true, false, false);
                    return timerObject(db);
                }
            }
            active.close();
            if (alreadySaved) throw new IllegalArgumentException("This timer already has a saved session today.");
            saveTimer(db, id, today(), 0, System.currentTimeMillis(), true, false, false);
            return timerObject(db);
        });
    }

    @JavascriptInterface
    public String pauseTimer(String ignored) {
        return safe(() -> {
            SQLiteDatabase db = db();
            Cursor cursor = db.rawQuery("SELECT * FROM timer WHERE id=1", null);
            if (!cursor.moveToFirst() || cursor.getInt(cursor.getColumnIndexOrThrow("running")) == 0) {
                cursor.close();
                return timerObject(db);
            }
            String id = cursor.getString(cursor.getColumnIndexOrThrow("habit_id"));
            String day = cursor.getString(cursor.getColumnIndexOrThrow("day"));
            long seconds = elapsed(cursor);
            cursor.close();
            saveTimer(db, id, day, seconds, 0, false, true, false);
            return timerObject(db);
        });
    }

    @JavascriptInterface
    public String resumeTimer(String ignored) {
        return safe(() -> {
            SQLiteDatabase db = db();
            Cursor cursor = db.rawQuery("SELECT * FROM timer WHERE id=1", null);
            if (!cursor.moveToFirst() || cursor.getInt(cursor.getColumnIndexOrThrow("finished")) == 1) {
                cursor.close();
                throw new IllegalArgumentException("No paused timer session to resume.");
            }
            String id = cursor.getString(cursor.getColumnIndexOrThrow("habit_id"));
            String day = cursor.getString(cursor.getColumnIndexOrThrow("day"));
            long seconds = cursor.getLong(cursor.getColumnIndexOrThrow("seconds"));
            cursor.close();
            saveTimer(db, id, day, seconds, System.currentTimeMillis(), true, false, false);
            return timerObject(db);
        });
    }

    @JavascriptInterface
    public String discardTimer(String ignored) {
        return safe(() -> {
            db().delete("timer", "id=1", null);
            return new JSONObject("{\"ok\":true}");
        });
    }

    @JavascriptInterface
    public String finishTimer(String payload) {
        return safe(() -> {
            SQLiteDatabase db = db();
            Cursor cursor = db.rawQuery("SELECT * FROM timer WHERE id=1", null);
            if (!cursor.moveToFirst()) { cursor.close(); throw new IllegalArgumentException("No timer session is running."); }
            String id = cursor.getString(cursor.getColumnIndexOrThrow("habit_id"));
            String day = cursor.getString(cursor.getColumnIndexOrThrow("day"));
            JSONObject request = input(payload);
            long seconds = request.has("seconds") && !request.isNull("seconds")
                ? request.getLong("seconds") : elapsed(cursor);
            cursor.close();
            Cursor habit = db.rawQuery("SELECT type, target FROM habits WHERE id=?", new String[]{id});
            if (habit.moveToFirst() && "quit".equals(habit.getString(0)) &&
                seconds >= habit.getLong(1) && seconds <= habit.getLong(1) + 60) seconds = habit.getLong(1);
            habit.close();
            valueChange(db, id, day, (int) seconds, false);
            if (seconds == 0) {
                db.delete("timer", "id=1", null);
                return JSONObject.NULL;
            }
            saveTimer(db, id, day, seconds, 0, false, false, true);
            return timerObject(db);
        });
    }

    @JavascriptInterface
    public String addHabit(String payload) {
        return safe(() -> {
            JSONObject habit = input(payload);
            if (!habit.has("id")) habit.put("id", UUID.randomUUID().toString());
            validateStartDate(habit.optString("start_date", today()), false);
            SQLiteDatabase db = db();
            JSONObject saved = saveHabit(db, habit, false);
            queue(db, "habit", saved);
            return saved;
        });
    }

    @JavascriptInterface
    public String updateHabit(String payload) {
        return safe(() -> {
            JSONObject request = input(payload);
            String id = request.getString("id");
            JSONObject changes = request.optJSONObject("changes");
            if (changes == null) throw new IllegalArgumentException("Habit changes must be a JSON object.");
            SQLiteDatabase db = db();
            Cursor history = db.rawQuery("SELECT COUNT(*) FROM habit_values WHERE habit_id=?", new String[]{id});
            boolean hasHistory = history.moveToFirst() && history.getInt(0) > 0;
            history.close();
            validateStartDate(changes.optString("start_date", oldStartDate(db, id)), hasHistory);
            Cursor old = db.rawQuery("SELECT start_date, track_by FROM habits WHERE id=?", new String[]{id});
            if (!old.moveToFirst()) { old.close(); throw new IllegalArgumentException("Habit not found."); }
            if (hasHistory && (!changes.optString("start_date", old.getString(0)).equals(old.getString(0)) ||
                !changes.optString("track_by", old.getString(1)).equals(old.getString(1)))) {
                old.close();
                throw new IllegalArgumentException("Start date and tracking type are locked after history.");
            }
            old.close();
            Cursor cursor = db.rawQuery("SELECT * FROM habits WHERE id=?", new String[]{id});
            JSONObject merged = cursor.moveToFirst() ? row(cursor, null) : new JSONObject();
            cursor.close();
            JSONArray names = changes.names();
            if (names != null) for (int i = 0; i < names.length(); i++) {
                String key = names.getString(i);
                merged.put(key, changes.get(key));
            }
            merged.put("id", id);
            JSONObject saved = saveHabit(db, merged, true);
            queue(db, "habit", saved);
            return saved;
        });
    }

    @JavascriptInterface
    public String reorder(String payload) {
        return safe(() -> {
            JSONObject request = input(payload);
            JSONArray visibleIds = request.getJSONArray("ids");
            SQLiteDatabase db = db();
            java.util.ArrayList<String> allIds = new java.util.ArrayList<>();
            Cursor current = db.rawQuery(
                "SELECT id FROM habits WHERE deleted=0 AND archived_at IS NULL ORDER BY position, rowid", null);
            while (current.moveToNext()) allIds.add(current.getString(0));
            current.close();
            java.util.ArrayList<String> visible = new java.util.ArrayList<>();
            for (int i = 0; i < visibleIds.length(); i++) visible.add(visibleIds.getString(i));
            java.util.HashSet<String> unique = new java.util.HashSet<>(visible);
            if (unique.size() != visible.size() || !allIds.containsAll(visible)) {
                throw new IllegalArgumentException("Reorder contains unknown or duplicate habits.");
            }
            int next = 0;
            JSONArray ids = new JSONArray();
            for (String id : allIds) ids.put(unique.contains(id) ? visible.get(next++) : id);
            for (int i = 0; i < ids.length(); i++) {
                ContentValues values = new ContentValues();
                values.put("position", i);
                db.update("habits", values, "id=?", new String[]{ids.getString(i)});
            }
            JSONObject change = new JSONObject();
            change.put("ids", ids);
            queue(db, "reorder", change);
            return new JSONObject("{\"ok\":true}");
        });
    }

    @JavascriptInterface
    public String archiveHabit(String payload) {
        return safe(() -> {
            String id = input(payload).getString("id");
            String day = today();
            ContentValues values = new ContentValues();
            values.put("archived_at", day);
            db().update("habits", values, "id=?", new String[]{id});
            JSONObject change = new JSONObject();
            change.put("id", id);
            change.put("archived_at", day);
            queue(db(), "archive", change);
            scheduleReminder(id, "", null);
            return change;
        });
    }

    @JavascriptInterface
    public String restoreHabit(String payload) {
        return safe(() -> {
            String id = input(payload).getString("id");
            ContentValues values = new ContentValues();
            values.putNull("archived_at");
            db().update("habits", values, "id=?", new String[]{id});
            Cursor cursor = db().rawQuery("SELECT * FROM habits WHERE id=?", new String[]{id});
            JSONObject habit = cursor.moveToFirst() ? row(cursor, null) : null;
            cursor.close();
            if (habit == null) throw new IllegalArgumentException("Habit not found.");
            JSONObject change = new JSONObject();
            change.put("id", id);
            queue(db(), "restore", change);
            return habit;
        });
    }

    @JavascriptInterface
    public String deleteHabit(String payload) {
        return safe(() -> {
            String id = input(payload).getString("id");
            SQLiteDatabase db = db();
            Cursor archived = db.rawQuery("SELECT archived_at FROM habits WHERE id=?", new String[]{id});
            if (!archived.moveToFirst() || archived.isNull(0)) {
                archived.close();
                throw new IllegalArgumentException("Archive the habit before deleting it.");
            }
            archived.close();
            java.util.ArrayList<String> days = new java.util.ArrayList<>();
            Cursor history = db.rawQuery("SELECT day FROM habit_values WHERE habit_id=?", new String[]{id});
            while (history.moveToNext()) days.add(history.getString(0));
            history.close();
            db.delete("habit_values", "habit_id=?", new String[]{id});
            db.delete("habit_goals", "habit_id=?", new String[]{id});
            db.delete("timer", "habit_id=?", new String[]{id});
            ContentValues values = new ContentValues();
            values.put("deleted", 1);
            db.update("habits", values, "id=?", new String[]{id});
            for (String day : days) reconcilePoints(db, day);
            JSONObject change = new JSONObject();
            change.put("id", id);
            queue(db, "delete", change);
            scheduleReminder(id, "", null);
            return new JSONObject("{\"ok\":true}");
        });
    }

    @JavascriptInterface
    public String getArchived(String ignored) {
        return safe(() -> {
            JSONArray result = new JSONArray();
            Cursor cursor = db().rawQuery("SELECT * FROM habits WHERE deleted=0 AND archived_at IS NOT NULL ORDER BY archived_at DESC", null);
            while (cursor.moveToNext()) {
                JSONObject habit = row(cursor, null);
                Cursor count = db().rawQuery("SELECT COUNT(*) FROM habit_values WHERE habit_id=?", new String[]{habit.getString("id")});
                habit.put("history_days", count.moveToFirst() ? count.getInt(0) : 0);
                count.close();
                result.put(habit);
            }
            cursor.close();
            return result;
        });
    }

    @JavascriptInterface
    public String historyDays(String payload) {
        return safe(() -> {
            String id = input(payload).getString("id");
            Cursor cursor = db().rawQuery("SELECT COUNT(*) FROM habit_values WHERE habit_id=?", new String[]{id});
            int result = cursor.moveToFirst() ? cursor.getInt(0) : 0;
            cursor.close();
            return result;
        });
    }

    @JavascriptInterface
    public String pendingCount(String ignored) {
        return safe(() -> {
            Cursor cursor = db().rawQuery("SELECT COUNT(*) FROM sync_queue", null);
            int result = cursor.moveToFirst() ? cursor.getInt(0) : 0;
            cursor.close();
            return result;
        });
    }

    @JavascriptInterface
    public String getSyncSettings(String ignored) {
        return safe(() -> {
            SharedPreferences preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
            JSONObject result = new JSONObject();
            result.put("url", preferences.getString("serverUrl", ""));
            result.put("token", "");
            return result;
        });
    }

    @JavascriptInterface
    public String saveSyncSettings(String payload) {
        return safe(() -> {
            JSONObject data = input(payload);
            String server = data.optString("url", "").trim().replaceAll("/+$", "");
            if (!server.isEmpty()) validateServerUrl(server);
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putString("serverUrl", server).apply();
            String token = data.optString("token", "").trim();
            if (!token.isEmpty()) {
                if (token.length() < 32) throw new IllegalArgumentException("The PC token must be at least 32 characters.");
                SecureTokenStore.save(context, token);
            }
            return new JSONObject("{\"ok\":true}");
        });
    }

    @JavascriptInterface
    public String sync(String ignored) {
        return safe(this::runSync);
    }

    private JSONObject runSync() throws Exception {
        SharedPreferences preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        String server = preferences.getString("serverUrl", "");
        String token = SecureTokenStore.read(context);
        validateServerUrl(server);
        if (token.length() < 32) throw new IllegalArgumentException("Enter the PC sync token before syncing.");
        SQLiteDatabase db = db();
        JSONArray changes = new JSONArray();
        Cursor queued = db.rawQuery("SELECT sequence, entity, data FROM sync_queue ORDER BY sequence LIMIT 10000", null);
        long lastSent = 0;
        while (queued.moveToNext()) {
            lastSent = queued.getLong(0);
            JSONObject item = new JSONObject();
            item.put("entity", queued.getString(1));
            item.put("data", new JSONObject(queued.getString(2)));
            changes.put(item);
        }
        queued.close();
        int since = preferences.getInt("revision", 0);
        JSONObject requestBody = new JSONObject();
        requestBody.put("since", since);
        requestBody.put("changes", changes);
        JSONObject response = new JSONObject(http(server + "/api/sync", token, requestBody.toString()));
        JSONArray remote = response.optJSONArray("changes");
        if (remote != null) {
            for (int i = 0; i < remote.length(); i++) {
                JSONObject change = remote.optJSONObject(i);
                if (change == null) throw new IllegalArgumentException("Sync changes must contain JSON objects.");
                applyRemote(db, change);
            }
        }
        JSONObject rewardState = response.optJSONObject("rewards");
        if (rewardState != null) applyRewards(db, rewardState);
        preferences.edit().putInt("revision", response.optInt("revision", since)).apply();
        if (lastSent > 0) db.delete("sync_queue", "sequence<=?", new String[]{Long.toString(lastSent)});
        JSONObject result = new JSONObject();
        result.put("ok", true);
        result.put("accepted", changes.length());
        result.put("revision", response.optInt("revision", since));
        return result;
    }

    private void applyRemote(SQLiteDatabase db, JSONObject change) throws Exception {
        String entity = change.optString("entity");
        JSONObject data = change.optJSONObject("data");
        if (data == null) return;
        if ("habit".equals(entity)) {
            String id = data.optString("id");
            Cursor cursor = db.rawQuery("SELECT 1 FROM habits WHERE id=?", new String[]{id});
            boolean exists = cursor.moveToFirst();
            cursor.close();
            saveHabit(db, data, exists);
        } else if ("value".equals(entity)) {
            valueChangeWithoutQueue(db, data.getString("habit_id"), data.getString("date"), data.optInt("value"), data.optBoolean("closed"));
        } else if ("archive".equals(entity)) {
            ContentValues values = new ContentValues();
            values.put("archived_at", data.optString("archived_at"));
            db.update("habits", values, "id=?", new String[]{data.getString("id")});
        } else if ("delete".equals(entity)) {
            String id = data.getString("id");
            java.util.ArrayList<String> days = new java.util.ArrayList<>();
            Cursor history = db.rawQuery("SELECT day FROM habit_values WHERE habit_id=?", new String[]{id});
            while (history.moveToNext()) days.add(history.getString(0));
            history.close();
            db.delete("habit_values", "habit_id=?", new String[]{id});
            db.delete("habit_goals", "habit_id=?", new String[]{id});
            db.delete("timer", "habit_id=?", new String[]{id});
            ContentValues values = new ContentValues();
            values.put("deleted", 1);
            db.update("habits", values, "id=?", new String[]{id});
            for (String day : days) reconcilePoints(db, day);
        }
    }

    private void applyRewards(SQLiteDatabase db, JSONObject response) throws Exception {
        db.delete("rewards", null, null);
        JSONArray credits = response.optJSONArray("credits");
        if (credits != null) {
            for (int i = 0; i < credits.length(); i++) {
                JSONObject item = credits.optJSONObject(i);
                if (item == null) throw new IllegalArgumentException("Reward credits must contain JSON objects.");
                ContentValues values = new ContentValues();
                values.put("id", item.getString("id"));
                values.put("earned_at", item.optString("earned_at"));
                values.put("status", item.optString("status", "available"));
                putNullable(values, "taken_day", item.optString("taken_day", null));
                db.insert("rewards", null, values);
            }
        }
        db.delete("reward_points", null, null);
        JSONArray points = response.optJSONArray("pending_days");
        if (points != null) {
            for (int i = 0; i < points.length(); i++) {
                JSONObject item = points.optJSONObject(i);
                if (item == null) throw new IllegalArgumentException("Reward points must contain JSON objects.");
                ContentValues values = new ContentValues();
                values.put("day", item.getString("date"));
                values.put("point_index", item.getInt("point_index"));
                values.put("status", "pending");
                db.insert("reward_points", null, values);
            }
        }
    }

    private void valueChangeWithoutQueue(SQLiteDatabase db, String id, String day, int value, boolean closed) {
        ContentValues content = new ContentValues();
        content.put("habit_id", id);
        content.put("day", day);
        content.put("value", value);
        content.put("closed", closed);
        content.put("updated_at", java.time.Instant.now().toString());
        db.insertWithOnConflict("habit_values", null, content, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private String http(String url, String token, String payload) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(12000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        connection.setRequestProperty("X-Requested-With", "XMLHttpRequest");
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        connection.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream output = connection.getOutputStream()) { output.write(bytes); }
        int status = connection.getResponseCode();
        InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        String response;
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            response = new String(output.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
        if (status < 200 || status >= 300) {
            JSONObject error = new JSONObject(response);
            throw new IllegalStateException(error.optString("error", "Sync failed (" + status + ")."));
        }
        return response;
    }

    @JavascriptInterface
    public String getSummary(String payload) {
        return safe(() -> {
            JSONObject request = input(payload);
            String start = request.isNull("start") ? "0001-01-01" : request.optString("start");
            String end = request.isNull("end") ? today() : request.optString("end");
            JSONArray categories = new JSONArray();
            int total = 0;
            Cursor cursor = db().rawQuery(
                "SELECT COALESCE(NULLIF(h.tag,''),'Untagged'), " +
                "SUM(CASE WHEN h.track_by='cumulative' THEN v.value ELSE 1 END), " +
                "COALESCE(SUM(CASE WHEN h.track_by='timer' THEN v.value ELSE 0 END),0) " +
                "FROM habit_values v JOIN habits h ON h.id=v.habit_id " +
                "WHERE v.day>=? AND v.day<=? AND v.value>0 GROUP BY COALESCE(NULLIF(h.tag,''),'Untagged')",
                new String[]{start, end});
            while (cursor.moveToNext()) {
                JSONObject category = new JSONObject();
                category.put("category", cursor.getString(0));
                category.put("sessions", cursor.getInt(1));
                category.put("hours", Math.round(cursor.getDouble(2) / 3600.0 * 100.0) / 100.0);
                category.put("metrics", new JSONArray());
                categories.put(category);
                total += cursor.getInt(1);
            }
            cursor.close();
            Map<LocalDate, int[]> weeks = new HashMap<>();
            Cursor activityDays = db().rawQuery(
                "SELECT v.day, SUM(CASE WHEN h.track_by='cumulative' THEN v.value ELSE 1 END) " +
                "FROM habit_values v JOIN habits h ON h.id=v.habit_id " +
                "WHERE v.day>=? AND v.day<=? AND v.value>0 GROUP BY v.day",
                new String[]{start, end});
            while (activityDays.moveToNext()) {
                LocalDate day = LocalDate.parse(activityDays.getString(0));
                LocalDate monday = day.minusDays(day.getDayOfWeek().getValue() - 1);
                int[] week = weeks.computeIfAbsent(monday, ignored -> new int[2]);
                week[0] += activityDays.getInt(1);
                if (qualifyingCount(db(), day.toString()) >= 3) week[1]++;
            }
            activityDays.close();
            LocalDate bestStart = null;
            int[] best = null;
            for (Map.Entry<LocalDate, int[]> entry : weeks.entrySet()) {
                int[] week = entry.getValue();
                if (best == null || week[1] > best[1] ||
                    (week[1] == best[1] && week[0] > best[0]) ||
                    (week[1] == best[1] && week[0] == best[0] && entry.getKey().isAfter(bestStart))) {
                    bestStart = entry.getKey();
                    best = week;
                }
            }
            JSONObject result = new JSONObject();
            result.put("categories", categories);
            result.put("sessions", total);
            if (best == null) {
                result.put("most_active_week", JSONObject.NULL);
            } else {
                JSONObject bestWeek = new JSONObject();
                bestWeek.put("start", bestStart.toString());
                bestWeek.put("end", bestStart.plusDays(6).toString());
                bestWeek.put("active_days", best[1]);
                bestWeek.put("sessions", best[0]);
                result.put("most_active_week", bestWeek);
            }
            return result;
        });
    }

    private int qualifyingCount(SQLiteDatabase db, String day) throws Exception {
        int passing = 0;
        Cursor habits = db.rawQuery("SELECT * FROM habits WHERE deleted=0", null);
        while (habits.moveToNext()) {
            JSONObject habit = row(habits, day);
            if (!scheduled(habit, day)) continue;
            int value = habit.optInt("value", 0);
            int goal = habit.optInt("goal", 1);
            boolean passes = "quit".equals(habit.optString("type")) ? value <= goal : value >= goal;
            if (passes) passing++;
        }
        habits.close();
        return passing;
    }

    @JavascriptInterface
    public String getNotifications(String ignored) {
        return safe(() -> {
            SQLiteDatabase db = db();
            JSONArray notifications = new JSONArray();
            Cursor cursor = db.rawQuery(
                "SELECT id, kind, habit_id, title, message, scheduled_for, status, created_at, delivered_at, read_at " +
                "FROM inbox_notifications WHERE status IN ('unread','read') " +
                "ORDER BY COALESCE(delivered_at, created_at) DESC LIMIT 100", null);
            while (cursor.moveToNext()) {
                JSONObject item = new JSONObject();
                item.put("id", cursor.getString(0));
                item.put("kind", cursor.getString(1));
                item.put("habit_id", cursor.getString(2));
                item.put("title", cursor.getString(3));
                item.put("message", cursor.getString(4));
                item.put("scheduled_for", cursor.getString(5));
                item.put("status", cursor.getString(6));
                item.put("created_at", cursor.getString(7));
                item.put("delivered_at", cursor.getString(8));
                item.put("read_at", cursor.getString(9));
                notifications.put(item);
            }
            cursor.close();
            JSONArray upcoming = getUpcomingReminders(db);
            Cursor count = db.rawQuery("SELECT COUNT(*) FROM inbox_notifications WHERE status='unread'", null);
            int unread = count.moveToFirst() ? count.getInt(0) : 0;
            count.close();
            JSONObject result = new JSONObject();
            result.put("notifications", notifications);
            result.put("upcoming", upcoming);
            result.put("unread_count", unread);
            return result;
        });
    }

    private JSONArray getUpcomingReminders(SQLiteDatabase db) throws Exception {
        JSONArray result = new JSONArray();
        LocalDateTime now = LocalDateTime.now();
        Cursor habits = db.rawQuery(
            "SELECT * FROM habits WHERE deleted=0 AND archived_at IS NULL AND reminder IS NOT NULL", null);
        while (habits.moveToNext()) {
            JSONObject habit = row(habits, null);
            JSONObject reminder = habit.optJSONObject("reminder");
            if (reminder == null || !reminder.optBoolean("enabled")) continue;
            LocalDate first = LocalDate.parse(habit.getString("start_date"));
            if (first.isBefore(now.toLocalDate())) first = now.toLocalDate();
            String kind = reminder.optString("kind", "at");
            int intervalHours = Math.max(1, reminder.optInt("hours", 3));
            LocalTime atTime = LocalTime.parse(reminder.optString("time", "09:00"));
            LocalTime from = LocalTime.parse(reminder.optString("from", "08:00"));
            LocalTime to = LocalTime.parse(reminder.optString("to", "20:00"));
            for (int offset = 0; offset < 3660; offset++) {
                LocalDate day = first.plusDays(offset);
                if (!scheduled(habit, day.toString())) continue;
                if ("interval".equals(kind)) {
                    LocalDateTime end = LocalDateTime.of(day, to);
                    LocalDateTime occurrence = LocalDateTime.of(day, from);
                    while (!occurrence.isAfter(end)) {
                        if (occurrence.isAfter(now)) {
                            JSONObject item = upcomingReminder(habit, occurrence);
                            result.put(item);
                            offset = 3660;
                            break;
                        }
                        if (intervalHours > 12) break;
                        occurrence = occurrence.plusHours(intervalHours);
                    }
                } else {
                    LocalDateTime occurrence = LocalDateTime.of(day, atTime);
                    if (occurrence.isAfter(now)) {
                        result.put(upcomingReminder(habit, occurrence));
                        offset = 3660;
                    }
                }
            }
        }
        habits.close();
        return result;
    }

    private JSONObject upcomingReminder(JSONObject habit, LocalDateTime occurrence) throws Exception {
        JSONObject item = new JSONObject();
        item.put("id", "upcoming:" + habit.getString("id"));
        item.put("kind", "reminder");
        item.put("habit_id", habit.getString("id"));
        item.put("title", "Upcoming reminder");
        item.put("message", "You have a scheduled task - " + habit.getString("name"));
        item.put("scheduled_for", occurrence.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        item.put("status", "upcoming");
        return item;
    }

    @JavascriptInterface
    public String markNotificationRead(String payload) {
        return safe(() -> {
            String id = input(payload).getString("id");
            ContentValues values = new ContentValues();
            values.put("status", "read");
            values.put("read_at", java.time.Instant.now().toString());
            int changed = db().update("inbox_notifications", values, "id=? AND status='unread'", new String[]{id});
            if (changed == 0) throw new IllegalArgumentException("Unread notification not found.");
            return new JSONObject("{\"ok\":true}");
        });
    }

    @JavascriptInterface
    public String markAllNotificationsRead(String ignored) {
        return safe(() -> {
            ContentValues values = new ContentValues();
            values.put("status", "read");
            values.put("read_at", java.time.Instant.now().toString());
            int changed = db().update("inbox_notifications", values, "status='unread'", null);
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("marked_read", changed);
            return result;
        });
    }

    @JavascriptInterface
    public String recordSyncFailure(String ignored) {
        return safe(() -> {
            SQLiteDatabase db = db();
            String key = "sync-failure:" + today();
            Cursor existing = db.rawQuery("SELECT id FROM inbox_notifications WHERE dedupe_key=?", new String[]{key});
            ContentValues values = new ContentValues();
            values.put("kind", "sync_failure");
            values.put("title", "Sync needs attention");
            values.put("message", "Your last entries were not synced. Retry once your other device is available.");
            values.put("status", "unread");
            values.put("created_at", java.time.Instant.now().toString());
            values.putNull("read_at");
            values.putNull("resolved_at");
            if (existing.moveToFirst()) {
                String id = existing.getString(0);
                existing.close();
                db.update("inbox_notifications", values, "id=?", new String[]{id});
                JSONObject result = new JSONObject();
                result.put("ok", true);
                result.put("id", id);
                return result;
            }
            existing.close();
            String id = UUID.randomUUID().toString();
            values.put("id", id);
            values.put("dedupe_key", key);
            db.insertOrThrow("inbox_notifications", null, values);
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("id", id);
            return result;
        });
    }

    @JavascriptInterface
    public String resolveSyncFailures(String ignored) {
        return safe(() -> {
            ContentValues values = new ContentValues();
            values.put("status", "resolved");
            values.put("resolved_at", java.time.Instant.now().toString());
            int count = db().update("inbox_notifications", values,
                "kind='sync_failure' AND status IN ('unread','read')", null);
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("resolved", count);
            return result;
        });
    }

    @JavascriptInterface
    public String getRewards(String ignored) {
        return safe(() -> {
            JSONArray credits = new JSONArray();
            Cursor cursor = db().rawQuery("SELECT id, earned_at, status, taken_day FROM rewards ORDER BY earned_at", null);
            while (cursor.moveToNext()) {
                JSONObject reward = new JSONObject();
                reward.put("id", cursor.getString(0));
                reward.put("earned_at", cursor.getString(1));
                reward.put("status", cursor.getString(2));
                reward.put("taken_day", cursor.getString(3));
                credits.put(reward);
            }
            cursor.close();
            Cursor pointsCursor = db().rawQuery("SELECT COUNT(*) FROM reward_points WHERE status='pending'", null);
            int points = pointsCursor.moveToFirst() ? pointsCursor.getInt(0) : 0;
            pointsCursor.close();
            JSONObject result = new JSONObject();
            result.put("credits", credits);
            result.put("points", points);
            return result;
        });
    }

    @JavascriptInterface
    public String claimReward(String payload) {
        return safe(() -> {
            JSONObject data = input(payload);
            String id = data.getString("id");
            ContentValues values = new ContentValues();
            values.put("status", "taken");
            values.put("taken_day", data.optString("date", today()));
            db().update("rewards", values, "id=? AND status='available'", new String[]{id});
            JSONObject change = new JSONObject();
            change.put("id", id);
            change.put("date", data.optString("date", today()));
            queue(db(), "reward", change);
            return getRewards("{}");
        });
    }

    private void scheduleReminder(String id, String name, JSONObject reminder) throws Exception {
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        Intent intent = new Intent(context, ReminderReceiver.class);
        intent.setData(Uri.parse("wholehabits://reminder/" + Uri.encode(id)));
        intent.putExtra("habitName", name);
        intent.putExtra("notificationId", id.hashCode());
        PendingIntent pending = PendingIntent.getBroadcast(
            context, id.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        alarms.cancel(pending);
        if (reminder == null || !reminder.optBoolean("enabled")) return;
        long interval;
        Calendar first = Calendar.getInstance();
        if ("interval".equals(reminder.optString("kind"))) {
            interval = Math.max(1, reminder.optInt("hours", 3)) * 60L * 60L * 1000L;
            first.set(Calendar.HOUR_OF_DAY, 8);
        } else {
            interval = AlarmManager.INTERVAL_DAY;
            String[] parts = reminder.optString("time", "09:00").split(":");
            first.set(Calendar.HOUR_OF_DAY, Integer.parseInt(parts[0]));
            first.set(Calendar.MINUTE, Integer.parseInt(parts[1]));
        }
        first.set(Calendar.MINUTE, "interval".equals(reminder.optString("kind")) ? 0 : first.get(Calendar.MINUTE));
        first.set(Calendar.SECOND, 0);
        first.set(Calendar.MILLISECOND, 0);
        if (first.getTimeInMillis() <= System.currentTimeMillis()) first.add(Calendar.DAY_OF_YEAR, 1);
        alarms.setInexactRepeating(AlarmManager.RTC_WAKEUP, first.getTimeInMillis(), interval, pending);
        if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED && !requestingNotifications) {
            requestingNotifications = true;
            activity.runOnUiThread(() -> activity.requestPermissions(
                new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 102));
        }
    }

    private static void validateServerUrl(String value) {
        URI uri = URI.create(value);
        if (!"http".equals(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getRawQuery() != null ||
            uri.getRawFragment() != null || !privateIpv4(uri.getHost()) || uri.getPort() < 1 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Use the PC's private IPv4 address and port.");
        }
    }

    private static boolean privateIpv4(String host) {
        if (host == null) return false;
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] values = new int[4];
        try {
            for (int i = 0; i < values.length; i++) {
                if (parts[i].isEmpty() || (parts[i].length() > 1 && parts[i].startsWith("0"))) return false;
                values[i] = Integer.parseInt(parts[i]);
                if (values[i] < 0 || values[i] > 255) return false;
            }
        } catch (NumberFormatException exception) { return false; }
        return values[0] == 10 || (values[0] == 192 && values[1] == 168) ||
            (values[0] == 172 && values[1] >= 16 && values[1] <= 31);
    }
}
