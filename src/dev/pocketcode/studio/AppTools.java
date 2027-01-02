package dev.pocketcode.studio;

import android.content.Context;
import java.io.*;
import java.util.*;
import org.json.*;

/**
 * The app itself as tools for the agent (served by the same local MCP front as the browser, as the `owlbit_*`
 * tools): automations, projects and conversations, so the agent can schedule work, read other chats when asked,
 * and move a chat into a project.
 */
final class AppTools {
    static Context app;
    /** The scope of the tool call being served (Services.scope): whose services and shared links it sees. */
    static final ThreadLocal<String> SCOPE = new ThreadLocal<>();

    private static File projects() {
        return new File(app.getFilesDir(), "projects");
    }

    /** Schema of the watch fields (automation_create/update). */
    private static final String WATCH_PROPS =
            "\"every\":{\"type\":\"string\",\"enum\":[\"15m\",\"30m\",\"1h\",\"3h\",\"6h\",\"12h\"],\"description\":\"watch: how often it checks (default 1h)\"},"
            + "\"url\":{\"type\":\"string\",\"description\":\"watch (optional): http(s) page the app fetches each interval; the AI runs only when its text changed. Empty string removes it\"},"
            + "\"maxRuns\":{\"type\":\"integer\",\"description\":\"watch (optional): stop after this many AI runs; 0 = no limit\"},";

    /** Schema of the optional template id (automation_create/update); see AutomationTemplates. */
    private static final String TEMPLATE_PROP =
            "\"template\":{\"type\":\"string\",\"description\":\"Optional template id: 'brief' (daily brief) or 'weekly' (weekly review); marks it in the app's template list. Empty string removes it\"},";

    /** The template id given in a (lowercase letters, digits, - or _, at most 32), "" for none/invalid. */
    private static String template(JSONObject a) {
        String t = a.optString("template", "").trim().toLowerCase(Locale.ROOT);
        return t.matches("[a-z0-9_-]{1,32}") ? t : "";
    }

    private static JSONObject tool(String name, String desc, String props, String... req) throws JSONException {
        JSONObject schema = new JSONObject("{\"type\":\"object\",\"properties\":{" + props + "}}");
        if (req.length > 0) schema.put("required", new JSONArray(Arrays.asList(req)));
        return new JSONObject().put("name", name).put("description", desc).put("inputSchema", schema);
    }

