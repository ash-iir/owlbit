package dev.pocketcode.studio;

import android.content.Context;
import java.util.Calendar;
import org.json.*;

/**
 * Ready-made automations ("Start from a template" on the Automations page, onboarding's daily brief, and the agent's
 * automation_create with template 'brief'). An automation made from one keeps the template id in its "template"
 * field, so the page can tell that a Daily brief already exists.
 */
final class AutomationTemplates {
    static final String BRIEF = "brief", WEEKLY = "weekly", WATCH = "watch";

    private AutomationTemplates() {
    }

    /** Shared rules for the read-only digests (brief and review). */
    private static final String RULES = "Rules: this runs by itself in the background, so only READ. Never send, buy, "
            + "delete, post, change settings or call any tool that needs the user's approval; never call "
            + "owlbit_notifications_access (it opens a settings page). If a tool is missing or fails, skip that part "
            + "silently. Never repeat one-time codes, passwords or full private messages. Write in the language the "
            + "user's remembered facts say they prefer (e.g. Roman Urdu); otherwise English. Plain short lines, no "
            + "headings or tables, at most about 12 lines. If nothing is worth saying, answer exactly NO_REPLY.";

    static final String BRIEF_PROMPT = "Build my short morning brief.\n"
            + "1. First line: today's weekday and date.\n"
            + "2. Call owlbit_phone_status; mention it only if notable (battery under 20% and not charging, no network, "
            + "storage almost full).\n"
            + "3. Call owlbit_notifications_recent (limit 60) and keep only notifications since the last run (see the "
            + "run header; first run: the last 24 hours). Group the important ones by app in one line each (messages "
            + "from people, bank or delivery updates, calendar, work). Skip noise, promotions, social likes and system "
            + "chatter. If notification access is off, skip this part.\n"
            + "4. Call owlbit_automation_list; for my active watch automations whose last result changed since the "
            + "last brief, give one line each with the new result. Ignore this brief itself.\n"
            + "5. Call owlbit_memory_search (e.g. 'today', 'this week', 'plan', 'deadline', 'birthday') and mention "
            + "remembered plans, deadlines or events that fall today or this week.\n"
            + "6. Only if my remembered facts say I want news: top 3 headlines, one line each.\n"
            + "7. End with at most 3 short suggested actions I can ask you for (e.g. 'Reply to Ali', 'Set a reminder "
            + "for the 3 pm call').\n" + RULES;

    static final String WEEKLY_PROMPT = "Build my short weekly review.\n"
            + "1. First line: the week it covers (dates).\n"
            + "2. Past week: call owlbit_notifications_recent (limit 100) and summarize what mattered since the last "
            + "run (first run: the last 7 days), grouped by app; skip noise and promotions. Skip if access is off.\n"
            + "3. Call owlbit_automation_list: what my watch automations found this week, one line each, only if "
            + "something changed. Ignore this review itself.\n"
            + "4. Coming week: call owlbit_memory_search (e.g. 'next week', 'plan', 'deadline', 'birthday', 'trip') "
            + "and list the plans, deadlines and events ahead.\n"
            + "5. Call owlbit_phone_status only to flag a real problem (storage almost full).\n"
            + "6. End with at most 3 short suggested actions for the week I can ask you for.\n" + RULES;

    static final String WATCH_PROMPT = "Check the watched page and tell me in one or two short lines what changed "
            + "that matters (a new price, stock, a release, a new post). Ignore ads, dates, counters and layout "
            + "changes. If nothing meaningful changed, answer exactly NO_REPLY.";

    /** The rows of the template section: id, title, subtitle. */
    static final String[][] ROWS = {
            {BRIEF, "Daily brief", "Every day at 08:00 \u00b7 notifications, plans and watches in a few lines"},
            {WEEKLY, "Weekly review", "Sundays at 18:00 \u00b7 the past week and the week ahead"},
            {WATCH, "Watch a page", "Checks a page every hour \u00b7 speaks only when it changes"}};

    /** A new (unsaved) automation filled in from the template, with a fresh id; null for an unknown template. */
    static JSONObject preset(String template, String time) {
        try {
            JSONObject o = new JSONObject().put("id", "a" + System.currentTimeMillis()).put("enabled", true)
                    .put("runsIn", "same").put("template", template);
            if (BRIEF.equals(template))
                return o.put("name", "Daily brief").put("prompt", BRIEF_PROMPT).put("schedule", "daily")
                        .put("time", time == null ? "08:00" : time).put("day", Calendar.MONDAY);
            if (WEEKLY.equals(template))
                return o.put("name", "Weekly review").put("prompt", WEEKLY_PROMPT).put("schedule", "weekly")
                        .put("time", time == null ? "18:00" : time).put("day", Calendar.SUNDAY);
            if (WATCH.equals(template))
                return o.put("name", "Watch a page").put("prompt", WATCH_PROMPT).put("schedule", AutomationRun.WATCH)
                        .put("every", "1h").put("time", "09:00").put("day", Calendar.MONDAY);
        } catch (JSONException ignored) {
        }
        return null;
    }

    /** The built-in prompt of a template, or null. */
    static String prompt(String template) {
        return BRIEF.equals(template) ? BRIEF_PROMPT : WEEKLY.equals(template) ? WEEKLY_PROMPT
                : WATCH.equals(template) ? WATCH_PROMPT : null;
    }

    /** The stored automation made from this template (first one), or null. */
    static JSONObject find(Context c, String template) {
        JSONArray arr = AutomationStore.all(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && template.equals(o.optString("template")))
                return o;
        }
        return null;
    }

    /**
     * Onboarding: stores and arms a Daily brief at this time in Conversations (its first run starts a conversation
     * named after it), unless one exists. Returns the stored automation.
     */
    static JSONObject createBrief(Context c, String time) {
        JSONObject have = find(c, BRIEF);
        if (have != null)
            return have;
        JSONObject o = preset(BRIEF, time);
        if (o == null)
            return null;
        try {
            o.put("project", MainActivity.SCRATCH);
        } catch (JSONException ignored) {
        }
        AutomationStore.put(c, o);
        JSONObject cur = AutomationStore.find(c, o.optString("id"));
        AutomationReceiver.schedule(c, cur != null ? cur : o);
        return cur != null ? cur : o;
    }
}
