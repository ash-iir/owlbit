package dev.pocketcode.studio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.*;

/**
 * The phone as tools for the agent (`owlbit_phone_*`, served with AppTools): notifications with reply buttons,
 * opening apps / links / drafts (the user always presses the final send), alarms and timers, calendar events, device
 * status, speech and the clipboard. Called from a background thread; activities start from the visible window, or
 * from the app context when Owlbit may draw over other apps.
 */
final class PhoneTools {
    static final String CHANNEL = "agent"; // shared with MainActivity.alertUser ("Agent")
    static final String X_ID = "phoneId", X_TEXT = "phoneReply";
    private static final int COLOR = 0xff2f71e3;
    private static final AtomicInteger NEXT = new AtomicInteger((int) (System.currentTimeMillis() / 1000 % 10000));
    private static TextToSpeech tts;

    private PhoneTools() {}

    private static JSONObject tool(String name, String desc, String props, String... req) throws JSONException {
        JSONObject schema = new JSONObject("{\"type\":\"object\",\"properties\":{" + props + "}}");
        if (req.length > 0) schema.put("required", new JSONArray(Arrays.asList(req)));
        return new JSONObject().put("name", name).put("description", desc).put("inputSchema", schema);
    }

    static JSONArray tools() {
        JSONArray a = new JSONArray();
        try {
            a.put(tool("phone_notify",
                    "Post a phone notification (tap opens this chat). Optional buttons: each sends its `reply` text back "
                            + "into this conversation as the user's next message when tapped (e.g. Yes/No, Snooze).",
                    "\"title\":{\"type\":\"string\"},\"text\":{\"type\":\"string\"},"
                            + "\"buttons\":{\"type\":\"array\",\"maxItems\":3,\"items\":{\"type\":\"object\",\"properties\":{"
                            + "\"label\":{\"type\":\"string\"},\"reply\":{\"type\":\"string\"}},\"required\":[\"label\",\"reply\"]}}",
                    "title", "text"));
            a.put(tool("phone_open",
                    "Open something on the phone for the user. kind: app (target = package or app name), url (target), "
                            + "share (text; target = optional package), dial (to), sms (to, text), email (to, subject, text), "
                            + "maps (target = place or address), settings (target: wifi, bluetooth, location, display, sound, "
                            + "battery, storage, apps, app (to = package), notifications, overlay, airplane, nfc, date, "
                            + "accessibility, security; empty = main). Drafts are only prefilled: the user presses send/call "
                            + "themselves; never say it was sent.",
                    "\"kind\":{\"type\":\"string\",\"enum\":[\"app\",\"url\",\"share\",\"dial\",\"sms\",\"email\",\"maps\",\"settings\"]},"
                            + "\"target\":{\"type\":\"string\"},\"text\":{\"type\":\"string\"},"
                            + "\"to\":{\"type\":\"string\",\"description\":\"Phone number(s) or email address(es), comma-separated\"},"
                            + "\"subject\":{\"type\":\"string\"}",
                    "kind"));
            a.put(tool("phone_apps", "List installed apps the user can open (label, package).",
                    "\"query\":{\"type\":\"string\",\"description\":\"Filter by words in label or package\"}"));
            a.put(tool("phone_alarm", "Set an alarm in the phone's clock app.",
                    "\"time\":{\"type\":\"string\",\"description\":\"HH:MM, 24h, phone's local time\"},"
                            + "\"label\":{\"type\":\"string\"},"
                            + "\"days\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"description\":\"Repeat on weekdays, e.g. [\\\"Mon\\\",\\\"Fri\\\"]; omit for once\"}",
                    "time"));
            a.put(tool("phone_timer", "Start a countdown timer in the phone's clock app.",
                    "\"seconds\":{\"type\":\"integer\"},\"label\":{\"type\":\"string\"}", "seconds"));
            a.put(tool("phone_calendar_add",
                    "Open the calendar app with a new event filled in (the user taps save). Use it for dated reminders.",
                    "\"title\":{\"type\":\"string\"},"
                            + "\"start\":{\"type\":\"string\",\"description\":\"ISO 8601, e.g. 2027-01-05T09:00 (phone's zone) or with offset; a date alone = all day\"},"
                            + "\"end\":{\"type\":\"string\",\"description\":\"ISO 8601; default start + 1 hour\"},"
                            + "\"location\":{\"type\":\"string\"},\"notes\":{\"type\":\"string\"}",
                    "title", "start"));
            a.put(tool("phone_status",
                    "Phone status: battery %, charging, network (wifi/cellular/none, metered), free storage, ringer mode, "
                            + "Do Not Disturb, local time and timezone.", ""));
            a.put(tool("phone_speak", "Say a text aloud with the phone's text-to-speech voice.",
                    "\"text\":{\"type\":\"string\"}", "text"));
            a.put(tool("phone_clipboard_get", "Read the phone's clipboard text (only while Owlbit is on screen).", ""));
            a.put(tool("phone_clipboard_set", "Copy a text to the phone's clipboard.", "\"text\":{\"type\":\"string\"}", "text"));
        } catch (JSONException ignored) {
        }
        return a;
    }

