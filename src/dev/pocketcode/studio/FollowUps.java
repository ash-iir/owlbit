package dev.pocketcode.studio;

import android.content.Context;
import org.json.*;

/**
 * Persisted list of follow-up prompts waiting to be sent into a conversation (SharedPreferences key {@link #KEY}):
 * {id, project, chat, text, t}. A "Reply" on an automation notification adds one (ActionReceiver);
 * MainActivity.drainFollowUps() (or a headless runner) sends them in order and removes each once its text is in
 * its conversation. Survives process death, like AutomationQueue.
 */
final class FollowUps {
    static final String KEY = "ag.followUps";

    private FollowUps() {}

    private static JSONArray read(Context c) {
        try {
            return new JSONArray(AutomationReceiver.prefs(c).getString(KEY, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }
    private static void write(Context c, JSONArray arr) {
        AutomationReceiver.prefs(c).edit().putString(KEY, arr.toString()).commit();
    }

    /**
     * Queues {@code text} for {@code project}/{@code chat}; an identical pending entry is kept once. Returns the
     * entry id (the existing one for a duplicate), or "" when nothing was queued.
     */
    static synchronized String add(Context c, String project, String chat, String text) {
        if (c == null || chat == null || chat.isEmpty() || text == null || text.trim().isEmpty())
            return "";
        String p = project == null ? "" : project, t = text.trim();
        JSONArray arr = read(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && p.equals(o.optString("project")) && chat.equals(o.optString("chat"))
                    && t.equals(o.optString("text")))
                return o.optString("id");
        }
        long now = System.currentTimeMillis();
        String id = now + "-" + Integer.toHexString((p + "/" + chat + "/" + t).hashCode());
        try {
            arr.put(new JSONObject().put("id", id).put("project", p).put("chat", chat).put("text", t).put("t", now));
        } catch (JSONException e) {
            return "";
        }
        write(c, arr);
        return id;
    }

    /** The oldest pending follow-up (a copy), or null. */
    static synchronized JSONObject peek(Context c) {
        if (c == null)
            return null;
        JSONArray arr = read(c);
        JSONObject best = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || o.optString("id", "").isEmpty())
                continue;
            if (best == null || o.optLong("t") < best.optLong("t"))
                best = o;
        }
        return best;
    }

    /** Number of pending follow-ups. */
    static synchronized int size(Context c) {
        return c == null ? 0 : read(c).length();
    }

    /** Removes the follow-up with this id (and any malformed entries). */
    static synchronized void remove(Context c, String id) {
        if (c == null || id == null)
            return;
        JSONArray arr = read(c), out = new JSONArray();
        boolean changed = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || o.optString("id", "").isEmpty() || id.equals(o.optString("id"))) {
                changed = true;
                continue;
            }
            out.put(o);
        }
        if (changed)
            write(c, out);
    }
}