    static JSONArray tools() {
        JSONArray a = new JSONArray();
        try {
            a.put(tool("automation_create",
                    "Schedule a prompt to run by itself (e.g. 'every day at 08:00 read my email and summarize it'). "
                            + "At that time the app opens and runs it in this same conversation, so its results arrive here (fully by itself when 'Display over other apps' is allowed, otherwise via a notification the user taps). Use this "
                            + "whenever the user asks for something daily/weekly/hourly; never promise recurring work "
                            + "without it. For 'tell me when X changes / is back in stock / is released / drops below…' use "
                            + "schedule 'watch': it checks every 'every' (15m..12h) and speaks only on a change (NO_REPLY "
                            + "otherwise). With 'url' the app itself fetches that page each interval and wakes you only "
                            + "when its text changed (cheap: no AI run while it is unchanged); without url each interval "
                            + "is a normal run. A watch stops itself after 'maxRuns' or when a run's reply contains [done]. "
                            + "When the user asks for summaries, a morning update or a daily digest, offer once to set up a "
                            + "daily brief and, if they agree, create it with template 'brief' (schedule daily, time default "
                            + "08:00, prompt '' to use the app's built-in read-only brief, or your own prompt); 'weekly' is the "
                            + "same for a weekly review (Sunday 18:00). Only one of each: check automation_list first. "
                            + "Returns the automation id.",
                    "\"name\":{\"type\":\"string\",\"description\":\"Short title\"},"
                            + "\"prompt\":{\"type\":\"string\",\"description\":\"Full instruction the agent gets each run; self-contained. With template 'brief' or 'weekly' an empty string uses the built-in prompt\"},"
                            + TEMPLATE_PROP
                            + "\"schedule\":{\"type\":\"string\",\"enum\":[\"daily\",\"weekly\",\"hourly\",\"watch\",\"manual\"]},"
                            + WATCH_PROPS
                            + "\"time\":{\"type\":\"string\",\"description\":\"HH:MM, 24h, phone's local time (daily/weekly)\"},"
                            + "\"day\":{\"type\":\"string\",\"description\":\"Weekday for weekly, e.g. Monday\"},"
                            + "\"project\":{\"type\":\"string\",\"description\":\"Project to run in (default: current scratch)\"},"
                            + "\"sameChat\":{\"type\":\"boolean\",\"description\":\"Default true: each run reports into this conversation (a new one named after the automation if it was deleted). false: a new conversation each run\"},"
                            + NotificationTools.TRIGGER_SCHEMA,
                    "name", "prompt", "schedule"));
            a.put(tool("status",
                    "Set your live status line in the app: what you are doing right now, in your own words (e.g. "
                            + "'Searching Stockholm news sites', 'Comparing the three reports', 'Fixing the login test'). "
                            + "The user watches it instead of raw tool names. Call it when you start working and each time "
                            + "your step changes (not for every tool call): 3-8 words, present tense, in the user's "
                            + "language. It is never your answer; keep working after it.",
                    "\"status\":{\"type\":\"string\",\"description\":\"3-8 words, present tense\"}", "status"));
            a.put(tool("automation_list", "List the user's automations with id, schedule, next/last run and where runs go.", ""));
            a.put(tool("automation_update", "Change an automation (any field of automation_create, or enabled).",
                    "\"id\":{\"type\":\"string\"},\"name\":{\"type\":\"string\"},\"prompt\":{\"type\":\"string\"},"
                            + "\"schedule\":{\"type\":\"string\",\"enum\":[\"daily\",\"weekly\",\"hourly\",\"watch\",\"manual\"]},"
                            + WATCH_PROPS
                            + "\"time\":{\"type\":\"string\",\"description\":\"HH:MM, 24h\"},\"day\":{\"type\":\"string\",\"description\":\"Weekday, e.g. Monday or Mon\"},"
                            + "\"project\":{\"type\":\"string\",\"description\":\"Existing project, or empty for Conversations\"},"
                            + "\"sameChat\":{\"type\":\"boolean\",\"description\":\"true: runs report into its conversation; false: a new conversation each run\"},"
                            + "\"enabled\":{\"type\":\"boolean\"}," + TEMPLATE_PROP + NotificationTools.TRIGGER_SCHEMA,
                    "id"));
            a.put(tool("automation_delete", "Delete an automation by id.", "\"id\":{\"type\":\"string\"}", "id"));
            a.put(tool("projects_list", "List the user's projects and how many chats each has.", ""));
            a.put(tool("project_create", "Create a project (a folder with its own files and chats).",
                    "\"name\":{\"type\":\"string\"}", "name"));
            a.put(tool("chats_list", "List conversations (id, title, last activity), newest first. Only on the user's request.",
                    "\"project\":{\"type\":\"string\",\"description\":\"Project name; omit for all\"},\"query\":{\"type\":\"string\",\"description\":\"Filter by words in title or text\"}"));
            a.put(tool("chat_read", "Read another conversation's messages (only when the user asks you to look at it).",
                    "\"project\":{\"type\":\"string\"},\"id\":{\"type\":\"string\"},\"maxChars\":{\"type\":\"integer\"}", "project", "id"));
            a.put(tool("chat_move",
                    "Move a conversation into another project (e.g. turn this chat into a project: project_create, then "
                            + "chat_move). The current chat's id is the name of your brain folder (…/chats/<id>.brain).",
                    "\"project\":{\"type\":\"string\",\"description\":\"Project it is in now\"},\"id\":{\"type\":\"string\"},"
                            + "\"to\":{\"type\":\"string\",\"description\":\"Target project\"}",
                    "project", "id", "to"));
            a.put(tool("chat_rename", "Rename a conversation (the current one too). Its id is the file name without .json; "
                            + "the current chat's id is your brain folder name.",
                    "\"project\":{\"type\":\"string\"},\"id\":{\"type\":\"string\"},\"title\":{\"type\":\"string\"}",
                    "project", "id", "title"));
            a.put(tool("chat_delete", "Delete a conversation and its artifacts. Only when the user asked for it and confirmed "
                            + "with the question tool; never the conversation you are running in.",
                    "\"project\":{\"type\":\"string\"},\"id\":{\"type\":\"string\"}", "project", "id"));
            a.put(tool("models_list", "List the models the user can pick (id provider/model, name, Free/Ready), and the current one.",
                    "\"query\":{\"type\":\"string\",\"description\":\"Filter by words in id or name\"}"));
            a.put(tool("model_set", "Switch the app's model (only when the user asks). Takes effect from the next message.",
                    "\"model\":{\"type\":\"string\",\"description\":\"provider/model id from models_list, or its name\"}",
                    "model"));
            a.put(tool("settings_get", "Show app settings you may change, with current values and allowed values.", ""));
            a.put(tool("settings_set", "Change one app setting (only when the user asks). Keys and values from settings_get. "
                            + "Permission presets (Review/Auto/Yolo) and rules are not changeable here.",
                    "\"key\":{\"type\":\"string\"},\"value\":{\"type\":\"string\"}", "key", "value"));
            JSONArray nt = NotificationTools.tools(); for (int i = 0; i < nt.length(); i++) a.put(nt.get(i));
            a.put(Preview.toolDef());
            a.put(Services.toolDef());
        } catch (JSONException ignored) {
        }
        { JSONArray m = MemoryTools.tools(); for (int i = 0; i < m.length(); i++) a.put(m.opt(i)); }
        { JSONArray co = CoMode.tools(); for (int i = 0; i < co.length(); i++) a.put(co.opt(i)); }
        JSONArray phone = PhoneTools.tools();
        for (int i = 0; i < phone.length(); i++) a.put(phone.opt(i));
        return a;
    }

