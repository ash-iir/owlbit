package dev.pocketcode.studio;

import android.app.*;
import android.content.*;
import android.os.Build;
import java.util.*;
import org.json.*;

/**
 * Fires scheduled automations (AlarmManager, exact setAlarmClock when allowed, else inexact). On fire it
 * dedupes by due time (lastFireToken), queues the run (AutomationQueue), re-arms the next occurrence and opens
 * MainActivity with extras {@link #EXTRA} = id and {@link #EXTRA_DUE} = due; when the app may not open itself the
 * "Automation due" notification opens it instead. Re-arms everything (with missed-run catch-up) on boot, package
 * replace and time/time-zone changes. Stores per automation "nextDue" and "lastFireToken".
 */
public final class AutomationReceiver extends BroadcastReceiver {
    static final String EXTRA = "automation";
    static final String ACTION = "app.owlbit.AUTOMATION";
    static final String CHANNEL = "automations";

    static SharedPreferences prefs(Context c) {
        return Prefs.p != null ? Prefs.p : c.getSharedPreferences("studio", Context.MODE_PRIVATE);
    }
    static JSONArray all(Context c) {
        try {
            return new JSONArray(prefs(c).getString(Prefs.AUTOMATIONS, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }
    static JSONObject find(Context c, String id) {
        JSONArray arr = all(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id")))
                return o;
        }
        return null;
    }

    static final String EXTRA_DUE = "due";
    static final long CATCH_UP_WINDOW = 12L * 60 * 60 * 1000;
    private static final Object LOCK = new Object();

    /**
     * Earliest fire time {@code >= after} (millis) for an automation, or -1 if manual/paused. Callers pass "now" for
     * normal arming/display; only {@link #onReceive} passes the fire time + 1 s so a run never re-arms itself.
     */
    static long next(JSONObject o, long after) {
        if (!o.optBoolean("enabled", true))
            return -1;
        String sch = o.optString("schedule", "manual");
        if (AutomationRun.WATCH.equals(sch)) // every 15m..12h, aligned, from the last run/check (AutomationRun)
            return AutomationRun.nextWatch(o, after);
        Calendar c = Calendar.getInstance();
        if ("hourly".equals(sch)) {
            c.setTimeInMillis(after);
            if (c.get(Calendar.MINUTE) == 0 && c.get(Calendar.SECOND) == 0 && c.get(Calendar.MILLISECOND) == 0)
                return after;
            // absolute +1 h, then truncate: DST-safe (no HOUR_OF_DAY arithmetic)
            c.setTimeInMillis(after + 3600000L);
            c.set(Calendar.MINUTE, 0);
            c.set(Calendar.SECOND, 0);
            c.set(Calendar.MILLISECOND, 0);
            return c.getTimeInMillis();
        }
        boolean weekly = "weekly".equals(sch);
        if (!"daily".equals(sch) && !weekly)
            return -1;
        int h = 9, m = 0;
        try {
            String[] t = o.optString("time", "09:00").split(":");
            h = Integer.parseInt(t[0].trim());
            m = Integer.parseInt(t[1].trim());
        } catch (Exception ignored) {
        }
        int day = o.optInt("day", Calendar.MONDAY); // Calendar.SUNDAY=1 .. SATURDAY=7
        c.setTimeInMillis(after);
        int y = c.get(Calendar.YEAR), doy = c.get(Calendar.DAY_OF_YEAR);
        for (int d = 0; d <= 8; d++) {
            c.clear();
            c.set(Calendar.YEAR, y);
            c.set(Calendar.DAY_OF_YEAR, doy + d); // lenient: rolls into next year
            c.set(Calendar.HOUR_OF_DAY, h);
            c.set(Calendar.MINUTE, m);
            long t = c.getTimeInMillis();
            if (weekly && c.get(Calendar.DAY_OF_WEEK) != day)
                continue;
            if (t >= after)
                return t;
        }
        return -1;
    }

    /** Fresh read-modify-commit of long fields of one automation (only those keys change). */
    /** Writes only these fields of one automation, through the shared store lock (no lost updates). */
    static void putLongs(Context c, String id, String[] keys, long[] vals) {
        AutomationStore.mutate(c, id, o -> {
            for (int k = 0; k < keys.length; k++) {
                if (vals[k] <= 0)
                    o.remove(keys[k]);
                else
                    o.put(keys[k], vals[k]);
            }
        });
    }

    private static PendingIntent pending(Context c, String id, long due, int flags) {
        Intent i = new Intent(c, AutomationReceiver.class).setAction(ACTION).putExtra(EXTRA, id);
        if (due > 0)
            i.putExtra(EXTRA_DUE, due);
        return PendingIntent.getBroadcast(c, id.hashCode(), i, flags | PendingIntent.FLAG_IMMUTABLE);
    }
    /** Arms (or cancels, for manual/paused) the alarm of one automation at its next occurrence {@code >= now}. */
    static void schedule(Context c, JSONObject o) {
        scheduleFrom(c, o, System.currentTimeMillis());
    }
    private static void scheduleFrom(Context c, JSONObject o, long after) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        String id = o.optString("id");
        if (am == null || id.isEmpty())
            return;
        long t = next(o, after);
        am.cancel(pending(c, id, 0, PendingIntent.FLAG_UPDATE_CURRENT));
        if (find(c, id) != null) // a deleted automation has nothing to store
            putLongs(c, id, new String[] {"nextDue"}, new long[] {t});
        if (t <= 0)
            return;
        PendingIntent p = pending(c, id, t, PendingIntent.FLAG_UPDATE_CURRENT);
        arm(c, am, t, p);
    }
    /**
     * Arms one automation alarm. When exact alarms are allowed it uses setAlarmClock: on Android 17 (OnePlus) even
     * setExactAndAllowWhileIdle got a 1 h window (dumpsys alarm: exactAllowReason=policy_permission, window=+1h),
     * alarm clocks are never windowed or deferred. Falls back to exact, then inexact.
     */
    private static void arm(Context c, AlarmManager am, long t, PendingIntent p) {
        if (exactAllowed(c)) {
            try {
                Intent show = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                PendingIntent sp = PendingIntent.getActivity(c, "owlbit:alarm-show".hashCode(), show,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(t, sp), p);
                return;
            } catch (Exception e) {
                // fall through
            }
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, p);
                return;
            } catch (Exception e) {
                // fall through
            }
        }
        try {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, p);
        } catch (Exception ignored) {
        }
    }
    /** True when exact alarms are allowed (Android 12+: Settings › Alarms & reminders, or USE_EXACT_ALARM where honoured). */
    static boolean exactAllowed(Context c) {
        if (android.os.Build.VERSION.SDK_INT < 31)
            return true;
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        } catch (Exception e) {
            return false;
        }
    }
    /** Opens Settings › Alarms & reminders for this app (falls back to the app's details page); false if nothing opened. */
    static boolean openExactSettings(Context c) {
        Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                           .setData(android.net.Uri.parse("package:" + c.getPackageName()));
        Intent d = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                           .setData(android.net.Uri.parse("package:" + c.getPackageName()));
        if (!(c instanceof android.app.Activity)) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            d.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        try {
            c.startActivity(i);
            return true;
        } catch (Exception e) {
            try {
                c.startActivity(d);
                return true;
            } catch (Exception e2) {
                return false;
            }
        }
    }
    static void cancel(Context c, String id) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            am.cancel(pending(c, id, 0, PendingIntent.FLAG_UPDATE_CURRENT));
            am.cancel(oneOff(c, id, 0, PendingIntent.FLAG_UPDATE_CURRENT));
        }
    }
    /** Alarm intent of a one-off extra run (own request code, so the regular schedule never replaces it). */
    private static PendingIntent oneOff(Context c, String id, long due, int flags) {
        Intent i = new Intent(c, AutomationReceiver.class).setAction(ACTION).putExtra(EXTRA, id);
        if (due > 0)
            i.putExtra(EXTRA_DUE, due);
        return PendingIntent.getBroadcast(c, ("once:" + id).hashCode(), i, flags | PendingIntent.FLAG_IMMUTABLE);
    }
    /**
     * Arms one extra run of automation {@code id} at {@code at} (millis), e.g. "Snooze 1h" on its result
     * notification; one pending per automation (a later call replaces it), cancelled by {@link #cancel}. The run
     * goes through onReceive like a scheduled one (queued, deduped by due time); the regular schedule is unchanged.
     */
    static void runAt(Context c, String id, long at) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null || id == null || id.isEmpty() || at <= 0)
            return;
        PendingIntent p = oneOff(c, id, at, PendingIntent.FLAG_UPDATE_CURRENT);
        arm(c, am, at, p);
    }
    /**
     * Re-arms every automation (MainActivity.onCreate, boot, package replaced, time/zone change). First queues a
     * missed run: stored nextDue in the past, within 12 h, after lastRun and not already queued by onReceive.
     */
    static void scheduleAll(Context c) {
        long now = System.currentTimeMillis();
        JSONArray arr = all(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null)
                continue;
            String id = o.optString("id");
            long due = o.optLong("nextDue", 0);
            // a missed watch check isn't caught up: the next interval checks anyway
            if (!id.isEmpty() && o.optBoolean("enabled", true) && !AutomationRun.isWatch(o) && due > 0 && due < now && now - due <= CATCH_UP_WINDOW
                    && due > o.optLong("lastRun", 0) && o.optLong("lastFireToken", 0) != due) {
                putLongs(c, id, new String[] {"lastFireToken"}, new long[] {due});
                try {
                    AutomationQueue.add(c, id, due, true);
                } catch (Exception ignored) {
                }
            }
            schedule(c, o);
        }
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        final Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        final Intent in = intent;
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                handleReceive(app, in);
            } catch (Exception ignored) {
            } finally {
                pr.finish();
            }
        }, "automation-receiver").start();
    }

    private static void handleReceive(Context c, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || Intent.ACTION_TIMEZONE_CHANGED.equals(action) || Intent.ACTION_TIME_CHANGED.equals(action)
                || "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED".equals(action)) {
            scheduleAll(c);
            return;
        }
        String id = intent.getStringExtra(EXTRA);
        if (id == null)
            return;
        JSONObject o = find(c, id);
        if (o == null || !o.optBoolean("enabled", true))
            return;
        long now = System.currentTimeMillis();
        long due = intent.getLongExtra(EXTRA_DUE, 0);
        if (due <= 0) // alarm armed by an older build: fall back to the stored due time
            due = o.optLong("nextDue", 0) > 0 && o.optLong("nextDue", 0) <= now ? o.optLong("nextDue", 0) : now;
        if (o.optLong("lastFireToken", 0) == due) {
            scheduleFrom(c, o, Math.max(due + 1000, now)); // already handled; just make sure the next one is armed
            return;
        }
        putLongs(c, id, new String[] {"lastFireToken"}, new long[] {due});
        // watch with a url: check the page first; unchanged (or first check / fetch failed) = no run, no chat, no noise
        if (AutomationRun.isWatch(o) && !AutomationRun.url(o).isEmpty()) {
            boolean changed = AutomationRun.check(c, id, o);
            JSONObject fresh = find(c, id);
            if (fresh == null)
                return;
            o = fresh;
            now = System.currentTimeMillis();
            if (!changed || !o.optBoolean("enabled", true)) {
                scheduleFrom(c, o, Math.max(due + 1000, now));
                return;
            }
        }
        try {
            AutomationQueue.add(c, id, due, false);
        } catch (Exception ignored) {
        }
        // re-arm from the fire time (+1 s) so this occurrence never re-arms itself; max(now) avoids a burst after a late delivery
        scheduleFrom(c, o, Math.max(due + 1000, now));
        Intent open = openIntent(c, id, due);
        // App not on screen: run it headless in the foreground service (Android 15+ blocks most background activity
        // starts; starting a foreground service right after an exact alarm is allowed). The window, when it is on
        // screen, keeps running automations itself (MainActivity.drainAutomations).
        MainActivity win = MainActivity.live;
        boolean onScreen = MainActivity.visible && win != null && win.resumed;
        if (!onScreen && PocketService.runAutomations(c))
            return;
        // Android 14+ silently drops a blocked background start (no exception), so decide up front:
        // only an app on screen or one holding the overlay permission may open itself.
        boolean canOpen = MainActivity.visible || android.provider.Settings.canDrawOverlays(c);
        boolean started = false;
        if (canOpen) {
            try {
                c.startActivity(open);
                started = true;
            } catch (Exception ignored) {
            }
        }
        if (!started)
            notifyDue(c, o, open);
    }
    static Intent openIntent(Context c, String id, long due) {
        return new Intent(c, MainActivity.class)
                .putExtra(EXTRA, id)
                .putExtra(EXTRA_DUE, due)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }
    /** The "Automation due — tap to run" notification for a queued run (fallback when it can't run by itself). */
    static void notifyDue(Context c, String id, long due) {
        JSONObject o = id == null ? null : find(c, id);
        if (o != null)
            notifyDue(c, o, openIntent(c, id, due));
    }
    private static void notifyDue(Context c, JSONObject o, Intent open) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null)
                return;
            if (Build.VERSION.SDK_INT >= 26)
                nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Automations", NotificationManager.IMPORTANCE_DEFAULT));
            String id = o.optString("id");
            PendingIntent pi = PendingIntent.getActivity(c, id.hashCode(), open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CHANNEL) : new Notification.Builder(c);
            b.setSmallIcon(android.R.drawable.ic_popup_reminder)
                    .setContentTitle(o.optString("name", "Automation"))
                    .setContentText("Automation due — tap to run")
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            nm.notify(id.hashCode(), b.build());
        } catch (Exception ignored) {
            // no POST_NOTIFICATIONS permission
        }
    }
    static void clearNotification(Context c, String id) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null)
            nm.cancel(id.hashCode());
    }
}
