package com.example.wholehabits;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.graphics.Insets;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private WebView webView;
    private final ExecutorService syncExecutor = Executors.newSingleThreadExecutor();
    private static final String PREFERENCES = "whole-habits";
    private static final int REMINDER_REQUEST = 100;
    private static final int NOTIFICATION_PERMISSION_REQUEST = 101;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        configureEdgeToEdgeInsets();
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setAllowFileAccess(false);
        webView.getSettings().setAllowContentAccess(false);
        webView.addJavascriptInterface(new HabitStoreBridge(this), "Android");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !isLocalAppUrl(request.getUrl().toString());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (isLocalAppUrl(url)) {
                    view.evaluateJavascript("window.enableAndroidHomeLogo && window.enableAndroidHomeLogo()", null);
                }
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (!isLocalAppUrl(request.getUrl().toString())) return notFound();
                try {
                    String path = request.getUrl().getPath();
                    String asset = path != null && path.startsWith("/assets/")
                        ? path.substring("/assets/".length()) : "";
                    if ("logo.png".equals(asset)) {
                        return new WebResourceResponse(
                            "image/png", null, getResources().openRawResource(R.mipmap.ic_launcher));
                    }
                    String mime = "text/plain";
                    if ("index.html".equals(asset)) mime = "text/html";
                    else if ("style.css".equals(asset)) mime = "text/css";
                    else if ("store.js".equals(asset) || "script.js".equals(asset)) mime = "application/javascript";
                    return new WebResourceResponse(mime, "UTF-8", getAssets().open(asset));
                } catch (Exception exception) {
                    return new WebResourceResponse("text/plain", "UTF-8",
                        new ByteArrayInputStream("App page unavailable.".getBytes(StandardCharsets.UTF_8)));
                }
            }
        });
        setContentView(webView);
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html");
    }

    private void configureEdgeToEdgeInsets() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;

        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
        getWindow().setNavigationBarColor(android.graphics.Color.TRANSPARENT);

        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller != null) {
            int lightSystemBars =
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(lightSystemBars, lightSystemBars);
        }

        webView.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsets.Type.systemBars());
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return WindowInsets.CONSUMED;
        });
    }

    @Override
    protected void onDestroy() {
        syncExecutor.shutdownNow();
        if (webView != null) {
            webView.removeJavascriptInterface("Android");
            webView.destroy();
        }
        super.onDestroy();
    }

    private final class SyncBridge {
        @JavascriptInterface
        public void sync(
            String baseUrl,
            String tokenInput,
            String habitChangesJson,
            String completionJson,
            String activityJson,
            String rewardTakeJson
        ) {
            syncExecutor.execute(() -> {
                String result;
                try {
                    String token = tokenInput == null ? "" : tokenInput.trim();
                    if (token.isEmpty()) token = SecureTokenStore.read(MainActivity.this);
                    if (token.length() < 32) {
                        throw new IllegalArgumentException("Enter the PC token the first time you sync.");
                    }
                    validateServerUrl(baseUrl);
                    if (tokenInput != null && !tokenInput.trim().isEmpty()) {
                        SecureTokenStore.save(MainActivity.this, token);
                    }
                    result = postSync(
                        baseUrl, token, habitChangesJson, completionJson, activityJson, rewardTakeJson);
                } catch (Exception exception) {
                    String message = exception.getMessage() == null ? "Sync failed." : exception.getMessage();
                    result = "{\"error\":" + JSONObject.quote(message) + "}";
                }
                String callbackValue = JSONObject.quote(result);
                runOnUiThread(() -> webView.evaluateJavascript(
                    "window.onAndroidSyncResult(" + callbackValue + ")", null));
            });
        }

        @JavascriptInterface
        public void fetchYearSummary(String baseUrl, String year) {
            syncExecutor.execute(() -> {
                String result;
                try {
                    String token = SecureTokenStore.read(MainActivity.this);
                    result = getYearSummary(baseUrl, token, year);
                } catch (Exception exception) {
                    String message = exception.getMessage() == null
                        ? "Could not load the year summary." : exception.getMessage();
                    result = "{\"error\":" + JSONObject.quote(message) + "}";
                }
                String callbackValue = JSONObject.quote(result);
                String yearValue = JSONObject.quote(year);
                runOnUiThread(() -> webView.evaluateJavascript(
                    "window.onAndroidYearSummaryResult(" + yearValue + "," + callbackValue + ")", null));
            });
        }

        @JavascriptInterface
        public void configureReminder(boolean enabled, int hour, int minute) {
            if (hour < 0 || hour > 23 || minute < 0 || minute > 59) return;
            SharedPreferences preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE);
            preferences.edit()
                .putBoolean("reminderEnabled", enabled)
                .putInt("reminderHour", hour)
                .putInt("reminderMinute", minute)
                .apply();
            AlarmManager alarmManager = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            PendingIntent pendingIntent = reminderPendingIntent();
            if (!enabled) {
                alarmManager.cancel(pendingIntent);
                return;
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(() -> requestPermissions(
                    new String[]{android.Manifest.permission.POST_NOTIFICATIONS},
                    NOTIFICATION_PERMISSION_REQUEST));
            }
            Calendar next = Calendar.getInstance();
            next.set(Calendar.HOUR_OF_DAY, hour);
            next.set(Calendar.MINUTE, minute);
            next.set(Calendar.SECOND, 0);
            next.set(Calendar.MILLISECOND, 0);
            if (next.getTimeInMillis() <= System.currentTimeMillis()) next.add(Calendar.DAY_OF_YEAR, 1);
            alarmManager.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                next.getTimeInMillis(),
                AlarmManager.INTERVAL_DAY,
                pendingIntent);
        }

        @JavascriptInterface
        public void noteActivity(String day) {
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                .putString("lastActivityDate", day).apply();
        }

        @JavascriptInterface
        public void clearActivity(String day) {
            SharedPreferences preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE);
            if (day.equals(preferences.getString("lastActivityDate", ""))) {
                preferences.edit().remove("lastActivityDate").apply();
            }
        }
    }

    private PendingIntent reminderPendingIntent() {
        Intent intent = new Intent(this, ReminderReceiver.class);
        return PendingIntent.getBroadcast(
            this, REMINDER_REQUEST, intent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private String postSync(
        String baseUrl,
        String token,
        String habitChangesJson,
        String completionJson,
        String activityJson,
        String rewardTakeJson
    ) throws Exception {
        validateServerUrl(baseUrl);
        if (token == null || token.length() < 32) {
            throw new IllegalArgumentException("The PC sync token is missing or invalid.");
        }
        JSONArray completions = new JSONArray(completionJson);
        JSONObject body = new JSONObject();
        body.put("habit_changes", new JSONArray(habitChangesJson));
        body.put("completions", completions);
        body.put("activity_logs", new JSONArray(activityJson));
        body.put("reward_takes", new JSONArray(rewardTakeJson));

        HttpURLConnection connection = (HttpURLConnection) URI.create(
            baseUrl.replaceAll("/+$", "") + "/api/sync").toURL().openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(12000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        connection.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream output = connection.getOutputStream()) {
            output.write(bytes);
        }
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
            try {
                JSONObject error = new JSONObject(response);
                throw new IllegalStateException(error.optString("error", "Sync failed (" + status + ")."));
            } catch (JSONException exception) {
                throw new IllegalStateException("Sync failed (" + status + ").");
            }
        }
        return response;
    }

    private String getYearSummary(String baseUrl, String token, String year) throws Exception {
        validateServerUrl(baseUrl);
        if (token == null || token.length() < 32) {
            throw new IllegalArgumentException("The PC sync token is missing or invalid.");
        }
        if (year == null || !year.matches("\\d{4}")) {
            throw new IllegalArgumentException("Choose a valid calendar year.");
        }

        HttpURLConnection connection = (HttpURLConnection) URI.create(
            baseUrl.replaceAll("/+$", "") + "/api/v1/summary?start=" +
                year + "-01-01&end=" + year + "-12-31").toURL().openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(12000);
        connection.setRequestProperty("Authorization", "Bearer " + token);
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
            try {
                JSONObject error = new JSONObject(response);
                throw new IllegalStateException(error.optString("error", "Request failed (" + status + ")."));
            } catch (JSONException exception) {
                throw new IllegalStateException("Request failed (" + status + ").");
            }
        }
        return response;
    }

    private void validateServerUrl(String baseUrl) {
        URI uri = URI.create(baseUrl);
        if (!"http".equals(uri.getScheme()) || uri.getRawUserInfo() != null ||
            uri.getRawQuery() != null || uri.getRawFragment() != null ||
            !isPrivateIpv4(uri.getHost()) || uri.getPort() < 1 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Use the PC's private IPv4 address and port.");
        }
    }

    private boolean isPrivateIpv4(String host) {
        if (host == null) return false;
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        try {
            for (int i = 0; i < parts.length; i++) {
                if (parts[i].isEmpty() || (parts[i].length() > 1 && parts[i].startsWith("0"))) return false;
                octets[i] = Integer.parseInt(parts[i]);
                if (octets[i] < 0 || octets[i] > 255) return false;
            }
        } catch (NumberFormatException exception) {
            return false;
        }
        return octets[0] == 10 ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31);
    }

    private boolean isLocalAppUrl(String value) {
        URI uri = URI.create(value);
        return "https".equals(uri.getScheme()) &&
            "appassets.androidplatform.net".equals(uri.getHost()) &&
            ("/assets/index.html".equals(uri.getPath()) ||
                "/assets/style.css".equals(uri.getPath()) ||
                "/assets/store.js".equals(uri.getPath()) ||
                "/assets/script.js".equals(uri.getPath()) ||
                "/assets/logo.png".equals(uri.getPath()));
    }

    private WebResourceResponse notFound() {
        return new WebResourceResponse(
            "text/plain", "UTF-8", 404, "Not Found", Collections.emptyMap(),
            new ByteArrayInputStream(new byte[0]));
    }
}