    static JSONObject call(String name, JSONObject a) {
        if (name.startsWith("owlbit_memory_") || name.startsWith("memory_") || name.startsWith("owlbit_palace_")
                || name.startsWith("palace_")) return MemoryTools.call(name, a);
        if (CoMode.isTool(name))
            return CoMode.call(name, a);
        if (name.startsWith("phone_") || name.startsWith("owlbit_phone_"))
            return PhoneTools.call(name, a);
        if (name.startsWith("notifications_") || name.startsWith("owlbit_notifications_")) return NotificationTools.call(name, a);
        if (name.equals("preview") || name.equals("owlbit_preview")) return Preview.call(a, SCOPE.get());
        if (name.equals("service") || name.equals("owlbit_service")) return Services.call(a, SCOPE.get());
        try {
            switch (name) {
            case "automation_create": return automationCreate(a);
            case "automation_list": return automationList();
            case "automation_update": return automationUpdate(a);
            case "automation_delete": return automationDelete(a.optString("id"));
            case "projects_list": return projectsList();
            case "project_create": return projectCreate(a.optString("name").trim());
            case "chats_list": return chatsList(a.optString("project").trim(), a.optString("query").trim().toLowerCase(Locale.ROOT));
            case "chat_read": return chatRead(a.optString("project").trim(), a.optString("id").trim(), a.optInt("maxChars", 20000));
            case "chat_move": return chatMove(a.optString("project").trim(), a.optString("id").trim(), a.optString("to").trim());
            case "chat_rename": return chatRename(a.optString("project").trim(), a.optString("id").trim(), a.optString("title").trim());
            case "chat_delete": return chatDelete(a.optString("project").trim(), a.optString("id").trim());
            case "models_list": return modelsList(a.optString("query").trim().toLowerCase(Locale.ROOT));
            case "model_set": return modelSet(a.optString("model").trim());
            case "settings_get": return settingsGet();
            case "status": return WebAgent.text("ok");
            case "settings_set": return settingsSet(a.optString("key").trim(), a.optString("value").trim());
            default: return WebAgent.error("Unknown tool " + name);
            }
        } catch (Exception e) {
            return WebAgent.error(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    // ------------------------------------------------------------------ automations
    private static JSONArray autos() {
        return AutomationStore.all(app);
    }

    /** Writes back each automation in arr by id through AutomationStore (never rewrites the whole stored list). */
    private static void save(JSONArray arr) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) AutomationStore.put(app, o);
        }
    }

    /** Weekday name or abbreviation (Mon, Tue, Tues, Thu, Thurs, ...) to Calendar.SUNDAY..SATURDAY; empty = Monday. */
    private static int day(String d) throws Exception {
        String[] days = {"sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"};
        String s = d == null ? "" : d.trim().toLowerCase(Locale.ROOT).replace(".", "");
        if (s.isEmpty()) return Calendar.MONDAY;
        if (s.equals("weds")) return Calendar.WEDNESDAY;
        if (s.length() >= 2) // every 2+ letter prefix of a weekday name is unique (mo, tu, we, th, fr, sa, su)
            for (int i = 0; i < days.length; i++)
                if (days[i].startsWith(s)) return i + 1;
        throw new Exception("day must be a weekday name, e.g. Monday or Mon (got '" + d + "')");
    }

    private static String time(String t) throws Exception {
        if (t == null || t.trim().isEmpty()) return "09:00";
        String[] p = t.trim().split(":");
        int h = Integer.parseInt(p[0].trim()), m = p.length > 1 ? Integer.parseInt(p[1].trim().substring(0, Math.min(2, p[1].trim().length()))) : 0;
        if (h < 0 || h > 23 || m < 0 || m > 59) throw new Exception("time must be HH:MM (24h)");
        return String.format(Locale.ROOT, "%02d:%02d", h, m);
    }

