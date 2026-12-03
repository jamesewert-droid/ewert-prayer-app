package com.ewert.prayer;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.HapticFeedbackConstants;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_SAVE = 1;
    private static final int REQ_OPEN = 2;

    private WebView web;
    private SharedPreferences prefs;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private String pendingBackup;
    private HashMap<String, String> kjv;
    private Vault vault;

    /** Loads the bundled King James text (assets/kjv.tsv: book, chapter, verse, text). */
    private synchronized HashMap<String, String> kjv() {
        if (kjv != null) return kjv;
        HashMap<String, String> m = new HashMap<>(40000);
        try (BufferedReader r = new BufferedReader(new InputStreamReader(getAssets().open("kjv.tsv"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\t", 4);
                if (f.length == 4) m.put(f[0] + "|" + f[1] + "|" + f[2], f[3]);
            }
        } catch (Exception ignored) { }
        kjv = m;
        return m;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("pj", MODE_PRIVATE);
        vault = new Vault(this);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });

        if (state != null) web.restoreState(state);
        else web.loadUrl("file:///android_asset/index.html" + (wantsPrayerTime(getIntent()) ? "#pray-now" : ""));
        Reminders.schedule(this);
    }

    private boolean wantsPrayerTime(Intent i) {
        return i != null && i.getBooleanExtra("prayerTime", false);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (wantsPrayerTime(intent) && web != null) {
            web.evaluateJavascript("window.startPrayerTime&&window.startPrayerTime()", null);
        }
    }

    /** Leaving the app always locks the private area and clears it from the screen. */
    @Override
    protected void onStop() {
        super.onStop();
        if (vault != null && vault.isUnlocked()) {
            vault.lock();
            web.evaluateJavascript("window.onNative&&window.onNative('privLocked',{})", null);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("window.appBack ? window.appBack() : false", new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String result) {
                if ("true".equals(result)) return;
                if (web.canGoBack()) web.goBack();
                else finish();
            }
        });
    }

    /** Sends an event to the page: window.onNative(type, payload). */
    private void emit(final String type, final JSONObject payload) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                web.evaluateJavascript("window.onNative&&window.onNative(" + JSONObject.quote(type) + "," + payload.toString() + ")", null);
            }
        });
    }

    private JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        try { for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]); } catch (Exception ignored) { }
        return o;
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return "backup file";
    }

    private void writeTo(Uri uri, String text) throws Exception {
        OutputStream os;
        try { os = getContentResolver().openOutputStream(uri, "wt"); }
        catch (Exception e) { os = getContentResolver().openOutputStream(uri, "w"); }
        if (os == null) throw new Exception("Could not open the backup file");
        try { os.write(text.getBytes(StandardCharsets.UTF_8)); } finally { os.close(); }
    }

    private String readFrom(Uri uri) throws Exception {
        InputStream is = getContentResolver().openInputStream(uri);
        if (is == null) throw new Exception("Could not open the file");
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        try { while ((n = is.read(buf)) > 0) bo.write(buf, 0, n); } finally { is.close(); }
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) {
            emit(req == REQ_SAVE ? "backupSaved" : "restoreFile", obj("ok", false, "cancelled", true));
            return;
        }
        final Uri uri = data.getData();
        if (req == REQ_SAVE) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) { }
            final String text = pendingBackup == null ? "" : pendingBackup;
            io.execute(new Runnable() {
                @Override public void run() {
                    try {
                        writeTo(uri, text);
                        String name = displayName(uri);
                        prefs.edit().putString("backupUri", uri.toString()).putString("backupName", name)
                                .putLong("backupAt", System.currentTimeMillis()).apply();
                        emit("backupSaved", obj("ok", true, "name", name, "at", System.currentTimeMillis()));
                    } catch (Exception e) {
                        emit("backupSaved", obj("ok", false, "error", String.valueOf(e.getMessage())));
                    }
                }
            });
        } else if (req == REQ_OPEN) {
            io.execute(new Runnable() {
                @Override public void run() {
                    try { emit("restoreFile", obj("ok", true, "text", readFrom(uri))); }
                    catch (Exception e) { emit("restoreFile", obj("ok", false, "error", String.valueOf(e.getMessage()))); }
                }
            });
        }
    }

    private class Bridge {
        @JavascriptInterface
        public void copy(String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Prayer Journal", text));
        }

        @JavascriptInterface
        public void share(String text) {
            final Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_SUBJECT, "Prayer Journal");
            i.putExtra(Intent.EXTRA_TEXT, text);
            runOnUiThread(new Runnable() {
                @Override public void run() { startActivity(Intent.createChooser(i, "Share")); }
            });
        }

        /** Opens the system file picker (Google Drive is offered there) to choose where backups are kept. */
        @JavascriptInterface
        public void chooseBackupFile(String json) {
            pendingBackup = json;
            final Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/json");
            i.putExtra(Intent.EXTRA_TITLE, "PrayerJournal-backup.json");
            runOnUiThread(new Runnable() {
                @Override public void run() { startActivityForResult(i, REQ_SAVE); }
            });
        }

        @JavascriptInterface
        public String backupInfo() {
            String uri = prefs.getString("backupUri", null);
            if (uri == null) return "{}";
            return obj("name", prefs.getString("backupName", "backup file"), "at", prefs.getLong("backupAt", 0)).toString();
        }

        /** Overwrites the chosen backup file with the latest data. */
        @JavascriptInterface
        public void autoBackup(final String json) {
            final String u = prefs.getString("backupUri", null);
            if (u == null) return;
            io.execute(new Runnable() {
                @Override public void run() {
                    try {
                        writeTo(Uri.parse(u), json);
                        long now = System.currentTimeMillis();
                        prefs.edit().putLong("backupAt", now).apply();
                        emit("autoBackup", obj("ok", true, "at", now));
                    } catch (Exception e) {
                        emit("autoBackup", obj("ok", false, "error", String.valueOf(e.getMessage())));
                    }
                }
            });
        }

        @JavascriptInterface
        public void stopAutoBackup() {
            String u = prefs.getString("backupUri", null);
            if (u != null) {
                try {
                    getContentResolver().releasePersistableUriPermission(Uri.parse(u),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception ignored) { }
            }
            prefs.edit().remove("backupUri").remove("backupName").remove("backupAt").apply();
        }

        @JavascriptInterface
        public void openBackupFile() {
            final Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            runOnUiThread(new Runnable() {
                @Override public void run() { startActivityForResult(i, REQ_OPEN); }
            });
        }

        @JavascriptInterface
        public void haptic() {
            runOnUiThread(new Runnable() {
                @Override public void run() { web.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); }
            });
        }

        @JavascriptInterface
        public String reminderInfo() {
            return obj("on", prefs.getBoolean("remOn", false), "h", prefs.getInt("remH", 7), "m", prefs.getInt("remM", 0)).toString();
        }

        @JavascriptInterface
        public void setReminder(boolean on, int hour, int minute) {
            prefs.edit().putBoolean("remOn", on).putInt("remH", hour).putInt("remM", minute).apply();
            Reminders.schedule(MainActivity.this);
            if (on && android.os.Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(new Runnable() {
                    @Override public void run() { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 5); }
                });
            }
        }

        @JavascriptInterface
        public void setApiKey(String key) {
            prefs.edit().putString("apiKey", key == null ? "" : key.trim()).apply();
        }

        @JavascriptInterface
        public boolean hasApiKey() {
            return prefs.getString("apiKey", "").length() > 0;
        }

        /* ----- private, fingerprint-locked area ----- */
        @JavascriptInterface
        public String privStatus() {
            return obj("setup", vault.isSetUp(), "unlocked", vault.isUnlocked(), "bio", vault.biometricStatus()).toString();
        }

        @JavascriptInterface
        public void privUnlock() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    vault.unlock(new Vault.Listener() {
                        @Override public void onUnlocked(String json) {
                            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
                            emit("privUnlocked", obj("data", json));
                        }
                        @Override public void onError(String message, boolean invalidated, boolean cancelled) {
                            emit("privError", obj("error", message, "invalidated", invalidated, "cancelled", cancelled));
                        }
                    });
                }
            });
        }

        @JavascriptInterface
        public boolean privSave(String json) {
            return vault.save(json);
        }

        @JavascriptInterface
        public void privLock() {
            vault.lock();
            runOnUiThread(new Runnable() {
                @Override public void run() { getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE); }
            });
        }

        @JavascriptInterface
        public void privReset() {
            vault.reset();
            runOnUiThread(new Runnable() {
                @Override public void run() { getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE); }
            });
        }

        /** Returns the KJV text for each key "Book|chapter|verse" (null when there is no such verse). */
        @JavascriptInterface
        public String kjvVerses(String keysJson) {
            JSONArray out = new JSONArray();
            try {
                JSONArray keys = new JSONArray(keysJson);
                HashMap<String, String> m = kjv();
                for (int i = 0; i < keys.length(); i++) {
                    String t = m.get(keys.optString(i));
                    out.put(t == null ? JSONObject.NULL : t);
                }
            } catch (Exception ignored) { }
            return out.toString();
        }

        /** Single-turn call kept for older code paths. */
        @JavascriptInterface
        public void askClaude(final String model, final String system, final String prompt) {
            try {
                JSONArray msgs = new JSONArray();
                msgs.put(new JSONObject().put("role", "user").put("content", prompt));
                askClaude2("", model, system, msgs.toString(), 1500);
            } catch (Exception e) {
                emit("claude", obj("ok", false, "tag", "", "error", String.valueOf(e.getMessage())));
            }
        }

        /** Calls the Claude API with a full message list. Result arrives as onNative('claude', {tag, ok, text | error}). */
        @JavascriptInterface
        public void askClaude2(final String tag, final String model, final String system, final String messagesJson, final int maxTokens) {
            final String key = prefs.getString("apiKey", "");
            net.execute(new Runnable() {
                @Override public void run() {
                    HttpURLConnection c = null;
                    try {
                        if (key.isEmpty()) throw new Exception("Add your Claude API key in More first.");
                        JSONObject body = new JSONObject();
                        body.put("model", model);
                        body.put("max_tokens", maxTokens > 0 ? maxTokens : 1500);
                        body.put("system", system);
                        body.put("messages", new JSONArray(messagesJson));

                        c = (HttpURLConnection) new URL("https://api.anthropic.com/v1/messages").openConnection();
                        c.setRequestMethod("POST");
                        c.setConnectTimeout(20000);
                        c.setReadTimeout(120000);
                        c.setDoOutput(true);
                        c.setRequestProperty("content-type", "application/json");
                        c.setRequestProperty("x-api-key", key);
                        c.setRequestProperty("anthropic-version", "2023-06-01");
                        try (OutputStream os = c.getOutputStream()) { os.write(body.toString().getBytes(StandardCharsets.UTF_8)); }

                        int code = c.getResponseCode();
                        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
                        StringBuilder sb = new StringBuilder();
                        if (is != null) {
                            try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                                String line;
                                while ((line = r.readLine()) != null) sb.append(line).append('\n');
                            }
                        }
                        JSONObject res = new JSONObject(sb.length() > 0 ? sb.toString() : "{}");
                        if (code >= 400) {
                            JSONObject err = res.optJSONObject("error");
                            String msg = err != null ? err.optString("message", "") : "";
                            if (code == 401) msg = "The API key was not accepted. Check it in More.";
                            if (code == 429 || code == 529) msg = "Claude is busy right now. Please try again in a minute.";
                            throw new Exception(msg.isEmpty() ? ("Claude API error " + code) : msg);
                        }
                        JSONArray content = res.optJSONArray("content");
                        StringBuilder text = new StringBuilder();
                        if (content != null) {
                            for (int i = 0; i < content.length(); i++) {
                                JSONObject part = content.optJSONObject(i);
                                if (part != null && "text".equals(part.optString("type"))) text.append(part.optString("text"));
                            }
                        }
                        emit("claude", obj("ok", true, "tag", tag, "text", text.toString().trim()));
                    } catch (java.net.UnknownHostException e) {
                        emit("claude", obj("ok", false, "tag", tag, "error", "No internet connection."));
                    } catch (Exception e) {
                        emit("claude", obj("ok", false, "tag", tag, "error", String.valueOf(e.getMessage())));
                    } finally {
                        if (c != null) c.disconnect();
                    }
                }
            });
        }
    }
}
