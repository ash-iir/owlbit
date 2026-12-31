package dev.pocketcode.studio;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.*;

/**
 * The only writer of the automations list (Prefs.AUTOMATIONS, a JSON array in the "studio" prefs). Every write
 * re-reads the stored array under one lock, changes one automation by id and commits, so the agent's tool thread
 * and the UI never write a stale copy of the whole list over each other. Returned objects are copies.
 */
final class AutomationStore {
    /** Change to one automation; runs on a fresh copy read under the lock. */
    interface Fn {
        void apply(JSONObject o) throws JSONException;
    }

    static final String MIGRATE1 = "ag.autoMigrate1";

    private AutomationStore() {
    }

    private static SharedPreferences prefs(Context c) {
        return AutomationReceiver.prefs(c);
    }

    /** Reads the stored array as is (caller holds the lock). */
    private static JSONArray read(Context c) {
        try {
            return new JSONArray(prefs(c).getString(Prefs.AUTOMATIONS, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void write(Context c, JSONArray arr) {
        prefs(c).edit().putString(Prefs.AUTOMATIONS, arr.toString()).commit();
    }

    private static int indexOf(JSONArray arr, String id) {
        if (id == null)
            return -1;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id")))
                return i;
        }
        return -1;
    }

    private static JSONObject copy(JSONObject o) {
        if (o == null)
            return null;
        try {
            return new JSONObject(o.toString());
        } catch (JSONException e) {
            return null;
        }
    }

    /**
     * One-time: automations made before runs reported into their own chat (no "chat" field) that say runsIn "new"
     * got that value as the old default, so they become "same".
     */
    private static void migrate(Context c) {
        SharedPreferences p = prefs(c);
        if (p.getBoolean(MIGRATE1, false))
            return;
        JSONArray arr = read(c);
        boolean changed = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && "new".equals(o.optString("runsIn")) && !o.has("chat")) {
                try {
                    o.put("runsIn", "same");
                    changed = true;
                } catch (JSONException ignored) {
                }
            }
        }
        SharedPreferences.Editor e = p.edit();
        if (changed)
            e.putString(Prefs.AUTOMATIONS, arr.toString());
        e.putBoolean(MIGRATE1, true).commit();
    }

    /** A fresh copy of every automation. */
    static synchronized JSONArray all(Context c) {
        migrate(c);
        return read(c);
    }

    /** A fresh copy of one automation, or null. */
    static synchronized JSONObject find(Context c, String id) {
        migrate(c);
        JSONArray arr = read(c);
        int i = indexOf(arr, id);
        return i < 0 ? null : arr.optJSONObject(i);
    }

    /** Re-reads, applies fn to the stored automation with this id, commits. Returns the updated copy, or null if gone. */
    static synchronized JSONObject mutate(Context c, String id, Fn fn) {
        migrate(c);
        JSONArray arr = read(c);
        int i = indexOf(arr, id);
        if (i < 0)
            return null;
        JSONObject o = arr.optJSONObject(i);
        try {
            fn.apply(o);
            o.put("id", id); // fn may not change the key
            arr.put(i, o);
        } catch (JSONException e) {
            return null;
        }
        write(c, arr);
        return copy(o);
    }

    /** Inserts the automation, or replaces the stored one with the same id. */
    static synchronized void put(Context c, JSONObject o) {
        if (o == null || o.optString("id").isEmpty())
            return;
        migrate(c);
        JSONArray arr = read(c);
        int i = indexOf(arr, o.optString("id"));
        JSONObject v = copy(o);
        if (v == null)
            return;
        try {
            if (i >= 0)
                arr.put(i, v);
            else
                arr.put(v);
        } catch (JSONException e) {
            return;
        }
        write(c, arr);
    }

    /** Removes the automation with this id; false when there was none. */
    static synchronized boolean remove(Context c, String id) {
        migrate(c);
        JSONArray arr = read(c);
        int i = indexOf(arr, id);
        if (i < 0)
            return false;
        arr.remove(i);
        write(c, arr);
        return true;
    }
}
