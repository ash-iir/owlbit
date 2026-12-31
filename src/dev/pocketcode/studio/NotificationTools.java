package dev.pocketcode.studio;

import java.text.SimpleDateFormat;
import java.util.*;
import org.json.*;

/**
 * The phone's notifications as agent tools (served with AppTools as `owlbit_notifications_*`), plus the validation of
 * an automation's notification "trigger" for automation_create/update. Reads what NotifyWatcher buffered; one-time
 * codes in it are already hidden.
 */
final class NotificationTools {
    private NotificationTools() {}

    private static JSONObject tool(String name, String desc, String props) throws JSONException {
        JSONObject schema = new JSONObject("{\"type\":\"object\",\"properties\":{" + props + "}}");
        return new JSONObject().put("name", name).put("description", desc).put("inputSchema", schema);
    }

    static JSONArray tools() {
        JSONArray a = new JSONArray();
        try {
            a.put(tool("notifications_recent",
                    "Recent phone notifications (newest first: time, app, title, text) seen since notification access was "
                            + "allowed. Only when the user asks or an automation needs it. One-time codes are hidden; never repeat a code.",
                    "\"app\":{\"type\":\"string\",\"description\":\"Package name or part of the app's name, e.g. WhatsApp\"},"
                            + "\"query\":{\"type\":\"string\",\"description\":\"Words in the title or text\"},"
                            + "\"limit\":{\"type\":\"integer\",\"description\":\"Default 20, max 100\"}"));
            a.put(tool("notifications_access",
                    "Whether Owlbit may read notifications (needed by notification triggers and notifications_recent). "
                            + "When not granted it opens the system setting for the user to allow it.",
                    ""));
        } catch (JSONException ignored) {
        }
        return a;
    }

    static JSONObject call(String name, JSONObject a) {
        try {
            String n = name.startsWith("owlbit_") ? name.substring(7) : name;
            switch (n) {
            case "notifications_recent": return recent(a);
            case "notifications_access": return access();
            default: return WebAgent.error("Unknown tool " + name);
            }
        } catch (Exception e) {
            return WebAgent.error(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static final String RESTRICTED = "If Android says it is a restricted setting: Settings \u203a Apps \u203a Owlbit \u203a "
            + "\u22ee \u203a Allow restricted settings, then try again.";

    private static JSONObject access() throws Exception {
        if (NotifyWatcher.granted(AppTools.app))
            return WebAgent.text("Notification access is allowed.");
        MainActivity m = MainActivity.live;
        Boolean opened = null;
        if (m != null && !m.isFinishing() && !m.isDestroyed())
            opened = WebAgent.onMain(() -> NotifyWatcher.openSettings(m), 10_000);
        if (opened == Boolean.TRUE)
            return WebAgent.text("Not allowed yet. The Notification access settings page is now open: tell the user to turn "
                    + "on Owlbit there and come back. " + RESTRICTED);
        return WebAgent.text("Not allowed. The user turns it on in Settings \u203a Notifications \u203a Notification access "
                + "(or Owlbit \u203a Automations \u203a an automation \u203a Allow notification access). " + RESTRICTED);
    }

    private static JSONObject recent(JSONObject a) {
        int limit = Math.max(1, Math.min(100, a.optInt("limit", 20)));
        List<JSONObject> list = NotifyWatcher.recent(AppTools.app, a.optString("app"), a.optString("query"), limit);
        boolean ok = NotifyWatcher.granted(AppTools.app);
        String warn = ok ? "" : "(Notification access is off, so nothing new is recorded; owlbit_notifications_access asks for it.)\n";
        if (list.isEmpty())
            return WebAgent.text(warn + "No matching notifications.");
        SimpleDateFormat fmt = new SimpleDateFormat("EEE HH:mm", Locale.ROOT);
        StringBuilder b = new StringBuilder(warn);
        for (JSONObject o : list) {
            b.append(fmt.format(new Date(o.optLong("time")))).append("  ").append(o.optString("app")).append("  ")
                    .append(o.optString("title"));
            if (!o.optString("text").isEmpty())
                b.append(" \u2014 ").append(o.optString("text"));
            b.append('\n');
        }
        return WebAgent.text(b.toString().trim());
    }

    // ------------------------------------------------------------------ automation trigger
    /** JSON schema of automation_create/update's "trigger" property (no leading comma). */
    static final String TRIGGER_SCHEMA = "\"trigger\":{\"type\":\"object\",\"description\":\"Run when a phone notification arrives "
            + "(schedule can be manual). {type:'notification', app: package or part of the app name, contains: text in title/body, "
            + "cooldownMin: default 5}; at least app or contains. null removes it. Needs notification access (owlbit_notifications_access).\","
            + "\"properties\":{\"type\":{\"type\":\"string\",\"enum\":[\"notification\"]},\"app\":{\"type\":\"string\"},"
            + "\"contains\":{\"type\":\"string\"},\"cooldownMin\":{\"type\":\"integer\"}}}";

    /**
     * A clean trigger from the tool's "trigger" argument (object or JSON text); null when it is null/empty (= no
     * trigger). Throws with a message the agent can act on when it is invalid.
     */
    static JSONObject validTrigger(Object raw) throws Exception {
        if (raw == null || raw == JSONObject.NULL)
            return null;
        JSONObject t;
        if (raw instanceof JSONObject)
            t = (JSONObject) raw;
        else {
            String s = String.valueOf(raw).trim();
            if (s.isEmpty() || s.equals("null") || s.equals("{}"))
                return null;
            try {
                t = new JSONObject(s);
            } catch (JSONException e) {
                throw new Exception("trigger must be an object like {\"type\":\"notification\",\"app\":\"WhatsApp\"}");
            }
        }
        if (t.length() == 0)
            return null;
        String type = t.optString("type", "notification").trim().toLowerCase(Locale.ROOT);
        if (!"notification".equals(type))
            throw new Exception("trigger.type must be notification");
        String app = t.optString("app", "").trim(), has = t.optString("contains", "").trim();
        if (app.isEmpty() && has.isEmpty())
            throw new Exception("trigger needs app and/or contains (a trigger on every notification is not allowed)");
        if (app.length() > 200 || has.length() > 200)
            throw new Exception("trigger app/contains are too long");
        int cool = 5;
        if (t.has("cooldownMin")) {
            try {
                cool = (int) Math.round(Double.parseDouble(String.valueOf(t.get("cooldownMin")).trim()));
            } catch (Exception e) {
                throw new Exception("trigger.cooldownMin must be a number of minutes");
            }
            if (cool < 0 || cool > 7 * 24 * 60)
                throw new Exception("trigger.cooldownMin must be 0..10080");
        }
        JSONObject out = new JSONObject().put("type", "notification").put("cooldownMin", cool);
        if (!app.isEmpty()) {
            out.put("app", app);
            String label = t.optString("appLabel", "").trim();
            if (label.isEmpty() && app.contains(".") && AppTools.app != null) {
                String l = NotifyWatcher.label(AppTools.app, app);
                if (!l.equals(app))
                    label = l;
            }
            if (!label.isEmpty())
                out.put("appLabel", label);
        }
        if (!has.isEmpty())
            out.put("contains", has);
        return out;
    }

    /** One line for automation_create/update results: trigger set but access not granted. */
    static String accessNote(JSONObject o) {
        if (o == null || o.optJSONObject("trigger") == null || AppTools.app == null || NotifyWatcher.granted(AppTools.app))
            return "";
        return "\nNotification access is off, so this trigger can't fire yet: call owlbit_notifications_access (opens the "
                + "setting) and tell the user to allow Owlbit in one line.";
    }
}
