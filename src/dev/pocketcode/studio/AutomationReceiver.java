package dev.pocketcode.studio;

import android.app.*;
import android.content.*;
import android.os.Build;
import java.util.*;
import org.json.*;

/**
 * Fires scheduled automations (AlarmManager, exact setExactAndAllowWhileIdle when allowed, else inexact). On fire it re-arms the next run and
 * opens MainActivity with extra {@link #EXTRA} = automation id; if Android blocks the background activity start,
 * the "Automation due" notification opens it instead. Also re-arms everything on BOOT_COMPLETED.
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

    /** Next fire time in millis for an automation, or -1 if manual/paused. */
    static long next(JSONObject o, long now) {
        if (!o.optBoolean("enabled", true))
            return -1;
        String sch = o.optString("schedule", "manual");
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(now);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if ("hourly".equals(sch)) {
            c.set(Calendar.MINUTE, 0);
            c.add(Calendar.HOUR_OF_DAY, 1);
            return c.getTimeInMillis();
        }
        if (!"daily".equals(sch) && !"weekly".equals(sch))
            return -1;
        int h = 9, m = 0;
        try {
            String[] t = o.optString("time", "09:00").split(":");
            h = Integer.parseInt(t[0].trim());
            m = Integer.parseInt(t[1].trim());
        } catch (Exception ignored) {
        }
        c.set(Calendar.HOUR_OF_DAY, h);
        c.set(Calendar.MINUTE, m);
        if ("daily".equals(sch)) {
            if (c.getTimeInMillis() <= now + 30000)
                c.add(Calendar.DAY_OF_YEAR, 1);
            return c.getTimeInMillis();
        }
        int day = o.optInt("day", Calendar.MONDAY); // Calendar.SUNDAY=1 .. SATURDAY=7
        c.set(Calendar.DAY_OF_WEEK, day);
        while (c.getTimeInMillis() <= now + 30000) c.add(Calendar.WEEK_OF_YEAR, 1);
        return c.getTimeInMillis();
    }

    private static PendingIntent pending(Context c, String id, int flags) {
        Intent i = new Intent(c, AutomationReceiver.class).setAction(ACTION).putExtra(EXTRA, id);
        return PendingIntent.getBroadcast(c, id.hashCode(), i, flags | PendingIntent.FLAG_IMMUTABLE);
    }
    /** Arms (or cancels, for manual/paused) the alarm of one automation. */
    static void schedule(Context c, JSONObject o) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        String id = o.optString("id");
        if (am == null || id.isEmpty())
            return;
        long t = next(o, System.currentTimeMillis());
        PendingIntent p = pending(c, id, PendingIntent.FLAG_UPDATE_CURRENT);
        am.cancel(p);
        if (t <= 0)
            return;
        // exact when allowed (USE_EXACT_ALARM / SCHEDULE_EXACT_ALARM): the inexact alarm got a 1 h window on Android 17
        boolean exact = android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
        try {
            if (exact)
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, p);
            else
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, p);
        } catch (SecurityException e) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, p);
        }
    }
    static void cancel(Context c, String id) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am != null)
            am.cancel(pending(c, id, PendingIntent.FLAG_UPDATE_CURRENT));
    }
    /** Re-arms every automation (call from MainActivity.onCreate and on boot). */
    static void scheduleAll(Context c) {
        JSONArray arr = all(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null)
                schedule(c, o);
        }
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            scheduleAll(c);
            return;
        }
        String id = intent.getStringExtra(EXTRA);
        if (id == null)
            return;
        JSONObject o = find(c, id);
        if (o == null || !o.optBoolean("enabled", true))
            return;
        schedule(c, o); // next occurrence
        Intent open = new Intent(c, MainActivity.class)
                              .putExtra(EXTRA, id)
                              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        notifyDue(c, o, open);
        try {
            c.startActivity(open);
        } catch (Exception ignored) {
            // background start blocked: the notification opens it
        }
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
