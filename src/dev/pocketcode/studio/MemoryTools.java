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
            default: return WebAgent.error("Unknown tool " + name);
            }
        } catch (Exception e) {
            return WebAgent.error(e.getMessage() == null ? e.toString() : e.getMessage());
        }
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