    static JSONObject call(String name, JSONObject a) {
        if (a == null) a = new JSONObject();
        String n = name == null ? "" : name;
        if (n.startsWith("owlbit_")) n = n.substring(7);
        if (n.startsWith("phone_")) n = n.substring(6);
        try {
            if (AppTools.app == null) return WebAgent.error("The app is not ready yet");
            switch (n) {
            case "notify": return postNotify(a.optString("title").trim(), a.optString("text").trim(), a.optJSONArray("buttons"));
            case "open": return open(a.optString("kind").trim().toLowerCase(Locale.ROOT), a.optString("target").trim(),
                    a.optString("text"), a.optString("to").trim(), a.optString("subject"));
            case "apps": return apps(a.optString("query").trim().toLowerCase(Locale.ROOT));
            case "alarm": return alarm(a.optString("time").trim(), a.optString("label").trim(), a.opt("days"));
            case "timer": return timer(a.optInt("seconds", 0), a.optString("label").trim());
            case "calendar_add": return calendarAdd(a.optString("title").trim(), a.optString("start").trim(),
                    a.optString("end").trim(), a.optString("location").trim(), a.optString("notes"));
            case "status": return status();
            case "speak": return speak(a.optString("text").trim());
            case "clipboard_get": return clipboardGet();
            case "clipboard_set": return clipboardSet(a.optString("text"));
            default: return WebAgent.error("Unknown tool " + name);
            }
        } catch (Exception e) {
            return WebAgent.error(msg(e));
        }
    }

