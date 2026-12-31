package dev.pocketcode.studio;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.*;

/**
 * Shared pieces of an automation run, used by both run paths (MainActivity.drainAutomationsNow/send in the window and
 * HeadlessRunner in the foreground service):
 * <ul>
 * <li>{@link #header}: the line(s) put in front of the prompt sent to the engine (never shown in the chat): local
 * date, weekday, time, time zone and the previous run, plus the watch instructions.</li>
 * <li>Watch automations (schedule "watch", fields "every" = 15m|30m|1h|3h|6h|12h, optional "url", optional
 * "maxRuns"): {@link #nextWatch} for AutomationReceiver.next, {@link #check} (the page check before the AI runs,
 * fields "watchHash", "lastChecked", "watchPending" = {at, prev, hint}, "watchError") and {@link #finished}
 * (auto-stop after maxRuns or a reply containing [done]; field "runCount").</li>
 * </ul>
 */
final class AutomationRun {
    static final String WATCH = "watch";
    static final String[] EVERY = {"15m", "30m", "1h", "3h", "6h", "12h"};
    static final String[] EVERY_LABELS = {"Every 15 minutes", "Every 30 minutes", "Every hour", "Every 3 hours",
            "Every 6 hours", "Every 12 hours"};
    static final String DONE = "[done]";
    static final int MAX_TEXT = 200 * 1024, HINT = 1500, TIMEOUT = 20_000;

    private AutomationRun() {}

    // ------------------------------------------------------------------ prompt header (both run paths)
    /**
     * The text put in front of an automation's prompt for the engine: one line
     * "[Automation run · Thu 31 Dec 2026 18:40 CET (Europe/Stockholm) · last run 10:00]" and, for a watch, the watch
     * instructions (with the changed page's start when the page check found a change). {@code previousRun} is the
     * automation's lastRun read before this run stamped its own (0 = first run). Ends with a blank line.
     */
    static String header(JSONObject auto, long previousRun) {
        long now = System.currentTimeMillis();
        TimeZone tz = TimeZone.getDefault();
        SimpleDateFormat full = new SimpleDateFormat("EEE d MMM yyyy HH:mm zzz", Locale.US);
        full.setTimeZone(tz);
        StringBuilder b = new StringBuilder("[Automation run \u00b7 ").append(full.format(new Date(now)));
        b.append(" (").append(tz.getID()).append(")");
        b.append(" \u00b7 ").append(previousRun > 0 ? "last run " + when(previousRun, now) : "first run").append(']');
        if (auto != null && isWatch(auto)) {
            String url = url(auto);
            JSONObject pending = auto.optJSONObject("watchPending");
            int max = auto.optInt("maxRuns", 0);
            b.append('\n');
            if (pending != null && !url.isEmpty()) {
                long prev = pending.optLong("prev", 0);
                b.append("The watched page changed (previous check ").append(prev > 0 ? when(prev, now) : "unknown")
                        .append("). Decide if it matters; else answer NO_REPLY.\nWatched page: ").append(url);
                String hint = pending.optString("hint", "").trim();
                if (!hint.isEmpty())
                    b.append("\nStart of the page text now:\n<<<\n").append(hint).append("\n>>>");
            } else if (!url.isEmpty()) {
                b.append("Watch run (every ").append(every(auto)).append("): check ").append(url)
                        .append(" for what the prompt asks about; if nothing changed since the last run, answer exactly NO_REPLY.");
            } else {
                b.append("Watch run (every ").append(every(auto))
                        .append("): if nothing changed since the last run, answer exactly NO_REPLY.");
            }
            b.append("\nWhen there is nothing left to watch (it happened or is over), include ").append(DONE)
                    .append(" in your reply to stop this watch.");
            if (max > 0)
                b.append(" Run ").append(runs(auto) + 1).append(" of at most ").append(max).append('.');
        }
        return b.append("\n\n").toString();
    }
    /** HH:mm today, else "Wed 30 Dec HH:mm". */
    private static String when(long t, long now) {
        Calendar a = Calendar.getInstance(), b = Calendar.getInstance();
        a.setTimeInMillis(t);
        b.setTimeInMillis(now);
        boolean today = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
        return new SimpleDateFormat(today ? "HH:mm" : "EEE d MMM HH:mm", Locale.US).format(new Date(t));
    }