    private static String describe(JSONObject o) {
        long next = AutomationReceiver.next(o, System.currentTimeMillis());
        long last = o.optLong("lastRun", 0);
        return o.optString("id") + "  " + o.optString("name") + "  [" + o.optString("schedule")
                + ("daily".equals(o.optString("schedule")) || "weekly".equals(o.optString("schedule")) ? " " + o.optString("time") : "")
                + ("weekly".equals(o.optString("schedule")) ? " day " + o.optInt("day") : "")
                + (AutomationRun.isWatch(o) ? " every " + AutomationRun.every(o)
                        + (AutomationRun.url(o).isEmpty() ? "" : " url " + AutomationRun.url(o))
                        + (o.optInt("maxRuns", 0) > 0 ? " maxRuns " + o.optInt("maxRuns") + " (done " + o.optInt("runCount", 0) + ")" : "")
                        + (o.optLong("lastChecked", 0) > 0 ? " lastChecked " + new java.text.SimpleDateFormat("EEE HH:mm", Locale.ROOT).format(new Date(o.optLong("lastChecked"))) : "")
                        : "") + "]"
                + (o.optJSONObject("trigger") != null ? "  trigger: " + o.optJSONObject("trigger") : "")
                + (o.optString("template").isEmpty() ? "" : "  template: " + o.optString("template"))
                + (o.optBoolean("enabled", true) ? "" : " (paused)")
                + (next > 0 ? "  next: " + new java.text.SimpleDateFormat("EEE yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date(next)) : "")
                + (last > 0 ? "  last: " + new java.text.SimpleDateFormat("EEE yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date(last)) : "  last: never")
                + "  project: " + (o.optString("project").isEmpty() ? MainActivity.SCRATCH : o.optString("project"))
                + "  runsIn: " + ("new".equals(o.optString("runsIn", "same")) ? "new conversation each run"
                        : "same conversation" + (o.optString("chat").isEmpty() ? "" : " (" + o.optString("chat") + ")"))
                + "\n    prompt: " + o.optString("prompt");
    }

    static final String[] SCHEDULES = {"manual", "hourly", "daily", "weekly", AutomationRun.WATCH};
    static final String SCHEDULE_ERROR = "schedule must be daily, weekly, hourly, watch or manual";

    /** Checks the watch fields (every, url, maxRuns) of a create/update call; null when fine. */
    private static String watchError(JSONObject a) {
        if (a.has("every") && AutomationRun.normEvery(a.optString("every")) == null)
            return "every must be one of 15m, 30m, 1h, 3h, 6h, 12h";
        if (a.has("url")) {
            String u = a.optString("url").trim();
            if (!u.isEmpty() && !u.matches("(?i)https?://\\S+"))
                return "url must be an http(s) address";
        }
        if (a.has("maxRuns")) {
            Object m = a.opt("maxRuns");
            int n = a.optInt("maxRuns", -1);
            if (!(m instanceof Number) && !String.valueOf(m).trim().matches("\\d+") || n < 0)
                return "maxRuns must be a whole number (0 = no limit)";
        }
        return null;
    }
    /** Writes the watch fields given in a (validated); a new url drops the stored page hash and pending change. */
    private static void applyWatch(JSONObject x, JSONObject a) throws JSONException {
        if (a.has("every") || !x.has("every"))
            x.put("every", a.has("every") ? AutomationRun.normEvery(a.optString("every")) : AutomationRun.every(x));
        if (a.has("url")) {
            String u = a.optString("url").trim();
            if (!u.equals(AutomationRun.url(x))) {
                x.remove("watchHash");
                x.remove("watchPending");
                x.remove("watchError");
            }
            if (u.isEmpty())
                x.remove("url");
            else
                x.put("url", u);
        }
        if (a.has("maxRuns")) {
            int n = a.optInt("maxRuns", 0);
            if (n > 0)
                x.put("maxRuns", n);
            else
                x.remove("maxRuns");
            x.put("runCount", 0);
        }
    }

    private static JSONObject automationCreate(JSONObject a) throws Exception {
        String name = a.optString("name").trim(), prompt = a.optString("prompt").trim(), sch = a.optString("schedule", "daily");
        String tpl = template(a);
        boolean digest = AutomationTemplates.BRIEF.equals(tpl) || AutomationTemplates.WEEKLY.equals(tpl);
        if (digest) {
            JSONObject have = AutomationTemplates.find(app, tpl);
            if (have != null)
                return WebAgent.error("A " + (AutomationTemplates.BRIEF.equals(tpl) ? "daily brief" : "weekly review")
                        + " already exists; change it with automation_update instead.\n" + describe(have));
            if (prompt.isEmpty()) prompt = AutomationTemplates.prompt(tpl);
            if (name.isEmpty()) name = AutomationTemplates.BRIEF.equals(tpl) ? "Daily brief" : "Weekly review";
            if (!a.has("schedule")) sch = AutomationTemplates.BRIEF.equals(tpl) ? "daily" : "weekly";
        }
        if (name.isEmpty() || prompt.isEmpty()) return WebAgent.error("name and prompt are required");
        if (!Arrays.asList(SCHEDULES).contains(sch)) return WebAgent.error(SCHEDULE_ERROR);
        String watchError = watchError(a);
        if (watchError != null) return WebAgent.error(watchError);
        String project = a.optString("project").trim();
        if (!project.isEmpty() && !new File(projects(), project).isDirectory()) return WebAgent.error("No project named " + project);
        JSONObject o = new JSONObject().put("id", "a" + System.currentTimeMillis()).put("enabled", true).put("name", name)
                .put("prompt", prompt).put("project", project).put("schedule", sch).put("time", time(a.optString("time")))
                .put("day", day(a.optString("day"))).put("runsIn", a.has("sameChat") && !a.optBoolean("sameChat") ? "new" : "same");
        if (digest && a.optString("time").trim().isEmpty())
            o.put("time", AutomationTemplates.BRIEF.equals(tpl) ? "08:00" : "18:00");
        if (AutomationTemplates.WEEKLY.equals(tpl) && a.optString("day").trim().isEmpty())
            o.put("day", Calendar.SUNDAY);
        if (!tpl.isEmpty()) o.put("template", tpl);
        if (AutomationRun.WATCH.equals(sch) || a.has("every") || a.has("url") || a.has("maxRuns"))
            applyWatch(o, a);
        JSONObject trig = NotificationTools.validTrigger(a.opt("trigger"));
        if (trig != null) o.put("trigger", trig);
        // runs report back into the conversation the automation was made in
        String[] here = ui(m -> {
            String k = m.toolChatKey();
            int cut = k.lastIndexOf('/');
            return cut <= 0 ? null : new String[] {k.substring(0, cut), k.substring(cut + 1)};
        });
        if (here != null) {
            if (project.isEmpty()) o.put("project", here[0]);
            if (o.optString("project").equals(here[0]) || (o.optString("project").isEmpty() && here[0].equals(MainActivity.SCRATCH)))
                o.put("chat", here[1]);
        }
        AutomationStore.put(app, o);
        AutomationReceiver.schedule(app, o);
        boolean auto = android.os.Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(app);
        return WebAgent.text("Created automation. The chat shows it as a card the user can tap to edit, pause or delete (also under Automations on the Home screen); confirm in one short line, no need to repeat every detail.\n" + describe(o)
                + (auto ? "\nIt starts by itself at that time, even when the app is closed."
                        : "\nNote for the user: right now a run shows a notification they tap to start it. To run fully by "
                                + "itself while the app is closed, they allow \"Display over other apps\" (Allow button "
                                + "in Automations on the Home screen). Tell them this in one line.") + NotificationTools.accessNote(o));
    }

    private static JSONObject automationList() {
        JSONArray arr = autos();
        if (arr.length() == 0) return WebAgent.text("No automations yet.");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) b.append(describe(o)).append('\n');
        }
        return WebAgent.text(b.toString().trim());
    }

    private static JSONObject automationUpdate(JSONObject a) throws Exception {
        String id = a.optString("id").trim();
        if (id.isEmpty() || AutomationStore.find(app, id) == null) return WebAgent.error("No automation with id " + id);
        // validate everything before writing anything
        final String sch = a.has("schedule") ? a.optString("schedule").trim().toLowerCase(Locale.ROOT) : null;
        if (sch != null && !Arrays.asList(SCHEDULES).contains(sch))
            return WebAgent.error(SCHEDULE_ERROR);
        final String watchError = watchError(a);
        if (watchError != null) return WebAgent.error(watchError);
        final String tm = a.has("time") ? time(a.optString("time")) : null;
        final Integer dy = a.has("day") ? day(a.optString("day")) : null;
        final String project = a.has("project") ? a.optString("project").trim() : null;
        if (project != null && !project.isEmpty() && !new File(projects(), project).isDirectory())
            return WebAgent.error("No project named " + project);
        final String name = a.has("name") ? a.optString("name").trim() : null;
        final String prompt = a.has("prompt") ? a.optString("prompt").trim() : null;
        if ((name != null && name.isEmpty()) || (prompt != null && prompt.isEmpty()))
            return WebAgent.error("name and prompt cannot be empty");
        final String runsIn = a.has("sameChat") ? (a.optBoolean("sameChat", true) ? "same" : "new") : null;
        final Boolean enabled = a.has("enabled") ? a.optBoolean("enabled") : null;
        final String tpl = a.has("template") ? template(a) : null;
        final boolean hasTrig = a.has("trigger");
        final JSONObject trig = hasTrig ? NotificationTools.validTrigger(a.opt("trigger")) : null;
        JSONObject o = AutomationStore.mutate(app, id, x -> {
            if (name != null) x.put("name", name);
            if (prompt != null) x.put("prompt", prompt);
            if (sch != null) x.put("schedule", sch);
            if (tm != null) x.put("time", tm);
            if (dy != null) x.put("day", dy.intValue());
            if (project != null) {
                String was = x.optString("project");
                boolean same = project.equals(was) || (project.isEmpty() && MainActivity.SCRATCH.equals(was))
                        || (was.isEmpty() && MainActivity.SCRATCH.equals(project));
                if (!same) x.remove("chat"); // its chat lives in the old project
                x.put("project", project);
            }
            if (runsIn != null) x.put("runsIn", runsIn);
            if (enabled != null) x.put("enabled", enabled.booleanValue());
            if (tpl != null && tpl.isEmpty()) x.remove("template");
            else if (tpl != null) x.put("template", tpl);
            if ((sch != null && sch.equals(AutomationRun.WATCH)) || a.has("every") || a.has("url") || a.has("maxRuns"))
                applyWatch(x, a);
            if (hasTrig && trig == null) x.remove("trigger");
            else if (trig != null) x.put("trigger", trig);
        });
        if (o == null) return WebAgent.error("No automation with id " + id);
        AutomationReceiver.schedule(app, o);
        return WebAgent.text("Updated.\n" + describe(o) + NotificationTools.accessNote(o));
    }

    private static JSONObject automationDelete(String id) throws Exception {
        JSONObject gone = AutomationStore.find(app, id);
        if (gone == null || !AutomationStore.remove(app, id)) return WebAgent.error("No automation with id " + id);
        AutomationReceiver.cancel(app, id);
        return WebAgent.text("Deleted " + gone.optString("name"));
    }

    // ------------------------------------------------------------------ projects and chats
    private static File[] chatFiles(File project) {
        File[] f = new File(project, "chats").listFiles((d, n) -> n.endsWith(".json"));
        return f == null ? new File[0] : f;
    }

    private static JSONObject projectsList() {
        File[] ps = projects().listFiles(File::isDirectory);
        if (ps == null || ps.length == 0) return WebAgent.text("No projects.");
        Arrays.sort(ps, (x, y) -> x.getName().compareToIgnoreCase(y.getName()));
        StringBuilder b = new StringBuilder();
        for (File p : ps)
            b.append(p.getName().equals(MainActivity.SCRATCH) ? p.getName() + " (default chats, not a project)" : p.getName())
                    .append("  — ").append(chatFiles(p).length).append(" chats\n");
        return WebAgent.text(b.toString().trim());
    }

    private static JSONObject projectCreate(String name) throws Exception {
        if (!Project.valid(name)) return WebAgent.error("Use a short name without slashes.");
        File dir = new File(projects(), name);
        if (dir.isDirectory()) return WebAgent.text("Project " + name + " already exists.");
        new Project(projects(), name);
        new File(dir, "chats").mkdirs();
        return WebAgent.text("Created project " + name + ".");
    }

    private static JSONObject readChat(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            return new JSONObject(new String(MainActivity.readAll(in), "UTF-8"));
        }
    }

    private static JSONObject chatsList(String project, String q) throws Exception {
        List<File> files = new ArrayList<>();
        File[] ps = project.isEmpty() ? projects().listFiles(File::isDirectory) : new File[] {new File(projects(), project)};
        if (ps == null) ps = new File[0];
        for (File p : ps) files.addAll(Arrays.asList(chatFiles(p)));
        files.sort((x, y) -> Long.compare(y.lastModified(), x.lastModified()));
        StringBuilder b = new StringBuilder();
        int n = 0;
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT);
        for (File f : files) {
            if (n >= 40) break;
            String title = "";
            try {
                JSONObject c = readChat(f);
                title = c.optString("title");
                if (!q.isEmpty() && !(title.toLowerCase(Locale.ROOT).contains(q) || c.toString().toLowerCase(Locale.ROOT).contains(q))) continue;
            } catch (Exception e) {
                continue;
            }
            b.append(f.getParentFile().getParentFile().getName()).append(" / ").append(f.getName().replace(".json", ""))
                    .append("  ").append(fmt.format(new Date(f.lastModified()))).append("  ").append(title).append('\n');
            n++;
        }
        return WebAgent.text(n == 0 ? "No conversations match." : "project / id  last activity  title\n" + b.toString().trim());
    }

