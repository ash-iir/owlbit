package dev.pocketcode.studio;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * The result notification of an automation run: one per automation (id 1000 + hash), BigText summary, tap opens
 * its conversation, actions Reply (RemoteInput → follow-up prompt into that chat), Snooze 1h (re-run in an hour)
 * and Mute (pause the automation). Handled by {@link ActionReceiver}.
 *
 * Rules: a final text that is or starts with "NO_REPLY" posts nothing; a leading "[urgent]" / "[low]" tag sets the
 * urgency (and is stripped). Urgent goes to the high "Urgent" channel and ignores quiet hours and the daily cap;
 * everything else posts on "Automation results", silently (low channel) during quiet hours ({@link #QUIET_FROM} /
 * {@link #QUIET_TO}, "HH:mm", empty = off) or when tagged [low], and at most {@link #DAILY_CAP} a day. Do Not
 * Disturb is applied by the system to every channel.
 */
final class AutomationNotify {
    static final String CH_RESULTS = "auto_results", CH_URGENT = "auto_urgent", CH_QUIET = "auto_quiet";
    static final String QUIET_FROM = Prefs.QUIET_FROM, QUIET_TO = Prefs.QUIET_TO;
    static final String COUNT_DAY = "ag.autoNotifyDay", COUNT = "ag.autoNotifyCount";
    static final int DAILY_CAP = 8;
    static final String KEY_REPLY = "reply";
    static final String X_AUTOMATION = "automation", X_PROJECT = "project", X_CHAT = "chat", X_TITLE = "title",
                        X_SUMMARY = "summary";
    static final int URGENT = 1, NORMAL = 0, LOW = -1;
    private static final int COLOR = 0xff2f71e3;
    private static final int MAX_TEXT = 1500;

    private AutomationNotify() {}

    /** What a run's final assistant text asks for. */
    static final class Parsed {
        /** True for NO_REPLY: record the run, post nothing. */
        final boolean silent;
        /** {@link #URGENT}, {@link #NORMAL} or {@link #LOW}. */
        final int urgency;
        /** The text without its tag (trimmed); "" when silent. */
        final String text;
        Parsed(boolean silent, int urgency, String text) {
            this.silent = silent;
            this.urgency = urgency;
            this.text = text;
        }
    }

    /** Parses a run's final assistant text: NO_REPLY, then a leading [urgent] / [low] tag (case-insensitive). */
    static Parsed parse(String text) {
        String t = text == null ? "" : text.trim();
        if (t.startsWith("NO_REPLY"))
            return new Parsed(true, NORMAL, "");
        int urgency = NORMAL;
        String lower = t.toLowerCase(Locale.ROOT);
        if (lower.startsWith("[urgent]")) {
            urgency = URGENT;
            t = t.substring(8).trim();
        } else if (lower.startsWith("[low]")) {
            urgency = LOW;
            t = t.substring(5).trim();
        }
        return new Parsed(false, urgency, t);
    }

    static int notificationId(String automationId) {
        return 1000 + ((automationId == null ? 0 : automationId.hashCode()) & 0xffff);
    }

    /**
     * Posts (or replaces) the result notification of automation {@code automationId} whose run ended in
     * {@code project}/{@code chat}. {@code summary} is the run's raw final text (parsed here: NO_REPLY posts
     * nothing, tags set urgency) or, when {@code failed}, the problem. Safe from any thread.
     */
    static void post(Context c, String automationId, String project, String chat, String title, String summary,
            boolean failed) {
        if (c == null || automationId == null || automationId.isEmpty())
            return;
        Parsed p = parse(summary);
        String text;
        int urgency;
        if (failed) {
            text = summary == null ? "" : summary.trim();
            urgency = NORMAL;
            if (text.isEmpty())
                text = "The run failed. Open the conversation for details.";
        } else {
            if (p.silent)
                return;
            text = p.text.isEmpty() ? "Finished. Open the conversation to see the result." : p.text;
            urgency = p.urgency;
        }
        if (text.length() > MAX_TEXT)
            text = text.substring(0, MAX_TEXT - 1).trim() + "\u2026";
        try {
            SharedPreferences prefs = AutomationReceiver.prefs(c);
            if (!prefs.getBoolean(Prefs.NOTIFY, true) || !allowed(c))
                return;
            boolean urgent = urgency == URGENT;
            if (!urgent && !takeDailySlot(prefs))
                return;
            String channel = urgent ? CH_URGENT : (urgency == LOW || quietNow(prefs)) ? CH_QUIET : CH_RESULTS;
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            channels(nm);
            String t = title == null || title.isEmpty() ? "Automation" : title;
            Notification.Builder b = base(c, channel, automationId, project, chat, t, text, failed ? "Failed" : null);
            String proj = project == null ? "" : project, ch = chat == null ? "" : chat;
            Intent base = new Intent(c, ActionReceiver.class)
                                  .putExtra(X_AUTOMATION, automationId)
                                  .putExtra(X_PROJECT, proj)
                                  .putExtra(X_CHAT, ch)
                                  .putExtra(X_TITLE, t)
                                  .putExtra(X_SUMMARY, text);
            if (!ch.isEmpty()) {
                RemoteInput ri = new RemoteInput.Builder(KEY_REPLY).setLabel("Reply").build();
                int mutable = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                PendingIntent reply = PendingIntent.getBroadcast(c, ("reply:" + automationId).hashCode(),
                        new Intent(base).setAction(ActionReceiver.ACTION_REPLY),
                        PendingIntent.FLAG_UPDATE_CURRENT | mutable);
                b.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null, "Reply", reply)
                                    .addRemoteInput(ri)
                                    .build());
            }
            b.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null, "Snooze 1h",
                                action(c, base, ActionReceiver.ACTION_SNOOZE, automationId))
                                .build());
            b.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null, "Mute",
                                action(c, base, ActionReceiver.ACTION_MUTE, automationId))
                                .build());
            if (urgent)
                b.setCategory(Notification.CATEGORY_REMINDER);
            nm.notify(notificationId(automationId), b.build());
        } catch (Exception ignored) {
            // no permission / channel trouble: the result is still in the conversation and on the card
        }
    }

    /**
     * Replaces the automation's notification with a silent status version (no actions): {@code status} is the
     * short line ("Paused", "Runs again at 15:30", "Reply sent"); {@code open} is the tap target (null = the chat).
     */
    static void update(Context c, String automationId, String project, String chat, String title, String summary,
            String status, PendingIntent open) {
        if (c == null || automationId == null || automationId.isEmpty())
            return;
        try {
            if (!allowed(c))
                return;
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            channels(nm);
            Notification.Builder b = base(c, CH_QUIET, automationId, project, chat,
                    title == null || title.isEmpty() ? "Automation" : title, summary == null ? "" : summary, status);
            if (open != null)
                b.setContentIntent(open);
            nm.notify(notificationId(automationId), b.build());
        } catch (Exception ignored) {
        }
    }

    static void cancel(Context c, String automationId) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null)
                nm.cancel(notificationId(automationId));
        } catch (Exception ignored) {
        }
    }

    private static Notification.Builder base(Context c, String channel, String automationId, String project,
            String chat, String title, String text, String status) {
        // agent markdown -> clean notification text (NotifyText): no raw **, >, # or long links
        String plain = NotifyText.line(text);
        CharSequence rich = NotifyText.rich(text);
        boolean noStatus = status == null || status.isEmpty();
        String line = noStatus ? plain : plain.isEmpty() ? status : status + " \u00b7 " + plain;
        CharSequence big = noStatus ? rich
                : rich.length() == 0 ? status : new android.text.SpannableStringBuilder(status).append("\n\n").append(rich);
        return new Notification.Builder(c, channel)
                .setSmallIcon(PocketService.smallIcon(c))
                .setColor(COLOR)
                .setContentTitle(title)
                .setContentText(line)
                .setStyle(new Notification.BigTextStyle().bigText(big))
                .setContentIntent(PocketService.openIntent(c, project == null ? "" : project, chat == null ? "" : chat))
                .setOnlyAlertOnce(status != null && !status.isEmpty())
                .setShowWhen(true)
                .setAutoCancel(true);
    }

    private static PendingIntent action(Context c, Intent base, String act, String automationId) {
        return PendingIntent.getBroadcast(c, (act + ":" + automationId).hashCode(), new Intent(base).setAction(act),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Opens the app and sends pending follow-ups (MainActivity.handleIntent "followUps"), showing that chat. */
    static PendingIntent followUpIntent(Context c, String project, String chat) {
        Intent open = new Intent(c, MainActivity.class)
                              .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK
                                      | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                              .putExtra("openProject", project == null ? "" : project)
                              .putExtra("openChat", chat == null ? "" : chat)
                              .putExtra("followUps", true);
        return PendingIntent.getActivity(c, ("followUp:" + project + "/" + chat).hashCode(), open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static boolean allowed(Context c) {
        if (Build.VERSION.SDK_INT >= 33
                && c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            return false;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    static void channels(NotificationManager nm) {
        if (nm.getNotificationChannel(CH_RESULTS) == null) {
            NotificationChannel ch = new NotificationChannel(CH_RESULTS, "Automation results",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("What a scheduled automation found");
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_URGENT) == null) {
            NotificationChannel ch = new NotificationChannel(CH_URGENT, "Urgent", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Time-critical automation results; shown during quiet hours too");
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_QUIET) == null) {
            NotificationChannel ch = new NotificationChannel(CH_QUIET, "Automation results (silent)",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Low-priority results and results during quiet hours, without sound");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    /** Minutes since midnight for "HH:mm", or -1 when empty/invalid. */
    static int minutes(String hhmm) {
        if (hhmm == null || hhmm.trim().isEmpty())
            return -1;
        try {
            String[] t = hhmm.trim().split(":");
            int h = Integer.parseInt(t[0].trim()), m = t.length > 1 ? Integer.parseInt(t[1].trim()) : 0;
            if (h < 0 || h > 23 || m < 0 || m > 59)
                return -1;
            return h * 60 + m;
        } catch (Exception e) {
            return -1;
        }
    }

    /** True when the phone's local time is inside the quiet hours (from inclusive, to exclusive; may wrap midnight). */
    static boolean quietNow(SharedPreferences prefs) {
        int from = minutes(prefs.getString(QUIET_FROM, "")), to = minutes(prefs.getString(QUIET_TO, ""));
        if (from < 0 || to < 0 || from == to)
            return false;
        Calendar cal = Calendar.getInstance();
        int now = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        return from < to ? now >= from && now < to : now >= from || now < to;
    }

    /** Counts one non-urgent notification for today; false when today's {@link #DAILY_CAP} is used up. */
    private static synchronized boolean takeDailySlot(SharedPreferences prefs) {
        String today = new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(new Date());
        int n = today.equals(prefs.getString(COUNT_DAY, "")) ? prefs.getInt(COUNT, 0) : 0;
        if (n >= DAILY_CAP)
            return false;
        prefs.edit().putString(COUNT_DAY, today).putInt(COUNT, n + 1).commit();
        return true;
    }
}