    // ------------------------------------------------------------------ watch schedule
    static boolean isWatch(JSONObject o) {
        return o != null && WATCH.equals(o.optString("schedule", ""));
    }
    static String url(JSONObject o) {
        return o == null ? "" : o.optString("url", "").trim();
    }
    /** The stored interval, normalized to one of {@link #EVERY} (default 1h). */
    static String every(JSONObject o) {
        String e = normEvery(o == null ? "" : o.optString("every", ""));
        return e == null ? "1h" : e;
    }
    /** "15m", "15 min", "60m", "1 hour", "hourly"… to one of {@link #EVERY}; null when it is none of them. */
    static String normEvery(String s) {
        String t = s == null ? "" : s.trim().toLowerCase(Locale.ROOT).replace(" ", "");
        if (t.isEmpty())
            return null;
        if (t.equals("hourly"))
            return "1h";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d+)(m|min|mins|minute|minutes|h|hr|hrs|hour|hours)$").matcher(t);
        if (!m.find())
            return null;
        int n = Integer.parseInt(m.group(1));
        int mins = m.group(2).startsWith("m") ? n : n * 60;
        String v = mins % 60 == 0 ? (mins / 60) + "h" : mins + "m";
        return Arrays.asList(EVERY).contains(v) ? v : null;
    }
    static long everyMs(JSONObject o) {
        String e = every(o);
        return e.endsWith("h") ? Long.parseLong(e.substring(0, e.length() - 1)) * 3_600_000L
                               : Long.parseLong(e.substring(0, e.length() - 1)) * 60_000L;
    }
    /**
     * Next watch check {@code >= after}: the first slot aligned to the interval from local midnight (15m → :00 :15 …,
     * 3h → 00:00 03:00 …), at least half an interval after the last run/check so a run never re-fires right away.
     */
    static long nextWatch(JSONObject o, long after) {
        long iv = everyMs(o);
        long last = Math.max(o.optLong("lastRun", 0), o.optLong("lastChecked", 0));
        long from = after;
        if (last > 0 && last <= after + iv && last + iv / 2 > from) // a clock set back: ignore a "future" last run
            from = last + iv / 2;
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(from);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        long mid = c.getTimeInMillis();
        long k = (from - mid + iv - 1) / iv;
        return mid + k * iv;
    }

    // ------------------------------------------------------------------ page check (AutomationReceiver, background thread)
    /**
     * Fetches the watched page of automation {@code id} and compares its text's SHA-256 with "watchHash". Records
     * "lastChecked". Returns true when the AI should run: the page changed (new hash and "watchPending" stored).
     * False = skip silently: unchanged, the first check (baseline stored) or the fetch failed ("watchError").
     */
    static boolean check(Context c, String id, JSONObject o) {
        String url = url(o);
        long now = System.currentTimeMillis();
        long prevChecked = o.optLong("lastChecked", 0);
        String fetched;
        String digest;
        try {
            fetched = fetchText(url);
            digest = sha256(fetched);
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            AutomationStore.mutate(c, id, x -> x.put("lastChecked", now).put("watchError", clip(why, 200)));
            return false;
        }
        final String text = fetched, hash = digest;
        String old = o.optString("watchHash", "");
        if (hash.equals(old)) {
            AutomationStore.mutate(c, id, x -> {
                x.put("lastChecked", now);
                x.remove("watchError");
            });
            return false;
        }
        boolean first = old.isEmpty();
        String hint = clip(text, HINT);
        AutomationStore.mutate(c, id, x -> {
            x.put("lastChecked", now).put("watchHash", hash);
            x.remove("watchError");
            if (!first)
                x.put("watchPending", new JSONObject().put("at", now).put("prev", prevChecked).put("hint", hint));
        });
        return !first;
    }
    /** The page as plain text: GET (20 s timeouts), scripts/styles/tags stripped crudely, whitespace collapsed, ≤ 200 KB. */
    static String fetchText(String url) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(TIMEOUT);
        h.setReadTimeout(TIMEOUT);
        h.setInstanceFollowRedirects(true);
        h.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Owlbit watch");
        h.setRequestProperty("Accept", "text/html,text/plain,application/json;q=0.9,*/*;q=0.5");
        try {
            int code = h.getResponseCode();
            if (code >= 400)
                throw new java.io.IOException("HTTP " + code);
            long deadline = System.currentTimeMillis() + TIMEOUT;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = h.getInputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, Math.min(n, 4 * MAX_TEXT - out.size()));
                    if (out.size() >= 4 * MAX_TEXT || System.currentTimeMillis() > deadline)
                        break;
                }
            }
            Charset cs = Charset.forName("UTF-8");
            String type = h.getContentType();
            if (type != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)charset=([\\w.:-]+)").matcher(type);
                if (m.find())
                    try {
                        cs = Charset.forName(m.group(1));
                    } catch (Exception ignored) {
                    }
            }
            return clip(strip(new String(out.toByteArray(), cs)), MAX_TEXT);
        } finally {
            h.disconnect();
        }
    }
    static String strip(String html) {
        String t = html.replaceAll("(?is)<(script|style|noscript|svg|template)\\b.*?</\\1\\s*>", " ")
                .replaceAll("(?s)<!--.*?-->", " ")
                .replaceAll("(?s)<[^>]*>", " ")
                .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'");
        return t.replaceAll("[ \\t\\x0B\\f\\r]+", " ").replaceAll("\\s*\\n\\s*", "\n").trim();
    }
    static String sha256(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
        StringBuilder b = new StringBuilder();
        for (byte x : d) b.append(String.format(Locale.ROOT, "%02x", x));
        return b.toString();
    }
    private static String clip(String s, int n) {
        return s == null ? "" : s.length() > n ? s.substring(0, n) : s;
    }

    // ------------------------------------------------------------------ end of a run (both run paths)
    /** The reply without the [done] marker (case-insensitive), for the card and the notification. */
    static String stripDone(String s) {
        return s == null ? "" : s.replaceAll("(?i)\\s*\\[done\\]\\s*", " ").trim();
    }
    /**
     * An AI run of automation {@code id} ended with final text {@code reply} (raw). For a watch: clears the
     * "watchPending" this run used, counts the run and disables the watch (alarm cancelled; the count stays for the card and restarts when it runs again) after
     * maxRuns or when the reply contains [done]. Returns true when it stopped the watch.
     */
    /** Runs counted so far; a watch that stopped (stoppedReason) starts again from 0 once it is turned back on. */
    static int runs(JSONObject o) {
        return o.has("stoppedReason") ? 0 : o.optInt("runCount", 0);
    }
    static boolean finished(Context c, String id, String reply) {
        JSONObject o = id == null ? null : AutomationStore.find(c, id);
        if (o == null || !isWatch(o))
            return false;
        boolean done = reply != null && reply.toLowerCase(Locale.ROOT).contains(DONE);
        boolean[] stop = {false};
        AutomationStore.mutate(c, id, x -> {
            JSONObject p = x.optJSONObject("watchPending");
            if (p != null && p.optLong("at", 0) <= x.optLong("lastRun", 0)) // a newer check's change waits for the next run
                x.remove("watchPending");
            int count = runs(x) + 1;
            int max = x.optInt("maxRuns", 0);
            if (done || (max > 0 && count >= max)) {
                stop[0] = true;
                x.put("enabled", false).put("runCount", count).put("stoppedReason", done ? "done" : "maxRuns");
                x.remove("nextDue");
            } else {
                x.put("runCount", count);
                x.remove("stoppedReason");
            }
        });
        if (stop[0])
            AutomationReceiver.cancel(c, id);
        return stop[0];
    }
}
