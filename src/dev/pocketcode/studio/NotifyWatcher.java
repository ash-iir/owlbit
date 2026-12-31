package dev.pocketcode.studio;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import java.io.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import org.json.*;

/**
 * Notification access (Settings › Notification access): keeps the last {@link #MAX} posted notifications
 * {key, pkg, app, title, text, time} in memory (and the newest {@link #KEEP} in files/notify_recent.json, already
 * redacted) for owlbit_notifications_recent, and starts automations whose "trigger" is
 * {type:"notification", app?, contains?, cooldownMin?}. Skips Owlbit's own, ongoing and foreground-service
 * notifications and group summaries. Likely one-time codes are redacted everywhere except in the run context of an
 * automation whose "contains" explicitly matched that notification.
 */
public final class NotifyWatcher extends NotificationListenerService {
    static final int MAX = 200, KEEP = 50;
    static final String FILE = "notify_recent.json";
    static final String HIDDEN = "[code hidden]";
    /** Each notification's job runs here, in order, off the main thread (disk, prefs, label lookups). */
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "notify-watcher");
        t.setDaemon(true);
        return t;
    });
    private static final ArrayDeque<JSONObject> RING = new ArrayDeque<>();
    private static boolean loaded;
    private static final Map<String, String> LABELS = new HashMap<>();
    static volatile boolean connected;

    // ------------------------------------------------------------------ access
    static boolean granted(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.isNotificationListenerAccessGranted(new ComponentName(c, NotifyWatcher.class));
        } catch (Exception e) {
            return false;
        }
    }
    /** Opens the system "Notification access" page from {@code c} (an Activity, or any context with NEW_TASK). */
    static boolean openSettings(Context c) {
        try {
            android.content.Intent i = new android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
            if (!(c instanceof android.app.Activity))
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ service
    @Override
    public void onListenerConnected() {
        connected = true;
    }
    @Override
    public void onListenerDisconnected() {
        connected = false;
    }
    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null)
            return;
        final Context app = getApplicationContext() != null ? getApplicationContext() : this;
        try {
            if (app.getPackageName().equals(sbn.getPackageName()) || sbn.isOngoing())
                return;
            Notification n = sbn.getNotification();
            if (n == null || (n.flags & (Notification.FLAG_FOREGROUND_SERVICE | Notification.FLAG_GROUP_SUMMARY)) != 0)
                return;
            Bundle x = n.extras;
            String title = x == null ? "" : str(x.getCharSequence(Notification.EXTRA_TITLE));
            String text = x == null ? "" : str(x.getCharSequence(Notification.EXTRA_TEXT));
            if (text.isEmpty() && x != null)
                text = str(x.getCharSequence(Notification.EXTRA_BIG_TEXT));
            if (title.isEmpty() && text.isEmpty())
                return;
            final String key = sbn.getKey(), pkg = sbn.getPackageName(), t = cut(title, 200), b = cut(text, 600);
            final long time = sbn.getPostTime() > 0 ? sbn.getPostTime() : System.currentTimeMillis();
            IO.execute(() -> {
                try {
                    handle(app, key, pkg, t, b, time);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    private static String str(CharSequence s) {
        return s == null ? "" : s.toString().replace('\n', ' ').replace('\r', ' ').trim();
    }
    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "\u2026";
    }

    // ------------------------------------------------------------------ one-time codes
    private static final Pattern OTP_WORD = Pattern.compile(
            "(?iu)(\\bcodes?\\b|\\botp\\b|verif|passcode|one[- ]?time|\\b2fa\\b|\\bpin\\b|kod\\b|koden\\b|kodu\\b|c[o\u00f3]digo|codice|\\bcode:)");
    private static final Pattern OTP_DIGITS = Pattern.compile("(?<![\\d-])(\\d{4,8}|\\d{3}[- ]\\d{3}|\\d{4}[- ]\\d{4})(?![\\d-])");

    /** {@code s} with likely one-time codes replaced, when {@code all} (title + text) mentions a code. */
    static String redact(String s, String all) {
        if (s == null || s.isEmpty() || all == null || !OTP_WORD.matcher(all).find())
            return s == null ? "" : s;
        return OTP_DIGITS.matcher(s).replaceAll(HIDDEN);
    }

    // ------------------------------------------------------------------ buffer
    private static void load(Context c) {
        if (loaded)
            return;
        loaded = true;
        try {
            File f = new File(c.getFilesDir(), FILE);
            if (!f.isFile())
                return;
            JSONArray arr = new JSONArray(Project.read(f));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null)
                    RING.addLast(o);
            }
            while (RING.size() > MAX)
                RING.removeFirst();
        } catch (Exception ignored) {
        }
    }
    private static void persist(Context c) {
        JSONArray arr = new JSONArray();
        int skip = Math.max(0, RING.size() - KEEP), i = 0;
        for (JSONObject o : RING)
            if (i++ >= skip)
                arr.put(o);
        try {
            File f = new File(c.getFilesDir(), FILE), tmp = new File(c.getFilesDir(), FILE + ".tmp");
            try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8")) {
                w.write(arr.toString());
            }
            if (!tmp.renameTo(f))
                tmp.delete();
        } catch (Exception ignored) {
        }
    }
    /** Newest first, already redacted; {@code app} matches package or label, {@code query} title or text. */
    static List<JSONObject> recent(Context c, String app, String query, int limit) {
        String a = app == null ? "" : app.trim().toLowerCase(Locale.ROOT);
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<JSONObject> out = new ArrayList<>();
        synchronized (RING) {
            load(c);
            Iterator<JSONObject> it = RING.descendingIterator();
            while (it.hasNext() && out.size() < limit) {
                JSONObject o = it.next();
                if (!a.isEmpty() && !appMatches(a, o.optString("pkg"), o.optString("app")))
                    continue;
                if (!q.isEmpty() && !(o.optString("title") + " " + o.optString("text")).toLowerCase(Locale.ROOT).contains(q))
                    continue;
                out.add(o);
            }
        }
        return out;
    }
    static String label(Context c, String pkg) {
        synchronized (LABELS) {
            String l = LABELS.get(pkg);
            if (l != null)
                return l;
        }
        String l = pkg;
        try {
            PackageManager pm = c.getPackageManager();
            CharSequence cs = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
            if (cs != null && cs.length() > 0)
                l = cs.toString();
        } catch (Exception ignored) {
        }
        synchronized (LABELS) {
            LABELS.put(pkg, l);
        }
        return l;
    }
    /** {@code want} (lower case): the exact package name, or a part of the app's label. */
    static boolean appMatches(String want, String pkg, String label) {
        return want.isEmpty() || want.equalsIgnoreCase(pkg) || label.toLowerCase(Locale.ROOT).contains(want);
    }

    private static void handle(Context c, String key, String pkg, String title, String text, long time) throws JSONException {
        String label = label(c, pkg);
        String all = title + " " + text;
        JSONObject e = new JSONObject().put("key", key).put("pkg", pkg).put("app", label)
                .put("title", redact(title, all)).put("text", redact(text, all)).put("time", time);
        synchronized (RING) {
            load(c);
            boolean repeat = false; // the same notification re-posted unchanged (progress, re-alert)
            for (Iterator<JSONObject> it = RING.descendingIterator(); it.hasNext();) {
                JSONObject o = it.next();
                if (time - o.optLong("time") > 10 * 60 * 1000L)
                    break;
                if (key.equals(o.optString("key")) && e.optString("title").equals(o.optString("title"))
                        && e.optString("text").equals(o.optString("text"))) {
                    repeat = true;
                    break;
                }
            }
            if (repeat)
                return;
            RING.addLast(e);
            while (RING.size() > MAX)
                RING.removeFirst();
            persist(c);
        }
        trigger(c, pkg, label, title, text, all);
    }

    // ------------------------------------------------------------------ triggers
    /** Short description for the automation card: "On notification from WhatsApp". */
    static String describe(JSONObject t) {
        if (t == null || !"notification".equals(t.optString("type")))
            return "";
        String app = t.optString("appLabel", "").trim();
        if (app.isEmpty())
            app = t.optString("app", "").trim();
        String has = t.optString("contains", "").trim();
        String s = "On notification" + (app.isEmpty() ? "" : " from " + app);
        if (!has.isEmpty())
            s += (app.isEmpty() ? " containing " : " with ") + "\u201c" + has + "\u201d";
        return s;
    }

    private static final Map<String, Long> FIRED = new HashMap<>();

    private static void trigger(Context c, String pkg, String label, String title, String text, String all) {
        JSONArray autos = AutomationStore.all(c);
        long now = System.currentTimeMillis();
        boolean queued = false;
        String lastId = "";
        for (int i = 0; i < autos.length(); i++) {
            JSONObject o = autos.optJSONObject(i);
            JSONObject t = o == null ? null : o.optJSONObject("trigger");
            if (t == null || !"notification".equals(t.optString("type")) || !o.optBoolean("enabled", true)
                    || o.optString("prompt", "").trim().isEmpty())
                continue;
            String id = o.optString("id", "");
            String want = t.optString("app", "").trim().toLowerCase(Locale.ROOT);
            String has = t.optString("contains", "").trim().toLowerCase(Locale.ROOT);
            if (id.isEmpty() || (want.isEmpty() && has.isEmpty()) || !appMatches(want, pkg, label))
                continue;
            if (!has.isEmpty() && !all.toLowerCase(Locale.ROOT).contains(has))
                continue;
            long cool = Math.max(0, t.optLong("cooldownMin", 5)) * 60000L;
            long last;
            synchronized (FIRED) {
                Long mem = FIRED.get(id);
                last = Math.max(mem == null ? 0 : mem, o.optLong("lastTriggered", 0));
                if (last > 0 && now - last < cool)
                    continue;
                FIRED.put(id, now);
            }
            AutomationReceiver.putLongs(c, id, new String[] {"lastTriggered"}, new long[] {now});
            // codes stay hidden unless this automation's own "contains" explicitly picked this notification
            boolean explicit = !has.isEmpty();
            String tt = explicit ? title : redact(title, all), bb = explicit ? text : redact(text, all);
            String ctx = "Triggered by a notification from " + label + ": " + (tt.isEmpty() ? "(no title)" : tt)
                    + (bb.isEmpty() ? "" : " \u2014 " + bb);
            AutomationQueue.add(c, id, now, false, ctx);
            queued = true;
            lastId = id;
        }
        if (queued)
            start(c, lastId, now);
    }

    /** Starts queued runs: the visible window drains them itself, otherwise the headless foreground service. */
    private static void start(Context c, String id, long due) {
        MainActivity win = MainActivity.live;
        if (MainActivity.visible && win != null && win.resumed) {
            new Handler(Looper.getMainLooper()).post(win::drainAutomations);
            return;
        }
        if (PocketService.runAutomations(c))
            return;
        AutomationReceiver.notifyDue(c, id, due); // Android refused the background start: "tap to run"
    }
}
