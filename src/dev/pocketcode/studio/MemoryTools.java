package dev.pocketcode.studio;

import java.util.*;
import org.json.*;

/**
 * Long-term memory as agent tools, served with AppTools on the `owlbit` MCP server, so the agent sees them as
 * owlbit_memory_save / owlbit_memory_search / owlbit_memory_forget. Same JSON shapes as AppTools: tools() gives
 * MCP tool descriptors, call() an MCP tools/call result (WebAgent.text / WebAgent.error). Nothing is listed while
 * Settings › General › Memory is off.
 */
final class MemoryTools {
    private static JSONObject tool(String name, String desc, String props, String... req) throws JSONException {
        JSONObject schema = new JSONObject("{\"type\":\"object\",\"properties\":{" + props + "}}");
        if (req.length > 0) schema.put("required", new JSONArray(Arrays.asList(req)));
        return new JSONObject().put("name", name).put("description", desc).put("inputSchema", schema);
    }

    static JSONArray tools() {
        JSONArray a = new JSONArray();
        if (!MemoryStore.enabled(AppTools.app)) return a;
        try {
            a.put(tool("memory_save",
                    "Remember a durable fact or preference about the user across all chats (one short self-contained "
                            + "sentence, e.g. 'Prefers TypeScript over JavaScript'). Near-duplicates are merged. Never "
                            + "save secrets, passwords, one-time codes, keys or card numbers. Returns the fact id.",
                    "\"text\":{\"type\":\"string\",\"description\":\"The fact, one sentence\"},"
                            + "\"tags\":{\"type\":\"string\",\"description\":\"Optional comma-separated tags, e.g. 'work,tools'\"},"
                            + "\"chat\":{\"type\":\"string\",\"description\":\"Optional: current chat id (your brain folder name)\"}",
                    "text"));
            a.put(tool("memory_search",
                    "Search what you remember about the user (full-text over facts and tags). Use before asking "
                            + "something they may have told you in another chat. Empty query lists the newest.",
                    "\"query\":{\"type\":\"string\"},\"limit\":{\"type\":\"integer\",\"description\":\"Default 10, max 50\"}",
                    "query"));
            a.put(tool("memory_forget", "Delete a remembered fact by id (when the user says 'forget …'; find the id "
                            + "with memory_search first).",
                    "\"id\":{\"type\":\"integer\"}", "id"));
            String scope = "\"wing\":{\"type\":\"string\",\"description\":\"Project name; omit for all wings\"},"
                    + "\"room\":{\"type\":\"string\",\"description\":\"Chat title; optional\"}";
            a.put(tool("palace_search",
                    "Search the memory palace: every past conversation turn, verbatim, across all chats (semantic + "
                            + "keyword). Use before answering anything that depends on earlier conversations or work. "
                            + "Scope with wing (project) first, then widen. Empty query lists the newest.",
                    "\"query\":{\"type\":\"string\"}," + scope
                            + ",\"limit\":{\"type\":\"integer\",\"description\":\"Default 5, max 20\"}", "query"));
            a.put(tool("palace_add", "File verbatim text worth keeping in the memory palace (a decision, spec, result) "
                            + "that isn't already in a chat. Never secrets.",
                    "\"text\":{\"type\":\"string\"}," + scope, "text", "wing"));
            a.put(tool("palace_wings", "List the palace's wings (projects) and rooms (chats) with drawer counts.",
                    "\"wing\":{\"type\":\"string\",\"description\":\"Only this wing; optional\"}"));
            a.put(tool("palace_diary_write", "Write one entry in an agent's diary (per-project agent memory: what was "
                            + "done, decisions, next steps).",
                    "\"agent\":{\"type\":\"string\",\"description\":\"The agent's name\"},"
                            + "\"wing\":{\"type\":\"string\",\"description\":\"Project name\"},"
                            + "\"text\":{\"type\":\"string\"}", "agent", "wing", "text"));
            a.put(tool("palace_diary_read", "Read an agent's latest diary entries (optionally searched).",
                    "\"agent\":{\"type\":\"string\"},\"wing\":{\"type\":\"string\"},\"query\":{\"type\":\"string\"},"
                            + "\"limit\":{\"type\":\"integer\",\"description\":\"Default 10\"}", "agent"));
            a.put(tool("palace_forget", "Delete one palace drawer by id (when the user asks to forget it).",
                    "\"id\":{\"type\":\"integer\"}", "id"));
        } catch (JSONException ignored) {
        }
        return a;
    }

