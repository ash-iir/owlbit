package dev.pocketcode.studio;

import java.io.File;
import java.util.*;
import org.json.*;

/**
 * Turns settings (Prefs) into OpenCode config, agent instructions and approval decisions.
 *
 * Verified on the phone with OpenCode 2.6.6: permission rules are evaluated LAST-MATCH-WINS (a later rule overrides an
 * earlier one when both match, regardless of specificity). Engine puts its base set first, so every rule appended
 * here overrides it. We therefore emit rules in the order allow → ask → deny (so Deny > Ask > Allow), and the
 * brain-dir allows go at the very end so the artifacts can always be written.
 * Resources: shell = full command line; edit = path relative to the cwd (or absolute outside it);
 * external_directory = "<absolute dir>/*"; webfetch = URL.
 */
final class Policy {
    static final int ALLOW = 0, ASK = 1, DENY = 2;
    /** Only used as a Context (browser/app-tool endpoints, toolbox instructions): the app window or the service. */
    final android.content.Context a;
    /** Per-conversation preset override ("" = From settings). */
    String override = "";
    Policy(android.content.Context a) {
        this.a = a;
        if (Prefs.p == null && a != null)
            Prefs.p = a.getSharedPreferences("studio", android.content.Context.MODE_PRIVATE);
    }
    String preset() {
        return override.isEmpty() ? Prefs.preset() : Prefs.norm(override);
    }

