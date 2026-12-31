package dev.pocketcode.studio;

import java.io.*;
import java.net.*;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;

/**
 * Usage limits of the free OpenCode models. The gateway answers a limited model with HTTP 429 and a Retry-After
 * (seconds until that model's limit resets, per model); it reports no usage amount. We ask it directly with an
 * empty (invalid) request and remember the reset time per model ("limit.reset/&lt;provider/model&gt;", epoch ms).
 */
final class Limits {
    static final String GATEWAY = "https://opencode.ai/zen/v1/chat/completions";

    static boolean free(String provider, String model) {
        return "opencode".equals(provider) && (model.endsWith("-free") || model.equals("big-pickle"));
    }

    /** Reset time in epoch ms for a free model, 0 when it isn't limited (or can't be checked). Blocking. */
    static long probe(String provider, String model) {
        if (!free(provider, model))
            return 0;
        HttpURLConnection c = null;
        try {
            c = (HttpsURLConnection) new URL(GATEWAY).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Authorization", "Bearer public");
            c.setRequestProperty("Content-Type", "application/json");
            // an empty conversation: a limited model still answers 429 + Retry-After (checked 2026-12-30), while a
            // working one rejects it as invalid, so the check itself uses no tokens
            String body = "{\"model\":\"" + model.replace("\"", "") + "\",\"messages\":[]}";
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.getBytes("UTF-8"));
            }
            int code = c.getResponseCode();
            long at = 0;
            if (code == 429) {
                String ra = c.getHeaderField("Retry-After");
                long secs = 0;
                try {
                    secs = Long.parseLong(ra == null ? "0" : ra.trim());
                } catch (NumberFormatException ignored) {
                }
                if (secs > 0)
                    at = System.currentTimeMillis() + secs * 1000;
            }
            // Not remembered: the gateway limits this anonymous check on its own, even while the app's real requests
            // still work, so only a real usage-limit error from a run marks a model as limited (owner, 2026-12-31).
            return at;
        } catch (Exception e) {
            return 0;
        } finally {
            if (c != null)
                c.disconnect();
        }
    }

    /** Drops limits saved by older builds from the anonymous check (they showed working models as limited). */
    static void migrate() {
        if (Prefs.p == null || Prefs.p.getBoolean("limit.migrated2", false))
            return;
        android.content.SharedPreferences.Editor e = Prefs.p.edit();
        for (String k : Prefs.p.getAll().keySet())
            if (k.startsWith("limit.reset/"))
                e.remove(k);
        e.putBoolean("limit.migrated2", true).apply();
    }
    static void remember(String full, long at) {
        Prefs.put("limit.reset/" + full, at);
    }

    /** Remembered reset time (epoch ms) when it is still in the future, else 0. */
    static long resetAt(String full) {
        long at = Prefs.big("limit.reset/" + full);
        return at > System.currentTimeMillis() ? at : 0;
    }

    /** "Resets at 21:24 · in 1h 13m" */
    static String describe(long at) {
        long left = Math.max(0, at - System.currentTimeMillis()) / 1000;
        java.text.DateFormat f = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT);
        String in = left >= 3600 ? (left / 3600) + "h " + (left % 3600) / 60 + "m"
                : left >= 60 ? (left / 60) + "m" : left + "s";
        return "Resets at " + f.format(new Date(at)) + " · in " + in;
    }
}