    static JSONObject call(String name, JSONObject a) {
        if (a == null) a = new JSONObject();
        String n = name.startsWith("owlbit_") ? name.substring(7) : name;
        try {
            if (!MemoryStore.enabled(AppTools.app))
                return WebAgent.error("Memory is turned off in Settings › General.");
            switch (n) {
            case "memory_save": {
                String text = a.optString("text").trim();
                if (text.isEmpty()) return WebAgent.error("text is required");
                if (secret(text)) return WebAgent.error("Not saved: this looks like a secret (password, code or key). Never store those.");
                MemoryStore.Fact f = MemoryStore.save(AppTools.app, text, a.optString("tags"), a.optString("chat"));
                return WebAgent.text(new JSONObject().put("saved", true).put("fact", f.json()).toString());
            }
            case "memory_search": {
                int limit = Math.max(1, Math.min(a.optInt("limit", 10), 50));
                JSONArray out = new JSONArray();
                for (MemoryStore.Fact f : MemoryStore.search(AppTools.app, a.optString("query"), limit)) out.put(f.json());
                return WebAgent.text(new JSONObject().put("count", out.length()).put("facts", out).toString());
            }
            case "memory_forget": {
                long id = a.optLong("id", -1);
                if (id < 0) {
                    String s = a.optString("id").replaceAll("[^0-9]", "");
                    id = s.isEmpty() ? -1 : Long.parseLong(s);
                }
                MemoryStore.Fact f = id < 0 ? null : MemoryStore.get(AppTools.app, id);
                if (f == null || !MemoryStore.forget(AppTools.app, id)) return WebAgent.error("No fact with id " + id);
                return WebAgent.text(new JSONObject().put("forgotten", f.json()).toString());
            }
            case "palace_search": {
                int limit = Math.max(1, Math.min(a.optInt("limit", 5), 20));
                JSONArray out = new JSONArray();
                for (Palace.Drawer d : Palace.search(AppTools.app, a.optString("query"), a.optString("wing"),
                             a.optString("room"), null, null, limit)) out.put(d.json(false));
                return WebAgent.text(new JSONObject().put("count", out.length()).put("semantic",
                        Palace.Embedder.ready(AppTools.app)).put("drawers", out).toString());
            }
            case "palace_add": {
                String text = a.optString("text").trim();
                if (text.isEmpty()) return WebAgent.error("text is required");
                long id = Palace.add(AppTools.app, a.optString("wing"), a.optString("room"), "", "note", "", text);
                palaceEmbedLater();
                return WebAgent.text(new JSONObject().put("saved", true).put("id", id).toString());
            }
            case "palace_wings":
                return WebAgent.text(new JSONObject().put("wings", Palace.wings(AppTools.app, a.optString("wing").trim())).toString());
            case "palace_diary_write": {
                String agent = a.optString("agent").trim(), text = a.optString("text").trim();
                if (agent.isEmpty() || text.isEmpty()) return WebAgent.error("agent and text are required");
                long id = Palace.add(AppTools.app, a.optString("wing"), "diary", "", "diary", agent, text);
                palaceEmbedLater();
                return WebAgent.text(new JSONObject().put("saved", true).put("id", id).toString());
            }
            case "palace_diary_read": {
                String agent = a.optString("agent").trim();
                if (agent.isEmpty()) return WebAgent.error("agent is required");
                int limit = Math.max(1, Math.min(a.optInt("limit", 10), 50));
                JSONArray out = new JSONArray();
                for (Palace.Drawer d : Palace.search(AppTools.app, a.optString("query"), a.optString("wing"), null,
                             "diary", agent, limit)) out.put(d.json(true));
                return WebAgent.text(new JSONObject().put("count", out.length()).put("entries", out).toString());
            }
            case "palace_forget": {
                long id = a.optLong("id", -1);
                if (id < 0 || !Palace.forget(AppTools.app, id)) return WebAgent.error("No drawer with id " + id);
                return WebAgent.text(new JSONObject().put("forgotten", id).toString());
            }
            default: return WebAgent.error("Unknown tool " + name);
            }
        } catch (Exception e) {
            return WebAgent.error(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static void palaceEmbedLater() {
        new Thread(() -> { try { Palace.embedPending(AppTools.app); } catch (Exception ignored) {} }, "palace-embed").start();
    }

    /** Cheap guard against storing credentials the agent should never keep. */
    static boolean secret(String t) {
        String s = t.toLowerCase(Locale.ROOT);
        if (s.matches("(?s).*\\b(password|passwd|passcode|pin|otp|one[- ]time code|2fa code|verification code|api[ _-]?key|token|secret key|private key|seed phrase|cvv)\\s*(is|:|=)\\s*\\S{4,}.*"))
            return true;
        if (t.matches("(?s).*\\b(sk-[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16}|xox[abpr]-[A-Za-z0-9-]{10,})\\b.*"))
            return true;
        return t.matches("(?s).*\\b(?:\\d[ -]?){13,19}\\b.*"); // card-number-like digit run
    }
}
