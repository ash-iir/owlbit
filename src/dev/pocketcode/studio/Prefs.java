package dev.pocketcode.studio;

import android.content.SharedPreferences;

/** Every setting, with its key and default. Read/write through these helpers only. */
final class Prefs {
    // Preferences › General
    static final String LAYOUT = "ag.layout";               // "se" (Software Engineering, default) | "kw" (Knowledge Work)
    static final String PLAN_REVIEW = "ag.planReview";      // "ask" (Always Ask, default) | "proceed" (Always Proceed)
    static final String QUEUE = "ag.queue";                 // "steer" (default: into the running turn) | "queue" | "now" (stop + send)
    static final String ENTER_SENDS = "ag.enterSends";      // boolean, default false
    static final String MODE = "ag.mode";                   // "planning" (default) | "fast"  (conversation mode)
    static final String PREVENT_SLEEP = "ag.preventSleep";  // boolean, default false (keep screen on while agent runs)
    static final String SUBAGENTS = "ag.subagents";  // boolean, default true (agent may start background subagents)
    // Preferences › Appearance
    static final String STEPS = "ag.steps";                 // "default" | "verbose"
    static final String CONTRAST = "ag.contrast";           // "default" | "strong"
    static final String FONT_SIZE = "ag.fontSize";          // 12 | 14 (default) | 16
    static final String CONTEXT_RING = "ag.contextRing";    // boolean, default false
    static final String LANGUAGE = "ag.language";           // "system" (only option shown with note)
    // Preferences › Voice
    static final String VOICE = "ag.voice";                 // boolean, default true: mic (dictation) button in the message box
    static final String CALL = "ag.call";                   // boolean, default true: voice call button in the message box
    // Preferences › Notifications
    static final String NOTIFY = "ag.notify";               // boolean, default true
    static final String SOUND = "ag.sound";                 // boolean, default false
    static final String VOLUME = "ag.volume";               // int 0..100, default 100
    static final String QUIET_FROM = "quietFrom";           // "HH:mm" or "" (off): automation results post silently from…
    static final String QUIET_TO = "quietTo";               // "HH:mm" or "" (off): …until (may wrap midnight); urgent still alerts
    // Agent › Permissions
    static final String PRESET = "ag.preset";               // "review" (default) | "auto" | "yolo" (was "turbo")
    static final String RULES = "ag.rules";                 // JSON array of {kind:"read|write|command|mcp|url", effect:"allow|ask|deny", value:"..."}
    // Agent › Browser
    static final String OPEN_LINKS = "ag.openLinks";        // "builtin" (default) | "external"
    static final String JS_POLICY = "ag.jsPolicy";          // "review" (default) | "proceed" | "disabled"  (maps to webfetch/websearch)
    static final String URL_RULES = "ag.urlRules";          // JSON array like RULES with kind "url"
    // System › Environments
    static final String ENV = "ag.env";                     // JSON object name -> value, passed to the agent's process
    // Plugins (outside Settings)
    static final String MCP = "ag.mcp";                     // JSON object name -> {type:"remote|local", url|command, enabled}
    static final String GLOBAL_RULES = "ag.globalRules";    // String: user's global rules (markdown), injected as instructions
    static final String SKILLS = "ag.skills";               // JSON array of {name, text, enabled}
    static final String AUTOMATIONS = "ag.automations";     // JSON array of {id,name,prompt,project,schedule:"manual|hourly|daily|weekly",time,enabled,lastRun}
    // Plugins › Co mode: member models as "provider/model[#level]"; "" = same as chat model / same as co-workers
    static final String CO_MODEL = "ag.co.model";
    static final String CO_VERIFIER_MODEL = "ag.co.verifierModel";
    // Settings › General › Memory: long-term memory across chats (MemoryStore / MemoryTools)
    static final String MEMORY = "memory.enabled";          // boolean, default true
    // Usage (accumulated from step_finish token counts)
    static final String USAGE_IN = "ag.usage.in", USAGE_OUT = "ag.usage.out", USAGE_TURNS = "ag.usage.turns"; // long, long, int

    static SharedPreferences p;

    static String str(String key, String def) {
        return p.getString(key, def);
    }
    static boolean has(String key) {
        return p != null && p.contains(key);
    }
    static boolean bool(String key, boolean def) {
        return p.getBoolean(key, def);
    }
    static int num(String key, int def) {
        return p.getInt(key, def);
    }
    static void put(String key, Object value) {
        SharedPreferences.Editor e = p.edit();
        if (value instanceof Boolean)
            e.putBoolean(key, (Boolean) value);
        else if (value instanceof Integer)
            e.putInt(key, (Integer) value);
        else if (value instanceof Long)
            e.putLong(key, (Long) value);
        else
            e.putString(key, String.valueOf(value));
        e.apply();
    }
    /** Long value that tolerates an older int value under the same key. */
    static long big(String key) {
        try {
            return p.getLong(key, 0);
        } catch (ClassCastException e) {
            return p.getInt(key, 0);
        }
    }
    static void remove(String... keys) {
        SharedPreferences.Editor e = p.edit();
        for (String k : keys) e.remove(k);
        e.apply();
    }
    static boolean fast() {
        return "fast".equals(str(MODE, "planning"));
    }
    /** The Interface Layout option was removed: the app always uses the full (Software Engineering) layout. */
    static boolean knowledgeWork() {
        return false;
    }
    static String preset() {
        String p = str(PRESET, "review");
        return "turbo".equals(p) ? "yolo" : p; // "Turbo" was renamed to "Yolo" in 0.8.0
    }
    /** Old saved value "turbo" (pref or per-conversation override) maps to "yolo". */
    static String norm(String preset) {
        return "turbo".equals(preset) ? "yolo" : preset;
    }
    /** "Star it on GitHub" link shown by the onboarding wizard; change here when the public repo moves. */
    static final String STAR_URL = "https://github.com/ash-iir/owlbit";
    static final String ONBOARDED = "ag.onboarded";
    static String presetLabel(String preset) {
        return "yolo".equals(norm(preset)) ? "Yolo" : "auto".equals(preset) ? "Auto" : "Request Review";
    }
}