    private static String msg(Throwable e) {
        if (e instanceof ExecutionException && e.getCause() != null) e = e.getCause();
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    // ------------------------------------------------------------------ the conversation this run belongs to
    /** {project, chat} of the run calling the tool: a headless automation run, else the app's current run. */
    static String[] currentChat() {
        if (HeadlessRunner.active && HeadlessRunner.runningChat != null && !HeadlessRunner.runningChat.isEmpty())
            return new String[] {nz(HeadlessRunner.runningProject), HeadlessRunner.runningChat};
        MainActivity m = MainActivity.live;
        if (m != null && m.lastRunChat != null && !m.lastRunChat.isEmpty())
            return new String[] {nz(m.lastRunProject), m.lastRunChat};
        return new String[] {"", ""};
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    // ------------------------------------------------------------------ notify
    private static boolean notificationsAllowed(Context c) {
        if (Build.VERSION.SDK_INT >= 33
                && c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            return false;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    private static NotificationManager manager(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Agent", NotificationManager.IMPORTANCE_HIGH));
        return nm;
    }

    private static Notification.Builder builder(Context c, String title, String text, PendingIntent open) {
        return new Notification.Builder(c, CHANNEL)
                .setSmallIcon(PocketService.smallIcon(c))
                .setColor(COLOR)
                .setContentTitle(title)
                .setContentText(NotifyText.line(text))
                .setStyle(new Notification.BigTextStyle().bigText(NotifyText.rich(text)))
                .setContentIntent(open)
                .setShowWhen(true)
                .setAutoCancel(true);
    }

    private static JSONObject postNotify(String title, String text, JSONArray buttons) throws Exception {
        Context c = AppTools.app;
        if (title.isEmpty() && text.isEmpty()) return WebAgent.error("title or text is required");
        if (!notificationsAllowed(c))
            return WebAgent.error("Notifications are off for Owlbit (Android settings), so nothing was posted.");
        String[] cur = currentChat();
        String project = cur[0], chat = cur[1];
        int id = 3000 + (NEXT.incrementAndGet() & 0xfff);
        String t = title.isEmpty() ? "Owlbit" : title;
        Notification.Builder b = builder(c, t, text, PocketService.openIntent(c, project, chat));
        int added = 0;
        boolean dropped = false;
        if (buttons != null) {
            for (int i = 0; i < buttons.length() && added < 3; i++) {
                JSONObject btn = buttons.optJSONObject(i);
                if (btn == null) continue;
                String label = btn.optString("label").trim(), reply = btn.optString("reply").trim();
                if (label.isEmpty()) continue;
                if (reply.isEmpty()) reply = label;
                if (chat.isEmpty()) {
                    dropped = true;
                    continue;
                }
                Intent in = new Intent(c, ActionReceiver.class)
                                    .setAction(ActionReceiver.ACTION_PHONE_REPLY)
                                    .putExtra(AutomationNotify.X_PROJECT, project)
                                    .putExtra(AutomationNotify.X_CHAT, chat)
                                    .putExtra(AutomationNotify.X_TITLE, t)
                                    .putExtra(AutomationNotify.X_SUMMARY, text)
                                    .putExtra(X_ID, id)
                                    .putExtra(X_TEXT, reply);
                PendingIntent pi = PendingIntent.getBroadcast(c, ("phone:" + id + ":" + i).hashCode(), in,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                b.addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null, label, pi).build());
                added++;
            }
        }
        manager(c).notify(id, b.build());
        String s = "Notification posted" + (added > 0 ? " with " + added + " button(s); a tap sends its reply into this chat" : "") + ".";
        if (dropped) s += " Buttons were left out: no current conversation to send their replies to.";
        return WebAgent.text(s);
    }

    /** After a button press (ActionReceiver): replaces notification {@code id} with a silent status version. */
    static void replied(Context c, int id, String title, String text, String status, PendingIntent open) {
        try {
            if (!notificationsAllowed(c)) return;
            String line = text == null || text.isEmpty() ? status : status + " \u00b7 " + text;
            Notification.Builder b = builder(c, title == null || title.isEmpty() ? "Owlbit" : title, line, open)
                                             .setOnlyAlertOnce(true);
            if (open == null) b.setContentIntent(PocketService.openIntent(c, "", ""));
            manager(c).notify(id, b.build());
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ starting activities
    /** Starts {@code i}; null on success, otherwise why it could not. */
    private static String start(Intent i, boolean check) {
        Context c = AppTools.app;
        if (check && i.resolveActivity(c.getPackageManager()) == null)
            return "No app on this phone can handle that.";
        final MainActivity m = MainActivity.live;
        try {
            if (m != null && MainActivity.visible && !m.isFinishing() && !m.isDestroyed()) {
                WebAgent.onMain(() -> {
                    m.startActivity(i);
                    return null;
                }, 5000);
                return null;
            }
            if (Settings.canDrawOverlays(c)) {
                c.startActivity(new Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return null;
            }
            return "Couldn't open it: Owlbit is in the background and Android only allows that with 'Display over "
                    + "other apps' on. Ask the user to open Owlbit (or allow that permission) and try again.";
        } catch (Exception e) {
            Throwable t = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            if (t instanceof ActivityNotFoundException) return "No app on this phone can handle that.";
            return "Couldn't open it: " + msg(t);
        }
    }

    private static JSONObject started(Intent i, boolean check, String ok) {
        String err = start(i, check);
        return err == null ? WebAgent.text(ok) : WebAgent.error(err);
    }

    // ------------------------------------------------------------------ open / apps
    private static List<String[]> launchable() {
        PackageManager pm = AppTools.app.getPackageManager();
        List<ResolveInfo> list = pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        Map<String, String[]> byPkg = new LinkedHashMap<>();
        for (ResolveInfo ri : list) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (byPkg.containsKey(pkg)) continue;
            CharSequence l = ri.loadLabel(pm);
            byPkg.put(pkg, new String[] {l == null ? pkg : l.toString(), pkg});
        }
        List<String[]> out = new ArrayList<>(byPkg.values());
        Collections.sort(out, (x, y) -> x[0].compareToIgnoreCase(y[0]));
        return out;
    }

    private static JSONObject apps(String q) throws Exception {
        JSONArray arr = new JSONArray();
        int total = 0;
        for (String[] app : launchable()) {
            if (!q.isEmpty() && !app[0].toLowerCase(Locale.ROOT).contains(q) && !app[1].toLowerCase(Locale.ROOT).contains(q))
                continue;
            total++;
            if (arr.length() < 300) arr.put(new JSONObject().put("label", app[0]).put("package", app[1]));
        }
        JSONObject res = new JSONObject().put("count", total).put("apps", arr);
        return WebAgent.text(res.toString(1));
    }

    private static JSONObject open(String kind, String target, String text, String to, String subject) throws Exception {
        Context c = AppTools.app;
        PackageManager pm = c.getPackageManager();
        String body = text == null ? "" : text;
        switch (kind) {
        case "app": {
            if (target.isEmpty()) return WebAgent.error("target (package or app name) is required");
            String pkg = null, label = target;
            if (pm.getLaunchIntentForPackage(target) != null) pkg = target;
            else {
                String want = target.toLowerCase(Locale.ROOT);
                List<String[]> partial = new ArrayList<>();
                for (String[] app : launchable()) {
                    String l = app[0].toLowerCase(Locale.ROOT);
                    if (l.equals(want)) {
                        pkg = app[1];
                        label = app[0];
                        break;
                    }
                    if (l.contains(want)) partial.add(app);
                }
                if (pkg == null && partial.size() == 1) {
                    pkg = partial.get(0)[1];
                    label = partial.get(0)[0];
                }
                if (pkg == null && partial.size() > 1) {
                    StringBuilder sb = new StringBuilder("Several apps match '" + target + "': ");
                    for (int i = 0; i < partial.size() && i < 10; i++)
                        sb.append(i > 0 ? ", " : "").append(partial.get(i)[0]).append(" (").append(partial.get(i)[1]).append(')');
                    return WebAgent.error(sb.append(". Pass the package.").toString());
                }
            }
            Intent li = pkg == null ? null : pm.getLaunchIntentForPackage(pkg);
            if (li == null) return WebAgent.error("No installed app matches '" + target + "' (see phone_apps).");
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            return started(li, false, "Opened " + label + ".");
        }
        case "url": {
            if (target.isEmpty()) return WebAgent.error("target (the link) is required");
            String u = target.contains("://") ? target : "https://" + target;
            String scheme = Uri.parse(u).getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")))
                return WebAgent.error("Only http(s) links can be opened");
            return started(new Intent(Intent.ACTION_VIEW, Uri.parse(u)).addCategory(Intent.CATEGORY_BROWSABLE), true,
                    "Opened " + u + ".");
        }
        case "share": {
            String share = body.isEmpty() ? target : body;
            if (share.isEmpty()) return WebAgent.error("text is required");
            Intent s = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, share);
            if (subject != null && !subject.isEmpty()) s.putExtra(Intent.EXTRA_SUBJECT, subject);
            if (!body.isEmpty() && !target.isEmpty() && pm.getLaunchIntentForPackage(target) != null) {
                s.setPackage(target);
                return started(s, true, "Opened the share screen of " + target + "; the user sends it.");
            }
            return started(Intent.createChooser(s, "Share"), false, "Opened the share sheet; the user picks where to send it.");
        }
        case "dial": {
            String num = to.isEmpty() ? target : to;
            if (num.isEmpty()) return WebAgent.error("to (phone number) is required");
            return started(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(num, "+"))), true,
                    "Opened the dialer with " + num + "; the user presses call.");
        }
        case "sms": {
            String num = to.isEmpty() ? target : to;
            Intent s = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(num, "+,;")));
            if (!body.isEmpty()) s.putExtra("sms_body", body);
            return started(s, true, "Opened an SMS draft" + (num.isEmpty() ? "" : " to " + num) + "; the user presses send.");
        }
        case "email": {
            String addr = to.isEmpty() ? target : to;
            Intent e = new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(addr, "@,+")));
            List<String> list = new ArrayList<>();
            for (String x : addr.split("[,;]")) if (!x.trim().isEmpty()) list.add(x.trim());
            if (!list.isEmpty()) e.putExtra(Intent.EXTRA_EMAIL, list.toArray(new String[0]));
            if (subject != null && !subject.isEmpty()) e.putExtra(Intent.EXTRA_SUBJECT, subject);
            if (!body.isEmpty()) e.putExtra(Intent.EXTRA_TEXT, body);
            return started(e, true, "Opened an email draft" + (addr.isEmpty() ? "" : " to " + addr) + "; the user presses send.");
        }
        case "maps": {
            if (target.isEmpty()) return WebAgent.error("target (place or address) is required");
            return started(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(target))), true,
                    "Opened maps for " + target + ".");
        }
        case "settings": return started(settingsIntent(target.toLowerCase(Locale.ROOT), to.isEmpty() ? c.getPackageName() : to),
                true, "Opened settings" + (target.isEmpty() ? "" : " (" + target + ")") + ".");
        default: return WebAgent.error("kind must be app, url, share, dial, sms, email, maps or settings");
        }
    }

    private static Intent settingsIntent(String t, String pkg) {
        switch (t) {
        case "wifi": return new Intent(Settings.ACTION_WIFI_SETTINGS);
        case "bluetooth": return new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
        case "location": return new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
        case "display": return new Intent(Settings.ACTION_DISPLAY_SETTINGS);
        case "sound": return new Intent(Settings.ACTION_SOUND_SETTINGS);
        case "battery": return new Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS);
        case "storage": return new Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS);
        case "apps": return new Intent(Settings.ACTION_APPLICATION_SETTINGS);
        case "app": return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
        case "notifications":
            return new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg);
        case "overlay": return new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + pkg));
        case "airplane": return new Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS);
        case "network": case "wireless": return new Intent(Settings.ACTION_WIRELESS_SETTINGS);
        case "nfc": return new Intent(Settings.ACTION_NFC_SETTINGS);
        case "date": case "time": return new Intent(Settings.ACTION_DATE_SETTINGS);
        case "accessibility": return new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        case "security": return new Intent(Settings.ACTION_SECURITY_SETTINGS);
        default: return new Intent(t.startsWith("android.settings.") ? t : Settings.ACTION_SETTINGS);
        }
    }

    // ------------------------------------------------------------------ alarm / timer / calendar
    private static JSONObject alarm(String time, String label, Object days) throws Exception {
        String[] p = time.split(":");
        int h, m;
        try {
            h = Integer.parseInt(p[0].trim());
            m = p.length > 1 ? Integer.parseInt(p[1].trim()) : 0;
        } catch (Exception e) {
            return WebAgent.error("time must be HH:MM (24h)");
        }
        if (h < 0 || h > 23 || m < 0 || m > 59) return WebAgent.error("time must be HH:MM (24h)");
        Intent i = new Intent(AlarmClock.ACTION_SET_ALARM)
                           .putExtra(AlarmClock.EXTRA_HOUR, h)
                           .putExtra(AlarmClock.EXTRA_MINUTES, m)
                           .putExtra(AlarmClock.EXTRA_SKIP_UI, true);
        if (!label.isEmpty()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label);
        ArrayList<Integer> d = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (days instanceof JSONArray) {
            JSONArray arr = (JSONArray) days;
            for (int k = 0; k < arr.length(); k++) names.add(arr.optString(k));
        } else if (days instanceof String) {
            names.addAll(Arrays.asList(((String) days).split("[,; ]+")));
        }
        for (String nm : names) {
            if (nm.trim().isEmpty()) continue;
            int w = weekday(nm);
            if (w < 0) return WebAgent.error("days must be weekday names, e.g. Mon, Tuesday (got '" + nm + "')");
            if (!d.contains(w)) d.add(w);
        }
        if (!d.isEmpty()) i.putExtra(AlarmClock.EXTRA_DAYS, d);
        String when = String.format(Locale.ROOT, "%02d:%02d", h, m);
        return started(i, true, "Alarm set for " + when + (d.isEmpty() ? "" : " (repeating)") + (label.isEmpty() ? "" : ": " + label) + ".");
    }

    /** Weekday name or 2+ letter prefix to Calendar.SUNDAY..SATURDAY, -1 when unknown. */
    private static int weekday(String s) {
        String[] days = {"sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"};
        String x = s.trim().toLowerCase(Locale.ROOT).replace(".", "");
        if (x.equals("weds")) return Calendar.WEDNESDAY;
        if (x.length() >= 2)
            for (int i = 0; i < days.length; i++)
                if (days[i].startsWith(x)) return i + 1;
        return -1;
    }

    private static JSONObject timer(int seconds, String label) {
        if (seconds < 1 || seconds > 86400) return WebAgent.error("seconds must be 1..86400");
        Intent i = new Intent(AlarmClock.ACTION_SET_TIMER)
                           .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                           .putExtra(AlarmClock.EXTRA_SKIP_UI, true);
        if (!label.isEmpty()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label);
        return started(i, true, "Timer started for " + seconds + " s" + (label.isEmpty() ? "" : ": " + label) + ".");
    }

    /** {epoch millis, 1 when a date alone (all day)}; local times use the phone's zone. */
    private static long[] when(String s) throws Exception {
        String t = s.trim();
        if (t.matches("\\d{4}-\\d{2}-\\d{2} \\d.*")) t = t.replaceFirst(" ", "T");
        try {
            return new long[] {ZonedDateTime.parse(t).toInstant().toEpochMilli(), 0};
        } catch (Exception ignored) {
        }
        try {
            return new long[] {LocalDateTime.parse(t).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), 0};
        } catch (Exception ignored) {
        }
        try {
            return new long[] {LocalDate.parse(t).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), 1};
        } catch (Exception ignored) {
        }
        throw new Exception("'" + s + "' is not an ISO 8601 date/time, e.g. 2027-01-05T09:00");
    }

    private static JSONObject calendarAdd(String title, String start, String end, String location, String notes)
            throws Exception {
        if (title.isEmpty() || start.isEmpty()) return WebAgent.error("title and start are required");
        long[] b = when(start);
        boolean allDay = b[1] == 1;
        long e = end.isEmpty() ? b[0] + (allDay ? 86_400_000L : 3_600_000L) : when(end)[0];
        if (e <= b[0]) return WebAgent.error("end must be after start");
        Intent i = new Intent(Intent.ACTION_INSERT)
                           .setData(CalendarContract.Events.CONTENT_URI)
                           .putExtra(CalendarContract.Events.TITLE, title)
                           .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, b[0])
                           .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, e);
        if (allDay) i.putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true);
        if (!location.isEmpty()) i.putExtra(CalendarContract.Events.EVENT_LOCATION, location);
        if (notes != null && !notes.trim().isEmpty()) i.putExtra(CalendarContract.Events.DESCRIPTION, notes.trim());
        return started(i, false, "Opened the calendar with '" + title + "' filled in; the user taps save.");
    }

    // ------------------------------------------------------------------ status
    private static JSONObject status() throws Exception {
        Context c = AppTools.app;
        JSONObject o = new JSONObject();
        try {
            BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
            o.put("batteryPercent", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
            o.put("charging", bm.isCharging());
        } catch (Exception ignored) {
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network net = cm.getActiveNetwork();
            NetworkCapabilities nc = net == null ? null : cm.getNetworkCapabilities(net);
            String type = "none";
            if (nc != null) {
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) type = "wifi";
                else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) type = "cellular";
                else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) type = "ethernet";
                else type = "other";
                o.put("metered", !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
                o.put("internet", nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) o.put("vpn", true);
            }
            o.put("network", type);
        } catch (Exception e) {
            o.put("network", "unknown");
        }
        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            o.put("freeStorageGB", Math.round(fs.getAvailableBytes() / 1e8) / 10.0);
            o.put("totalStorageGB", Math.round(fs.getTotalBytes() / 1e8) / 10.0);
        } catch (Exception ignored) {
        }
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            int r = am.getRingerMode();
            o.put("ringer", r == AudioManager.RINGER_MODE_SILENT ? "silent" : r == AudioManager.RINGER_MODE_VIBRATE ? "vibrate" : "normal");
        } catch (Exception ignored) {
        }
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            int f = nm.getCurrentInterruptionFilter();
            String dnd = f == NotificationManager.INTERRUPTION_FILTER_ALL ? "off"
                    : f == NotificationManager.INTERRUPTION_FILTER_PRIORITY ? "priority only"
                    : f == NotificationManager.INTERRUPTION_FILTER_ALARMS ? "alarms only"
                    : f == NotificationManager.INTERRUPTION_FILTER_NONE ? "total silence" : "unknown";
            o.put("doNotDisturb", dnd);
        } catch (Exception ignored) {
        }
        ZonedDateTime now = ZonedDateTime.now();
        o.put("localTime", now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        o.put("weekday", now.getDayOfWeek().toString().charAt(0) + now.getDayOfWeek().toString().substring(1).toLowerCase(Locale.ROOT));
        o.put("timezone", TimeZone.getDefault().getID());
        return WebAgent.text(o.toString(1));
    }

    // ------------------------------------------------------------------ speak
    private static synchronized JSONObject speak(String text) throws Exception {
        if (text.isEmpty()) return WebAgent.error("text is required");
        if (tts == null) {
            final CountDownLatch ready = new CountDownLatch(1);
            final int[] st = {TextToSpeech.ERROR};
            TextToSpeech t = WebAgent.onMain(() -> new TextToSpeech(AppTools.app, s -> {
                st[0] = s;
                ready.countDown();
            }), 5000);
            if (!ready.await(10, TimeUnit.SECONDS) || st[0] != TextToSpeech.SUCCESS) {
                try {
                    t.shutdown();
                } catch (Exception ignored) {
                }
                return WebAgent.error("The phone's text-to-speech engine isn't available.");
            }
            tts = t;
        }
        int max = TextToSpeech.getMaxSpeechInputLength();
        String say = text.length() > max ? text.substring(0, max) : text;
        if (tts.speak(say, TextToSpeech.QUEUE_FLUSH, null, "owlbit-" + System.nanoTime()) != TextToSpeech.SUCCESS)
            return WebAgent.error("Text-to-speech couldn't speak that.");
        return WebAgent.text("Speaking.");
    }

    // ------------------------------------------------------------------ clipboard
    private static JSONObject clipboardGet() throws Exception {
        final MainActivity m = MainActivity.live;
        if (m == null || !MainActivity.visible || m.isFinishing() || m.isDestroyed())
            return WebAgent.error("Android only lets Owlbit read the clipboard while it is on screen; it isn't right now.");
        String s = WebAgent.onMain(() -> {
            ClipboardManager cm = (ClipboardManager) m.getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData cd = cm == null ? null : cm.getPrimaryClip();
            if (cd == null || cd.getItemCount() == 0) return null;
            CharSequence cs = cd.getItemAt(0).coerceToText(m);
            return cs == null ? null : cs.toString();
        }, 5000);
        return s == null ? WebAgent.text("The clipboard is empty (or Android hid it).") : WebAgent.text(s);
    }

    private static JSONObject clipboardSet(String text) throws Exception {
        if (text == null || text.isEmpty()) return WebAgent.error("text is required");
        WebAgent.onMain(() -> {
            ClipboardManager cm = (ClipboardManager) AppTools.app.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("Owlbit", text));
            return null;
        }, 5000);
        return WebAgent.text("Copied to the clipboard.");
    }
}