    private static File chatFile(String project, String id) throws IOException {
        if (project.isEmpty()) project = MainActivity.SCRATCH;
        if (!Project.valid(project) || !id.matches("[A-Za-z0-9_.-]+")) throw new IOException("Bad project or chat id");
        File f = new File(new File(new File(projects(), project), "chats"), id.endsWith(".json") ? id : id + ".json");
        if (!f.isFile()) throw new IOException("No chat " + id + " in " + project);
        return f;
    }

    private static JSONObject chatRead(String project, String id, int max) throws Exception {
        JSONObject c = readChat(chatFile(project, id));
        JSONArray ms = c.optJSONArray("messages");
        StringBuilder b = new StringBuilder("# " + c.optString("title") + "\n");
        for (int i = 0; ms != null && i < ms.length(); i++) {
            JSONObject m = ms.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role"), text = m.optString("text");
            if (!("user".equals(role) || "assistant".equals(role) || "error".equals(role))) continue; // skip thoughts and tool dumps
            b.append("\n## ").append(role).append('\n').append(text).append('\n');
        }
        String s = b.toString();
        max = Math.max(1000, Math.min(max, 60000));
        return WebAgent.text(s.length() <= max ? s : "…(earlier part cut)\n" + s.substring(s.length() - max));
    }

