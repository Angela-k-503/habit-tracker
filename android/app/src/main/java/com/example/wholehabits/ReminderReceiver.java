package com.example.wholehabits;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.ContentValues;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.content.pm.PackageManager;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.time.LocalDate;

public final class ReminderReceiver extends BroadcastReceiver {
    private static final String PREFERENCES = "whole-habits";
    private static final String CHANNEL_ID = "gentle-check-in";

    @Override
    public void onReceive(Context context, Intent intent) {
        String habit = intent.getStringExtra("habitName");
        SharedPreferences preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        if (habit == null && (!preferences.getBoolean("reminderEnabled", false) ||
            LocalDate.now().toString().equals(preferences.getString("lastActivityDate", "")))) {
            return;
        }
        recordInboxReminder(context, intent, habit);
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) {
            return;
        }

        NotificationManager manager =
            (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "Gentle check-in", NotificationManager.IMPORTANCE_DEFAULT));
        }
        Intent openApp = new Intent(context, MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(
            context, 0, openApp, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder notification = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? new Notification.Builder(context, CHANNEL_ID)
            : new Notification.Builder(context);
        notification
            .setSmallIcon(android.R.drawable.ic_menu_my_calendar)
            .setContentTitle(habit == null ? "A gentle check-in" : "A gentle reminder")
            .setContentText(habit == null
                ? "Take a moment for Body, Mind, or Spirit—if it feels right."
                : "A reminder for " + habit + ".")
            .setContentIntent(contentIntent)
            .setAutoCancel(true);
        manager.notify(habit == null ? 1 : intent.getIntExtra("notificationId", 2), notification.build());
    }

    private void recordInboxReminder(Context context, Intent intent, String habit) {
        PhoneDatabase helper = new PhoneDatabase(context);
        SQLiteDatabase db = helper.getWritableDatabase();
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        String scheduled = now.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        String habitId = intent.getData() == null ? null : intent.getData().getLastPathSegment();
        String dedupe = "reminder:" + (habitId == null ? "daily" : habitId) + ":" + scheduled;
        ContentValues values = new ContentValues();
        values.put("id", UUID.randomUUID().toString());
        values.put("kind", "reminder");
        if (habitId == null) values.putNull("habit_id"); else values.put("habit_id", habitId);
        values.put("title", "Scheduled reminder");
        values.put("message", habit == null
            ? "A gentle check-in is scheduled."
            : "You have a scheduled task - " + habit);
        values.put("scheduled_for", scheduled);
        values.put("status", "unread");
        values.put("created_at", java.time.Instant.now().toString());
        values.put("delivered_at", java.time.Instant.now().toString());
        values.put("dedupe_key", dedupe);
        db.insertWithOnConflict("inbox_notifications", null, values, SQLiteDatabase.CONFLICT_IGNORE);
        helper.close();
    }
}
