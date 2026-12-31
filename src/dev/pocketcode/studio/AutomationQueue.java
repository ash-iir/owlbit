package dev.pocketcode.studio;

import android.content.Context;
import org.json.*;

/**
 * Persisted queue of automation runs waiting to start (SharedPreferences key {@link #KEY}). Entries are
 * {id, due, late}: AutomationReceiver adds one when an alarm fires or a run was missed, "Run now" adds one with
 * due = now; MainActivity.drainAutomations() starts them one at a time and removes each once its prompt is in
 * its conversation. Survives process death, so a run is never lost between the alarm and the app being ready.
 */
final class AutomationQueue {
    static final String KEY = "ag.autoQueue";

    private AutomationQueue() {}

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

    /** Queues a run of automation {@code id} that was due at {@code due} (millis); the same id+due is kept once. */
    static synchronized void add(Context c, String id, long due, boolean late) {
        if (c == null || id == null || id.isEmpty())
            return;
        JSONArray arr = read(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id")) && o.optLong("due") == due)
                return;
        }
        try {
            arr.put(new JSONObject().put("id", id).put("due", due).put("late", late));
        } catch (JSONException e) {
            return;
        }
        write(c, arr);
    }

    /** The next run to start (earliest due, then oldest queued), or null when the queue is empty. */
    static synchronized JSONObject peek(Context c) {
        if (c == null)
            return null;
        JSONArray arr = read(c);
        JSONObject best = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || o.optString("id", "").isEmpty())
                continue;
            if (best == null || o.optLong("due") < best.optLong("due"))
                best = o;
        }
        return best;
    }

    /** Removes the queued run id+due (and any malformed entries). */
    static synchronized void remove(Context c, String id, long due) {
        if (c == null || id == null)
            return;
        JSONArray arr = read(c), out = new JSONArray();
        boolean changed = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || o.optString("id", "").isEmpty() || (id.equals(o.optString("id")) && o.optLong("due") == due)) {
                changed = true;
                continue;
            }
            out.put(o);
        }
        if (changed)
            write(c, out);
    }
}