    private static JSONObject chatMove(String project, String id, String to) throws Exception {
        File f = chatFile(project, id);
        if (!Project.valid(to)) return WebAgent.error("Bad target project name");
        File target = new File(projects(), to);
        if (!target.isDirectory()) new Project(projects(), to);
        File dir = new File(target, "chats");
        dir.mkdirs();
        String base = f.getName().replace(".json", "");
        File brain = new File(f.getParentFile(), base + ".brain");
        if (!f.renameTo(new File(dir, f.getName()))) return WebAgent.error("Could not move the chat");
        if (brain.isDirectory()) brain.renameTo(new File(dir, brain.getName()));
        try (Writer w = new OutputStreamWriter(new FileOutputStream(new File(f.getParentFile(), base + ".moved")), "UTF-8")) {
            w.write(to); // the open chat keeps saving to its new place
        }
        return WebAgent.text("Moved chat " + base + " to project " + to + ". The user finds it under that project; if this is "
                + "the chat you are in, finish your reply normally.");
    }

    // ------------------------------------------------------------------ chats: rename / delete
    /** Runs on the UI thread with the open window, when there is one (null otherwise). */
    private static <T> T ui(java.util.function.Function<MainActivity, T> f) throws Exception {
        MainActivity m = MainActivity.live;
        if (m == null || m.isFinishing() || m.isDestroyed()) return null;
        return WebAgent.onMain(() -> f.apply(m), 10_000);
    }

