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

    private static File projects() {
        return new File(app.getFilesDir(), "projects");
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
                            + "At that time the app opens and runs it as a new chat (fully by itself when 'Display over other apps' is allowed, otherwise via a notification the user taps). Use this "
                            + "whenever the user asks for something daily/weekly/hourly; never promise recurring work "
                            + "without it. Returns the automation id.",
                    "\"name\":{\"type\":\"string\",\"description\":\"Short title\"},"
                            + "\"prompt\":{\"type\":\"string\",\"description\":\"Full instruction the agent gets each run; self-contained\"},"
                            + "\"schedule\":{\"type\":\"string\",\"enum\":[\"daily\",\"weekly\",\"hourly\",\"manual\"]},"
                            + "\"time\":{\"type\":\"string\",\"description\":\"HH:MM, 24h, phone's local time (daily/weekly)\"},"
                            + "\"day\":{\"type\":\"string\",\"description\":\"Weekday for weekly, e.g. Monday\"},"
                            + "\"project\":{\"type\":\"string\",\"description\":\"Project to run in (default: current scratch)\"},"
                            + "\"sameChat\":{\"type\":\"boolean\",\"description\":\"true: every run continues one conversation\"}",
                    "name", "prompt", "schedule"));
            a.put(tool("automation_list", "List the user's automations with id, schedule and next run.", ""));
            a.put(tool("automation_update", "Change an automation (any field of automation_create, or enabled).",
                    "\"id\":{\"type\":\"string\"},\"name\":{\"type\":\"string\"},\"prompt\":{\"type\":\"string\"},"
                            + "\"schedule\":{\"type\":\"string\",\"enum\":[\"daily\",\"weekly\",\"hourly\",\"manual\"]},"
                            + "\"time\":{\"type\":\"string\"},\"day\":{\"type\":\"string\"},\"enabled\":{\"type\":\"boolean\"}",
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
        } catch (JSONException ignored) {
        }
        return a;
    }

    static JSONObject call(String name, JSONObject a) {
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
            default: return WebAgent.error("Unknown tool " + name);
            }
        } catch (Exception e) {
            return WebAgent.error(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    // ------------------------------------------------------------------ automations
    private static JSONArray autos() {
        return AutomationReceiver.all(app);
    }

    private static void save(JSONArray arr) {
        AutomationReceiver.prefs(app).edit().putString(Prefs.AUTOMATIONS, arr.toString()).apply();
    }

    private static int day(String d) {
        String[] days = {"sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday"};
        d = d.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < days.length; i++)
            if (!d.isEmpty() && days[i].startsWith(d.length() >= 3 ? d.substring(0, 3) : d)) return i + 1;
        return Calendar.MONDAY;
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
        return o.optString("id") + "  " + o.optString("name") + "  [" + o.optString("schedule")
                + ("daily".equals(o.optString("schedule")) || "weekly".equals(o.optString("schedule")) ? " " + o.optString("time") : "")
                + ("weekly".equals(o.optString("schedule")) ? " day " + o.optInt("day") : "") + "]"
                + (o.optBoolean("enabled", true) ? "" : " (paused)")
                + (next > 0 ? "  next: " + new java.text.SimpleDateFormat("EEE yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date(next)) : "")
                + "  project: " + (o.optString("project").isEmpty() ? MainActivity.SCRATCH : o.optString("project"))
                + "\n    prompt: " + o.optString("prompt");
    }

    private static JSONObject automationCreate(JSONObject a) throws Exception {
        String name = a.optString("name").trim(), prompt = a.optString("prompt").trim(), sch = a.optString("schedule", "daily");
        if (name.isEmpty() || prompt.isEmpty()) return WebAgent.error("name and prompt are required");
        if (!Arrays.asList("manual", "hourly", "daily", "weekly").contains(sch)) return WebAgent.error("schedule must be daily, weekly, hourly or manual");
        String project = a.optString("project").trim();
        if (!project.isEmpty() && !new File(projects(), project).isDirectory()) return WebAgent.error("No project named " + project);
        JSONObject o = new JSONObject().put("id", "a" + System.currentTimeMillis()).put("enabled", true).put("name", name)
                .put("prompt", prompt).put("project", project).put("schedule", sch).put("time", time(a.optString("time")))
                .put("day", day(a.optString("day"))).put("runsIn", a.optBoolean("sameChat") ? "same" : "new");
        JSONArray arr = autos();
        arr.put(o);
        save(arr);
        AutomationReceiver.schedule(app, o);
        boolean auto = android.os.Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(app);
        return WebAgent.text("Created automation. The user sees it under Automations at the top of the Home screen.\n" + describe(o)
                + (auto ? "\nIt starts by itself at that time, even when the app is closed."
                        : "\nNote for the user: right now a run shows a notification they tap to start it. To run fully by "
                                + "itself while the app is closed, they allow \"Display over other apps\" in Settings › "
                                + "Automations (Allow button). Tell them this in one line."));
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
        JSONArray arr = autos();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !a.optString("id").equals(o.optString("id"))) continue;
            if (a.has("name")) o.put("name", a.optString("name"));
            if (a.has("prompt")) o.put("prompt", a.optString("prompt"));
            if (a.has("schedule")) o.put("schedule", a.optString("schedule"));
            if (a.has("time")) o.put("time", time(a.optString("time")));
            if (a.has("day")) o.put("day", day(a.optString("day")));
            if (a.has("enabled")) o.put("enabled", a.optBoolean("enabled"));
            arr.put(i, o);
            save(arr);
            AutomationReceiver.schedule(app, o);
            return WebAgent.text("Updated.\n" + describe(o));
        }
        return WebAgent.error("No automation with id " + a.optString("id"));
    }

    private static JSONObject automationDelete(String id) throws Exception {
        JSONArray arr = autos(), out = new JSONArray();
        JSONObject gone = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) gone = o;
            else if (o != null) out.put(o);
        }
        if (gone == null) return WebAgent.error("No automation with id " + id);
        gone.put("enabled", false);
        AutomationReceiver.schedule(app, gone); // cancels its alarm
        save(out);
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
}