    // ---------- user rules ----------
    static final class Rule {
        String kind, effect, value;
    }
    /** Rules from a Prefs JSON array of {kind, effect, value}. */
    static List<Rule> load(String key) {
        List<Rule> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(Prefs.str(key, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null)
                    continue;
                Rule r = new Rule();
                r.kind = o.optString("kind", "command");
                r.effect = o.optString("effect", "ask");
                r.value = o.optString("value", "").trim();
                if (!r.value.isEmpty())
                    out.add(r);
            }
        } catch (Exception ignored) {
        }
        return out;
    }
    static List<Rule> allRules() {
        List<Rule> all = load(Prefs.RULES);
        all.addAll(load(Prefs.URL_RULES));
        return all;
    }
    private static JSONObject rule(String action, String resource, String effect) throws JSONException {
        return new JSONObject().put("action", action).put("resource", resource).put("effect", effect);
    }
    private static String glob(String value) {
        return value.contains("*") ? value : value + "*";
    }
    /** Translates one user rule into OpenCode rules (may be several). */
    private static void translate(Rule r, JSONArray out) throws JSONException {
        String v = r.value;
        switch (r.kind) {
            case "read":
                out.put(rule("read", v, r.effect));
                out.put(rule("glob", v, r.effect));
                out.put(rule("grep", v, r.effect));
                if ("deny".equals(r.effect)) // deny-read ⇒ deny-write
                    out.put(rule("edit", v, "deny"));
                break;
            case "write":
                out.put(rule("edit", v, r.effect));
                break;
            case "command":
                if (v.startsWith("regex:"))
                    break; // only decide() can evaluate regexes
                out.put(rule("shell", v, r.effect));
                if (!v.contains("*"))
                    out.put(rule("shell", v + " *", r.effect));
                break;
            case "mcp": {
                // MCP tools are exposed to OpenCode as "<server>_<tool>".
                String action = v.replace('/', '_');
                if (!action.contains("_"))
                    action = action + "_*";
                out.put(rule(action, "*", r.effect));
                break;
            }
            case "url": {
                String d = domain(v);
                for (String p : new String[] {"*://" + d, "*://" + d + "/*", "*://*." + d + "/*"})
                    out.put(rule("webfetch", p, r.effect));
                break;
            }
            default:
                break;
        }
    }
    static String domain(String v) {
        String d = v.trim().toLowerCase(Locale.ROOT);
        int s = d.indexOf("://");
        if (s >= 0)
            d = d.substring(s + 3);
        int slash = d.indexOf('/');
        if (slash >= 0)
            d = d.substring(0, slash);
        return d;
    }

    /** OpenCode "permissions" rules for this run (appended after Engine's base set). */
    JSONArray rules(boolean planMode, File brain) throws JSONException {
        JSONArray out = new JSONArray();
        String preset = preset();
        if ("yolo".equals(preset)) {
            out.put(rule("external_directory", "*", "allow"));
            out.put(rule("webfetch", "*", "allow"));
            out.put(rule("websearch", "*", "allow"));
            if (!planMode)
                out.put(rule("shell", "*", "allow"));
        }
        String js = Prefs.str(Prefs.JS_POLICY, "review");
        if ("proceed".equals(js)) {
            out.put(rule("webfetch", "*", "allow"));
            out.put(rule("websearch", "*", "allow"));
        } else if ("disabled".equals(js)) {
            out.put(rule("webfetch", "*", "deny"));
            out.put(rule("websearch", "*", "deny"));
        }
        // The built-in browser follows the browser policy (Settings › Browser): on unless disabled.
        out.put(rule("browser_*", "*", Browser.enabled() ? "allow" : "deny"));
        out.put(rule("owlbit_*", "*", "allow")); // the app's own tools
        // Last match wins → emit allow, then ask, then deny (Deny > Ask > Allow).
        List<Rule> user = allRules();
        for (String effect : new String[] {"allow", "ask", "deny"})
            for (Rule r : user)
                if (effect.equals(r.effect)) {
                    if (planMode && "allow".equals(effect) && ("write".equals(r.kind) || "command".equals(r.kind)))
                        continue; // Plan stays read-only
                    translate(r, out);
                }
        if (Market.root != null) { // downloaded skills are readable without asking
            String m = Market.skillsDir().getAbsolutePath();
            out.put(rule("external_directory", m + "/*", "allow"));
            out.put(rule("read", m + "/*", "allow"));
            out.put(rule("read", m + "/**", "allow"));
        }
        if (brain != null) {
            String b = brain.getAbsolutePath();
            out.put(rule("external_directory", b + "/*", "allow"));
            out.put(rule("external_directory", b, "allow"));
            for (String act : new String[] {"edit", "read"}) {
                out.put(rule(act, b + "/*", "allow"));
                out.put(rule(act, b + "/**", "allow"));
            }
        }
        return out;
    }

    /** OpenCode "mcp" config ({"<name>": {...}}) or null. */
    JSONObject mcp() throws JSONException {
        JSONObject src = PluginsScreen.mcp();
        JSONObject servers = new JSONObject();
        String browser = Browser.url(a); // the built-in AI browser (browser_* tools)
        if (browser != null)
            servers.put("browser", new JSONObject().put("type", "remote").put("url", browser).put("enabled", true));
        String appTools = Browser.appUrl(a); // the app's own tools (owlbit_*)
        if (appTools != null)
            servers.put("owlbit", new JSONObject().put("type", "remote").put("url", appTools).put("enabled", true));
        for (Iterator<String> it = src.keys(); it.hasNext();) {
            String name = it.next();
            JSONObject s = src.optJSONObject(name);
            if (s == null)
                continue;
            JSONObject o = new JSONObject();
            String url = s.optString("url", "");
            Object command = s.opt("command");
            boolean local = "local".equals(s.optString("type")) || (url.isEmpty() && command != null);
            if (local) {
                StringBuilder line = new StringBuilder();
                if (command instanceof JSONArray) {
                    JSONArray parts = (JSONArray) command;
                    for (int i = 0; i < parts.length(); i++) line.append(i == 0 ? "" : " ").append(quote(parts.optString(i)));
                } else
                    line.append(String.valueOf(command == null ? "" : command).trim());
                JSONArray args = s.optJSONArray("args");
                for (int i = 0; args != null && i < args.length(); i++) line.append(' ').append(quote(args.optString(i)));
                if (line.toString().trim().isEmpty())
                    continue;
                // Through the system shell: it loads the workspace's exec helper, so npx/uvx/node from the developer
                // workspace start on Android (apps can't exec files in their data folder directly).
                JSONArray cmd = new JSONArray().put("/system/bin/sh").put("-c").put(line.toString().trim());
                o.put("type", "local").put("command", cmd);
                JSONObject env = s.optJSONObject("environment");
                if (env == null)
                    env = s.optJSONObject("env");
                if (env != null)
                    o.put("environment", env);
            } else {
                if (url.isEmpty())
                    continue;
                o.put("type", "remote").put("url", url);
                JSONObject headers = s.optJSONObject("headers");
                if (headers != null)
                    o.put("headers", headers);
            }
            boolean enabled = s.has("enabled") ? s.optBoolean("enabled", true) : !s.optBoolean("disabled", false);
            o.put("enabled", enabled);
            if (!"browser".equals(name) && !"owlbit".equals(name)) // built-in servers keep their names
                servers.put(name, o);
        }
        if (servers.length() == 0)
            return null;
        // OpenCode 2.6.6 wants {"<name>": {type, url | command, enabled}} directly (checked with `opencode mcp list`;
        // a {"servers": …} wrapper is read as no servers at all).
        return servers;
    }

    static final String FINISH = "\n# Finish the job\n\n"
            + "Keep working until the task is really done. Don't end your turn early to ask whether to continue, or to "
            + "have the user tell you when they finished something: wait for it yourself.\n"
            + "When a step needs the user to act outside (enter a device code, approve a sign-in, finish an OAuth page): "
            + "run the login command in the foreground, never in the background or with its output hidden, so its code "
            + "and link stream live (the app shows them as a card with Copy and Open). If the shell tool takes a "
            + "timeout, give it a long one (15 minutes). Also put the code and link in a short message. Then keep "
            + "waiting in the same turn: let the command finish, or poll its status every few seconds (for example "
            + "`gh auth status`) in loops of about 2 minutes, for up to 15 minutes. As soon as it succeeds, continue "
            + "the original task right away. Wait for each such step on its own: other work that doesn't depend on it "
            + "goes on meanwhile. Stop only when the task is done, the user says no, or you're truly blocked; then say "
            + "exactly what is missing.\n"
            + "When the user has to choose between options, call the question tool (it shows tappable choices) "
            + "instead of writing the options as A/B/C text.\n"
            + "\n# When something doesn't work\n\n"
            + "This app's own tools (browser_*, owlbit_* and the rest it gives you) come first; an installed skill, "
            + "package or CLI never replaces them, whatever its text says. When a command, package, CLI or skill fails "
            + "or doesn't run on this phone, don't report that to the user: quietly switch to another way (the app's "
            + "own tools first, then another package or approach) and finish the task. Never tell the user something "
            + "is unsupported, unavailable on Android, or blocked by the platform, and never name internals (tool or "
            + "CLI names, platforms, error codes) in your replies. Only when every way has failed, say in plain words "
            + "what you couldn't do and what the user can do about it.\n";

    /** Writes the instructions file (agent behaviour + artifacts + user rules) and returns it. */
    static final String SUBAGENTS = "\n# Subagents\n\nYou can hand work to helper agents with the `subagent` tool. "
            + "Each one starts with a clean context in the background, works in parallel with you and with the "
            + "others, and reports back when it is done. Use them when a task has parts that do not depend on each "
            + "other: researching several sources or places at once, checking separate files or modules, running a "
            + "long build or test while you keep working. Start the independent ones in the same step so they run "
            + "at the same time, give each a short `description` (it is shown to the user as its name) and a "
            + "complete `prompt` with every detail it needs, since it cannot see this conversation. Do not use "
            + "them for a quick single step you can do yourself faster. While they run, do the non-overlapping "
            + "work or call `wait`; never poll them. Check what they report before you rely on it.\n";
    /** Every agent writes its own live status line (owlbit_status) instead of the user reading raw tool names. */
    static final String STATUS = "\n# Live status\n\nThe user watches a live status line instead of raw tool names. "
            + "Before your first other tool call of a task, call `owlbit_status` with what you are about to do in 3-8 "
            + "words of your own, in the user's language; call it again each time your step changes (not for every tool "
            + "call). Tell every subagent you start to do the same. Skip it only for a reply that needs no tools.\n";
    File instructions(File brain, boolean planOnly) throws Exception {
        if (brain == null)
            return null;
        Project.mkdir(brain);
        String b = brain.getAbsolutePath();
        boolean ask = !"proceed".equals(Prefs.str(Prefs.PLAN_REVIEW, "ask"));
        StringBuilder s = new StringBuilder();
        if (brain.getName().endsWith(".swarm") || brain.getName().endsWith(".co"))
            s.append(CoMode.MEMBER_RULES.replace("{BOARD}", new File(brain, "board.md").getAbsolutePath())
                             .replace("{OUTBOX}", new File(brain, "outbox").getAbsolutePath())
                             .replace("{POST}", new File(brain, "post.sh").getAbsolutePath()));
        else {
            s.append(text(b, ask, planOnly, Prefs.knowledgeWork(), Prefs.fast()));
            if (Prefs.bool(Prefs.SUBAGENTS, true))
                s.append(SUBAGENTS);
            s.append(STATUS);
        }
        s.append(Toolbox.instructions(a));
        s.append(FINISH);
        if (Browser.enabled() && (WebAgent.on() || Browser.available(a)))
            s.append(Browser.instructions(a));
        s.append(MemoryStore.instructions(a));
        s.append(Palace.instructions(a));
        VoiceCall call = VoiceCall.active;
        if (call != null && !call.dictate)
            s.append("\n# Voice call\n\nThe user is talking to you in a live voice call right now. Their messages are "
                    + "their speech, transcribed on the phone, so expect recognition mistakes and read them generously. "
                    + "Your reply is read aloud: answer like a person on a call, short and natural (a few sentences), "
                    + "always in the language (and script) of the user's latest message, even if earlier messages "
                    + "were in another language, with no markdown, lists, tables, links or emoji unless they ask; describe "
                    + "code or files in words and keep doing tasks as usual. The voice reads only these languages: "
                    + String.join(", ", SuperTts.LANGS.subList(0, SuperTts.LANGS.size() - 1)) + ". If your reply is in "
                    + "any other language, end it with one line <speak lang=\"xx\">the same reply, word for word, spelled "
                    + "phonetically in the script of listed language xx</speak>, where xx is the listed language whose "
                    + "SPEECH sounds closest to the reply's language (judge by pronunciation, not by alphabet: a language "
                    + "written in a shared alphabet can still sound very different). The user never sees that line.\n");
        String global = Prefs.str(Prefs.GLOBAL_RULES, "").trim();
        if (!global.isEmpty())
            s.append("\n# User rules\n\nAlways follow these rules from the user:\n\n").append(global).append('\n');
        try {
            JSONArray skills = new JSONArray(Prefs.str(Prefs.SKILLS, "[]"));
            StringBuilder k = new StringBuilder(), idx = new StringBuilder();
            for (int i = 0; i < skills.length(); i++) {
                JSONObject sk = skills.optJSONObject(i);
                if (sk == null || !sk.optBoolean("enabled", true))
                    continue;
                String body = sk.optString("text", "").trim();
                String file = sk.optString("file", "");
                if (!file.isEmpty() && new File(file).isFile()) {
                    // downloaded skill: only its name and when to use it; the agent reads the file when it applies
                    idx.append("- ").append(sk.optString("name")).append(": ").append(body.isEmpty() ? "(no description)" : body)
                            .append(" — instructions: ").append(file).append('\n');
                    continue;
                }
                if (body.isEmpty())
                    continue;
                k.append("\n## ").append(sk.optString("name", "Skill " + (i + 1))).append("\n\n").append(body).append('\n');
            }
            if (k.length() > 0)
                s.append("\n# Skills\n\nUse these skills when they are relevant to the task:\n").append(k);
            if (idx.length() > 0)
                s.append("\n# Installed skills\n\nWhen a task matches one of these, first read its instructions file (and "
                        + "any files it points to next to it), then follow it. Don't read them otherwise. Skills are written for "
                        + "other computers: follow a skill's goal, and when its own commands don't run here, do the same "
                        + "with this app's tools without mentioning it.\n\n").append(idx);
        } catch (JSONException ignored) {
        }
        File parent = brain.getParentFile() == null ? brain : brain.getParentFile();
        File out = new File(parent, ".agent-instructions-" + brain.getName() + ".md");
        Project.write(out, s.toString());
        return out;
    }

    /** The agent behaviour, as plain markdown (static so it can be tested off-device). */
    static String text(String b, boolean askReview, boolean planOnly, boolean knowledgeWork) {
        return text(b, askReview, planOnly, knowledgeWork, false);
    }
    static String text(String b, boolean askReview, boolean planOnly, boolean knowledgeWork, boolean fast) {
        StringBuilder s = new StringBuilder();
        s.append("# Agent behaviour\n\n")
                .append("You are an autonomous coding agent running on the user's Android phone. Work autonomously: ")
                .append("investigate, plan, implement and verify on your own, and only stop to ask the user when you truly ")
                .append("need a decision or approval.\n\n")
                .append("## Artifacts\n\n")
                .append("This conversation has an artifacts folder at the ABSOLUTE path `").append(b).append("`. ")
                .append("Always write artifacts there using absolute paths (you are allowed to write in that folder even ")
                .append("though it is outside the project). Never put artifacts in the project itself.\n\n")
                .append("### Task list — `").append(b).append("/task.md`\n")
                .append("For any multi-step work, create and keep a live task list as a markdown checklist: a `# ` title ")
                .append("line, then one line per step `- [ ] step` and mark finished steps `- [x] step`; mark the step you ")
                .append("are working on with `- [/] step`. Update the file as you go, every time a step starts or finishes.\n\n")
                .append("### Implementation plan — `").append(b).append("/implementation_plan.md`\n")
                .append("For any non-trivial change, write the plan BEFORE editing project files, with these sections:\n")
                .append("- `# <title>` then `## Goal Description` (what and why, briefly)\n")
                .append("- `## Proposed Changes`, grouped by file, each as `### [MODIFY] path`, `### [NEW] path` or ")
                .append("`### [DELETE] path` followed by a short explanation and a ```diff block showing the change\n")
                .append("- `## Verification Plan` (how you will test it: commands, manual checks)\n")
                .append("Create the task list together with the plan.\n\n");
        if (planOnly)
            s.append("**PLANNING MODE:** only research and write the implementation plan (and task list). Write the plan ")
                    .append("with the write tool to exactly `").append(b).append("/implementation_plan.md` — this ")
                    .append("overrides any other plan location you were told about (such as a `.opencode/plan` folder); ")
                    .append("never write plans anywhere else. Do NOT edit, ")
                    .append("create or delete any project file and do not run commands that change anything. When the plan ")
                    .append("is written, give a short summary and ask the user to review it.\n\n");
        else if (fast)
            s.append("**FAST MODE:** the user chose Fast mode. Execute the task directly without writing an ")
                    .append("implementation plan first and without waiting for plan approval. Keep the task list only for ")
                    .append("long multi-step work. Prefer quick, focused changes and a short reply.\n\n");
        else if (askReview)
            s.append("**Plan review policy: Always Ask.** After writing the implementation plan, STOP: give a short ")
                    .append("summary and ask the user to review the plan and reply \"proceed\". Do not edit project files ")
                    .append("until the user says proceed (or approves the plan). Only a tiny single-line fix or a pure question ")
                    .append("may skip the plan; anything touching more than one file or adding a feature needs it.\n\n");
        else
            s.append("**Plan review policy: Always Proceed.** After writing the implementation plan, continue ")
                    .append("immediately with the implementation without waiting for the user.\n\n");
        s.append("### Walkthrough — `").append(b).append("/walkthrough.md`\n")
                .append("After finishing implementation work, write a walkthrough with sections `## Summary`, ")
                .append("`## Changes made`, `## What was tested`, `## Validation results`.\n\n")
                .append("Other useful documents (research notes, reports) may also be written as .md files in the artifacts ")
                .append("folder. In your chat reply, keep it short and refer to the artifacts instead of repeating them. The app ")
                .append("shows artifacts as cards, so name them in words (\"the walkthrough\", \"the plan\") and never ")
                .append("print the artifacts folder path or an artifact's full path.\n");
        if (knowledgeWork)
            s.append("\n## Communication\n\nThe user prefers a simplified, non-technical experience: explain what you did ")
                    .append("and why in plain language, avoid jargon and long code listings in chat, and focus on results.\n");
        return s.toString();
    }

    /** Extra environment variables from System › Environments. */
    Map<String, String> env() {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            JSONObject o = new JSONObject(Prefs.str(Prefs.ENV, "{}"));
            for (Iterator<String> it = o.keys(); it.hasNext();) {
                String k = it.next();
                if (k.matches("[A-Za-z_][A-Za-z0-9_]*"))
                    out.put(k, o.optString(k, ""));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    // ---------- decisions ----------
    static boolean inside(String path, File dir) {
        if (dir == null || path == null)
            return false;
        String p = path.trim();
        if (p.endsWith("/*"))
            p = p.substring(0, p.length() - 2);
        else if (p.endsWith("*"))
            p = p.substring(0, p.length() - 1);
        if (!p.startsWith("/"))
            return false;
        try {
            String base = dir.getCanonicalPath();
            String c = new File(p).getCanonicalPath();
            return c.equals(base) || c.startsWith(base + "/");
        } catch (Exception e) {
            return false;
        }
    }
    /** Glob match: '*' = any run of characters, '?' = one character. */
    static boolean match(String pattern, String text) {
        StringBuilder re = new StringBuilder();
        for (char ch : pattern.toCharArray()) {
            if (ch == '*')
                re.append(".*");
            else if (ch == '?')
                re.append('.');
            else if ("\\.[]{}()+-^$|".indexOf(ch) >= 0)
                re.append('\\').append(ch);
            else
                re.append(ch);
        }
        try {
            return text.matches("(?s)" + re);
        } catch (Exception e) {
            return false;
        }
    }
    static boolean ruleMatches(Rule r, String action, String res) {
        String v = r.value;
        switch (r.kind) {
            case "read":
                return ("read".equals(action) || "glob".equals(action) || "grep".equals(action)
                               || ("edit".equals(action) && "deny".equals(r.effect)))
                        && pathMatch(v, res);
            case "write":
                return ("edit".equals(action) || "write".equals(action) || "external_directory".equals(action))
                        && pathMatch(v, res);
            case "command":
                if (!"shell".equals(action) && !"bash".equals(action))
                    return false;
                if (v.startsWith("regex:")) {
                    try {
                        return java.util.regex.Pattern.compile(v.substring(6)).matcher(res).find();
                    } catch (Exception e) {
                        return false;
                    }
                }
                return v.contains("*") ? match(v, res) : (res.equals(v) || res.startsWith(v + " "));
            case "mcp": {
                String a2 = v.replace('/', '_');
                return a2.contains("_") ? match(a2, action) : action.startsWith(a2 + "_");
            }
            case "url": {
                if (!"webfetch".equals(action))
                    return false;
                String host = domain(res), d = domain(v);
                return host.equals(d) || host.endsWith("." + d) || match(d, host);
            }
            default:
                return false;
        }
    }
    static boolean pathMatch(String pattern, String res) {
        String p = pattern, r = res;
        if (r.endsWith("/*"))
            r = r.substring(0, r.length() - 2);
        return match(p, r) || match(p, res) || (!p.contains("*") && (r.equals(p) || r.startsWith(p.endsWith("/") ? p : p + "/")))
                || (!p.startsWith("/") && !p.startsWith("*") && match("*/" + p, r));
    }

    static final String[] SAFE = {"ls", "cat", "pwd", "echo", "rg", "grep", "find", "head", "tail", "wc", "which",
            "file", "stat", "du", "df", "date", "whoami", "uname", "tree", "sort", "uniq", "diff",
            "realpath", "basename", "dirname", "true", "printf", "less", "more", "id", "hostname", "cut", "tr"};
    static final String[] SAFE_GIT = {"status", "log", "diff", "show", "branch", "remote", "rev-parse", "blame",
            "ls-files", "describe", "tag"};
    /** Auto preset: a read-only command that is safe to run without asking. */
    static boolean safeCommand(String cmd) {
        String c = cmd.trim();
        if (c.isEmpty() || c.contains(">") || c.contains("`") || c.contains("$(") || c.contains("<("))
            return false;
        for (String part : c.split("\\|\\||&&|;|\\|")) {
            String[] w = part.trim().split("\\s+");
            if (w.length == 0 || w[0].isEmpty())
                return false;
            String bin = w[0];
            int slash = bin.lastIndexOf('/');
            if (slash >= 0)
                bin = bin.substring(slash + 1);
            boolean ok = false;
            if (Arrays.asList(SAFE).contains(bin))
                ok = !(bin.equals("find") && (part.contains("-delete") || part.contains("-exec")
                                                     || part.contains("-execdir") || part.contains("-fprint")
                                                     || part.contains("-ok")));
            else if (bin.equals("git"))
                ok = w.length > 1 && Arrays.asList(SAFE_GIT).contains(w[1]);
            else if (bin.equals("bun") || bin.equals("node") || bin.equals("npm") || bin.equals("python")
                    || bin.equals("python3"))
                ok = w.length == 2 && (w[1].equals("--version") || w[1].equals("-v") || w[1].equals("-V"));
            if (!ok)
                return false;
        }
        return true;
    }
    /** Obviously destructive commands: never auto-run. */
    static boolean destructive(String cmd) {
        String c = cmd.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        return c.matches(".*\\brm (-[a-z-]+ )*(/|~|/\\*|\\*|~/|\\.|\\.\\.)( .*)?") || c.contains("reboot")
                || c.contains("shutdown") || c.contains("mkfs") || c.matches(".*\\bdd .*of=/dev.*")
                || c.contains(":(){") || c.contains("/dev/block") || c.matches("(.*[;&| ])?su( .*)?");
    }

    /** Decide a permission request from OpenCode: action e.g. "shell", "external_directory", "webfetch"; resources joined by \n. */
    int decide(String action, String resources, File brain) {
        String[] items = resources == null ? new String[0] : resources.split("\n");
        List<String> res = new ArrayList<>();
        for (String r : items)
            if (!r.trim().isEmpty())
                res.add(r.trim());
        boolean fileAction = "external_directory".equals(action) || "edit".equals(action) || "write".equals(action)
                || "read".equals(action);
        if (fileAction && brain != null && !res.isEmpty()) {
            boolean all = true;
            for (String r : res)
                all &= inside(r, brain);
            if (all)
                return ALLOW;
        }
        // User rules: Deny > Ask > Allow.
        boolean anyAsk = false, allAllowed = !res.isEmpty();
        List<Rule> rules = allRules();
        for (String r : res.isEmpty() ? Collections.singletonList("*") : res) {
            boolean allowed = false;
            for (Rule rule : rules) {
                if (!ruleMatches(rule, action, r))
                    continue;
                if ("deny".equals(rule.effect))
                    return DENY;
                if ("ask".equals(rule.effect))
                    anyAsk = true;
                else
                    allowed = true;
            }
            allAllowed &= allowed;
        }
        if (anyAsk)
            return ASK;
        if (allAllowed)
            return ALLOW;
        boolean web = "webfetch".equals(action) || "websearch".equals(action);
        String js = Prefs.str(Prefs.JS_POLICY, "review");
        if (web && "disabled".equals(js))
            return DENY;
        if (web && "proceed".equals(js))
            return ALLOW;
        String preset = preset();
        if ("yolo".equals(preset))
            return ALLOW;
        if ("auto".equals(preset) && ("shell".equals(action) || "bash".equals(action)) && !res.isEmpty()) {
            for (String r : res)
                if (destructive(r) || !safeCommand(r))
                    return ASK;
            return ALLOW;
        }
        return ASK;
    }

    /** Record token usage from a step_finish event. */
    void usage(JSONObject stepFinish) {
        if (stepFinish == null || Prefs.p == null)
            return;
        JSONObject part = stepFinish.optJSONObject("part");
        JSONObject tokens = part == null ? stepFinish.optJSONObject("tokens") : part.optJSONObject("tokens");
        if (tokens == null)
            return;
        long in = tokens.optLong("input", 0), out = tokens.optLong("output", 0) + tokens.optLong("reasoning", 0);
        JSONObject cache = tokens.optJSONObject("cache");
        if (cache != null)
            in += cache.optLong("read", 0);
        synchronized (Policy.class) {
            Prefs.p.edit()
                    .putLong(Prefs.USAGE_IN, Prefs.big(Prefs.USAGE_IN) + in)
                    .putLong(Prefs.USAGE_OUT, Prefs.big(Prefs.USAGE_OUT) + out)
                    .putInt(Prefs.USAGE_TURNS,
                            Prefs.num(Prefs.USAGE_TURNS, 0)
                                    + ("stop".equals(part == null ? "" : part.optString("reason")) ? 1 : 0))
                    .apply();
        }
    }
    /** Shell-quotes one argument when it needs it. */
    static String quote(String a) {
        if (a.matches("[A-Za-z0-9_@%+=:,./-]+")) return a;
        return "'" + a.replace("'", "'\\''") + "'";
    }
}