    private static JSONObject chatRename(String project, String id, String title) throws Exception {
        if (title.isEmpty()) return WebAgent.error("title is required");
        File f = chatFile(project, id);
        Boolean done = ui(m -> {
            m.updateChat(f, "title", title);
            return true;
        });
        if (done == null) {
            JSONObject o = new JSONObject(Project.text(f));
            o.put("title", title);
            Project.write(f, o.toString());
        }
        return WebAgent.text("Renamed to \u201c" + title + "\u201d");
    }

    private static JSONObject chatDelete(String project, String id) throws Exception {
        File f = chatFile(project, id);
        String proj = f.getParentFile().getParentFile().getName(), file = f.getName();
        if (ui(m -> m.toolChatKey().equals(MainActivity.key(proj, file)) && m.runs.containsKey(m.toolChatKey()))
                == Boolean.TRUE)
            return WebAgent.error("That is the conversation you are running in; it can't delete itself.");
        Boolean done = ui(m -> {
            m.deleteChat(proj, file);
            return true;
        });
        if (done == null) {
            f.delete();
            Project.erase(Artifacts.brain(f.getParentFile(), file));
        }
        return WebAgent.text("Deleted conversation " + id);
    }

    // ------------------------------------------------------------------ models
    private static JSONObject modelsList(String q) throws Exception {
        String out = ui(m -> {
            if (m.engine == null || m.engine.catalog.all.isEmpty()) return "Model list is not ready yet; try again in a moment.";
            StringBuilder b = new StringBuilder("Current: " + m.settings.provider + "/" + m.settings.model + "\n");
            int n = 0;
            for (Catalog.Model x : m.engine.catalog.all) {
                if (!m.allowed(x.full) || (!q.isEmpty() && !(x.full + " " + x.name).toLowerCase(Locale.ROOT).contains(q))) continue;
                if (n++ >= 150) {
                    b.append("\u2026 more; filter with query\n");
                    break;
                }
                b.append(x.full).append("  ").append(x.name).append("  ").append(x.badge())
                        .append(Privacy.trains(x) ? "  (" + Privacy.label().toLowerCase(Locale.ROOT) + ")" : "").append('\n');
            }
            return n == 0 ? b + "(no match)" : b.toString().trim();
        });
        return out == null ? WebAgent.error("Open the app to list models.") : WebAgent.text(out);
    }

    private static JSONObject modelSet(String want) throws Exception {
        String w = want.toLowerCase(Locale.ROOT);
        String out = ui(m -> {
            if (m.engine == null || m.engine.catalog.all.isEmpty()) return "!Model list is not ready yet.";
            Catalog.Model hit = m.engine.catalog.lookup.get(want);
            if (hit == null)
                for (Catalog.Model x : m.engine.catalog.all)
                    if (m.allowed(x.full) && (x.name.equalsIgnoreCase(want) || x.id.equalsIgnoreCase(want))) {
                        hit = x;
                        break;
                    }
            if (hit == null || !m.allowed(hit.full)) return "!No usable model \u201c" + want + "\u201d. Use models_list.";
            m.selectModel(hit, m.prefs.getString("effort/" + hit.full, ""));
            return "Model set to " + hit.name + " (" + hit.full + "). It is used from the next message.";
        });
        if (out == null) return WebAgent.error("Open the app to change the model.");
        return out.startsWith("!") ? WebAgent.error(out.substring(1)) : WebAgent.text(out);
    }

    // ------------------------------------------------------------------ settings (safe subset)
    /** key, pref, allowed values (first = default), description. Never permissions/rules/keys. */
    private static final String[][] SETTINGS = {
        {"mode", Prefs.MODE, "planning|fast", "Conversation mode: planning (plans first) or fast (acts directly)"},
        {"messagesWhileRunning", Prefs.QUEUE, "steer|queue|now", "What a message sent while the agent works does"},
        {"notifications", Prefs.NOTIFY, "true|false", "Notify when a run finishes"},
        {"sound", Prefs.SOUND, "false|true", "Sound when a run finishes"},
        {"keepScreenOn", Prefs.PREVENT_SLEEP, "false|true", "Keep the screen on while the agent runs"},
        {"fontSize", Prefs.FONT_SIZE, "14|12|16", "Chat text size"},
        {"steps", Prefs.STEPS, "default|verbose", "How much of the agent's steps the chat shows"},
        {"openLinks", Prefs.OPEN_LINKS, "builtin|external", "Open links in the built-in browser or another app"},
        {"micButton", Prefs.VOICE, "true|false", "Dictation button in the message box"},
        {"callButton", Prefs.CALL, "true|false", "Voice call button in the message box"},
    };

    private static String current(String[] s) {
        String def = s[2].split("\\|")[0];
        android.content.SharedPreferences p = AutomationReceiver.prefs(app);
        Object v = p.getAll().get(s[1]);
        return v == null ? def : String.valueOf(v);
    }

    private static JSONObject settingsGet() {
        StringBuilder b = new StringBuilder();
        for (String[] s : SETTINGS)
            b.append(s[0]).append(" = ").append(current(s)).append("   (").append(s[2].replace("|", ", ")).append(")  ").append(s[3]).append('\n');
        return WebAgent.text(b.toString().trim());
    }

    private static JSONObject settingsSet(String key, String value) throws Exception {
        for (String[] s : SETTINGS) {
            if (!s[0].equalsIgnoreCase(key)) continue;
            String v = value.toLowerCase(Locale.ROOT);
            if (!Arrays.asList(s[2].split("\\|")).contains(v)) return WebAgent.error(key + " must be one of " + s[2].replace("|", ", "));
            Object val = v.equals("true") || v.equals("false") ? (Object) Boolean.valueOf(v) : s[1].equals(Prefs.FONT_SIZE) ? (Object) Integer.valueOf(v) : v;
            Prefs.put(s[1], val);
            ui(m -> {
                m.refreshChips();
                m.render();
                return true;
            });
            return WebAgent.text(s[0] + " set to " + v);
        }
        return WebAgent.error("Unknown or protected setting " + key + ". Use settings_get.");
    }
}
