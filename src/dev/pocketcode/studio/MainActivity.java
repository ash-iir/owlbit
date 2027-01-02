package dev.pocketcode.studio;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.*;
import android.content.*;
import android.content.ClipboardManager;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.*;
import android.speech.RecognizerIntent;
import android.text.*;
import android.text.style.*;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import java.util.*;
import java.util.regex.*;
import java.io.*;
import java.net.URI;
import org.json.*;

/**
 * App shell: Home (Automations, Plugins, Projects with nested conversations, standalone
 * Conversations, floating composer) and the Conversation screen (breadcrumb header, stream with Worked groups,
 * artifact cards, in-stream approvals, composer with model + permission preset chips) plus the Overview sheet.
 */
public final class MainActivity extends Workspace {
    static final int HOME = 4;
    static final int SPEECH = 31, ATTACH = 32;
    /** Standalone conversations live in this hidden project (Project.valid() rejects a leading dot). */
    static final String SCRATCH = "_scratch";
    static final String PROCEED = "Proceed with the implementation plan.";

    final Engine.Settings settings = new Engine.Settings();
    /** The open window, for the agent's app tools (AppTools) that act on it. */
    static volatile MainActivity live;
    Policy policy;
    Artifacts artifacts;

    LinearLayout root, activity, header, stream;
    ScrollView chatScroll;
    EditText composer;
    String draft = "", attachment = "", session = "", diagnostic = "", chatName = "", consent = "";
    JSONArray messages = new JSONArray();
    boolean plan, running, resumed;
    String runKey = "";
    int returnTab = HOME;
    final List<String> queued = new ArrayList<>();
    /** Steered messages the running turn could not take: already shown as bubbles, sent next without a new one. */
    final List<String> unsent = new ArrayList<>();
    String unsentNow;
    final List<String> mentions = new ArrayList<>();
    final List<File> uploads = new ArrayList<>();
    final Set<String> sessionAllow = new HashSet<>();
    String[] pendingRun;
    Approval approval;
    TextView thinking;
    String thinkingText = "Thinking…";
    String liveProgress = "";
    /** A tapped notification's conversation that must wait for the current job ({project, chat}), or null. */
    String[] pendingOpen;
    /** Non-empty while that conversation waits behind a non-run job: the Conversation tab shows "Loading…". */
    String openingNote = "";
    /** True while the boot job only starts the engine: opening a conversation from its files is safe then. */
    volatile boolean engineStarting;
    long lastBack;
    static final String UI_TAB = "ui.tab", UI_PROJECT = "ui.project", UI_CHAT = "ui.chat";

    static final class Approval {
        String title, details, action;
        java.util.concurrent.CompletableFuture<Boolean> answer;
        /** For OpenCode forms (question tool, web search provider…): the form event; result = the user's answer. */
        JSONObject form, result;
        String summary = "";
    }

    // ------------------------------------------------------------------ runs, one per conversation
    /**
     * One live run of one conversation: a chat turn, a compaction or a Co mode run. Conversations run side by side,
     * each run with its own engine (its own process tree, Stop, approvals and steering). While its conversation is on
     * screen, the conversation's state lives in the activity's fields (messages, session…) exactly as before; when the
     * user opens another conversation that state is kept here ({@link #stashShown}) and comes back when the
     * conversation is opened again ({@link #restoreShown}), so every chat shows its own live state.
     */
    static final class ChatRun {
        /** A save of this run's conversation is already scheduled (see {@link MainActivity#autosave}). */
        boolean savePending;
        final String kind, project, chat, key;
        final Project proj;
        volatile Engine engine;
        /** Its conversation's preset, whatever chat is on screen. */
        final Policy policy;
        /** The model it was started with (changing the model elsewhere doesn't change a running turn). */
        final Engine.Settings settings = new Engine.Settings();
        File brain;
        volatile boolean steerable;
        /** Started by an automation: automations run one at a time among themselves. */
        boolean automation;
        /** For the foreground notification: "Responding…" / "Co mode", what it is about, and its live progress. */
        String title = "Responding\u2026", name = "", status = "";
        /** The agent's own status line (status tool); wins over tool-derived progress until it writes a new one. */
        volatile String said = "";
        /** Actions waiting for this run to end (afterRun / afterStop): they run then, while its chat is on screen. */
        final List<Runnable> after = new ArrayList<>();
        /** Tools still running: part id → {tool, target, output, start}; drawn again when the chat comes back. */
        final Map<String, Object[]> tools = new LinkedHashMap<>();
        /** Background subagents this run started: child session → its record (sid, desc, agent, status, t0…). */
        final Map<String, JSONObject> subs = new LinkedHashMap<>();
        // the conversation's state while it is not on screen
        JSONArray messages = new JSONArray();
        String session = "", chatTitle = "", chatAutomation = "", preset = "", thinkingText = "Thinking\u2026",
                liveProgress = "";
        long ctxTokens;
        boolean coSticky, chatPinned;
        final List<String> queued = new ArrayList<>(), unsent = new ArrayList<>();
        final Set<String> sessionAllow = new HashSet<>();
        Artifacts artifacts;
        Approval approval;
        ChatRun(String kind, Project proj, String chat, Policy base, Engine.Settings s) {
            this.kind = kind;
            this.proj = proj;
            this.project = proj.root.getName();
            this.chat = chat;
            this.key = MainActivity.key(project, chat);
            policy = new Policy(base.a);
            settings.provider = s.provider;
            settings.model = s.model;
            settings.url = s.url;
            settings.key = s.key;
            settings.effort = s.effort;
        }
    }
    /** Every live run by conversation key (main thread only). */
    final Map<String, ChatRun> runs = new LinkedHashMap<>();
    /** The live run of the conversation on screen, or null ({@link #running} mirrors it). */
    ChatRun shownRun;
    /** Live automation runs in this window (read by HeadlessRunner from its own thread). */
    static volatile int appAutomations;
    final java.util.concurrent.ExecutorService runPool = java.util.concurrent.Executors.newCachedThreadPool();

    boolean shown(ChatRun r) {
        return r != null && r == shownRun;
    }
    /** An automation run is live in this window (automations run one at a time among themselves). */
    boolean automationRunning() {
        for (ChatRun r : runs.values())
            if (r.automation)
                return true;
        return false;
    }
    /** The conversation the agent's own tools act on: the one on screen when it runs, else the only live one. */
    String toolChatKey() {
        if (shownRun != null)
            return shownRun.key;
        if (runs.size() == 1)
            return runs.values().iterator().next().key;
        return project == null || chatName.isEmpty() ? "" : key(project.root.getName(), chatName);
    }
    /** The open conversation's state goes into its live run (when it has one) before another conversation is shown. */
    void stashShown() {
        ChatRun r = shownRun;
        shownRun = null;
        running = false;
        runKey = "";
        if (r == null)
            return;
        r.messages = messages;
        r.session = session;
        r.ctxTokens = ctxTokens;
        r.chatTitle = chatTitle;
        r.chatAutomation = chatAutomation;
        r.coSticky = coSticky;
        r.chatPinned = chatPinned;
        r.preset = policy.override;
        r.queued.clear();
        r.queued.addAll(queued);
        r.unsent.clear();
        r.unsent.addAll(unsent);
        r.sessionAllow.clear();
        r.sessionAllow.addAll(sessionAllow);
        if (artifacts != null)
            r.artifacts = artifacts;
        r.thinkingText = thinkingText;
        r.liveProgress = liveProgress;
        r.approval = approval;
        approval = null;
        clearLive();
    }
    /** Shows a live run's conversation from the state it keeps (newer than its file). */
    void restoreShown(ChatRun r) {
        messages = r.messages;
        session = r.session;
        ctxTokens = r.ctxTokens;
        chatTitle = r.chatTitle;
        chatAutomation = r.chatAutomation;
        coSticky = r.coSticky;
        chatPinned = r.chatPinned;
        policy.override = r.preset;
        chatName = r.chat;
        scope();
        queued.clear();
        queued.addAll(r.queued);
        unsent.clear();
        unsent.addAll(r.unsent);
        sessionAllow.clear();
        sessionAllow.addAll(r.sessionAllow);
        if (r.artifacts == null) {
            Artifacts made = new Artifacts(this, Artifacts.brain(chats(), chatName));
            made.onCommentsChanged = this::render;
            r.artifacts = made;
        }
        artifacts = r.artifacts;
        thinkingText = r.thinkingText;
        liveProgress = r.liveProgress;
        approval = r.approval;
        r.approval = null;
        shownRun = r;
        running = true;
        runKey = r.key;
    }
    /** A new run of the conversation on screen. */
    ChatRun beginRun(String kind) {
        if (chatName.isEmpty())
            chatName = System.currentTimeMillis() + ".json";
        scope();
        ChatRun r = new ChatRun(kind, project, chatName, policy, settings);
        r.preset = policy.override;
        r.policy.override = policy.override;
        r.artifacts = artifacts;
        runs.put(r.key, r);
        shownRun = r;
        running = true;
        runKey = r.key;
        lastRunProject = r.project;
        lastRunChat = r.chat;
        return r;
    }
    /** Set while an automation's prompt is submitted on screen: the run it starts is that automation's. */
    boolean autoStarting;
    /** The conversation's title for a line of text ("New conversation" when it has none yet). */
    String chatTitleOf(String proj, String chat) {
        ChatRun r = runs.get(key(proj, chat));
        String t = r == null ? "" : titleOf(r);
        if (t.isEmpty())
            t = meta(new File(new File(new File(projects, proj), "chats"), chat)).title;
        return t == null || t.isEmpty() ? "New conversation" : t;
    }
    /** That conversation is a Co mode one (its follow-ups start a team). */
    boolean chatIsCo(String proj, String chat) {
        if (project != null && project.root.getName().equals(proj) && chatName.equals(chat))
            return coSticky;
        ChatRun r = runs.get(key(proj, chat));
        if (r != null)
            return shown(r) ? coSticky : r.coSticky;
        try {
            File f = Project.child(new File(new File(projects, proj), "chats"), chat);
            return f.isFile() && new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"))
                    .optBoolean("co", false);
        } catch (Exception e) {
            return false;
        }
    }
    /** This run is an automation's (one at a time among themselves, see drainAutomationsNow). */
    void markAutomation(ChatRun r) {
        if (!r.automation) {
            r.automation = true;
            appAutomations++;
        }
    }
    /** The run is over: its chat is no longer live, its engine is closed and the notification follows. */
    void endRun(ChatRun r) {
        settleSubagents(r);
        if (runs.get(r.key) == r)
            runs.remove(r.key);
        boolean wasShown = shown(r);
        if (wasShown) {
            shownRun = null;
            running = false;
            runKey = "";
        }
        if (r.automation)
            appAutomations = Math.max(0, appAutomations - 1);
        Engine e = r.engine;
        if (e != null && e != engine)
            e.close();
        if (runs.isEmpty())
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        serviceEnd();
        if (!r.after.isEmpty()) {
            List<Runnable> next = new ArrayList<>(r.after);
            r.after.clear();
            if (wasShown) // they act on the chat on screen: only while it still is
                getWindow().getDecorView().post(() -> {
                    if (project != null && key(project.root.getName(), chatName).equals(r.key))
                        for (Runnable fn : next) fn.run();
                });
        }
    }
    /** Stops one run (its own process tree only). */
    void stopRun(ChatRun r) {
        if (r == null)
            return;
        CoMode co = CoMode.current;
        if ("co".equals(r.kind) && co != null && co.live && co.chatKey.equals(r.key)) {
            stopCo();
            return;
        }
        Engine e = r.engine;
        if (e != null)
            e.cancel();
        stopSubagents(r);
        think(r, "Stopping\u2026");
    }
    void stopAllRuns() {
        for (ChatRun r : new ArrayList<>(runs.values()))
            stopRun(r);
    }
    JSONArray msgs(ChatRun r) {
        return shown(r) ? messages : r.messages;
    }
    static void recordInto(JSONArray msgs, String role, String text, long t0, long t1) {
        try {
            JSONObject m = new JSONObject().put("role", role).put("text", text).put("t", System.currentTimeMillis());
            if (role.equals("tool") && t0 > 0)
                m.put("t0", t0).put("t1", t1);
            msgs.put(m);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
    /** Records into the run's conversation (no bubble). */
    void rec(ChatRun r, String role, String text) {
        if (shown(r))
            record(role, text);
        else
            recordInto(r.messages, role, text, 0, 0);
        autosave(r);
    }
    /** Adds to the run's conversation: a live bubble when it is on screen. */
    void put(ChatRun r, String role, String text) {
        if (shown(r))
            append(role, text);
        else
            recordInto(r.messages, role, text, 0, 0);
        autosave(r);
    }
    void putTool(ChatRun r, String desc, long t0, long t1) {
        if (shown(r)) {
            toolT0 = t0;
            toolT1 = t1;
            append("tool", desc);
            toolT0 = toolT1 = 0;
        } else
            recordInto(r.messages, "tool", desc, t0, t1);
        autosave(r);
    }
    /**
     * Writes a running conversation to its file a moment after it changes, so what the agent already said and did
     * is still there when the app is killed or updated mid-turn (the turn then resumes after it).
     */
    void autosave(ChatRun r) {
        if (r == null || r.savePending)
            return;
        r.savePending = true;
        ui.postDelayed(() -> {
            r.savePending = false;
            if (runs.get(r.key) == r)
                saveRun(r);
        }, 1500);
    }
    String sess(ChatRun r) {
        return shown(r) ? session : r.session;
    }
    void sess(ChatRun r, String id) {
        if (shown(r))
            session = id;
        else
            r.session = id;
    }
    void ctx(ChatRun r, long used) {
        if (shown(r)) {
            ctxTokens = used;
            if (ctxView != null)
                ctxView.refresh();
        } else
            r.ctxTokens = used;
    }
    String titleOf(ChatRun r) {
        return shown(r) ? chatTitle : r.chatTitle;
    }
    List<String> queueOf(ChatRun r) {
        return shown(r) ? queued : r.queued;
    }
    /** The run's thinking line (on screen when its chat is) and the notification. */
    void think(ChatRun r, String text) {
        if (shown(r)) {
            setThinking(text);
            return;
        }
        r.thinkingText = text;
        r.status = r.liveProgress.isEmpty() ? text : r.liveProgress;
        if (!"co".equals(r.kind))
            serviceUpdate();
    }
    void progress(ChatRun r, String line) {
        if (shown(r))
            liveProgress = line;
        else
            r.liveProgress = line;
    }
    void liveToolOf(ChatRun r, String id, String tool, String target, String out, long start) {
        if (id.isEmpty())
            return;
        r.tools.put(id, new Object[] {tool, target, out, start});
        if (shown(r))
            liveTool(id, tool, target, out, start);
    }
    void doneToolOf(ChatRun r, String id) {
        r.tools.remove(id);
        if (shown(r))
            doneTool(id);
    }
    // ------------------------------------------------------------------ subagents (Agy-style background helpers)
    /** Subagent cards on screen: child session → redraw its status line. */
    final Map<String, Runnable> subCards = new HashMap<>();
    LinearLayout subSlot;
    boolean subTicking;
    final Runnable subTicker = new Runnable() {
        @Override
        public void run() {
            boolean any = false;
            for (Runnable f : new ArrayList<>(subCards.values())) f.run();
            ChatRun r = shownRun;
            if (r != null)
                for (JSONObject x : r.subs.values())
                    if ("running".equals(x.optString("status"))) any = true;
            if (!any) {
                subTicking = false;
                return;
            }
            ui.postDelayed(this, 1000);
        }
    };
    /** The line an agent wrote with its status tool (owlbit_status), or null for any other tool call. */
    static String agentStatus(String tool, JSONObject in) {
        if (in == null || !(tool.equals("owlbit_status") || tool.equals("status") || tool.endsWith("_owlbit_status")))
            return null;
        String s = in.optString("status", "").trim().replaceAll("\\s+", " ");
        if (s.isEmpty()) return null;
        return s.length() > 90 ? s.substring(0, 89) + "\u2026" : s;
    }
    static void jput(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (JSONException ignored) {
        }
    }
    /** A `subagent` tool call of this run: becomes (or wakes) its card. False when it is not one to show. */
    boolean subagentCall(ChatRun r, JSONObject part) {
        JSONObject st = part.optJSONObject("state");
        if (st == null || !st.optString("error").isEmpty())
            return false;
        JSONObject in = st.optJSONObject("input");
        JSONObject md = st.optJSONObject("metadata");
        JSONObject inner = md == null ? null : md.optJSONObject("metadata");
        String sid = inner == null ? "" : inner.optString("sessionID");
        if (sid.isEmpty() && in != null)
            sid = in.optString("sessionID");
        if (sid.isEmpty()) {
            Matcher m = Pattern.compile("sessionID: (ses_[A-Za-z0-9]+)").matcher(st.optString("output"));
            if (m.find())
                sid = m.group(1);
        }
        if (sid.isEmpty())
            return false;
        String child = sid;
        String desc = redact(r, in == null ? "" : in.optString("description", "")).trim();
        String agent = in == null ? "" : in.optString("agent", "");
        JSONObject tm = st.optJSONObject("time");
        long t0 = tm == null ? System.currentTimeMillis() : tm.optLong("start", System.currentTimeMillis());
        runOnUiThread(() -> subStarted(r, child, desc, agent, t0));
        return true;
    }
    /** The conversation's message for one subagent (role "subagent", its record as JSON text). */
    JSONObject subMessage(ChatRun r, String sid) {
        JSONArray ms = msgs(r);
        for (int i = ms.length() - 1; i >= 0; i--) {
            JSONObject m = ms.optJSONObject(i);
            if (m == null || !"subagent".equals(m.optString("role")))
                continue;
            try {
                if (sid.equals(new JSONObject(m.optString("text")).optString("sid")))
                    return m;
            } catch (JSONException ignored) {
            }
        }
        return null;
    }
    void subStarted(ChatRun r, String sid, String desc, String agent, long t0) {
        JSONObject x = r.subs.get(sid);
        if (x == null) {
            JSONObject m = subMessage(r, sid); // a follow-up to a helper from an earlier turn
            try {
                x = m != null ? new JSONObject(m.optString("text")) : new JSONObject();
            } catch (JSONException e) {
                x = new JSONObject();
            }
            jput(x, "sid", sid);
            jput(x, "dir", r.proj.stage.getAbsolutePath());
            if (!desc.isEmpty() || !x.has("desc"))
                jput(x, "desc", desc.isEmpty() ? "Helper" : desc);
            if (!agent.isEmpty())
                jput(x, "agent", agent);
            r.subs.put(sid, x);
            if (m == null) {
                jput(x, "status", "running");
                jput(x, "t0", t0);
                put(r, "subagent", x.toString());
                subTick(r);
                if (shown(r))
                    fillSubSlot();
                return;
            }
        }
        subUpdate(r, sid, y -> {
            jput(y, "status", "running");
            jput(y, "t0", t0);
            y.remove("t1");
        });
    }
    /** OpenCode's job update for a subagent: running, completed, error or cancelled. */
    void subJob(ChatRun r, JSONObject info) {
        String sid = info.optString("childSessionID", info.optString("id"));
        if (sid.isEmpty())
            return;
        if (!r.subs.containsKey(sid))
            subStarted(r, sid, redact(r, info.optString("description", info.optString("title", ""))),
                    info.optString("agent", ""), info.optJSONObject("time") == null ? System.currentTimeMillis()
                            : info.optJSONObject("time").optLong("started", System.currentTimeMillis()));
        String status = info.optString("status", "running");
        JSONObject tm = info.optJSONObject("time");
        subUpdate(r, sid, x -> {
            jput(x, "status", status.equals("completed") ? "done" : status.equals("error") ? "failed"
                    : status.equals("cancelled") ? "stopped" : "running");
            if (!status.equals("running"))
                jput(x, "t1", tm == null ? System.currentTimeMillis() : tm.optLong("completed", System.currentTimeMillis()));
            if (!info.optString("agent").isEmpty())
                jput(x, "agent", info.optString("agent"));
        });
    }
    void subUpdate(ChatRun r, String sid, java.util.function.Consumer<JSONObject> change) {
        JSONObject x = r.subs.get(sid);
        if (x == null)
            return;
        change.accept(x);
        JSONObject m = subMessage(r, sid);
        if (m != null)
            jput(m, "text", x.toString());
        if (shown(r)) {
            Runnable f = subCards.get(sid);
            if (f != null)
                f.run();
            fillSubSlot();
        }
        subTick(r);
    }
    void subTick(ChatRun r) {
        if (shown(r) && !subTicking) {
            subTicking = true;
            ui.postDelayed(subTicker, 1000);
        }
    }
    /** The run ended: its helpers delivered (the turn waits for them) or were stopped with it. */
    void settleSubagents(ChatRun r) {
        if (r.subs.isEmpty())
            return;
        boolean stopped = r.engine != null && r.engine.isCancelled();
        for (String sid : new ArrayList<>(r.subs.keySet()))
            if ("running".equals(r.subs.get(sid).optString("status")))
                subUpdate(r, sid, x -> {
                    jput(x, "status", stopped ? "stopped" : "done");
                    jput(x, "t1", System.currentTimeMillis());
                });
        if (shown(r))
            ui.post(this::fillSubSlot);
    }
    void stopSubagents(ChatRun r) {
        List<String> live = new ArrayList<>();
        for (Map.Entry<String, JSONObject> e : r.subs.entrySet())
            if ("running".equals(e.getValue().optString("status")))
                live.add(e.getKey());
        if (live.isEmpty())
            return;
        File dir = r.proj.stage;
        new Thread(() -> {
            for (String sid : live) Engine.stopSession(dir, sid);
        }, "owl-substop").start();
    }
    /** The live record of a subagent in any running conversation, or null when none of them has it. */
    JSONObject liveSub(String sid) {
        for (ChatRun r : runs.values()) {
            JSONObject x = r.subs.get(sid);
            if (x != null)
                return x;
        }
        return null;
    }
    ChatRun runOfSub(String sid) {
        for (ChatRun r : runs.values())
            if (r.subs.containsKey(sid))
                return r;
        return null;
    }
    String subLine(JSONObject x) {
        String st = x.optString("status", "running");
        long t0 = x.optLong("t0", 0), t1 = x.optLong("t1", 0);
        String took = t0 > 0 ? duration(Math.max(0, (t1 > 0 ? t1 : System.currentTimeMillis()) - t0)) : "";
        if (st.equals("running")) {
            String step = x.optString("step", "");
            return "Working" + (took.isEmpty() ? "" : " · " + took) + (step.isEmpty() ? "" : " · " + step);
        }
        String word = st.equals("done") ? "Done" : st.equals("failed") ? "Failed" : "Stopped";
        return word + (took.isEmpty() ? "" : " · " + took);
    }
    static int subColor(String status) {
        return status.equals("running") ? BLUE : status.equals("done") ? GREEN : status.equals("failed") ? RED : DIM;
    }
    /** Its record now: the live one, else the saved one (a helper still "running" from a closed app stopped). */
    JSONObject subNow(String sid, JSONObject saved) {
        JSONObject x = liveSub(sid);
        if (x != null)
            return x;
        if (!"running".equals(saved.optString("status")))
            return saved;
        JSONObject y;
        try {
            y = new JSONObject(saved.toString());
        } catch (JSONException e) {
            y = new JSONObject();
        }
        jput(y, "status", "stopped");
        return y;
    }
    /** One subagent in the conversation: "Started ‹name›", what it does right now, tap for its own conversation. */
    View subCard(String json) {
        JSONObject saved;
        try {
            saved = new JSONObject(json);
        } catch (JSONException e) {
            return new View(this);
        }
        String sid = saved.optString("sid");
        LinearLayout card = row();
        card.setBackground(bg(0xff0e0e11, 14, LINE));
        pad(card, 12, 10);
        CoMode.Dot dot = new CoMode.Dot(this, BLUE, true);
        card.addView(dot, lp(14, 14));
        gap(card, 10);
        LinearLayout text = col();
        LinearLayout top = row();
        TextView verb = label("Started", ts(13.5f), muted());
        top.addView(verb);
        gap(top, 5);
        TextView name = label(saved.optString("desc", "Helper"), ts(13.5f), TEXT);
        name.setTypeface(medium());
        oneLine(name);
        top.addView(name, weight(0, W));
        text.addView(top);
        TextView line = label("", ts(12.5f), MUTED);
        oneLine(line);
        text.addView(line, margin(F, W, 0, 2, 0, 0));
        card.addView(text, weight(0, W));
        gap(card, 8);
        card.addView(ag("right", DIM, 16), lp(18, 36));
        Runnable draw = () -> {
            JSONObject x = subNow(sid, saved);
            String st = x.optString("status", "running");
            dot.set(subColor(st), st.equals("running"));
            verb.setText(st.equals("running") ? "Subagent" : st.equals("done") ? "Finished" : st.equals("failed") ? "Failed" : "Stopped");
            name.setText(x.optString("desc", "Helper"));
            String agent = x.optString("agent", "");
            String l = subLine(x);
            line.setText(agent.isEmpty() ? l : capitalize(agent) + " · " + l);
            line.setTextColor(st.equals("failed") ? RED : MUTED);
        };
        draw.run();
        subCards.put(sid, draw);
        press(card, 0, 14, 0, () -> openSubagent(sid, saved.optString("dir", project == null ? "" : project.stage.getAbsolutePath()),
                saved.optString("desc", "Helper")));
        return card;
    }
    /** Above the composer while helpers work: "2 subagents working", tap to see them. */
    void fillSubSlot() {
        if (subSlot == null)
            return;
        subSlot.removeAllViews();
        ChatRun r = shownRun;
        if (r == null || tab != AGENT)
            return;
        List<JSONObject> live = new ArrayList<>();
        for (JSONObject x : r.subs.values())
            if ("running".equals(x.optString("status")))
                live.add(x);
        if (live.isEmpty())
            return;
        LinearLayout pill = row();
        pill.setBackground(bg(0xff101014, 14, LINE));
        pad(pill, 12, 0);
        pill.addView(new CoMode.Dot(this, BLUE, true), lp(14, 14));
        gap(pill, 8);
        TextView t = label(live.size() == 1 ? "1 subagent working" : live.size() + " subagents working", ts(13.5f), TEXT);
        pill.addView(t);
        gap(pill, 6);
        TextView what = label(live.size() == 1 ? live.get(0).optString("desc", "") : "", ts(12.5f), MUTED);
        oneLine(what);
        pill.addView(what, weight(0, W));
        gap(pill, 8);
        pill.addView(label("Open", ts(13), LINK));
        press(pill, 0, 14, 0, () -> {
            if (live.size() == 1) {
                JSONObject x = live.get(0);
                openSubagent(x.optString("sid"), x.optString("dir"), x.optString("desc", "Helper"));
                return;
            }
            subList(r);
        });
        subSlot.addView(pill, margin(F, 38, 0, 0, 0, 6));
    }
    /** Every subagent of a run, working ones first (like Antigravity's Subagents sheet). */
    void subList(ChatRun r) {
        LinearLayout list = col();
        Dialog[] box = {null};
        List<JSONObject> all = new ArrayList<>(r.subs.values());
        for (int pass = 0; pass < 2; pass++) {
            boolean working = pass == 0;
            List<JSONObject> part = new ArrayList<>();
            for (JSONObject x : all)
                if ("running".equals(x.optString("status")) == working)
                    part.add(x);
            if (part.isEmpty())
                continue;
            list.addView(caps(working ? "Working" : "Earlier"), margin(F, W, 4, pass == 0 ? 0 : 14, 0, 6));
            for (JSONObject x : part) {
                LinearLayout h = row();
                pad(h, 10, 0);
                h.setMinimumHeight(dp(54));
                String st = x.optString("status", "running");
                h.addView(new CoMode.Dot(this, subColor(st), st.equals("running")), lp(14, 14));
                gap(h, 12);
                LinearLayout c = col();
                TextView n = label(x.optString("desc", "Helper"), ts(14.5f), TEXT);
                n.setTypeface(medium());
                oneLine(n);
                c.addView(n);
                TextView l = label(subLine(x), ts(12.5f), MUTED);
                oneLine(l);
                c.addView(l);
                h.addView(c, weight(0, W));
                h.addView(ag("right", DIM, 16), lp(20, 40));
                press(h, 0, 12, 0, () -> {
                    if (box[0] != null) box[0].dismiss();
                    openSubagent(x.optString("sid"), x.optString("dir"), x.optString("desc", "Helper"));
                });
                list.addView(h);
            }
        }
        box[0] = sheet("Subagents", list);
        box[0].show();
    }
    /** A subagent's own conversation, drawn like a chat, live while it works, with Stop. */
    void openSubagent(String sid, String dirPath, String desc) {
        Page pg = page(null, null);
        pg.content.setPadding(dp(16), dp(14), dp(16), dp(24));
        LinearLayout head = row();
        LinearLayout badge = row();
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(bg(0xff17223a, 12, 0));
        badge.addView(ag("fork", LINK, 18), lp(20, 20));
        head.addView(badge, lp(38, 38));
        gap(head, 12);
        LinearLayout titles = col();
        TextView title = label(desc, ts(17), TEXT);
        title.setTypeface(medium());
        title.setMaxLines(2);
        titles.addView(title);
        LinearLayout meta = row();
        CoMode.Dot dot = new CoMode.Dot(this, BLUE, true);
        meta.addView(dot, lp(12, 12));
        gap(meta, 6);
        TextView status = label("", ts(12.5f), MUTED);
        oneLine(status);
        meta.addView(status, weight(0, W));
        titles.addView(meta, margin(F, 20, 0, 2, 0, 0));
        head.addView(titles, weight(0, W));
        gap(head, 8);
        TextView stop = label("Stop", ts(13), RED);
        stop.setGravity(Gravity.CENTER);
        stop.setBackground(bg(0x22ff5a5a, 16, 0x55ff5a5a));
        pad(stop, 14, 0);
        head.addView(stop, lp(W, 32));
        pg.content.addView(head, lp(F, W));
        gap(pg.content, 14);
        line(pg.content);
        gap(pg.content, 10);
        LinearLayout list = col();
        pg.content.addView(list, lp(F, W));
        LinearLayout working = row();
        working.addView(new CoMode.Dot(this, BLUE, true), lp(12, 12));
        gap(working, 8);
        TextView workLine = label("Working\u2026", ts(13), MUTED);
        oneLine(workLine);
        working.addView(workLine, weight(0, W));
        pg.content.addView(working, margin(F, 28, 2, 8, 0, 0));
        ScrollView sc = pg.content.getParent() instanceof ScrollView ? (ScrollView) pg.content.getParent() : null;
        File dir = new File(dirPath.isEmpty() && project != null ? project.stage.getAbsolutePath() : dirPath);
        boolean[] open = {true};
        String[] sig = {""};
        press(stop, 0, 16, 0, () -> {
            ChatRun r = runOfSub(sid);
            new Thread(() -> Engine.stopSession(dir, sid), "owl-substop").start();
            if (r != null)
                subUpdate(r, sid, y -> {
                    jput(y, "status", "stopped");
                    jput(y, "t1", System.currentTimeMillis());
                });
        });
        Runnable[] load = {null};
        load[0] = () -> new Thread(() -> {
            JSONArray data = Engine.sessionMessages(dir, sid);
            runOnUiThread(() -> {
                if (!open[0])
                    return;
                JSONObject x = liveSub(sid);
                String st = x == null ? "" : x.optString("status", "");
                boolean live = st.equals("running");
                String agent = x == null ? "" : x.optString("agent", "");
                status.setText(x == null ? "Subagent" : (agent.isEmpty() ? "" : capitalize(agent) + " subagent · ") + subLine(x));
                dot.set(subColor(st.isEmpty() ? "done" : st), live);
                dot.setVisibility(x == null ? View.GONE : View.VISIBLE);
                stop.setVisibility(live ? View.VISIBLE : View.GONE);
                working.setVisibility(live ? View.VISIBLE : View.GONE);
                String step = x == null ? "" : x.optString("step", "");
                workLine.setText(step.isEmpty() ? "Working\u2026" : step);
                if (data == null) {
                    if (sig[0].isEmpty()) {
                        list.removeAllViews();
                        list.addView(label("Its conversation can\u2019t be read right now. It shows up here while the "
                                + "agent is running.", ts(13.5f), MUTED));
                    }
                } else {
                    String now = data.length() + ":" + data.toString().length();
                    if (!now.equals(sig[0])) {
                        boolean atEnd = sc == null || sc.getChildAt(0) == null
                                || sc.getScrollY() + sc.getHeight() >= sc.getChildAt(0).getHeight() - dp(80);
                        sig[0] = now;
                        subTranscript(list, data, live);
                        if (atEnd && sc != null)
                            sc.post(() -> sc.fullScroll(View.FOCUS_DOWN));
                    }
                }
                if (live)
                    ui.postDelayed(load[0], 1500);
            });
        }, "owl-subread").start();
        load[0].run();
        pg.dialog.setOnDismissListener(d -> open[0] = false);
        pg.dialog.show();
    }
    /** The conversation (OpenCode v2 messages, newest first) in the chat's own look: task bubble, thoughts, a
     *  collapsible "Worked for" group of its steps, and its answers with their code blocks. */
    void subTranscript(LinearLayout list, JSONArray data, boolean live) {
        list.removeAllViews();
        LinearLayout[] body = {null};
        TextView[] label = {null};
        long[] span = {0, 0};
        int[] steps = {0};
        Runnable close = () -> {
            if (label[0] != null) {
                long spent = span[1] > span[0] ? span[1] - span[0] : 0;
                label[0].setText(spent >= 1000 ? "Worked for " + duration(spent)
                        : "Worked · " + steps[0] + (steps[0] == 1 ? " step" : " steps"));
            }
            body[0] = null;
            label[0] = null;
            steps[0] = 0;
        };
        for (int i = data.length() - 1; i >= 0; i--) {
            JSONObject m = data.optJSONObject(i);
            if (m == null)
                continue;
            String type = m.optString("type");
            if (type.equals("user") || type.equals("synthetic")) {
                String t = m.optString("text", "").replaceFirst("^You are a subagent spawned by another session\\.\\s*", "").trim();
                if (t.isEmpty())
                    continue;
                close.run();
                LinearLayout box = col();
                box.setBackground(bg(ELEVATED, 16, LINE));
                pad(box, 13, 9);
                prose(box, redact(t), true, false);
                list.addView(box, margin(W, W, 48, list.getChildCount() == 0 ? 2 : 14, 0, 12));
                ((LinearLayout.LayoutParams) box.getLayoutParams()).gravity = Gravity.END;
                continue;
            }
            if (!type.equals("assistant"))
                continue;
            JSONObject mt = m.optJSONObject("time");
            JSONArray content = m.optJSONArray("content");
            for (int k = 0; content != null && k < content.length(); k++) {
                JSONObject c = content.optJSONObject(k);
                if (c == null)
                    continue;
                String ct = c.optString("type");
                if (ct.equals("reasoning")) {
                    String t = c.optString("text").trim();
                    if (t.isEmpty())
                        continue;
                    JSONObject tm = c.optJSONObject("time");
                    long secs = tm == null ? 0 : Math.max(0, (tm.optLong("completed") - tm.optLong("created")) / 1000);
                    list.addView(thoughtRow(secs + "\n" + redact(t)), margin(F, W, 0, 2, 0, 6));
                } else if (ct.equals("text")) {
                    String t = c.optString("text").trim();
                    if (t.isEmpty())
                        continue;
                    close.run();
                    LinearLayout box = col();
                    richText(box, redact(t));
                    list.addView(box, margin(F, W, 0, 4, 0, 8));
                } else if (ct.startsWith("tool")) {
                    if (body[0] == null) {
                        LinearLayout group = col();
                        LinearLayout h = row();
                        label[0] = label("Worked", ts(13.5f), muted());
                        h.addView(label[0]);
                        gap(h, 4);
                        View chev = ag("chevron", muted(), 15);
                        chev.setRotation(live ? 0 : -90);
                        h.addView(chev, lp(16, 26));
                        group.addView(h, lp(F, 30));
                        LinearLayout gb = col();
                        gb.setVisibility(live ? View.VISIBLE : View.GONE);
                        group.addView(gb, margin(F, W, 2, 2, 0, 4));
                        press(h, 0, 10, 0, () -> {
                            boolean o = gb.getVisibility() != View.VISIBLE;
                            gb.setVisibility(o ? View.VISIBLE : View.GONE);
                            chev.animate().rotation(o ? 0 : -90).setDuration(150).start();
                        });
                        list.addView(group, margin(F, W, 0, 2, 0, 6));
                        body[0] = gb;
                        span[0] = mt == null ? 0 : mt.optLong("created", 0);
                        span[1] = span[0];
                    }
                    if (mt != null)
                        span[1] = Math.max(span[1], mt.optLong("completed", mt.optLong("created", 0)));
                    steps[0]++;
                    JSONObject st = c.optJSONObject("state");
                    JSONObject in = c.optJSONObject("input");
                    if (in == null && st != null)
                        in = st.optJSONObject("input");
                    String tool = c.optString("name", c.optString("tool", "tool"));
                    String target = in == null ? ""
                            : in.optString("command", in.optString("filePath", in.optString("path",
                                    in.optString("pattern", in.optString("url", in.optString("query", ""))))));
                    Object res = st == null ? c.opt("output") : st.opt("output");
                    String out = res == null ? "" : String.valueOf(res);
                    if (!(tool.equals("shell") || tool.equals("bash")))
                        out = "";
                    if (out.length() > 1800)
                        out = out.substring(0, 1800) + "\u2026";
                    body[0].addView(toolView(redact(tool + "  " + target + (out.isEmpty() ? "" : "\n" + out))),
                            margin(F, W, 0, 1, 0, 1));
                }
            }
        }
        close.run();
    }
    /** Writes a run's conversation to its file (from the screen's fields when it is the one on screen). */
    void saveRun(ChatRun r) {
        if (shown(r)) {
            saveChat();
            return;
        }
        try {
            writeChat(new File(new File(projects, r.project), "chats"), r.chat, r.chatTitle, r.coSticky,
                    r.chatAutomation, r.chatPinned, 0, r.preset, r.session, r.ctxTokens, r.messages);
        } catch (Exception e) {
            tip("Couldn\u2019t save chat");
        }
    }
    String redact(ChatRun r, String s) {
        return redactWith(r.settings.key, r.proj.stage, s);
    }

    // ------------------------------------------------------------------ the foreground notification
    /** The latest run that is still going. */
    ChatRun newestRun() {
        ChatRun last = null;
        for (ChatRun r : runs.values()) last = r;
        return last;
    }
    /** The notification shows every running conversation: one by its progress, several as "N chats running". */
    void serviceShow(boolean now) {
        int n = runs.size();
        ChatRun one = newestRun();
        if (one == null)
            return;
        if (n == 1) {
            if (now)
                PocketService.set(this, one.title, one.status.isEmpty() ? one.name : one.status, one.project, one.chat);
            else
                PocketService.update(this, one.title, one.status.isEmpty() ? one.name : one.status);
            return;
        }
        StringBuilder b = new StringBuilder();
        for (ChatRun r : runs.values()) {
            String t = titleOf(r);
            if (t.isEmpty())
                t = r.name.isEmpty() ? "New conversation" : r.name;
            b.append(b.length() == 0 ? "" : " \u00b7 ").append(t);
        }
        if (now)
            PocketService.set(this, n + " chats running", b.toString(), "", "");
        else
            PocketService.update(this, n + " chats running", b.toString());
    }
    void serviceUpdate() {
        serviceShow(false);
    }
    void serviceStart(ChatRun r) {
        if (runs.size() <= 1 || !PocketService.appActive)
            PocketService.start(this, r.title, r.status.isEmpty() ? r.name : r.status, r.project, r.chat);
        if (runs.size() > 1)
            serviceShow(true);
    }
    void serviceEnd() {
        if (runs.isEmpty())
            PocketService.stop(this);
        else
            serviceShow(true);
    }
    static int notifyId(int base, String key) {
        return base * 0x10000 + (key.hashCode() & 0xffff);
    }

    // ------------------------------------------------------------------ the project's staging folder, shared
    /**
     * Runs of several conversations of one project work in its one staging folder: the first run copies the files in
     * (prepare), later ones join it, and the last one out keeps what changed for review (or drops a folder that only
     * read-only runs used). Project name → {runs using it, whether one of them may write}.
     */
    static final Map<String, int[]> STAGES = new HashMap<>();
    static void stageIn(Project p) throws IOException {
        synchronized (STAGES) {
            int[] u = STAGES.get(p.id);
            if (u == null || u[0] <= 0) {
                boolean cut = p.interrupted(); // the app was killed mid-run: keep that run's work, don't start over
                if (!cut)
                    p.prepare();
                Project.write(p.inUse(), "run");
                u = new int[2];
                if (cut)
                    u[1] = 1;
                STAGES.put(p.id, u);
            }
            u[0]++;
        }
    }
    /** Ends one run's use; {@code keep} = it may have written (finish), else read-only (discard). Returns the changes. */
    static List<String> stageOut(Project p, boolean keep) throws IOException {
        synchronized (STAGES) {
            int[] u = STAGES.get(p.id);
            if (u != null && keep)
                u[1] = 1;
            if (u != null && --u[0] > 0)
                return keep ? p.differences() : new ArrayList<String>();
            STAGES.remove(p.id);
            if (u != null && u[1] != 0 || u == null && keep)
                return p.finish();
            p.discard();
            return new ArrayList<>();
        }
    }
    /** A run of this window works in this project's staging folder right now. */
    static boolean stageBusy(String project) {
        synchronized (STAGES) {
            if (project == null)
                return false;
            // a project name covers its conversations' own folders too ("name#chat"); an id is that one folder
            for (Map.Entry<String, int[]> e : STAGES.entrySet())
                if ((e.getKey().equals(project) || !project.contains("#") && e.getKey().startsWith(project + "#"))
                        && e.getValue()[0] > 0)
                    return true;
            return false;
        }
    }
    /** After a failed start (nothing staged by this run): what the run used to do, unless other runs use the folder. */
    static List<String> stageFallback(Project p, boolean keep) {
        try {
            if (stageBusy(p.id))
                return new ArrayList<>();
            if (keep)
                return p.finish();
            p.discard();
        } catch (Exception ignored) {
        }
        return new ArrayList<>();
    }

    // ------------------------------------------------------------------ lifecycle
    @Override
    public void onCreate(Bundle b) {
        super.onCreate(b);
        loadFonts();
        prefs = getSharedPreferences("studio", MODE_PRIVATE);
        Prefs.p = prefs;
        Market.init(this);
        Toolbox.ensure(this); // the agent's native developer tools (first run: ~37 MB, in the background)
        Toolbox.shims(this);
        Toolbox.watchOpens(this); // links the agent's tools open (OAuth sign-ins) go to the phone's browser
        Browser.shower = this::handoffPage; // the agent's browser hands a page to the user
        Browser.showerOwner = this;
        Limits.migrate();
        Browser.prewarm(this);
        android.content.SharedPreferences fixes = getSharedPreferences("studio", MODE_PRIVATE);
        if (!fixes.getBoolean("web.cookieFix3", false)) { // 0.9.52 copied duplicate cookies into the page view
            try {
                android.webkit.CookieManager.getInstance().removeAllCookies(null);
            } catch (Throwable ignored) {
            }
            fixes.edit().putBoolean("web.cookieFix3", true).apply();
        }
        if ("turbo".equals(prefs.getString(Prefs.PRESET, "")))
            prefs.edit().putString(Prefs.PRESET, "yolo").apply();
        if (!prefs.getBoolean("ag.queue.v18", false)) // steering became the default in 0.8.2; move old installs over once
            prefs.edit().putString(Prefs.QUEUE, "steer").putBoolean("ag.queue.v18", true).apply();
        if (!prefs.getBoolean("ag.queue.v19", false)) // owner 0.9.64: Steer is the default; move installs over once more
            prefs.edit().putString(Prefs.QUEUE, "steer").putBoolean("ag.queue.v19", true).apply();
        try {
            AutomationReceiver.scheduleAll(this);
        } catch (Exception ignored) {
        }
        policy = new Policy(this);
        projects = new File(getFilesDir(), "projects");
        engine = new Engine(this);
        Thread qc = new Thread(engine::quickCatalog, "owl-catalog");
        qc.setDaemon(true);
        qc.start();
        settings.provider = prefs.getString("providerID", "opencode");
        settings.model = prefs.getString("model", Engine.Settings.DEFAULT_MODEL);
        settings.url = prefs.getString("url", "");
        settings.effort = prefs.getString("effort/" + settings.id(), "");
        if (settings.custom() && !settings.url.isEmpty()) {
            customUrl = settings.url;
            customModel = settings.model;
        }
        restoreProviders();
        importName = b == null ? "" : b.getString("import", "");
        try {
            if (!projects.exists()) {
                Project sample = new Project(projects, "Playground");
                Project.write(new File(sample.files, "hello.js"),
                        "// Tap Run to execute this file on your phone.\n\nfunction greet(name) {\n  return "
                                + "\u0060Hello, \u0024{name}!\u0060;\n}\n\nconsole.log(greet('Android'));\n");
            }
            new Project(projects, SCRATCH);
            String last = prefs.getString("project", "Playground");
            if (!new File(projects, last).isDirectory())
                last = SCRATCH;
            load(last);
        } catch (Exception e) {
            alert("Couldn’t open workspace", message(e));
            return;
        }
        tab = HOME;
        restoreView(b);
        Window w = getWindow();
        w.setStatusBarColor(BG);
        w.setNavigationBarColor(BG);
        if (Build.VERSION.SDK_INT >= 30)
            w.setDecorFitsSystemWindows(false);
        root = col();
        root.setBackgroundColor(BG);
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);
        // Edge-to-edge: status/nav bars (gesture or 3-button, any side in landscape), display cutout and the
        // keyboard all pad the root, so header, composer and the scroll-to-bottom button stay visible.
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int[] i = insetsOf(insets, true);
            v.setPadding(i[0], i[1], i[2], i[3]);
            return Build.VERSION.SDK_INT >= 30 ? WindowInsets.CONSUMED : insets.consumeSystemWindowInsets();
        });
        header = row();
        root.addView(header, lp(F, W));
        activity = row();
        activity.setVisibility(View.GONE);
        root.addView(activity, lp(F, W));
        body = col();
        root.addView(body, weight(F, 0));
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33)
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, this::back);
        applyAppearance();
        boot();
        root.postDelayed(() -> Updater.onOpen(this), 2500); // what's new / update check on every open
        PocketService.onStop = this::stopAllRuns; // the notification's Stop: every running chat
        // A recreated window (or one relaunched from Recents) carries the intent it was first opened with: replaying
        // it would reopen an old notification's chat or run an automation again.
        Intent first = getIntent();
        if (b == null && (first == null || (first.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0))
            handleIntent(first);
        drainAutomations(); // queued automation runs (waits for boot: busy until the engine is up)
        if (!Onboarding.done())
            root.post(() -> new Onboarding(this).show());
    }
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }
    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        live = this;
        if (root != null)
            root.postDelayed(() -> Updater.check(this, false), 3000); // every open / return (20 s burst guard)
        Browser.shower = this::handoffPage;
        Browser.showerOwner = this;
        visible = true;
        MAIN_HANDLER.removeCallbacks(agoTick);
        MAIN_HANDLER.post(agoTick);
        if (pinned && chatScroll != null && stream != null) // back from the background: show the live end
            chatScroll.post(() -> {
                if (chatScroll != null && stream != null)
                    chatScroll.scrollTo(0, Math.max(0, stream.getHeight() - chatScroll.getHeight()));
            });
        if (Onboarding.showing != null)
            Onboarding.showing.refresh();
        if (project != null && tab == AGENT && !chatName.isEmpty() && unread().remove(key(project.root.getName(), chatName)))
            saveUnread();
        drainAutomations();
        drainFollowUps();
    }
    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (Onboarding.showing != null)
            Onboarding.showing.refresh();
        if (VoiceSetup.showing != null)
            VoiceSetup.showing.refresh();
        if (request == 41 && pendingVoice != 0) {
            boolean dictation = pendingVoice == 2;
            pendingVoice = 0;
            if (results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED)
                VoiceCall.start(this, dictation);
            else
                tip("Voice needs the microphone");
        }
    }
    int pendingVoice; // 1 call, 2 dictation, waiting for the microphone permission
    VoicePacks voicePacks;
    VoicePacks voicePacks() {
        if (voicePacks == null)
            voicePacks = new VoicePacks(getFilesDir());
        return voicePacks;
    }
    /** A voice-call turn: sent like a typed message (queued when a run is live). */
    void voiceSend(String text) {
        if (tab != AGENT) {
            tab = AGENT;
            render();
        }
        if (running) {
            if (!steerNow(text)) {
                queued.add(text);
                render();
            }
            return;
        }
        submitText(text);
    }
    String lastReply() {
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String r = m.optString("role");
            if (r.equals("user")) return "";
            if (r.equals("assistant")) return m.optString("text");
        }
        return "";
    }
    @Override
    protected void onPause() {
        super.onPause();
        persistDraft();
        resumed = false;
        visible = false;
        String[] v = viewState();
        if (v != null && prefs != null)
            prefs.edit().putInt(UI_TAB, Integer.parseInt(v[0])).putString(UI_PROJECT, v[1]).putString(UI_CHAT, v[2]).apply();
    }
    @Override
    public void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        String[] v = viewState();
        if (v == null)
            return;
        b.putInt(UI_TAB, Integer.parseInt(v[0]));
        b.putString(UI_PROJECT, v[1]);
        b.putString(UI_CHAT, v[2]);
    }
    /** {tab, project, chat} to come back to: the open conversation (or the one still loading), else Home. */
    String[] viewState() {
        if (project == null)
            return null;
        if (pendingOpen != null)
            return new String[] {String.valueOf(AGENT), pendingOpen[0], pendingOpen[1]};
        return new String[] {String.valueOf(tab == AGENT ? AGENT : HOME), project.root.getName(), chatName};
    }
    /** A recreated window comes back to the conversation it showed (from its saved state, else the last pause). */
    void restoreView(Bundle b) {
        if (b == null) // a fresh launch opens Home, as before
            return;
        boolean saved = b.containsKey(UI_TAB);
        int t = saved ? b.getInt(UI_TAB, HOME) : prefs.getInt(UI_TAB, HOME);
        String p = saved ? b.getString(UI_PROJECT, "") : prefs.getString(UI_PROJECT, "");
        String c = saved ? b.getString(UI_CHAT, "") : prefs.getString(UI_CHAT, "");
        if (t != AGENT || p == null || p.isEmpty() || !new File(projects, p).isDirectory())
            return;
        try {
            if (!p.equals(project.root.getName()))
                load(p);
            if (c != null && !c.isEmpty() && !c.equals(chatName)) {
                if (!new File(chats(), c).isFile()) {
                    tab = HOME;
                    return;
                }
                readChat(c);
            }
            tab = AGENT;
        } catch (Exception e) {
            tab = HOME;
        }
    }
    void handleIntent(Intent intent) {
        if (intent == null)
            return;
        if (intent.getBooleanExtra("followUps", false)) { intent.removeExtra("followUps"); drainFollowUps(); }
        String op = intent.getStringExtra("openProject"), oc = intent.getStringExtra("openChat");
        if (op != null && !op.isEmpty() && oc != null && !oc.isEmpty()) {
            intent.removeExtra("openProject");
            intent.removeExtra("openChat");
            if (new File(projects, op).isDirectory())
                openFromNotification(op, oc);
            return;
        }
        if (AutomationsScreen.handle(this, intent)) return;
    }
    /**
     * A notification tap shows its conversation right away, read from its files: only engine work waits for the
     * engine. The conversation tab is shown at once in every case, so Back goes to Home rather than out of the app.
     */
    void openFromNotification(String op, String oc) {
        afterEditor(() -> {
            hideIme();
            editor = null;
            opened = "";
            review = "";
            pendingOpen = null;
            openingNote = "";
            boolean same = project != null && project.root.getName().equals(op) && chatName.equals(oc);
            if (same || openableNow()) {
                openConversation(op, oc);
                return;
            }
            // Another job (restore, import…) may change the open chat or project: show "Loading…". Live runs never
            // hold a conversation on screen (each keeps its own state).
            String[] want = {op, oc};
            pendingOpen = want;
            openingNote = "Loading conversation…";
            tab = AGENT;
            render();
            idle(() -> {
                if (pendingOpen != want)
                    return; // the user went elsewhere meanwhile
                pendingOpen = null;
                openingNote = "";
                openConversation(op, oc);
            });
        });
    }
    /** Reading a conversation from disk needs no engine: it only waits for runs and for jobs other than boot. */
    boolean openableNow() {
        return !busy || engineStarting;
    }
    void loadingView() {
        header.setVisibility(View.GONE);
        LinearLayout c = col();
        c.setGravity(Gravity.CENTER);
        c.addView(label(openingNote, ts(15), muted()), lp(W, W));
        body.addView(c, weight(F, 0));
    }
    boolean booting;
    void boot() {
        // job() queues behind a running job; returning here when busy left the engine never started
        if (booting)
            return;
        booting = true;
        engineStarting = !busy; // job() starts right away when nothing else runs
        job("Starting OpenCode", false,
                ()
                        -> {
                    engineStarting = true;
                    // A cold start can lose a race (phone busy, previous engine still exiting): retry before
                    // showing the engine as unavailable.
                    for (int attempt = 0; attempt < 3; attempt++) {
                        try {
                            engine.start();
                            online = true;
                            diagnostic = "";
                            break;
                        } catch (Exception e) {
                            online = false;
                            diagnostic = message(e);
                            try {
                                Thread.sleep(1500L * (attempt + 1));
                            } catch (InterruptedException ie) {
                                break;
                            }
                        }
                    }
                },
                () -> {
                    booting = false;
                    engineStarting = false;
                    if (online && !allowed(settings.id()))
                        selectDefault();
                    if (!online)
                        status("Engine unavailable · tap for details", false);
                    if (online)
                        resumeInterrupted(false);
                    if (online)
                        root.post(this::prewarmChat);
                    drainPending();
                    if (online && pendingSubmit != null && !running && !busy) {
                        String t = pendingSubmit;
                        pendingSubmit = null;
                        submitText(t);
                    }
                    drainAutomations();
                    drainFollowUps();
                });
    }
    // ------------------------------------------------------------------ resume after restart
    /** Set while send() re-runs an interrupted turn: it records a "Resumed" note instead of a new user bubble. */
    boolean resuming;
    static final String RUN = "ag.run";
    static final String CONTINUE = "The app was restarted while you were working on my last request, so your turn "
            + "was cut off. Continue exactly where you stopped (check what you already did first) and finish it.";
    /** Runs in progress (one entry per conversation), written synchronously so they survive an update or force stop. */
    JSONArray runMarks() {
        String raw = prefs.getString(RUN, "").trim();
        try {
            if (raw.startsWith("["))
                return new JSONArray(raw);
            if (raw.startsWith("{")) // one run, as written before conversations ran side by side
                return new JSONArray().put(new JSONObject(raw));
        } catch (JSONException ignored) {
        }
        return new JSONArray();
    }
    void saveMarks(JSONArray marks) {
        if (marks.length() == 0)
            prefs.edit().remove(RUN).commit();
        else
            prefs.edit().putString(RUN, marks.toString()).commit();
    }
    int markIndex(JSONArray marks, String runProject, String runChat) {
        for (int i = 0; i < marks.length(); i++) {
            JSONObject o = marks.optJSONObject(i);
            if (o != null && o.optString("project").equals(runProject) && o.optString("chat").equals(runChat))
                return i;
        }
        return -1;
    }
    /** The run in progress, written synchronously so it survives an app update, force stop or process death. */
    void markRun(String kind, String runProject, String runChat, String dir, String prompt, boolean plan, String sid) {
        try {
            JSONObject r = new JSONObject().put("kind", kind).put("project", runProject).put("chat", runChat)
                                   .put("dir", dir).put("prompt", prompt).put("plan", plan)
                                   .put("session", kind.equals("chat") ? sid : "").put("t", System.currentTimeMillis());
            JSONArray marks = runMarks();
            int at = markIndex(marks, runProject, runChat);
            if (at >= 0) {
                r.put("tries", marks.getJSONObject(at).optInt("tries", 0));
                marks.put(at, r);
            } else
                marks.put(r);
            saveMarks(marks);
        } catch (JSONException ignored) {
        }
    }
    void runSession(String runProject, String runChat, String id) {
        try {
            JSONArray marks = runMarks();
            int at = markIndex(marks, runProject, runChat);
            if (at < 0 || !"chat".equals(marks.getJSONObject(at).optString("kind")))
                return;
            marks.getJSONObject(at).put("session", id);
            saveMarks(marks);
        } catch (JSONException ignored) {
        }
    }
    void clearRun(String runProject, String runChat) {
        JSONArray marks = runMarks();
        int at = markIndex(marks, runProject, runChat);
        if (at < 0)
            return;
        marks.remove(at);
        saveMarks(marks);
    }
    /** This conversation has an interrupted run that can be resumed. */
    boolean resumable(String runProject, String runChat) {
        return markIndex(runMarks(), runProject, runChat) >= 0;
    }
    /**
     * On start (engine online): runs that were still marked active were cut off by a restart. Each continues: a chat
     * turn on its OpenCode session (re-sent if no session existed yet), a Co mode run from its state.json. The first
     * one opens on screen as before; others continue in their conversations in the background. After two failed
     * automatic attempts, or when it cannot start, the conversation shows a Resume button instead ({@code manual}:
     * that button, for the conversation on screen).
     */
    void resumeInterrupted(boolean manual) {
        if (busy || !online)
            return;
        JSONArray marks = runMarks();
        boolean opened = false;
        for (int i = 0; i < marks.length(); i++) {
            JSONObject r = marks.optJSONObject(i);
            if (r == null)
                continue;
            String proj = r.optString("project"), chat = r.optString("chat");
            if (runs.containsKey(key(proj, chat)))
                continue;
            if (manual && !(project != null && project.root.getName().equals(proj) && chatName.equals(chat)))
                continue;
            if (resumeOne(r, manual, !opened))
                opened = true;
        }
    }
    /** Resumes one interrupted run; true when it opened its conversation on screen. */
    boolean resumeOne(JSONObject r, boolean manual, boolean onScreen) {
        String proj = r.optString("project"), chat = r.optString("chat"), kind = r.optString("kind");
        try {
            File chatFile = new File(new File(new File(projects, proj), "chats"), chat);
            if (!chatFile.isFile() || System.currentTimeMillis() - r.optLong("t") > 2 * 86400000L) {
                clearRun(proj, chat);
                return false;
            }
            if (!manual && r.optBoolean("manual", false))
                return false;
            if (!onScreen && kind.equals("co"))
                return false; // one Co mode run at a time: it resumes on a later start
            int tries = manual ? 0 : r.optInt("tries", 0);
            JSONArray marks = runMarks();
            int at = markIndex(marks, proj, chat);
            if (tries >= 2) {
                if (at >= 0) {
                    marks.put(at, r.put("manual", true));
                    saveMarks(marks);
                }
                String msg = "This run was interrupted by an app restart and couldn’t resume automatically.";
                if (project.root.getName().equals(proj) && chatName.equals(chat)) {
                    record("resume", msg);
                    saveChat();
                    render();
                } else
                    appendToChatFile(proj, chat, "resume", msg);
                metas.remove(chatFile.getPath());
                return false;
            }
            if (at >= 0) {
                marks.put(at, r.put("tries", tries + 1).put("manual", false));
                saveMarks(marks);
            }
            String again = r.optString("prompt");
            // Send the request the run stopped on again (same session keeps the context), never a "continue" prompt.
            String text = r.optBoolean("plan") && !again.startsWith("/plan") ? "/plan " + again : again;
            if (!onScreen) {
                if (!canAside(proj, chat, text))
                    return false;
                pendingResume = "since:" + r.optLong("t"); // go on in the session when the request reached it
                try {
                    sendAside(proj, chat, text, "", "↻ Resumed after restart", "", false, r.optString("session", ""));
                } finally {
                    pendingResume = null;
                }
                return false;
            }
            openConversation(proj, chat);
            if (!project.root.getName().equals(proj) || !chatName.equals(chat))
                return false;
            if (kind.equals("co")) {
                File dir = new File(chats(), r.optString("dir"));
                CoMode co = CoMode.restore(this, dir, project.stage, key(proj, chat), proj, chat);
                String asked = r.optString("prompt");
                // A later task that was cut off before its board saved it: start that task on the same board again.
                if (co != null && !co.savedOutcome.isEmpty() && !co.savedOutcome.equals("interrupted") && !asked.isEmpty()
                        && !asked.equals(co.task)) {
                    CoMode next = CoMode.continueOn(this, dir, project.stage, asked, key(proj, chat), proj, chat);
                    if (next != null)
                        co = next;
                }
                if (co == null)
                    co = new CoMode(this, dir, project.stage, r.optString("prompt"), key(proj, chat), proj, chat);
                coSticky = true;
                record("note", "↻ Resumed after restart");
                saveChat();
                runCo(co, proj, chat, true);
            } else {
                String sid = r.optString("session", "");
                if (!sid.isEmpty())
                    session = sid;
                resuming = true;
                pendingResume = "since:" + r.optLong("t"); // go on in the session when the request reached it
                try {
                    send(text);
                } finally {
                    resuming = false;
                    pendingResume = null;
                }
            }
            return true;
        } catch (Exception e) {
            clearRun(proj, chat);
            return false;
        }
    }
    @Override
    public void onDestroy() {
        super.onDestroy();
        if (live == this)
            live = null;
        if (Browser.showerOwner == this) { // a newer window may already have taken over
            Browser.shower = null;
            Browser.showerOwner = null;
        }
        // A run in progress keeps going in the foreground service; only an idle app tears the engine down.
        boolean working = !runs.isEmpty() || busy;
        if (engine != null && !working)
            engine.close();
        if (!working)
            worker.shutdownNow();
        if (Onboarding.showing != null)
            Onboarding.showing = null;
    }
    @Override
    void detachedDone() {
        // runs finish on their own (detachedRun); a plain job has nothing to record
    }
    @Override
    public void onBackPressed() {
        back();
    }
    void back() {
        long now = SystemClock.uptimeMillis();
        if (now - lastBack < 350) // one gesture can arrive twice (callback + key): never act on it twice
            return;
        lastBack = now;
        if (editor != null) {
            leaveFile();
            return;
        }
        if (!review.isEmpty()) {
            review = "";
            if (tab == CHANGES)
                tab = returnTab == AGENT ? AGENT : HOME;
            render();
            return;
        }
        if (tab == FILES && !folder.isEmpty()) {
            parentFolder();
            return;
        }
        if (tab == FILES || tab == TERMINAL || tab == CHANGES) {
            hideIme();
            tab = returnTab == AGENT ? AGENT : HOME;
            render();
            return;
        }
        if (tab == AGENT) {
            goHome();
            return;
        }
        if (tab == HOME && composer != null && composer.hasFocus()) {
            hideIme();
            composer.clearFocus();
            homeFocus(false);
            return;
        }
        moveTaskToBack(true);
    }
    void goHome() {
        pendingOpen = null;
        openingNote = "";
        hideIme();
        if (composer != null)
            draft = composer.getText().toString();
        tab = HOME;
        render();
    }

    // ------------------------------------------------------------------ public API for other screens
    /** Start a new conversation in that project (created when missing; "" = standalone) and send the prompt. */
    void runPrompt(String projectName, String prompt) {
        runPrompt(projectName, prompt, "", "");
    }
    /**
     * An automation's run goes into its conversation (the one it was made in, or the one an earlier run made): the
     * prompt arrives there after an "Automation · name" note. When that conversation is gone, a new one named after
     * the automation is made and remembered, so later runs continue in it. {@code chat} = that conversation's file.
     */
    void runPrompt(String projectName, String prompt, String automation, String chat) {
        runPrompt(projectName, prompt, automation, chat, null);
    }
    /**
     * As above; {@code note} replaces the default "Automation · name" note (e.g. a late run). Returns true when the
     * automation's note and prompt went into its conversation (false when it waited, or could not start).
     */
    boolean runPrompt(String projectName, String prompt, String automation, String chat, String note) {
        if (prompt == null || prompt.trim().isEmpty())
            return false;
        if (automation != null && !automation.isEmpty()) {
            String name = projectName == null || projectName.trim().isEmpty() || !Project.valid(projectName.trim()) ? SCRATCH
                                                                                                                 : projectName.trim();
            if (!idle(() -> runPrompt(projectName, prompt, automation, chat, note)))
                return false;
            JSONObject auto = AutomationReceiver.find(this, automation);
            String autoName = auto == null ? "Automation" : auto.optString("name", "Automation");
            boolean exists = chat != null && !chat.isEmpty()
                    && new File(new File(new File(projects, name), "chats"), chat).isFile();
            if (exists && runs.containsKey(key(name, chat)))
                return false; // its conversation is still answering: the queue tries again when it ends
            String target = exists ? chat : "";
            if (watchingLive(name, target)) {
                // the user watches another live chat: the automation runs in its own conversation in the background
                if (!canAside(name, target, prompt.trim()))
                    return false;
                ChatRun r = sendAside(name, target, prompt.trim(), autoName,
                        note != null && !note.isEmpty() ? note : "Automation \u00b7 " + autoName, automation, true, null);
                if (r == null)
                    return false;
                if (auto != null) // later runs continue here
                    try {
                        auto.put("project", name).put("chat", r.chat);
                        new AutomationsScreen(this).upsert(auto);
                    } catch (JSONException ignored) {
                    }
                return true;
            }
            if (exists) {
                openConversation(name, chat);
                if (project == null || !project.root.getName().equals(name) || !chatName.equals(chat))
                    return false;
            } else {
                if (!openNew(name))
                    return false;
                chatName = System.currentTimeMillis() + ".json";
                scope();
                chatTitle = autoName;
            }
            chatAutomation = automation; // saveChat writes "automation" into the conversation
            if (auto != null) // later runs continue here
                try {
                    auto.put("project", name).put("chat", chatName);
                    new AutomationsScreen(this).upsert(auto);
                } catch (JSONException ignored) {
                }
            record("note", note != null && !note.isEmpty() ? note : "Automation \u00b7 " + autoName);
            saveChat();
            render();
            autoStarting = true;
            try {
                submitText(prompt.trim());
            } finally {
                autoStarting = false;
            }
            return true;
        }
        String name = projectName == null || projectName.trim().isEmpty() ? SCRATCH : projectName.trim();
        if (busy) {
            pendingRun = new String[] {name, prompt};
            tip("Will run when the current task finishes");
            return false;
        }
        if (!Project.valid(name))
            name = SCRATCH;
        if (!openNew(name))
            return false;
        submitText(prompt.trim());
        return true;
    }
    void drainPending() {
        if (pendingRun != null && !busy) {
            String[] p = pendingRun;
            pendingRun = null;
            runPrompt(p[0], p[1]);
        }
    }
    // ------------------------------------------------------------------ automation queue
    /** Starts the next queued automation run (AutomationQueue) on the main thread; deduped, safe to call anytime. */
    final Runnable automationDrain = this::drainAutomationsNow;
    /** The queued run whose "finish your message first" tip was shown (shown once per run). */
    String autoWaitTipped = "";
    long autoBootAt;
    /**
     * AutomationRun.header for the automation prompt {@link #autoHeaderFor} that drainAutomationsNow is starting:
     * send() puts it in front of that prompt for the engine only (the chat shows the plain prompt), then clears it.
     */
    String autoHeader = "", autoHeaderFor = "";
    long autoHeaderAt;
    void drainAutomations() {
        MAIN_HANDLER.removeCallbacks(automationDrain);
        MAIN_HANDLER.post(automationDrain);
    }
    /** A run (chat turn, Co mode, compaction) ended: start the next queued automation, if any. */
    void onRunEndedForAutomations() {
        drainAutomations();
    }
    private void retryAutomations() {
        MAIN_HANDLER.removeCallbacks(automationDrain);
        MAIN_HANDLER.postDelayed(automationDrain, 5000);
    }
    // ------------------------------------------------------------------ follow-ups (notification replies)
    /** Sends the next pending follow-up (FollowUps) into its conversation on the main thread; safe to call anytime. */
    final Runnable followUpDrain = this::drainFollowUpsNow;
    String followUpWaitTipped = "";
    void drainFollowUps() {
        MAIN_HANDLER.removeCallbacks(followUpDrain);
        MAIN_HANDLER.post(followUpDrain);
    }
    /** Queues {@code text} as a follow-up prompt for {@code project}/{@code chat} and sends it as soon as the app is free. */
    void runFollowUp(String project, String chat, String text) {
        FollowUps.add(this, project, chat, text);
        drainFollowUps();
    }
    private void retryFollowUps() {
        MAIN_HANDLER.removeCallbacks(followUpDrain);
        MAIN_HANDLER.postDelayed(followUpDrain, 5000);
    }
    void drainFollowUpsNow() {
        if (isFinishing() || isDestroyed() || root == null || project == null || projects == null)
            return;
        JSONObject head = FollowUps.peek(this);
        if (head == null)
            return;
        String fid = head.optString("id", ""), chat = head.optString("chat", ""), text = head.optString("text", "").trim();
        String p = head.optString("project", "").trim();
        String name = p.isEmpty() || !Project.valid(p) ? SCRATCH : p;
        if (chat.isEmpty() || text.isEmpty() || !new File(new File(new File(projects, name), "chats"), chat).isFile()) {
            FollowUps.remove(this, fid); // conversation gone: nothing to answer into
            if (!chat.isEmpty() && !text.isEmpty())
                tip("Couldn\u2019t send your reply: its conversation is gone");
            drainFollowUps();
            return;
        }
        // Waits only for what it would collide with: its own conversation still answering, an engine job, a Co mode
        // team when it starts one (one at a time), or anything already waiting to be sent on screen.
        boolean co = coCommand(text) != null || chatIsCo(name, chat);
        boolean aside = watchingLive(name, chat);
        if (runs.containsKey(key(name, chat)) || !idle() || booting || pendingRun != null || pendingSubmit != null
                || (!aside && (!queued.isEmpty() || !unsent.isEmpty())) || VoiceCall.active != null
                || (co && CoMode.current != null && CoMode.current.live)) {
            retryFollowUps();
            return;
        }
        if (!online) {
            long now = System.currentTimeMillis();
            if (now - autoBootAt > 60000) {
                autoBootAt = now;
                boot();
            }
            retryFollowUps();
            return;
        }
        if (aside) { // the user watches another live chat: answer in the background instead of taking the screen
            if (!canAside(name, chat, text)) {
                retryFollowUps();
                return;
            }
            FollowUps.remove(this, fid);
            sendAside(name, chat, text, "", null, "", true, null);
            retryFollowUps();
            return;
        }
        boolean same = project.root.getName().equals(name) && chatName.equals(chat);
        if (composer != null && ((resumed && composer.hasFocus()) || composer.getText().length() > 0)) {
            if (!fid.equals(followUpWaitTipped)) {
                followUpWaitTipped = fid;
                tip("Your reply is sent when you send or clear your message");
            }
            retryFollowUps();
            return;
        }
        if (!same)
            openConversation(name, chat);
        if (!project.root.getName().equals(name) || !chatName.equals(chat)) { // couldn't open it: don't loop
            FollowUps.remove(this, fid);
            tip("Couldn\u2019t open the conversation for your reply");
            drainFollowUps();
            return;
        }
        if (tab != AGENT) {
            tab = AGENT;
            render();
        }
        FollowUps.remove(this, fid);
        submitText(text);
        retryFollowUps(); // the next one waits for this run
    }
    void drainAutomationsNow() {
        if (isFinishing() || isDestroyed() || root == null || project == null || projects == null)
            return;
        JSONObject head = AutomationQueue.peek(this);
        if (head == null) {
            HeadlessRunner.release("app");
            return;
        }
        String id = head.optString("id", "");
        long due = head.optLong("due", 0);
        JSONObject auto = AutomationReceiver.find(this, id);
        if (auto == null || auto.optString("prompt", "").trim().isEmpty()) { // deleted or empty: drop it
            AutomationQueue.remove(this, id, due);
            drainAutomations();
            return;
        }
        // Off screen, queued runs go to the foreground service (HeadlessRunner) once this window is idle; on screen
        // they run here, but never while a headless run is going (it holds the shared claim): wait for it.
        if (!visible) {
            if (!automationRunning() && idle() && pendingRun == null) {
                HeadlessRunner.release("app");
                PocketService.runAutomations(this);
            } else
                retryAutomations();
            return;
        }
        if (HeadlessRunner.active || !HeadlessRunner.claim("app")) {
            String k = "bg:" + id + "@" + due;
            if (!k.equals(autoWaitTipped)) {
                autoWaitTipped = k;
                tip("An automation is running in the background");
            }
            retryAutomations();
            return;
        }
        // One automation at a time, never over an engine job or anything already waiting to be sent. Chats of the
        // user's own keep running: the automation runs beside them, in its own conversation (waiting only when that
        // conversation itself is still answering). A run's end re-drains (onRunEndedForAutomations); the 5 s retry
        // covers everything else.
        String autoProject = auto.optString("project", "").trim();
        String autoTarget = autoProject.isEmpty() || !Project.valid(autoProject) ? SCRATCH : autoProject;
        String autoChat = "new".equals(auto.optString("runsIn", "same")) ? "" : auto.optString("chat", "");
        boolean autoAside = watchingLive(autoTarget, autoChat);
        if (automationRunning() || !idle() || booting || pendingRun != null || pendingSubmit != null
                || (!autoAside && (!queued.isEmpty() || !unsent.isEmpty())) || VoiceCall.active != null
                || (!autoChat.isEmpty() && runs.containsKey(key(autoTarget, autoChat)))) {
            retryAutomations();
            return;
        }
        if (!online) { // engine down: try starting it (at most once a minute); boot() drains when it is up
            long now = System.currentTimeMillis();
            if (now - autoBootAt > 60000) {
                autoBootAt = now;
                boot();
            }
            retryAutomations();
            return;
        }
        // Don't wipe what the user is typing: opening the automation's conversation replaces the composer.
        if (!autoAside && composer != null && ((resumed && composer.hasFocus()) || composer.getText().length() > 0)) {
            String k = id + "@" + due;
            if (!k.equals(autoWaitTipped)) {
                autoWaitTipped = k;
                tip("Automation \u201c" + auto.optString("name", "Automation") + "\u201d runs when you send or clear your message");
            }
            retryAutomations();
            return;
        }
        if (autoAside && !canAside(autoTarget, autoChat, auto.optString("prompt", "").trim())) {
            retryAutomations(); // a Co mode team or a command needs the screen: after the chat on screen finishes
            return;
        }
        String name = auto.optString("name", "Automation");
        String note = "Automation \u00b7 " + name;
        if (head.optBoolean("late", false) && due > 0)
            note += " (late, was due " + new java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(due)) + ")";
        long startedAt = System.currentTimeMillis();
        autoHeader = AutomationRun.header(auto, auto.optLong("lastRun", 0)); // before this run stamps lastRun
        autoHeaderFor = auto.optString("prompt", "").trim();
        autoHeaderAt = startedAt;
        AutomationStore.mutate(this, id, x -> x.put("lastRun", startedAt));
        String chat = "new".equals(auto.optString("runsIn", "same")) ? "" : auto.optString("chat", "");
        boolean started;
        try {
            started = runPrompt(auto.optString("project", ""), AutomationQueue.withContext(auto.optString("prompt", ""), head), id, chat, note);
        } catch (RuntimeException e) {
            started = false;
        }
        if (started || (idle() && !automationRunning())) {
            // recorded into its conversation (or it can't start at all: don't block the queue on it)
            AutomationQueue.remove(this, id, due);
            if (!started)
                tip("Couldn\u2019t start automation \u201c" + name + "\u201d");
        }
        retryAutomations(); // the next one waits for this run (onRunEndedForAutomations / retry)
    }
    void openSettings() {
        hideIme();
        new SettingsScreen(this).show();
    }
    /** Re-read Appearance settings (font size, contrast) and re-render. */
    void applyAppearance() {
        int size = 14;
        try {
            size = Prefs.num(Prefs.FONT_SIZE, 14);
        } catch (ClassCastException e) {
            try {
                size = Integer.parseInt(Prefs.str(Prefs.FONT_SIZE, "14").replaceAll("[^0-9]", ""));
            } catch (Exception ignored) {
            }
        }
        fontScale = size <= 12 ? .86f : size >= 16 ? 1.14f : 1f;
        if (root != null)
            render();
    }
    int muted() {
        return "strong".equals(Prefs.str(Prefs.CONTRAST, "default")) ? 0xffb4b5bc : MUTED;
    }
    void openReview() {
        hideIme();
        new ReviewScreen(this).show();
    }
    void sub(int next) {
        if (tab == HOME || tab == AGENT)
            returnTab = tab;
        afterEditor(() -> {
            hideIme();
            editor = null;
            opened = "";
            review = "";
            folder = next == FILES ? "" : folder;
            tab = next;
            render();
        });
    }

    // ------------------------------------------------------------------ status line
    @Override
    void status(String text, boolean canStop) {
        // The engine starts almost instantly; no "Starting OpenCode" row (owner request).
        if (text.startsWith("Starting OpenCode"))
            text = "";
        if (running) {
            activity.setVisibility(View.GONE);
            return;
        }
        boolean opening = activity.getVisibility() != View.VISIBLE;
        activity.removeAllViews();
        activity.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        if (text.isEmpty())
            return;
        if (opening)
            enter(activity, 0, 6, 165);
        pad(activity, 18, 4);
        if (busy) {
            ProgressBar p = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
            activity.addView(p, lp(15, 15));
            gap(activity, 9);
        }
        TextView v = label(text, sp(13), busy ? muted() : RED);
        oneLine(v);
        activity.addView(v, weight(0, 32));
        activity.setOnClickListener(x -> {
            if (!busy && !online)
                showDiagnostic();
        });
        if (canStop)
            activity.addView(chip("Stop", () -> {
                engine.cancel();
                status("Stopping…", false);
            }), lp(W, 34));
    }
    void showDiagnostic() {
        dialog("OpenCode engine", diagnostic, null, null, null, "Close", "Retry", false, () -> { boot(); return true; });
    }

    // ------------------------------------------------------------------ render
    private int previousTab = -1;
    private String previousPage = "";

    void render() {
        scope();
        if (root == null)
            return;
        String page = tab + "/" + project.root.getName() + "/" + chatName + "/" + folder + "/" + opened + "/" + review;
        if (composer != null && (tab == HOME || tab == AGENT))
            draft = composer.getText().toString();
        syncDraft();
        composer = null;
        stream = null;
        thinking = null;
        header.removeAllViews();
        body.removeAllViews();
        header.setVisibility(View.VISIBLE);
        if (tab == AGENT && !openingNote.isEmpty())
            loadingView();
        else if (tab == HOME)
            home();
        else if (tab == AGENT)
            conversation();
        else {
            header.setVisibility(View.GONE);
            switch (tab) {
                case FILES:
                    files();
                    break;
                case CHANGES:
                    changes();
                    break;
                case TERMINAL:
                    terminal();
                    break;
            }
        }
        if (previousTab != tab)
            enter(body, previousTab < 0 ? 0 : (tab == HOME ? -18 : 18), previousTab < 0 ? 12 : 0, 210);
        else if (!page.equals(previousPage))
            enter(body, 0, 6, 170);
        previousTab = tab;
        previousPage = page;
    }
    @Override
    LinearLayout pageHead(String heading) {
        LinearLayout head = row();
        pad(head, 8, 6);
        head.addView(iconButton("back", "Back", this::back), lp(42, 44));
        gap(head, 4);
        head.addView(title(heading), weight(0, 44));
        body.addView(head, lp(F, W));
        line(body);
        return head;
    }
    View hairline() {
        View v = new View(this);
        v.setBackgroundColor(STRONG_LINE);
        return v;
    }

    // ------------------------------------------------------------------ HOME
    /** App bar (same on Home and in a conversation): logo, search, settings. */
    void appBar() {
        header.setPadding(dp(12), 0, dp(8), 0);
        header.setBackgroundColor(BG);
        header.setMinimumHeight(dp(APP_BAR));
        View logo = logo(19);
        logo.setContentDescription("Home");
        if (tab != HOME)
            press(logo, 0, 22, 0, this::goHome);
        header.addView(logo, lp(36, APP_BAR));
        spacer(header);
        View search = ag("search", TEXT, 19);
        press(search, 0, 20, 0, this::searchConversations);
        search.setContentDescription("Search conversations");
        header.addView(search, lp(40, 40));
        gap(header, 8);
        View gear = ag("gear", TEXT, 19);
        press(gear, 0, 20, 0, this::openSettings);
        gear.setContentDescription("Settings");
        header.addView(gear, lp(40, 40));
        body.addView(hairline(), new LinearLayout.LayoutParams(F, Math.max(1, dp(.8f))));
    }

    LinearLayout homeProjects, homeConvos;
    View homeProjChev, homeConvChev, envRow;

    void home() {
        appBar();

        LinearLayout c = col();
        c.setPadding(dp(8), dp(8), dp(8), dp(8));
        c.addView(navRow("clock", "Automations", () -> new AutomationsScreen(this).show()), lp(F, 38));
        c.addView(navRow("grid", "Plugins", () -> new PluginsScreen(this).show()), lp(F, 38));
        gap(c, 6);

        boolean projectsOpen = prefs.getBoolean("ag.projectsOpen", true);
        LinearLayout projBody = col();
        homeProjects = projBody;
        LinearLayout ph = sectionHead("Projects", projectsOpen, () -> {
            prefs.edit().putBoolean("ag.projectsOpen", !projectsOpen).apply();
            render();
        });
        View filter = ag("filter", muted(), 17);
        press(filter, 0, 20, 0, () -> {
            String[] opts = {"Last Updated", "Last Prompt"};
            choose("Sort by", opts, "prompt".equals(prefs.getString("ag.sort", "updated")) ? 1 : 0, i -> {
                prefs.edit().putString("ag.sort", i == 1 ? "prompt" : "updated").apply();
                render();
            });
        });
        filter.setContentDescription("Sort");
        ph.addView(filter, lp(36, 36));
        View newFolder = ag("folderPlus", muted(), 17);
        press(newFolder, 0, 20, 0, () -> {
            if (!idle(newFolder::performClick)) // starting up / a job runs: opens as soon as it ends
                return;
            menu(null, new String[] {"New project", "Import folder", "Import ZIP"}, i -> {
                if (i == 0)
                    create(0);
                else
                    create(i == 1 ? FOLDER : ZIP);
            });
        });
        newFolder.setContentDescription("New project");
        ph.addView(newFolder, lp(36, 36));
        c.addView(ph);
        homeProjChev = sectionChevron;
        c.addView(projBody, lp(F, W));
        projBody.setVisibility(projectsOpen ? View.VISIBLE : View.GONE);
        {
            Set<String> expanded = new HashSet<>(prefs.getStringSet("ag.expanded", new HashSet<String>()));
            for (File p : projectDirs()) {
                String name = p.getName();
                boolean open = expanded.contains(name);
                LinearLayout r = row();
                pad(r, 8, 0);
                r.addView(ag(open ? "folderOpen" : "folderOutline", muted(), 17), lp(20, 37));
                gap(r, 10);
                TextView t = label(name, ts(15.5f), open ? TEXT : NAV);
                oneLine(t);
                r.addView(t, weight(0, 37));
                View plus = ag("plus", muted(), 17);
                press(plus, 0, 20, 0, () -> {
                    if (openNew(name))
                        focus(composer);
                });
                plus.setContentDescription("New conversation in " + name);
                r.addView(plus, lp(36, 36));
                press(r, 0, 10, 0, () -> {
                    Set<String> next = new HashSet<>(prefs.getStringSet("ag.expanded", new HashSet<String>()));
                    if (!next.remove(name))
                        next.add(name);
                    prefs.edit().putStringSet("ag.expanded", next).putString("ag.homeProject", name).apply();
                    render();
                });
                r.setOnLongClickListener(v -> {
                    projectMenu(name);
                    return true;
                });
                projBody.addView(r, lp(F, 37));
                if (open) {
                    List<File> list = chatFiles(p);
                    for (File f : list) projBody.addView(chatRow(name, f, true), lp(F, 37));
                    if (list.isEmpty()) {
                        TextView none = label("No conversations", sp(14), DIM);
                        none.setPadding(dp(46), 0, 0, 0);
                        projBody.addView(none, lp(F, 38));
                    }
                    gap(projBody, 4);
                }
            }
        }
        if (projBody.getChildCount() == 0) {
            TextView none = label("No projects yet. Tap the folder icon to create or import one.", ts(14), DIM);
            none.setPadding(dp(8), dp(6), dp(8), dp(8));
            projBody.addView(none, lp(F, W));
        }
        gap(c, 14);
        boolean convosOpen = prefs.getBoolean("ag.convosOpen", true);
        LinearLayout chh = sectionHead("Conversations", convosOpen, () -> {
            prefs.edit().putBoolean("ag.convosOpen", !convosOpen).apply();
            render();
        });
        View plus = ag("plus", muted(), 17);
        press(plus, 0, 20, 0, () -> {
            if (openNew(SCRATCH))
                focus(composer);
        });
        plus.setContentDescription("New conversation");
        chh.addView(plus, lp(36, 36));
        c.addView(chh);
        homeConvChev = sectionChevron;
        LinearLayout convBody = col();
        homeConvos = convBody;
        convBody.setVisibility(convosOpen ? View.VISIBLE : View.GONE);
        c.addView(convBody, lp(F, W));
        List<File> standalone = chatFiles(new File(projects, SCRATCH));
        for (File f : standalone) convBody.addView(chatRow(SCRATCH, f, false), lp(F, 37));
        if (standalone.isEmpty()) {
            TextView none = label("No conversations yet. Ask anything below to start one.", ts(14), DIM);
            none.setPadding(dp(8), dp(6), dp(8), dp(8));
            convBody.addView(none, lp(F, W));
        }
        gap(c, 24);
        ScrollView s = scroll(c);
        body.addView(s, weight(F, 0));
        envRow = chipRow(true);
        envRow.setVisibility(View.GONE);
        body.addView(envRow, margin(F, W, 10, 0, 10, 2));
        body.addView(composerCard(true), margin(F, W, 3, 2, 3, 6));
        composer.setOnFocusChangeListener((v, has) -> homeFocus(has));
        if (composer.hasFocus())
            homeFocus(true);
    }
    /** Focusing the composer on Home folds the lists and shows the environment / project row. */
    void homeFocus(boolean on) {
        if (tab != HOME || homeProjects == null)
            return;
        boolean compose = on || (composer != null && composer.getText().length() > 0 && composer.hasFocus());
        boolean po = !compose && prefs.getBoolean("ag.projectsOpen", true);
        boolean co = !compose && prefs.getBoolean("ag.convosOpen", true);
        homeProjects.setVisibility(po ? View.VISIBLE : View.GONE);
        homeConvos.setVisibility(co ? View.VISIBLE : View.GONE);
        if (homeProjChev != null)
            homeProjChev.animate().rotation(po ? 0 : -90).setDuration(150).start();
        if (homeConvChev != null)
            homeConvChev.animate().rotation(co ? 0 : -90).setDuration(150).start();
        if (envRow != null) {
            boolean was = envRow.getVisibility() == View.VISIBLE;
            envRow.setVisibility(compose ? View.VISIBLE : View.GONE);
            if (compose && !was)
                enter(envRow, 0, 8, 170);
        }
    }
    /** Chips above the composer: (Home) device + project; (both) conversation mode; (conversation) permission preset. */
    /** The chip row on screen and which kind it is, so a mode/preset change swaps just it (no full re-render). */
    View chipRowView;
    boolean chipRowHome;
    void refreshChips() {
        View old = chipRowView;
        android.view.ViewParent vp = old == null ? null : old.getParent();
        if (!(vp instanceof ViewGroup)) {
            render();
            return;
        }
        ViewGroup parent = (ViewGroup) vp;
        boolean home = chipRowHome;
        int at = parent.indexOfChild(old);
        ViewGroup.LayoutParams lp = old.getLayoutParams();
        int vis = old.getVisibility();
        View fresh = chipRow(home);
        fresh.setVisibility(vis);
        parent.removeViewAt(at);
        parent.addView(fresh, at, lp);
        if (home && old == envRow)
            envRow = fresh;
    }
    LinearLayout chipRow(boolean home) {
        LinearLayout r = row();
        if (home) {
            r.addView(envChip("computer", "This Phone", NAV, () -> choose("Run on",
                    new String[] {"This Phone  ·  on-device OpenCode engine"}, 0, i -> {})));
            gap(r, 10);
            String hp = prefs.getString("ag.homeProject", SCRATCH);
            if (!new File(projects, hp).isDirectory())
                hp = SCRATCH;
            String label = hp.equals(SCRATCH) ? "No Project" : hp;
            r.addView(envChip(hp.equals(SCRATCH) ? null : "folderOutline", label, NAV, this::projectChooser));
            gap(r, 14);
        }
        boolean fast = Prefs.fast();
        r.addView(envChip(fast ? "bolt" : "checklist", fast ? "Fast" : "Planning", NAV, this::modeSheet));
        if (!home) {
            gap(r, 10);
            String preset = Prefs.presetLabel(policy.preset());
            r.addView(envChip(preset.equals("Yolo") ? "rocket_launch" : preset.equals("Auto") ? "auto_awesome" : "shield",
                    preset, NAV, this::presetSheet));
        }
        if (home) {
            HorizontalScrollView hs = new HorizontalScrollView(this);
            hs.setHorizontalScrollBarEnabled(false);
            hs.addView(r);
            LinearLayout wrap = row();
            wrap.addView(hs, lp(F, W));
            chipRowView = wrap;
            chipRowHome = true;
            return wrap;
        }
        // Conversation: mode, preset and the context ring always fit the width (narrow phone, large font): the chips'
        // labels shorten with an ellipsis instead of the row running off screen.
        FitRow wrap = new FitRow();
        while (r.getChildCount() > 0) {
            View v = r.getChildAt(0);
            ViewGroup.LayoutParams vl = v.getLayoutParams();
            r.removeViewAt(0);
            wrap.addView(v, vl);
        }
        wrap.addView(new View(this), weight(0, 1));
        wrap.addView(contextChip(), lp(W, 32));
        chipRowView = wrap;
        chipRowHome = false;
        return wrap;
    }
    /**
     * A row of chips that never overflows: when its children are wider than the row, the labels of its chips (the
     * TextViews inside its LinearLayout children, not the context ring) are capped to the same width, widest first,
     * down to nothing, so icons, chevrons and the ring stay whole. Setters run only when a cap changes (no layout loop).
     */
    final class FitRow extends LinearLayout {
        FitRow() {
            super(MainActivity.this);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
        }
        @Override
        protected void onMeasure(int ws, int hs) {
            if (MeasureSpec.getMode(ws) != MeasureSpec.UNSPECIFIED) {
                List<TextView> labels = new ArrayList<>();
                int need = getPaddingLeft() + getPaddingRight();
                for (int i = 0; i < getChildCount(); i++) {
                    View c = getChildAt(i);
                    if (c.getVisibility() == GONE)
                        continue;
                    LayoutParams l = (LayoutParams) c.getLayoutParams();
                    c.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                            getChildMeasureSpec(hs, getPaddingTop() + getPaddingBottom(), l.height));
                    need += (l.weight > 0 ? 0 : c.getMeasuredWidth()) + l.leftMargin + l.rightMargin;
                    if (c instanceof ContextChip || !(c instanceof ViewGroup))
                        continue;
                    ViewGroup g = (ViewGroup) c;
                    for (int j = 0; j < g.getChildCount(); j++)
                        if (g.getChildAt(j) instanceof TextView && !(g.getChildAt(j) instanceof EditText)) {
                            TextView t = (TextView) g.getChildAt(j);
                            need += natural(t) - t.getMeasuredWidth(); // as if no cap were set
                            labels.add(t);
                        }
                }
                int over = need - MeasureSpec.getSize(ws);
                int cap = Integer.MAX_VALUE;
                if (over > 0 && !labels.isEmpty()) {
                    int lo = 0, hi = 0;
                    for (TextView t : labels) hi = Math.max(hi, natural(t));
                    while (lo < hi) { // the largest cap that removes at least `over` pixels
                        int mid = (lo + hi + 1) / 2, cut = 0;
                        for (TextView t : labels) cut += Math.max(0, natural(t) - mid);
                        if (cut >= over)
                            lo = mid;
                        else
                            hi = mid - 1;
                    }
                    cap = lo;
                }
                for (TextView t : labels)
                    if (t.getMaxWidth() != cap) {
                        t.setEllipsize(TextUtils.TruncateAt.END);
                        t.setMaxWidth(cap);
                    }
            }
            super.onMeasure(ws, hs);
        }
        int natural(TextView t) {
            return (int) Math.ceil(t.getPaint().measureText(t.getText().toString())) + t.getCompoundPaddingLeft()
                    + t.getCompoundPaddingRight();
        }
    }
    void coOff() {
        coSticky = false;
        saveChat();
        {}
        render();
    }
    View envChip(String icon, String text, int color, Runnable fn) {
        LinearLayout c = row();
        pad(c, 6, 0);
        if (icon != null) {
            View s = sym(icon, color, 16); // Lucide drawable when there is one, else the drawn icon
            c.addView(s != null ? s : ag(icon, color, 16), lp(18, 32));
            gap(c, 6);
        }
        TextView t = label(text.length() > 24 ? text.substring(0, 23) + "…" : text, ts(14), color);
        t.setSingleLine(true);
        c.addView(t, lp(W, W));
        gap(c, 4);
        c.addView(ag("chevron", MUTED, 15), lp(16, 32));
        press(c, 0, 14, 0, () -> {
            hideIme();
            fn.run();
        });
        return c;
    }
    void projectChooser() {
        List<File> dirs = projectDirs();
        String[] opts = new String[dirs.size() + 1];
        opts[0] = "No Project";
        String cur = prefs.getString("ag.homeProject", SCRATCH);
        int sel = 0;
        for (int i = 0; i < dirs.size(); i++) {
            opts[i + 1] = dirs.get(i).getName();
            if (opts[i + 1].equals(cur))
                sel = i + 1;
        }
        choose("Select Project", opts, sel, i -> {
            prefs.edit().putString("ag.homeProject", i == 0 ? SCRATCH : opts[i]).apply();
            render();
        });
    }
    void modeSheet() {
        String[] opts = {"Planning  ·  plans first, artifacts for review", "Fast  ·  executes directly"};
        choose("Conversation mode", opts, Prefs.fast() ? 1 : 0, i -> {
            Prefs.put(Prefs.MODE, i == 1 ? "fast" : "planning");
            refreshChips();
        });
    }
    LinearLayout navRow(String kind, String text, Runnable fn) {
        LinearLayout r = row();
        pad(r, 8, 0);
        r.addView(ag(kind, TEXT, 17), lp(20, 38));
        gap(r, 10);
        r.addView(label(text, ts(15.5f), TEXT), weight(0, 38));
        press(r, 0, 12, 0, () -> {
            hideIme();
            fn.run();
        });
        return r;
    }
    View sectionChevron;
    LinearLayout sectionHead(String text, boolean open, Runnable toggle) {
        LinearLayout h = row();
        pad(h, 8, 0);
        h.setMinimumHeight(dp(40));
        LinearLayout left = row();
        left.addView(label(text, ts(15), muted()));
        gap(left, 4);
        View chev = ag("chevron", muted(), 16);
        chev.setRotation(open ? 0 : -90);
        sectionChevron = chev;
        left.addView(chev, lp(18, 28));
        h.addView(left, lp(W, 40));
        spacer(h);
        press(h, 0, 10, 0, toggle);
        return h;
    }
    View chatRow(String projectName, File f, boolean nested) {
        Meta m = meta(f);
        LinearLayout r = row();
        r.setPadding(dp(nested ? 38 : 8), 0, dp(8), 0);
        String k = key(projectName, f.getName());
        if (m.pinned) {
            r.addView(ag("pin", muted(), 14), lp(18, 40));
            gap(r, 6);
        }
        TextView t = label(m.title, ts(15.5f), TEXT);
        oneLine(t);
        r.addView(t, weight(0, 37));
        gap(r, 10);
        boolean live = runs.containsKey(k); // every chat that is running shows it, not only the open one
        if (live) {
            ProgressBar p = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
            r.addView(p, lp(14, 14));
        } else if (unread().contains(k)) {
            View dot = new View(this);
            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(ACCENT);
            dot.setBackground(d);
            r.addView(dot, lp(8, 8));
            gap(r, 8);
        }
        if (!live)
        {
            long at = sortTime(m, f);
            TextView tv = label(ago(at), ts(14.5f), muted());
            tv.setTag(new Ago(at));
            r.addView(tv);
        }
        press(r, 0, 10, 0, () -> openConversation(projectName, f.getName()));
        r.setOnLongClickListener(v -> {
            chatMenu(projectName, f.getName());
            return true;
        });
        return r;
    }
    long sortTime(Meta m, File f) {
        return "prompt".equals(prefs.getString("ag.sort", "updated")) ? m.prompted : f.lastModified();
    }
    /** Tag on a "5m" label so the minute ticker keeps it current while the list stays on screen. */
    static final class Ago {
        final long t;
        Ago(long t) {
            this.t = t;
        }
    }
    private final Runnable agoTick = new Runnable() {
        @Override
        public void run() {
            if (!visible)
                return;
            refreshAgo(getWindow().getDecorView());
            MAIN_HANDLER.postDelayed(this, 30_000);
        }
    };
    static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static void refreshAgo(View v) {
        if (v instanceof TextView && v.getTag() instanceof Ago) {
            String now = ago(((Ago) v.getTag()).t);
            if (!now.contentEquals(((TextView) v).getText()))
                ((TextView) v).setText(now);
        } else if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++)
                refreshAgo(g.getChildAt(i));
        }
    }
    static String ago(long t) {
        long s = Math.max(0, (System.currentTimeMillis() - t) / 1000);
        if (s < 60)
            return "now";
        if (s < 3600)
            return (s / 60) + "m";
        if (s < 86400)
            return (s / 3600) + "h";
        if (s < 86400L * 30)
            return (s / 86400) + "d";
        if (s < 86400L * 365)
            return (s / (86400L * 30)) + "mo";
        return (s / (86400L * 365)) + "y";
    }
    List<File> projectDirs() {
        List<File> out = new ArrayList<>();
        try {
            for (File p : Project.children(projects))
                if (p.isDirectory() && Project.valid(p.getName()) && !p.getName().equals(SCRATCH))
                    out.add(p);
        } catch (Exception ignored) {
        }
        final Map<File, Long> times = new HashMap<>();
        for (File p : out) {
            long t = p.lastModified();
            for (File f : chatFiles(p)) t = Math.max(t, sortTime(meta(f), f));
            times.put(p, t);
        }
        Collections.sort(out, (a, b) -> Long.compare(times.get(b), times.get(a)));
        return out;
    }
    List<File> chatFiles(File projectRoot) {
        List<File> out = new ArrayList<>();
        File[] all = new File(projectRoot, "chats").listFiles((d, n) -> n.endsWith(".json"));
        if (all == null)
            return out;
        out.addAll(Arrays.asList(all));
        Collections.sort(out, (a, b) -> {
            Meta x = meta(a), y = meta(b);
            if (x.pinned != y.pinned)
                return x.pinned ? -1 : 1;
            return Long.compare(sortTime(y, b), sortTime(x, a));
        });
        return out;
    }

    /** Every conversation an automation's runs made (all projects), newest first: {project name, file}. */
    List<String[]> automationRuns(String id) {
        List<String[]> out = new ArrayList<>();
        List<File> dirs = projectDirs();
        dirs.add(new File(projects, SCRATCH));
        List<File> files = new ArrayList<>();
        for (File p : dirs) {
            File[] all = new File(p, "chats").listFiles((d, n) -> n.endsWith(".json"));
            if (all != null)
                for (File f : all)
                    if (id.equals(meta(f).automation))
                        files.add(f);
        }
        Collections.sort(files, (a, b) -> Long.compare(meta(b).prompted, meta(a).prompted));
        for (File f : files)
            out.add(new String[] {f.getParentFile().getParentFile().getName(), f.getName()});
        return out;
    }
    static final class Meta {
        String title = "Untitled", text = "", automation = "";
        long modified, prompted;
        boolean pinned;
    }
    final Map<String, Meta> metas = new HashMap<>();
    Meta meta(File f) {
        Meta m = metas.get(f.getPath());
        if (m != null && m.modified == f.lastModified())
            return m;
        m = new Meta();
        m.modified = f.lastModified();
        m.prompted = f.lastModified();
        try {
            JSONObject o = new JSONObject(Project.text(f));
            m.pinned = o.optBoolean("pinned");
            m.automation = o.optString("automation", "");
            m.prompted = o.optLong("prompted", f.lastModified());
            JSONArray msgs = o.optJSONArray("messages");
            String first = "";
            StringBuilder all = new StringBuilder();
            if (msgs != null)
                for (int i = 0; i < msgs.length(); i++) {
                    JSONObject x = msgs.optJSONObject(i);
                    if (x == null)
                        continue;
                    String role = x.optString("role");
                    if (role.equals("user") && first.isEmpty())
                        first = x.optString("text");
                    if ((role.equals("user") || role.equals("assistant")) && all.length() < 20000)
                        all.append(x.optString("text")).append('\n');
                }
            String title = o.optString("title", "");
            m.title = !title.isEmpty() ? title : first.isEmpty() ? "Untitled" : titleFrom(first);
            m.text = all.toString().toLowerCase(Locale.ROOT);
        } catch (Exception ignored) {
        }
        metas.put(f.getPath(), m);
        return m;
    }
    static String titleFrom(String prompt) {
        String t = prompt.trim().replaceAll("\\s+", " ");
        if (t.startsWith("/") && t.indexOf(' ') > 0)
            t = t.substring(t.indexOf(' ') + 1).trim();
        return t.length() > 60 ? t.substring(0, 60).trim() + "…" : t;
    }
    static String key(String projectName, String chat) {
        return projectName + "/" + chat;
    }
    Set<String> unreadCache;
    Set<String> unread() {
        if (unreadCache == null)
            unreadCache = new HashSet<>(prefs.getStringSet("ag.unread", new HashSet<String>()));
        return unreadCache;
    }
    void saveUnread() {
        prefs.edit().putStringSet("ag.unread", new HashSet<>(unread())).apply();
    }

    void projectMenu(String name) {
        String[] opts = {"Files", "Terminal", "History", "Export ZIP", "Rename", "Delete"};
        menu(name, opts, j -> {
            int i = j == 2 ? -1 : j > 2 ? j - 1 : j; // History sits after Terminal; the rest keep their numbers
            if (!idle(() -> projectMenu(name)))
                return;
            if (!name.equals(project.root.getName())) {
                try {
                    load(name);
                } catch (Exception e) {
                    alert("Open project", message(e));
                    return;
                }
            }
            if (i == -1) {
                historySheet();
                return;
            }
            tab = HOME;
            switch (i) {
                case 0:
                    sub(FILES);
                    break;
                case 1:
                    sub(TERMINAL);
                    break;
                case 2:
                    startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                                                   .setType("application/zip")
                                                   .addCategory(Intent.CATEGORY_OPENABLE)
                                                   .putExtra(Intent.EXTRA_TITLE, name + ".zip"),
                            EXPORT);
                    break;
                case 3:
                    renameProject(name);
                    break;
                case 4:
                    deleteProject(name);
                    break;
            }
        });
    }
    void renameProject(String name) {
        prompt("Rename project", "Project name", name, next -> {
            if (next.equals(name))
                return;
            if (!Project.valid(next) || next.equals(SCRATCH)) {
                tip("Use letters, numbers, spaces, dots or dashes");
                return;
            }
            File to = new File(projects, next);
            if (to.exists()) {
                tip("Name already in use");
                return;
            }
            if (!new File(projects, name).renameTo(to)) {
                tip("Couldn’t rename");
                return;
            }
            Set<String> ex = new HashSet<>(prefs.getStringSet("ag.expanded", new HashSet<String>()));
            if (ex.remove(name))
                ex.add(next);
            Set<String> un = unread(), moved = new HashSet<>();
            for (String k : new ArrayList<>(un))
                if (k.startsWith(name + "/")) {
                    un.remove(k);
                    moved.add(next + k.substring(name.length()));
                }
            un.addAll(moved);
            saveUnread();
            prefs.edit().putStringSet("ag.expanded", ex).apply();
            metas.clear();
            try {
                load(next);
            } catch (Exception e) {
                alert("Rename project", message(e));
            }
            tab = HOME;
            render();
        });
    }
    void deleteProject(String name) {
        Page pg = page("Delete project", "Danger zone");
        LinearLayout card = card();
        card.setBackground(bg(BG, 16, 0xff5c2b29));
        TextView warn = label("Deleting “" + name + "” permanently removes its files, conversations and artifacts "
                        + "from this phone. Export a ZIP first if you want to keep them.",
                sp(15), muted());
        warn.setLineSpacing(dp(4), 1);
        pad(warn, 18, 16);
        card.addView(warn);
        divider(card);
        LinearLayout actions = row();
        pad(actions, 16, 14);
        spacer(actions);
        actions.addView(chip("Cancel", pg.dialog::dismiss));
        gap(actions, 10);
        TextView del = label("Delete project", sp(15), 0xffffffff);
        pad(del, 18, 10);
        press(del, 0xffb3261e, 20, 0, () -> {
            pg.dialog.dismiss();
            job("Deleting project", false, () -> Project.erase(new File(projects, name)), () -> {
                metas.clear();
                for (String k : new ArrayList<>(unread()))
                    if (k.startsWith(name + "/"))
                        unread().remove(k);
                saveUnread();
                if (project.root.getName().equals(name))
                    try {
                        load(SCRATCH);
                    } catch (Exception ignored) {
                    }
                tab = HOME;
                render();
                {}
            });
        });
        actions.addView(del);
        card.addView(actions);
        pg.content.addView(card, lp(F, W));
        pg.dialog.show();
    }
    void chatMenu(String projectName, String file) {
        File f = new File(new File(new File(projects, projectName), "chats"), file);
        Meta m = meta(f);
        boolean current = file.equals(chatName) && project != null && project.root.getName().equals(projectName);
        if (current && coSticky) {
            menu(m.title, new String[] {"Rename", m.pinned ? "Unpin" : "Pin", "Fork", "Turn off Co mode", "Delete"}, i -> {
                if (i == 3)
                    coOff();
                else
                    chatMenuPick(f, m, projectName, file, i == 4 ? 3 : i);
            });
            return;
        }
        String[] opts = {"Rename", m.pinned ? "Unpin" : "Pin", "Fork", "Delete"};
        menu(m.title, opts, i -> chatMenuPick(f, m, projectName, file, i));
    }
    void chatMenuPick(File f, Meta m, String projectName, String file, int i) {
        {
            if (i == 0)
                prompt("Rename conversation", "Title", m.title, t -> {
                    if (!t.isEmpty())
                        updateChat(f, "title", t);
                });
            else if (i == 1)
                updateChat(f, "pinned", !m.pinned);
            else if (i == 2)
                fork(projectName, file);
            else
                confirmDelete(m.title, projectName, file);
        }
    }
    void updateChat(File f, String field, Object value) {
        try {
            boolean current = f.getName().equals(chatName) && f.getParentFile().getParentFile().equals(project.root);
            if (current && "title".equals(field))
                chatTitle = String.valueOf(value);
            if (current && "pinned".equals(field))
                chatPinned = (Boolean) value;
            ChatRun live = runs.get(key(f.getParentFile().getParentFile().getName(), f.getName()));
            if (live != null && !shown(live)) { // its run saves the chat when it ends: give it the change too
                if ("title".equals(field))
                    live.chatTitle = String.valueOf(value);
                if ("pinned".equals(field))
                    live.chatPinned = (Boolean) value;
            }
            JSONObject o = f.isFile() ? new JSONObject(Project.text(f)) : new JSONObject();
            o.put(field, value);
            Project.write(f, o.toString());
            render();
        } catch (Exception e) {
            tip("Couldn’t update conversation");
        }
    }
    /** Delete a conversation; a standalone one can take its own files with it (on by default). */
    void confirmDelete(String title, String projectName, String file) {
        File own = Project.spaceDir(projects, projectName, file);
        boolean hasFiles = false;
        try {
            hasFiles = own != null && !Project.list(new File(own, "files")).isEmpty();
        } catch (Exception ignored) {
        }
        String msg = "“\u2068" + title + "\u2069” and its artifacts will be removed.";
        if (!hasFiles) {
            confirm("Delete conversation?", msg, "Delete", () -> deleteChat(projectName, file, false));
            return;
        }
        final boolean[] withFiles = {true};
        LinearLayout r = row();
        TextView t = label("Also delete this conversation’s files", ts(15), TEXT);
        r.addView(t, weight(0, W));
        r.addView(toggle(true, on -> withFiles[0] = on));
        dialog("Delete conversation?", msg, r, null, null, "Cancel", "Delete", true, () -> {
            deleteChat(projectName, file, withFiles[0]);
            return true;
        });
    }
    void deleteChat(String projectName, String file) {
        deleteChat(projectName, file, false);
    }
    void deleteChat(String projectName, String file, boolean withFiles) {
        ChatRun live = runs.get(key(projectName, file));
        if (live != null) {
            if (shown(live))
                afterStop(() -> deleteChat(projectName, file, withFiles));
            else { // not on screen: stop it, then delete once it has ended
                live.after.clear();
                stopRun(live);
                MAIN_HANDLER.postDelayed(() -> deleteChat(projectName, file, withFiles), 600);
            }
            return;
        }
        try {
            File dir = new File(new File(projects, projectName), "chats");
            new File(dir, file).delete();
            Palace.forgetChat(this, file);
            getSharedPreferences("palace_marks", MODE_PRIVATE).edit().remove(projectName + "/" + file).apply();
            Project.erase(Artifacts.brain(dir, file));
            File own = Project.spaceDir(projects, projectName, file);
            if (withFiles && own != null && !stageBusy(projectName + "#" + own.getName()))
                Project.erase(own);
            // Co / swarm state folders of this chat ("<chat>-<run>.co") go with it.
            String base = file.endsWith(".json") ? file.substring(0, file.length() - 5) : file;
            File[] left = dir.listFiles();
            if (left != null)
                for (File x : left)
                    if (x.getName().startsWith(base + "-") && (x.getName().endsWith(".co") || x.getName().endsWith(".swarm")))
                        Project.erase(x);
        } catch (Exception ignored) {
        }
        unread().remove(key(projectName, file));
        saveUnread();
        if (projectName.equals(project.root.getName()) && file.equals(chatName)) {
            resetChat();
            tab = HOME;
            homeFocus(false);
        }
        render();
    }
    void fork(String projectName, String file) {
        if (!idle(() -> fork(projectName, file)))
            return;
        try {
            File dir = new File(new File(projects, projectName), "chats");
            JSONObject o = new JSONObject(Project.text(new File(dir, file)));
            String name = System.currentTimeMillis() + ".json";
            Meta m = meta(new File(dir, file));
            o.put("title", "Fork of " + m.title);
            o.put("session", "");
            o.put("pinned", false);
            Project.write(new File(dir, name), o.toString());
            File from = Artifacts.brain(dir, file);
            if (from.isDirectory())
                copyDir(from, Artifacts.brain(dir, name));
            copyChatFiles(projectName, file, name);
            openConversation(projectName, name);
            {}
        } catch (Exception e) {
            alert("Fork conversation", message(e));
        }
    }
    /** A branch or fork of a standalone conversation starts with a copy of that conversation's files. */
    void copyChatFiles(String projectName, String from, String to) {
        File dest = Project.spaceDir(projects, projectName, to);
        if (dest == null)
            return;
        try {
            Project src = new Project(projects, projectName, from);
            if (!src.home.equals(dest))
                Project.copyTree(src.files, new File(dest, "files"));
        } catch (Exception e) {
            alert("Conversation files", message(e));
        }
    }
    static void copyDir(File from, File to) throws IOException {
        to.mkdirs();
        File[] list = from.listFiles();
        if (list == null)
            return;
        for (File f : list) {
            File t = new File(to, f.getName());
            if (f.isDirectory())
                copyDir(f, t);
            else
                java.nio.file.Files.copy(f.toPath(), t.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }
    void searchConversations() {
        LinearLayout c = col();
        Dialog d = sheet("Search", c);
        EditText q = input("Search conversations");
        q.setBackground(bg(COMPOSER, 14, STRONG_LINE));
        c.addView(q, lp(F, 48));
        gap(c, 10);
        LinearLayout results = col();
        c.addView(results, lp(F, W));
        Runnable update = () -> {
            results.removeAllViews();
            String s = q.getText().toString().trim().toLowerCase(Locale.ROOT);
            int count = 0;
            List<File> dirs = projectDirs();
            dirs.add(new File(projects, SCRATCH));
            for (File p : dirs) {
                String pn = p.getName();
                for (File f : chatFiles(p)) {
                    Meta m = meta(f);
                    if (!s.isEmpty() && !m.title.toLowerCase(Locale.ROOT).contains(s)
                            && !pn.toLowerCase(Locale.ROOT).contains(s) && !m.text.contains(s))
                        continue;
                    if (count++ >= 60)
                        break;
                    LinearLayout r = col();
                    pad(r, 10, 8);
                    TextView t = label(m.title, sp(15.5f), TEXT);
                    oneLine(t);
                    r.addView(t);
                    gap(r, 3);
                    r.addView(label((pn.equals(SCRATCH) ? "Conversations" : pn) + "  ·  " + ago(f.lastModified()),
                            sp(13), muted()));
                    press(r, 0, 12, 0, () -> {
                        d.dismiss();
                        openConversation(pn, f.getName());
                    });
                    results.addView(r, lp(F, W));
                }
            }
            if (count == 0)
                results.addView(label("No conversations found", sp(14), muted()), lp(F, 44));
        };
        q.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c2) {}
            public void onTextChanged(CharSequence s, int a, int b, int c2) {}
            public void afterTextChanged(Editable s) {
                update.run();
            }
        });
        update.run();
        d.show();
        focus(q);
    }

    // ------------------------------------------------------------------ conversation navigation
    String chatTitle = "";
    /** Id of the automation whose run this conversation is ("" for a normal chat). */
    String chatAutomation = "";
    /** Co mode stays on for a conversation once /co was used in it (the conversation menu turns it off). */
    boolean coSticky;
    /** A message sent while the engine was still starting; submitted once it is online. */
    String pendingSubmit;
    boolean chatPinned;

    boolean openNew(String projectName) {
        if (!idle(() -> openNew(projectName)))
            return false;
        try {
            if (!projectName.equals(project.root.getName()))
                load(projectName);
        } catch (Exception e) {
            alert("Open project", message(e));
            return false;
        }
        resetChat();
        prefs.edit().putString("ag.homeProject", projectName).apply();
        tab = AGENT;
        render();
        return true;
    }
    void openConversation(String projectName, String file) {
        pendingOpen = null;
        openingNote = "";
        String k = key(projectName, file);
        if (!(projectName.equals(project.root.getName()) && file.equals(chatName))) {
            // Showing a conversation reads files only: it waits for a run or a job, never for the engine to boot.
            if (!openableNow() && !idle(() -> openConversation(projectName, file)))
                return;
            try {
                if (!projectName.equals(project.root.getName()))
                    load(projectName);
            } catch (Exception e) {
                alert("Open project", message(e));
                return;
            }
            persistDraft(); // readChat resets the chat; the draft is restored for the new one on render
            readChat(file);
        }
        if (unread().remove(k))
            saveUnread();
        prefs.edit().putString("ag.homeProject", projectName).apply();
        tab = AGENT;
        render();
    }
    /**
     * A standalone conversation (not in a project) works on its own files: the project on screen follows the
     * conversation shown, so Files, review and history show only that conversation's files. A conversation not sent
     * yet keeps what is added to it in a "new" folder that becomes its own once it gets its name.
     */
    void scope() {
        if (project == null || !project.root.getName().equals(SCRATCH))
            return;
        String want = Project.spaceOf(project.root, chatName);
        if (want.equals(project.space))
            return;
        try {
            Project was = project;
            File target = want.isEmpty() ? null : new File(new File(was.root, Project.SPACES), want);
            if (was.space.equals(Project.NEW) && target != null && !target.exists() && !stageBusy(was.id)
                    && !Project.list(was.files).isEmpty())
                Project.move(was.home, target);
            project = new Project(projects, SCRATCH, chatName);
            changed = project.pending() ? project.differences() : new ArrayList<>();
            opened = folder = review = "";
            editor = null;
        } catch (Exception e) {
            android.util.Log.w("Owlbit", "conversation files", e);
        }
    }
    void resetChat() {
        persistDraft();
        stashShown(); // a live run keeps this conversation's state while another one is shown
        draftFor = null; // the next render loads the draft of whatever chat this becomes
        messages = new JSONArray();
        ctxTokens = 0;
        editIdx = -1;
        session = chatName = draft = attachment = chatTitle = chatAutomation = "";
        coSticky = false;
        chatPinned = false;
        mentions.clear();
        uploads.clear();
        queued.clear();
        unsent.clear();
        sessionAllow.clear();
        artifacts = null;
        policy.override = "";
        composer = null;
        scope();
    }
    // ------------------------------------------------------------------ per-chat drafts
    /** Key of the chat the text in {@link #draft} belongs to; null = not known yet (loaded on the next render). */
    String draftFor;
    /** Drafts are kept per chat: "home" (Home's composer), "new/<project>" (an unsaved new chat), "<project>/<chat>". */
    String currentDraftKey() {
        if (tab != HOME && tab != AGENT)
            return draftFor; // screens without a composer keep the draft of the chat they came from
        if (tab == HOME)
            return "home";
        if (project == null)
            return null;
        return chatName.isEmpty() ? "new/" + project.root.getName() : project.root.getName() + "/" + chatName;
    }
    String loadDraft(String k) {
        return k == null ? "" : prefs.getString("draft/" + k, "");
    }
    void storeDraft(String k, String text) {
        if (k == null || prefs == null)
            return;
        if (text == null || text.isEmpty())
            prefs.edit().remove("draft/" + k).apply();
        else
            prefs.edit().putString("draft/" + k, text).apply();
    }
    /** Saves the composer's text for the chat it belongs to (leaving a chat, onPause). */
    void persistDraft() {
        if (composer != null && (tab == HOME || tab == AGENT))
            draft = composer.getText().toString();
        if (draftFor != null)
            storeDraft(draftFor, draft);
    }
    /** On render: when the shown chat changed, store the old chat's draft and bring back the new one's. */
    void syncDraft() {
        String k = currentDraftKey();
        if (k == null)
            return;
        if (draftFor == null) {
            draftFor = k;
            if (draft.isEmpty())
                draft = loadDraft(k);
            return;
        }
        if (k.equals(draftFor))
            return;
        storeDraft(draftFor, draft);
        draftFor = k;
        draft = loadDraft(k);
    }
    void newChat() {
        if (!idle(() -> newChat()))
            return;
        resetChat();
        tab = AGENT;
        render();
    }
    String projectLabel() {
        String n = project.root.getName();
        return n.equals(SCRATCH) ? "Conversations" : n;
    }

    // ------------------------------------------------------------------ CONVERSATION
    void conversation() {
        root.post(this::prewarmChat);
        // Conversation header only: ‹  project / Conversation title   ⋮  ▤ — the Home app bar is
        // hidden inside a chat so the conversation gets the full height.
        LinearLayout bar = header;
        bar.setPadding(dp(2), 0, dp(4), 0);
        bar.setBackgroundColor(BG);
        bar.setMinimumHeight(dp(APP_BAR));
        View back = ag("chevronLeft", NAV, 22);
        press(back, 0, 20, 0, this::goHome);
        back.setContentDescription("Back");
        bar.addView(back, lp(40, 44));
        LinearLayout crumb = row();
        TextView pn = label(projectLabel(), ts(14.5f), muted());
        oneLine(pn);
        pn.setMaxWidth(dp(120));
        press(pn, 0, 10, 0, this::goHome);
        crumb.addView(pn);
        crumb.addView(label(" / ", ts(14.5f), DIM));
        String title = chatTitle.isEmpty() ? (messages.length() == 0 ? "New conversation" : firstPromptTitle()) : chatTitle;
        TextView tt = label(title, ts(14.5f), TEXT);
        oneLine(tt);
        crumb.addView(tt, weight(0, W));
        bar.addView(crumb, weight(0, 44));
        View more = ag("dots", NAV, 19);
        press(more, 0, 20, 0, this::conversationMenu);
        more.setContentDescription("More actions");
        bar.addView(more, lp(38, 40));
        View ov = ag("overview", NAV, 19);
        press(ov, 0, 20, 0, this::overview);
        ov.setContentDescription("Toggle overview panel");
        bar.addView(ov, lp(38, 40));
        body.addView(hairline(), new LinearLayout.LayoutParams(F, Math.max(1, dp(.8f))));

        stream = col();
        pad(stream, 18, 14);
        chatScroll = scroll(stream);
        FrameLayout chatFrame = new FrameLayout(this);
        chatFrame.addView(chatScroll, new FrameLayout.LayoutParams(F, F));
        View down = ag("chevron", TEXT, 20);
        down.setBackground(bg(0xff1d1e22, 18, STRONG_LINE));
        down.setElevation(dp(4));
        down.setContentDescription("Scroll to bottom");
        down.setOnClickListener(v -> {
            pinned = true;
            chatScroll.smoothScrollTo(0, stream.getHeight());
        });
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        dlp.bottomMargin = dp(10);
        down.setVisibility(View.GONE);
        chatFrame.addView(down, dlp);
        if (!chatName.equals(pinnedChat)) {
            pinnedChat = chatName;
            pinned = true;
        }
        LinearLayout st = stream;
        ScrollView sc = chatScroll;
        sc.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_MOVE || e.getAction() == MotionEvent.ACTION_UP)
                sc.post(() -> pinned = st.getHeight() - (sc.getScrollY() + sc.getHeight()) < dp(72));
            return false;
        });
        st.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (pinned && b - t != ob - ot && sc == chatScroll)
                sc.post(() -> sc.scrollTo(0, Math.max(0, st.getHeight() - sc.getHeight())));
        });
        chatScroll.setOnScrollChangeListener((v, x, y, ox, oy) -> {
            if (stream == null || chatScroll == null)
                return;
            if (stream.getHeight() - (y + chatScroll.getHeight()) < dp(72))
                pinned = true; // a fling back to the bottom picks the live end up again
            boolean far = stream.getHeight() - (y + chatScroll.getHeight()) > dp(240);
            if (far && down.getVisibility() != View.VISIBLE) {
                down.setVisibility(View.VISIBLE);
                down.setAlpha(0f);
                down.animate().alpha(1f).setDuration(150).start();
            } else if (!far && down.getVisibility() == View.VISIBLE)
                down.setVisibility(View.GONE);
        });
        body.addView(chatFrame, weight(F, 0));
        if (artifacts == null && !chatName.isEmpty()) {
            Artifacts made = new Artifacts(this, Artifacts.brain(chats(), chatName));
            made.onCommentsChanged = this::render;
            artifacts = made;
        }
        renderStream();
        LinearLayout bottom = col();
        if (artifacts != null && !artifacts.comments.isEmpty()) {
            LinearLayout chips = row();
            int n = artifacts.comments.size();
            TextView cm = label(n + (n == 1 ? " Comment" : " Comments") + "   ×", sp(13.5f), TEXT);
            pad(cm, 14, 7);
            press(cm, CONTROL, 16, 0, () -> confirm("Discard comments?",
                    "The queued artifact comments won’t be sent.", "Discard", () -> {
                        artifacts.comments.clear();
                        render();
                    }));
            chips.addView(cm);
            bottom.addView(chips, margin(W, W, 14, 0, 0, 6));
        }
        subSlot = col();
        bottom.addView(subSlot, margin(F, W, 4, 0, 4, 0));
        fillSubSlot();
        if (editing()) {
            View eb = editBar();
            bottom.addView(eb, margin(F, 36, 4, 0, 4, 6));
            enter(eb, 0, 6, 180);
        }
        bottom.addView(chipRow(false), margin(F, W, 7, 0, 7, 2));
        bottom.addView(composerCard(false), lp(F, W));
        body.addView(bottom, margin(F, W, 3, 2, 3, 6));
        scrollDown();
    }
    // ------------------------------------------------------------------ CO MODE (/co; /hive and /swarm are aliases)
    String lastRunProject = "", lastRunChat = "";
    CoMode coFor(String dirName) {
        CoMode co = CoMode.current;
        return co != null && co.dir.getName().equals(dirName) ? co : null;
    }
    void onCoChanged() {
        CoMode co = CoMode.current;
        if (co == null)
            return;
        ChatRun r = runs.get(co.chatKey);
        if (co.live && r != null) {
            if (shown(r))
                hideThinking(); // the live Co card in the conversation shows the team's state (one place, not three)
            String retry = co.retryLine();
            r.title = "Co mode · " + co.title;
            r.status = retry.isEmpty() ? co.summary() : retry;
            serviceUpdate();
        }
    }
    /** Coordinator narration: a normal assistant message in the conversation the run belongs to. */
    void coSay(String runProject, String runChat, String text) {
        runOnUiThread(() -> {
            String clean = redact(text);
            if (project != null && project.root.getName().equals(runProject) && chatName.equals(runChat)) {
                append("assistant", clean);
                saveChat();
            } else
                appendToChatFile(runProject, runChat, "assistant", clean);
            ChatRun r = runs.get(key(runProject, runChat));
            if (!resumed && r != null) {
                r.status = CoMode.firstLine(clean.replace("*", ""));
                serviceUpdate();
            }
        });
    }
    /** A message in the conversation a Co mode run belongs to (the user's words sent from the live view). */
    void coRecord(String runProject, String runChat, String role, String text) {
        runOnUiThread(() -> {
            if (project != null && project.root.getName().equals(runProject) && chatName.equals(runChat)) {
                append(role, text);
                saveChat();
            } else
                appendToChatFile(runProject, runChat, role, text);
        });
    }
    /**
     * The coordinator's reply that lists its team: the Co card (live view link) moves below it, so the reply ends
     * with the link like a normal message.
     */
    void coSayWithCard(String runProject, String runChat, String text, String dirName) {
        runOnUiThread(() -> {
            String clean = redact(text);
            boolean here = project != null && project.root.getName().equals(runProject) && chatName.equals(runChat);
            ChatRun r = runs.get(key(runProject, runChat));
            JSONArray msgs = here ? messages : r != null ? r.messages : null;
            if (msgs == null) {
                appendToChatFile(runProject, runChat, "assistant", clean);
                return;
            }
            for (int i = msgs.length() - 1; i >= 0; i--) {
                JSONObject m = msgs.optJSONObject(i);
                if (m != null && "co".equals(m.optString("role")) && dirName.equals(m.optString("text"))) {
                    msgs.remove(i);
                    break;
                }
            }
            if (here) {
                record("assistant", clean);
                record("co", dirName);
                saveChat();
                render();
            } else {
                rec(r, "assistant", clean);
                rec(r, "co", dirName);
            }
            if (r != null && !resumed) {
                r.status = CoMode.firstLine(clean.replace("*", ""));
                serviceUpdate();
            }
        });
    }
    void appendToChatFile(String projectName, String chat, String role, String text) {
        ChatRun live = runs.get(key(projectName, chat));
        if (live != null) { // its run keeps the chat and saves it when it ends
            rec(live, role, text);
            return;
        }
        try {
            File f = Project.child(new File(new File(projects, projectName), "chats"), chat);
            JSONObject o = f.isFile() ? new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"))
                                      : new JSONObject().put("messages", new JSONArray());
            JSONArray arr = o.optJSONArray("messages");
            if (arr == null)
                o.put("messages", arr = new JSONArray());
            arr.put(new JSONObject().put("role", role).put("text", text).put("t", System.currentTimeMillis()));
            Project.write(f, o.toString());
        } catch (Exception ignored) {
        }
    }
    View coCard(String dirName) {
        CoMode co = coFor(dirName);
        if (co != null)
            return co.card();
        File dir = new File(chats(), dirName);
        LinearLayout card = col();
        card.setBackground(bg(0xff0e0e11, 14, LINE));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout h = row();
        h.addView(logo(16), lp(20, 22));
        gap(h, 8);
        String t = "Co mode";
        for (String meta : new String[] {"co.json", "swarm.json"})
            try {
                t = new JSONObject(new String(java.nio.file.Files.readAllBytes(new File(dir, meta).toPath()), "UTF-8"))
                            .optString("title", t);
                break;
            } catch (Exception ignored) {
            }
        TextView tt = label("Co mode · " + t, ts(14.5f), TEXT);
        tt.setTypeface(medium());
        oneLine(tt);
        h.addView(tt, weight(0, W));
        card.addView(h, lp(F, 24));
        CoView.Source saved = CoView.saved(dir);
        String sub = "Finished";
        if (saved != null)
            try {
                JSONObject st = new JSONObject(saved.state(1 << 30));
                String out = st.optString("outcome");
                int n = 0;
                JSONArray ms = st.optJSONArray("members");
                for (int i = 0; ms != null && i < ms.length(); i++)
                    if ("worker".equals(ms.getJSONObject(i).optString("role")))
                        n++;
                sub = (out.equals("verified") ? "Verified" : out.equals("answered") ? "Answered" : out.equals("stopped")
                        ? "Stopped" : out.equals("interrupted") ? "Interrupted" : "Finished")
                        + (st.optInt("taskNo", 1) > 1 ? " · " + st.optInt("taskNo", 1) + " tasks" : "") + " · " + n
                        + (n == 1 ? " co-worker" : " co-workers") + " · " + st.optInt("postCount") + " posts";
            } catch (Exception ignored) {
            }
        card.addView(label(sub, ts(12.5f), MUTED), margin(F, W, 28, 2, 0, 0));
        TextView open = label("Open Co mode  ›", ts(13.5f), LINK);
        card.addView(open, margin(W, W, 28, 8, 0, 0));
        press(card, 0, 14, 0, () -> openCo(dirName));
        return card;
    }
    void openCo(String dirName) {
        CoMode co = coFor(dirName);
        if (co != null) {
            CoView.open(this, co);
            return;
        }
        File dir = new File(chats(), dirName);
        CoView.Source saved = CoView.saved(dir);
        if (saved != null) {
            CoView.open(this, saved);
            return;
        }
        File board = new File(dir, "board.md");
        Ui.Page pg = page("Co mode", "Finished board (read-only).");
        TextView v = label("", ts(13.5f), NAV);
        try {
            v.setText(markdown(new String(java.nio.file.Files.readAllBytes(board.toPath()), "UTF-8")));
        } catch (Exception e) {
            v.setText("The board is not available.");
        }
        v.setTextIsSelectable(true);
        v.setLineSpacing(dp(3), 1);
        pg.content.addView(v);
        pg.dialog.show();
    }
    final Object approvalLock = new Object();
    /** Co mode members' permission requests: policy first; "ask" goes to the normal approval card, one at a time. */
    boolean coPermission(String who, JSONObject event, File dir) {
        ChatRun r = coRun;
        if (r == null)
            return false;
        if ("form".equals(event.optString("type"))) {
            synchronized (approvalLock) {
                return form(r, event, dir);
            }
        }
        JSONArray items = event.optJSONArray("resources");
        if (CoMode.postCommand(event.optString("action"), items, dir))
            return true; // the member's own mid-turn board post (post.sh) needs no approval
        StringBuilder text = new StringBuilder();
        for (int i = 0; items != null && i < items.length(); i++) text.append(items.optString(i)).append('\n');
        int d = policyOf(r).decide(event.optString("action"), text.toString().trim(), dir);
        if (d == Policy.ALLOW)
            return true;
        if (d == Policy.DENY)
            return false;
        synchronized (approvalLock) {
            return permission(r, event, dir);
        }
    }
    void stopCo() {
        CoMode co = CoMode.current;
        if (co == null || !co.live)
            return;
        Engine e = co.engine;
        if (e != null)
            e.cancel();
        co.stop();
    }
    static String coCommand(String text) {
        for (String c : new String[] {"/co", "/hive", "/swarm"})
            if (text.equals(c) || text.startsWith(c + " ") || text.startsWith(c + "\n"))
                return c;
        return null;
    }
    void startCo(String text) {
        String cmd = coCommand(text);
        String goal = text.substring(cmd.length()).trim();
        if (goal.isEmpty()) {
            if (composer != null) {
                composer.setText("/co ");
                composer.setSelection(composer.getText().length());
            }
            tip("Describe the task after /co");
            return;
        }
        if (!Prefs.bool("ag.swarm.enabled", true)) {
            tip("Co mode is turned off in Plugins");
            return;
        }
        if (!idle(() -> startCo(text)))
            return;
        CoMode other = CoMode.current;
        if (other != null && other.live && project != null) {
            // Co mode runs one team at a time: this one starts in its conversation when the other one ends
            if (chatName.isEmpty())
                chatName = System.currentTimeMillis() + ".json";
            scope();
            if (composer != null)
                composer.setText("");
            draft = "";
            hideIme();
            record("note", "Co mode starts here when the Co mode run in \u201c" + chatTitleOf(other.runProject,
                    other.runChat) + "\u201d finishes.");
            saveChat();
            FollowUps.add(this, project.root.getName(), chatName, text);
            render();
            return;
        }
        if (!online) {
            // Engine still starting: send as soon as it is up, without a status row.
            pendingSubmit = text;
            if (composer != null)
                composer.setText("");
            draft = "";
            boot();
            return;
        }
        if (project.pending())
            try {
                project.accept();
            } catch (IOException e) {
                tip(message(e));
                return;
            }
        hideIme();
        if (chatName.isEmpty())
            chatName = System.currentTimeMillis() + ".json";
        scope();
        if (composer != null)
            composer.setText("");
        draft = "";
        String base = chatName.endsWith(".json") ? chatName.substring(0, chatName.length() - 5) : chatName;
        // One board per conversation: a later /co continues on the newest board of this chat as a new task.
        String board = coBoardOf(messages);
        CoMode cont = board == null ? null : CoMode.continueOn(this, new File(chats(), board), project.stage, goal,
                key(project.root.getName(), chatName), project.root.getName(), chatName);
        if (cont == null)
            board = null; // a board that can't be read again: start a new one
        File dir = board != null ? new File(chats(), board)
                                 : new File(chats(), base + "-" + System.currentTimeMillis() + ".co");
        coSticky = true;
        record("user", text);
        if (board != null) // its one card moves to the bottom of the conversation
            for (int i = messages.length() - 1; i >= 0; i--) {
                JSONObject m = messages.optJSONObject(i);
                if (m != null && "co".equals(m.optString("role")) && board.equals(m.optString("text")))
                    messages.remove(i);
            }
        record("co", dir.getName());
        prompted = System.currentTimeMillis();
        saveChat();
        prompted = 0;
        String runProject = project.root.getName(), runChat = chatName;
        String runKey = key(runProject, runChat);
        // Follow-ups in a sticky Co mode conversation: give the team the recent conversation as context.
        String task = goal;
        StringBuilder earlier = new StringBuilder();
        // A continued board keeps its history in its members' sessions; a new board gets the recent conversation.
        for (int i = Math.max(0, messages.length() - 9); board == null && i < messages.length() - 2; i++) {
            JSONObject x = messages.optJSONObject(i);
            if (x == null)
                continue;
            String role = x.optString("role");
            if (role.equals("user") || role.equals("assistant"))
                earlier.append(role.equals("user") ? "User: " : "Assistant: ")
                        .append(CoMode.clip(x.optString("text"), 1500)).append("\n\n");
        }
        if (earlier.length() > 0)
            task = "Earlier in this conversation (context only):\n\n" + CoMode.clip(earlier.toString().trim(), 6000)
                    + "\n\n" + CoMode.NEW_REQUEST + goal;
        CoMode co = cont != null ? cont : new CoMode(this, dir, project.stage, task, runKey, runProject, runChat);
        markRun("co", runProject, runChat, dir.getName(), task, false, "");
        runCo(co, runProject, runChat, false);
    }
    /**
     * The board a new /co in this conversation continues on: the newest Co card whose board folder has a saved state,
     * or null for a new board.
     */
    String coBoardOf(JSONArray msgs) {
        for (int i = msgs.length() - 1; i >= 0; i--) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null || !"co".equals(m.optString("role")))
                continue;
            String name = m.optString("text");
            if (!name.isEmpty() && !name.contains("/") && new File(new File(chats(), name), "state.json").isFile())
                return name;
        }
        return null;
    }
    /** Runs (or, after an app restart, resumes) a Co mode run on a worker thread and finishes it in the chat. */
    void runCo(CoMode co, String runProject, String runChat, boolean resume) {
        ChatRun r = beginRun("co");
        r.title = "Co mode";
        r.name = co.title;
        r.status = "Starting…";
        r.engine = engine.fork();
        co.engine = r.engine;
        co.policy = r.policy;
        coRun = r;
        CoMode.current = co;
        co.chatSession = sess(r);
        co.listeners.add(this::onCoChanged);
        liveProgress = "";
        thinkingText = resume ? "Co mode · resuming…" : "Co mode · starting…";
        render();
        serviceStart(r);
        String[] problem = {""};
        List<String> changes = new ArrayList<>();
        runPool.execute(() -> {
            boolean staged = false;
            try {
                r.engine.ready();
                new History(r.proj).snapshot("Before Co mode: " + firstLine(co.title), runChat);
                stageIn(r.proj);
                staged = true;
                if (resume)
                    co.resumeBlocking();
                else if (co.tasks.size() > 1)
                    co.continueBlocking();
                else
                    co.runBlocking();
            } catch (Exception e) {
                problem[0] = co.stopped ? "Co mode stopped." : redact(r, message(e));
                if (!co.stopped)
                    co.stop();
            }
            try {
                changes.addAll(staged ? stageOut(r.proj, true) : stageFallback(r.proj, true));
            } catch (Exception e) {
                try {
                    if (!stageBusy(r.proj.id))
                        r.proj.discard();
                } catch (IOException ignored) {
                }
            }
            runOnUiThread(() -> {
                if (coRun == r)
                    coRun = null;
                if (isDestroyed()) {
                    detachedRun(r, problem[0]);
                    return;
                }
                boolean same = shown(r);
                if (same)
                    changed = changes;
                CoMode.Member lead = co.member("coordinator"); // the conversation continues on its agent's session
                if (lead != null && !lead.session.isEmpty())
                    sess(r, lead.session);
                if (!problem[0].isEmpty())
                    rec(r, problem[0].equals("Co mode stopped.") ? "note" : "error", problem[0]);
                saveRun(r);
                metas.remove(new File(new File(new File(projects, runProject), "chats"), runChat).getPath());
                if (!(resumed && tab == AGENT && same)) {
                    unread().add(key(runProject, runChat));
                    saveUnread();
                }
                List<String> leftQueued = same ? new ArrayList<String>() : new ArrayList<>(r.queued);
                clearRun(runProject, runChat);
                endRun(r);
                if (problem[0].isEmpty())
                    autoTitle(runProject, runChat);
                if (!automationFinished(runProject, runChat, !problem[0].isEmpty(), problem[0]))
                    alertUser(problem[0].isEmpty() ? "Co mode finished" : "Co mode stopped", co.title, false, runProject,
                            runChat, notifyId(5, r.key));
                if (tab == HOME || tab == AGENT)
                    render();
                if (!queued.isEmpty() && same) // messages the run could no longer take (it was ending)
                    root.post(this::drainQueue);
                else if (!leftQueued.isEmpty()) {
                    for (String s : leftQueued) FollowUps.add(this, runProject, runChat, s);
                }
                drainFollowUps(); // a Co mode run that waited for this one
                onRunEndedForAutomations();
            });
        });
    }
    /** The live Co mode run (Co mode runs one at a time); its members ask for approvals in its chat. */
    volatile ChatRun coRun;
    // ------------------------------------------------------------------ CONTEXT USAGE + COMPACTION
    long ctxTokens;
    ContextChip ctxView;
    /** Rough token count: about 4 characters per token for Latin text, 2 for other scripts. */
    static long estTokens(String t) {
        if (t == null) return 0;
        long latin = 0, other = 0;
        for (int i = 0; i < t.length(); i++) if (t.charAt(i) < 0x250) latin++; else other++;
        return latin / 4 + other / 2;
    }
    /** Context size after a step = prompt tokens (incl. cache reads) + the step's output, as OpenCode reports them. */
    /** Co mode: the coordinator's session context drives the ring of the chat that started the run. */
    void coContext(String runProject, String runChat, long used) {
        runOnUiThread(() -> {
            ChatRun r = runs.get(key(runProject, runChat));
            if (r != null)
                ctx(r, used);
            else if (project != null && project.root.getName().equals(runProject) && chatName.equals(runChat)) {
                ctxTokens = used;
                if (ctxView != null)
                    ctxView.refresh();
            }
        });
    }
    static long contextOf(JSONObject stepFinish) {
        JSONObject part = stepFinish.optJSONObject("part");
        JSONObject tk = part == null ? stepFinish.optJSONObject("tokens") : part.optJSONObject("tokens");
        if (tk == null)
            return 0;
        long n = tk.optLong("input", 0) + tk.optLong("output", 0) + tk.optLong("reasoning", 0);
        JSONObject cache = tk.optJSONObject("cache");
        if (cache != null)
            n += cache.optLong("read", 0) + cache.optLong("write", 0);
        return n;
    }
    long contextLimit() {
        Catalog.Model m = engine == null ? null : engine.catalog.lookup.get(settings.id());
        return m != null && m.context > 0 ? m.context : 128000;
    }
    static String kTokens(long n) {
        if (n >= 1000000)
            return String.format(Locale.US, "%.1fM", n / 1e6);
        if (n >= 1000)
            return String.format(Locale.US, n >= 100000 ? "%.0fk" : "%.1fk", n / 1e3);
        return String.valueOf(n);
    }
    /** Small ring + percentage next to the composer chips; tap for details and "Compact now". */
    final class ContextChip extends LinearLayout {
        final View ring;
        final TextView pct;
        float frac;
        ContextChip() {
            super(MainActivity.this);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(8), 0, dp(8), 0);
            ring = new View(MainActivity.this) {
                final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                @Override
                protected void onDraw(Canvas c) {
                    float s = Math.min(getWidth(), getHeight()), sw = dp(2.2f), r = s / 2f - sw;
                    float cx = getWidth() / 2f, cy = getHeight() / 2f;
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(sw);
                    p.setStrokeCap(Paint.Cap.ROUND);
                    p.setColor(0xff2a2a2e);
                    c.drawCircle(cx, cy, r, p);
                    p.setColor(frac >= .9f ? RED : frac >= .7f ? YELLOW : NAV);
                    if (frac > 0)
                        c.drawArc(new RectF(cx - r, cy - r, cx + r, cy + r), -90, Math.max(8, 360 * frac), false, p);
                }
            };
            addView(ring, lp(16, 16));
            pct = label("", ts(12.5f), muted());
            addView(pct, margin(W, W, 6, 0, 0, 0));
            press(this, 0, 14, 0, MainActivity.this::contextSheet);
            setContentDescription("Context usage");
            refresh();
        }
        void refresh() {
            frac = Math.min(1f, ctxTokens / (float) Math.max(1, contextLimit()));
            pct.setText(ctxTokens == 0 ? "0%" : Math.max(1, Math.round(frac * 100)) + "%");
            ring.invalidate();
        }
        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (ctxView == this)
                ctxView = null;
        }
    }
    View contextChip() {
        ctxView = new ContextChip();
        return ctxView;
    }
    void contextSheet() {
        hideIme();
        long limit = contextLimit();
        int pc = (int) Math.round(100.0 * ctxTokens / Math.max(1, limit));
        LinearLayout c = col();
        TextView big = label(pc + "% of context used", ts(18), TEXT);
        c.addView(big);
        gap(c, 4);
        c.addView(label(kTokens(ctxTokens) + " of " + kTokens(limit) + " tokens · " + modelName(), ts(13), muted()));
        gap(c, 12);
        View bar = new View(this) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override
            protected void onDraw(Canvas cv) {
                float h = getHeight(), w = getWidth();
                p.setColor(0xff1f2024);
                cv.drawRoundRect(new RectF(0, 0, w, h), h / 2, h / 2, p);
                float f = Math.min(1f, ctxTokens / (float) Math.max(1, limit));
                p.setColor(f >= .9f ? RED : f >= .7f ? YELLOW : ACCENT);
                if (f > 0)
                    cv.drawRoundRect(new RectF(0, 0, Math.max(h, w * f), h), h / 2, h / 2, p);
            }
        };
        c.addView(bar, lp(F, 6));
        gap(c, 14);
        TextView d = label("When a conversation gets long, compacting asks the agent to summarize everything so far and "
                        + "continue in a fresh context. It also happens automatically near the limit.", ts(13.5f), MUTED);
        d.setLineSpacing(dp(2), 1);
        c.addView(d);
        gap(c, 16);
        Dialog[] dl = {null};
        TextView go = primary("Compact now", () -> {
            if (dl[0] != null)
                dl[0].dismiss();
            compact(false);
        });
        LinearLayout r = row();
        r.addView(go, lp(W, 34));
        c.addView(r);
        dl[0] = sheet("Context window", c);
        dl[0].show();
    }
    /** Compaction: the agent summarizes the conversation; the next turn starts a fresh session from that summary. */
    void compact(boolean auto) {
        if (running && !auto) {
            afterRun(() -> compact(false));
            tip("Compacting after the current task");
            return;
        }
        if (running || busy || project == null)
            return;
        if (messages.length() == 0) {
            tip("Nothing to compact yet");
            return;
        }
        String prev = session;
        String ask = "Summarize this conversation so far so that it can continue in a fresh context without losing "
                + "anything important: the user's goals and preferences, decisions made, files created or changed (with "
                + "paths), commands and results that matter, open problems and the next steps. Be complete but compact. "
                + "Use Markdown bullet points. Do not call tools; reply with the summary only.";
        String prompt = prev.isEmpty() ? ask + "\n\nConversation:\n" + transcript() : ask;
        ChatRun r = beginRun("compact");
        r.title = "Compacting\u2026";
        r.name = chatTitle;
        r.engine = engine.fork();
        liveProgress = "";
        thinkingText = "Compacting conversation…";
        render();
        serviceStart(r);
        File brain = Artifacts.brain(chats(), r.chat);
        StringBuilder summary = new StringBuilder();
        String[] err = {""};
        runPool.execute(() -> {
            boolean staged = false;
            try {
                r.engine.ready();
                stageIn(r.proj);
                staged = true;
                r.engine.ask(r.proj, r.settings, prompt, prev, true, null, brain, ev -> false, line -> {
                    try {
                        JSONObject e = new JSONObject(line);
                        JSONObject part = e.optJSONObject("part");
                        if ("text".equals(e.optString("type")) && part != null)
                            summary.append(summary.length() > 0 ? "\n\n" : "").append(part.optString("text").trim());
                        else if ("error".equals(e.optString("type"))) {
                            JSONObject x = e.optJSONObject("error");
                            err[0] = x == null ? e.optString("error") : x.optString("message", x.toString());
                        }
                    } catch (JSONException ignored) {
                    }
                });
            } catch (Exception e) {
                if (err[0].isEmpty())
                    err[0] = message(e);
            }
            try {
                if (staged)
                    stageOut(r.proj, false);
                else
                    stageFallback(r.proj, false);
            } catch (IOException ignored) {
            }
            runOnUiThread(() -> {
                String s = redact(r, summary.toString().trim());
                if (!s.isEmpty() && err[0].isEmpty()) {
                    rec(r, "compact", s);
                    sess(r, "");
                    // the next turn starts with the summary plus the agent's own instructions and tools
                    if (shown(r))
                        ctxTokens = Prefs.num("ctx.base", 4000) + estTokens(s);
                    else
                        r.ctxTokens = Prefs.num("ctx.base", 4000) + estTokens(s);
                } else
                    rec(r, "note", "Couldn’t compact the conversation" + (err[0].isEmpty() ? "" : ": " + firstLine(redact(r, err[0]))));
                saveRun(r);
                boolean same = shown(r);
                List<String> leftQueued = same ? new ArrayList<String>() : new ArrayList<>(r.queued);
                endRun(r);
                if (isDestroyed())
                    return;
                if (tab == AGENT || tab == HOME)
                    render();
                if (same && !queued.isEmpty())
                    root.post(this::drainQueue);
                else if (!leftQueued.isEmpty())
                    root.post(() -> continueAside(r.project, r.chat, new ArrayList<String>(), leftQueued));
                else
                    root.post(this::drainPending);
                onRunEndedForAutomations();
            });
        });
    }
    /** collapsed "Conversation compacted" divider that expands to the summary. */
    View compactRow(String summary) {
        LinearLayout box = col();
        LinearLayout r = row();
        View l1 = new View(this);
        l1.setBackgroundColor(LINE);
        r.addView(l1, weight(0, 1));
        gap(r, 10);
        r.addView(icon("refresh", muted(), 14), lp(16, 28));
        gap(r, 6);
        r.addView(label("Conversation compacted", ts(12.5f), muted()));
        gap(r, 4);
        View chev = ag("chevron", muted(), 14);
        chev.setRotation(-90);
        r.addView(chev, lp(16, 28));
        gap(r, 10);
        View l2 = new View(this);
        l2.setBackgroundColor(LINE);
        r.addView(l2, weight(0, 1));
        box.addView(r, lp(F, 30));
        TextView body = label("", ts(13.5f), NAV);
        body.setText(markdown(summary));
        body.setLineSpacing(dp(3), 1);
        body.setTextIsSelectable(true);
        LinearLayout card = col();
        card.setBackground(bg(0xff0e0e11, 12, LINE));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.addView(body);
        card.setVisibility(View.GONE);
        box.addView(card, margin(F, W, 0, 6, 0, 0));
        press(r, 0, 10, 0, () -> {
            boolean open = card.getVisibility() != View.VISIBLE;
            card.setVisibility(open ? View.VISIBLE : View.GONE);
            chev.animate().rotation(open ? 0 : -90).setDuration(150).setInterpolator(ease).start();
            if (open)
                enter(card, 0, -3, 160);
        });
        return box;
    }
    final Set<String> titling = new HashSet<>();
    /**
     * title: after the first finished reply of an untitled conversation, ask the current model in
     * the background (read-only, no tools) for a 3–6 word title in the user's language; slash commands stripped.
     * Header and conversation list update when it arrives. Falls back silently to the first prompt.
     */
    void autoTitle(String runProject, String runChat) {
        if (engine == null || !online || runChat.isEmpty())
            return;
        File f = new File(new File(new File(projects, runProject), "chats"), runChat);
        String first = "", reply = "";
        try {
            JSONObject o = new JSONObject(Project.text(f));
            if (!o.optString("title", "").isEmpty())
                return;
            JSONArray msgs = o.optJSONArray("messages");
            for (int i = 0; msgs != null && i < msgs.length(); i++) {
                JSONObject x = msgs.optJSONObject(i);
                if (x == null)
                    continue;
                if (first.isEmpty() && "user".equals(x.optString("role")))
                    first = x.optString("text");
                else if (!first.isEmpty() && reply.isEmpty() && "assistant".equals(x.optString("role")))
                    reply = x.optString("text");
            }
        } catch (Exception e) {
            return;
        }
        titleWith(runProject, runChat, first, reply);
    }
    void titleWith(String runProject, String runChat, String first, String reply) {
        if (engine == null || !online || runChat.isEmpty())
            return;
        File f = new File(new File(new File(projects, runProject), "chats"), runChat);
        String q = titleFrom(first);
        if (q.isEmpty() || !titling.add(key(runProject, runChat)))
            return;
        String prompt = "Write a short title (3 to 6 words) for this conversation, in the same language as the user's "
                + "message. Describe the topic, like a chat list title. Reply with ONLY the title: no quotes, no "
                + "markdown, no trailing punctuation.\n\nUser: " + CoMode.clip(q, 600)
                + (reply.isEmpty() ? "" : "\n\nAssistant (start): " + CoMode.clip(reply, 400));
        Engine.Settings st = new Engine.Settings();
        st.provider = settings.provider;
        st.model = settings.model;
        st.url = settings.url;
        st.key = settings.key;
        new Thread(() -> {
            StringBuilder out = new StringBuilder();
            try {
                File cwd = new File(getCacheDir(), "titles");
                Project.mkdir(cwd);
                engine.run(cwd, st, prompt, "", true, null, null, null, line -> {
                    try {
                        JSONObject e = new JSONObject(line);
                        JSONObject part = e.optJSONObject("part");
                        if ("text".equals(e.optString("type")) && part != null)
                            out.append(part.optString("text"));
                    } catch (JSONException ignored) {
                    }
                }, new java.util.concurrent.atomic.AtomicReference<>(), 90);
            } catch (Exception ignored) {
            }
            String t = cleanTitle(out.toString());
            runOnUiThread(() -> {
                titling.remove(key(runProject, runChat));
                if (t.isEmpty())
                    return;
                boolean current = project.root.getName().equals(runProject) && chatName.equals(runChat);
                if (current) {
                    if (!chatTitle.isEmpty())
                        return;
                    chatTitle = t;
                    saveChat();
                } else
                    try {
                        ChatRun live = runs.get(key(runProject, runChat));
                        if (live != null && live.chatTitle.isEmpty())
                            live.chatTitle = t; // its run saves the chat when it ends
                        JSONObject o = new JSONObject(Project.text(f));
                        if (!o.optString("title", "").isEmpty())
                            return;
                        o.put("title", t);
                        Project.write(f, o.toString());
                    } catch (Exception e) {
                        return;
                    }
                metas.remove(f.getPath());
                if (tab == HOME || tab == AGENT)
                    render();
            });
        }, "title").start();
    }
    static String cleanTitle(String raw) {
        String t = raw == null ? "" : raw.trim();
        int nl = t.indexOf('\n');
        if (nl > 0)
            t = t.substring(0, nl).trim();
        t = t.replaceAll("^(?i)title\\s*:\\s*", "").replaceAll("[*_`#\"“”]", "").replaceAll("[.。!?:;,]+$", "").trim();
        if (t.length() > 60)
            t = t.substring(0, 60).trim() + "…";
        return t.split("\\s+").length > 12 ? "" : t;
    }
    String firstPromptTitle() {
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && "user".equals(m.optString("role")))
                return titleFrom(m.optString("text"));
        }
        return "New conversation";
    }
    void conversationMenu() {
        if (chatName.isEmpty() || messages.length() == 0) {
            tip("Send a message first");
            return;
        }
        chatMenu(project.root.getName(), chatName);
    }

    int window = 60;
    String windowChat = "";
    /** The chat follows new content only while the reader is at the bottom (they didn't scroll up). */
    boolean pinned = true;
    String pinnedChat = "";
    LinearLayout group;
    TextView groupLabel;
    LinearLayout groupBody;
    int groupCount;
    final StringBuilder turnText = new StringBuilder();

    void renderStream() {
        group = null;
        turnText.setLength(0);
        if (messages.length() == 0) {
            LinearLayout intro = col();
            intro.setGravity(Gravity.CENTER_HORIZONTAL);
            gap(intro, 60);
            intro.addView(logo(40), lp(48, 48));
            gap(intro, 18);
            TextView h = label(project.root.getName().equals(SCRATCH) ? "What can I help with?" : projectLabel(),
                    sp(22), TEXT);
            h.setGravity(Gravity.CENTER);
            intro.addView(h);
            gap(intro, 8);
            TextView d = label("Ask anything, @ to mention files, / for actions like /plan.", sp(14.5f), muted());
            d.setGravity(Gravity.CENTER);
            intro.addView(d);
            stream.addView(intro, lp(F, W));
        }
        boolean turnHasReply = false;
        if (!chatName.equals(windowChat)) {
            windowChat = chatName;
            window = 60;
        }
        int from = Math.max(0, messages.length() - window);
        if (from > 0) {
            TextView more = label("Show earlier messages", ts(13.5f), LINK);
            more.setGravity(Gravity.CENTER);
            press(more, 0, 12, 0, () -> {
                int keepFromBottom = stream.getHeight() - chatScroll.getScrollY();
                window += 60;
                pinned = false;
                render();
                if (chatScroll != null)
                    chatScroll.post(() -> chatScroll.scrollTo(0, Math.max(0, stream.getHeight() - keepFromBottom)));
            });
            stream.addView(more, margin(F, 40, 0, 0, 0, 8));
        }
        for (int i = from; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null)
                continue;
            String role = m.optString("role");
            if (role.equals("user") && turnHasReply) {
                replyActions(turnText.toString(), false);
                turnText.setLength(0);
                turnHasReply = false;
            }
            if (role.equals("assistant")) {
                turnHasReply = true;
                turnText.append(m.optString("text")).append("\n\n");
            }
            msgTime = m.optLong("t", 0);
            msgIndex = i;
            toolT0 = m.optLong("t0", 0);
            toolT1 = m.optLong("t1", 0);
            bubble(role, m.optString("text"));
            toolT0 = toolT1 = 0;
        }
        boolean live = running && key(project.root.getName(), chatName).equals(runKey);
        JSONObject lastMsg = messages.length() == 0 ? null : messages.optJSONObject(messages.length() - 1);
        if (!live && lastMsg != null && "error".equals(lastMsg.optString("role")) && CoMode.quota(lastMsg.optString("text")))
            stream.addView(limitRow(), margin(F, W, 0, 0, 0, 8));
        if (turnHasReply && !live)
            replyActions(turnText.toString(), true);
        if (!live && !changed.isEmpty() && !Prefs.knowledgeWork())
            stream.addView(changesCard(), margin(F, W, 0, 8, 0, 8));
        for (int i = 0; i < queued.size(); i++) stream.addView(queuedBubble(i), queuedParams());
        if (live) {
            if (approval != null && !approval.answer.isDone())
                stream.addView(approvalCard(approval), margin(F, W, 0, 6, 0, 6));
            showThinking();
            if (shownRun != null) // its tools that are still running (it may have run while another chat was open)
                for (Map.Entry<String, Object[]> t : new ArrayList<>(shownRun.tools.entrySet()))
                    liveTool(t.getKey(), (String) t.getValue()[0], (String) t.getValue()[1], (String) t.getValue()[2],
                            (Long) t.getValue()[3]);
        }
    }
    LinearLayout.LayoutParams queuedParams() {
        LinearLayout.LayoutParams p = margin(W, W, 40, 6, 0, 6);
        p.gravity = Gravity.END;
        return p;
    }
    View queuedBubble(int index) {
        LinearLayout box = col();
        box.setBackground(bg(ELEVATED, 18, STRONG_LINE));
        pad(box, 14, 10);
        box.setAlpha(.75f);
        box.setMinimumWidth(dp(170));
        TextView t = label(shownText(queued.get(index)), sp(15), TEXT);
        box.addView(t, lp(W, W));
        gap(box, 8);
        LinearLayout r = row();
        r.addView(label("Queued", sp(12.5f), muted()));
        gap(r, 12);
        TextView now = label("Send now", sp(13), TEXT);
        pad(now, 12, 5);
        press(now, CONTROL, 14, 0, () -> {
            if (index < queued.size()) {
                String s = queued.remove(index);
                queued.add(0, s);
            }
            if (running)
                stopRun(shownRun);
            else
                drainQueue();
        });
        r.addView(now);
        box.addView(r, lp(W, W));
        return box;
    }
    View changesCard() {
        LinearLayout c = row();
        c.setBackground(bg(ELEVATED, 16, LINE));
        pad(c, 16, 12);
        c.addView(ag("review", TEXT, 18), lp(22, 22));
        gap(c, 10);
        int n = changed.size();
        c.addView(label(n + (n == 1 ? " file changed" : " files changed"), sp(15), TEXT), weight(0, W));
        c.addView(chip("Review", this::openReview));
        return c;
    }
    void replyActions(String text, boolean last) {
        LinearLayout r = row();
        View copy = ag("copy", muted(), 16);
        press(copy, 0, 14, 0, () -> { copyText(text.trim()); pulse(copy); });
        copy.setContentDescription("Copy");
        r.addView(copy, lp(34, 32));
        final View[] thumbs = new View[2];
        for (int j = 0; j < 2; j++) {
            int idx = j;
            View t = ag(j == 0 ? "thumbUp" : "thumbDown", muted(), 16);
            press(t, 0, 14, 0, () -> {
                thumbs[idx].setAlpha(1f);
                thumbs[1 - idx].setAlpha(.35f);
                {}
            });
            t.setContentDescription(j == 0 ? "Good response" : "Bad response");
            thumbs[j] = t;
            r.addView(t, lp(34, 32));
        }
        if (last && !running) {
            View retry = icon("refresh", muted(), 16);
            press(retry, 0, 14, 0, this::retryLast);
            retry.setContentDescription("Retry");
            r.addView(retry, lp(34, 32));
        }
        if (last && !chatName.isEmpty()) {
            View branch = icon("split", muted(), 16);
            press(branch, 0, 14, 0, () -> fork(project.root.getName(), chatName));
            branch.setContentDescription("Branch to new chat");
            r.addView(branch, lp(34, 32));
        }
        stream.addView(r, margin(W, W, -8, 2, 0, 14));
    }

    void selectFile() {
        try {
            List<String> all = new ArrayList<>();
            for (String p : Project.list(project.files))
                if (!Project.bulky(p)) all.add(p); // not node_modules/.git/... (thousands of files)
            String[] files = all.toArray(new String[0]);
            if (files.length == 0) {
                tip("This project has no files");
                return;
            }
            Arrays.sort(files);
            menu("Mention a file", files, i -> attach(files[i]));
        } catch (Exception e) {
            alert("Mention a file", message(e));
        }
    }
    @Override
    void attach(String file) {
        if (tab != AGENT && tab != HOME) {
            if (composer != null)
                draft = composer.getText().toString();
            tab = AGENT;
            editor = null;
            opened = "";
            render();
        }
        if (!mentions.contains(file))
            mentions.add(file);
        if (composer != null) {
            Editable e = composer.getText();
            int at = composer.getSelectionStart();
            if (at > 0 && e.charAt(at - 1) == '@')
                e.replace(at - 1, at, "@" + file + " ");
            else
                e.insert(Math.max(0, at), "@" + file + " ");
            focus(composer);
        }
    }
    void scrollDown() {
        ScrollView s = chatScroll;
        if (s != null && pinned)
            s.post(() -> {
                if (s.getChildCount() > 0)
                    s.scrollTo(0, s.getChildAt(0).getHeight());
            });
    }
    /** Quick fade on a tapped icon: the feedback instead of a toast. */
    static void pulse(View v) {
        v.animate().alpha(.3f).setDuration(110).withEndAction(() -> v.animate().alpha(1f).setDuration(220));
    }
    void copyText(String content) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("Owlbit", content)); // no toast (owner rule); Android shows its own
    }

    // ------------------------------------------------------------------ stream items
    void addToStream(View v, LinearLayout.LayoutParams p) {
        if (stream == null)
            return;
        int at = stream.getChildCount();
        if (thinking != null && thinking.getParent() == stream)
            at = stream.indexOfChild(thinking);
        // queued bubbles stay last (before thinking)
        stream.addView(v, at, p);
        if (stream.isLaidOut()) // live additions rise in; a full render (not laid out yet) appears at once
            enter(v, 0, 10, 240);
    }
    /** The current "Worked" group (made when the last thing in the chat isn't one). */
    void ensureGroup(long start) {
        boolean verbose = false; // tool calls are always collapsed by default ("Worked for" group)
        if (group == null || group.getParent() != stream || stream.indexOfChild(group) != lastContentIndex()) {
            group = col();
            groupCount = 0;
            groupStart = start > 0 ? start : msgTime;
            groupEnd = groupStart;
            LinearLayout head = row();
            groupLabel = label("Worked", ts(13.5f), muted());
            head.addView(groupLabel);
            gap(head, 4);
            View chev = ag("chevron", muted(), 15);
            chev.setRotation(verbose ? 0 : -90);
            head.addView(chev, lp(16, 26));
            group.addView(head, lp(F, 30));
            groupBody = col();
            groupBody.setVisibility(verbose ? View.VISIBLE : View.GONE);
            group.addView(groupBody, margin(F, W, 2, 2, 0, 4));
            LinearLayout gb = groupBody;
            press(head, 0, 10, 0, () -> {
                boolean open = gb.getVisibility() != View.VISIBLE;
                gb.setVisibility(open ? View.VISIBLE : View.GONE);
                chev.animate().rotation(open ? 0 : -90).setDuration(150).start();
                if (open)
                    enter(gb, 0, -3, 145);
            });
            addToStream(group, margin(F, W, 0, 2, 0, 6));
        }
    }
    void groupLabel() {
        if (groupLabel == null)
            return;
        boolean liveHere = false;
        for (Object[] l : liveTools.values())
            if (((View) l[0]).getParent() == groupBody)
                liveHere = true;
        if (liveHere) {
            groupLabel.setText("Working for " + duration(System.currentTimeMillis() - groupStart));
            return;
        }
        long spent = groupEnd > groupStart ? groupEnd - groupStart : 0;
        groupLabel.setText(spent >= 1000 ? "Worked for " + duration(spent)
                                         : "Worked · " + groupCount + (groupCount == 1 ? " step" : " steps"));
    }
    void toolRow(String value) {
        if (Prefs.knowledgeWork())
            return;
        ensureGroup(toolT0);
        groupCount++;
        if (toolT0 > 0 && toolT0 < groupStart)
            groupStart = toolT0;
        long end = toolT1 > 0 ? toolT1 : msgTime;
        if (end > groupEnd)
            groupEnd = end;
        groupBody.addView(toolView(value), margin(F, W, 0, 1, 0, 1));
        groupLabel();
    }

    // ------------------------------------------------------------------ tools while they run
    /** part id → {row, output view, clock view, start ms} for tools that are still running. */
    final Map<String, Object[]> liveTools = new HashMap<>();
    final Handler ui = new Handler(Looper.getMainLooper());
    boolean ticking;
    final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (liveTools.isEmpty()) {
                ticking = false;
                return;
            }
            long now = System.currentTimeMillis();
            for (Object[] l : liveTools.values())
                ((TextView) l[2]).setText(duration(now - (Long) l[3]));
            groupLabel();
            ui.postDelayed(this, 1000);
        }
    };
    /** A tool that is still running: shown in the "Working for" group, tap it to watch its output. */
    void liveTool(String id, String tool, String target, String output, long start) {
        if (stream == null || Prefs.knowledgeWork() || id.isEmpty() || !key(project.root.getName(), chatName).equals(runKey))
            return;
        Object[] l = liveTools.get(id);
        if (l == null || ((View) l[0]).getParent() == null || ((View) l[0]).getParent().getParent() != group
                || group.getParent() != stream) {
            if (l != null && ((View) l[0]).getParent() != null)
                ((ViewGroup) ((View) l[0]).getParent()).removeView((View) l[0]);
            long st = start > 0 ? start : System.currentTimeMillis();
            ensureGroup(st);
            if (st < groupStart)
                groupStart = st;
            l = runningView(tool, target, st);
            groupBody.addView((View) l[0], margin(F, W, 0, 1, 0, 1));
            if (groupBody.isLaidOut())
                enter((View) l[0], 0, 4, 180);
            liveTools.put(id, l);
            groupLabel();
            if (!ticking) {
                ticking = true;
                ui.postDelayed(ticker, 1000);
            }
        }
        String[] lines = output.replace("\r", "").split("\n");
        StringBuilder tail = new StringBuilder();
        for (int i = Math.max(0, lines.length - 14); i < lines.length; i++)
            tail.append(i > Math.max(0, lines.length - 14) ? "\n" : "").append(lines[i]);
        String shown = tail.toString().trim().isEmpty() ? "No output yet" : tail.toString();
        TextView o = (TextView) l[1];
        if (!shown.contentEquals(o.getText()))
            o.setText(shown);
        signInCard(id, output);
    }
    final Map<String, View> codeCards = new HashMap<>();
    static final java.util.regex.Pattern CODE = java.util.regex.Pattern.compile(
            "[Cc][Oo][Dd][Ee]\\b[^\\n]{0,40}?\\b([A-Z0-9]{4,5}-[A-Z0-9]{4,5}|[A-Z0-9]{8,10})\\b");
    static final java.util.regex.Pattern URL = java.util.regex.Pattern.compile("https?://[^\\s'\"<>)]+");
    /**
     * A device sign-in (gh, az, npm, gcloud…) prints a one-time code and a page while the command keeps waiting:
     * show both as a card with Copy and Open, so the user acts and the agent just keeps going when it's done.
     */
    void signInCard(String id, String output) {
        if (codeCards.containsKey(id) || output.length() > 200_000)
            return;
        java.util.regex.Matcher m = CODE.matcher(output);
        String code = null;
        while (m.find())
            if (m.group(1).contains("-") || m.group(1).matches(".*\\d.*")) { code = m.group(1); break; }
        if (code == null)
            return;
        String url = null;
        java.util.regex.Matcher u = URL.matcher(output);
        while (u.find()) {
            String c = u.group().replaceAll("[.,;:]+$", "");
            if (url == null || c.matches("(?i).*(device|login|activate|auth|verif|code).*")) {
                url = c;
                if (c.matches("(?i).*(device|login|activate|auth|verif|code).*")) break;
            }
        }
        final String fc = code, fu = url;
        LinearLayout c = col();
        c.setBackground(bg(ELEVATED, 16, STRONG_LINE));
        pad(c, 16, 14);
        LinearLayout top = row();
        top.addView(ag("lock", TEXT, 18), lp(22, 22));
        gap(top, 10);
        top.addView(label("Sign-in waiting", ts(15), TEXT), weight(0, W));
        c.addView(top);
        gap(c, 6);
        c.addView(label(fu == null ? "Enter this code where the sign-in asks for it. The agent keeps going once it's done."
                : "Enter this code on the page. The agent keeps going once it's done.", ts(13), muted()));
        gap(c, 10);
        TextView big = mono(fc, 22, TEXT);
        big.setTextIsSelectable(true);
        big.setLetterSpacing(.12f);
        pad(big, 14, 10);
        big.setBackground(bg(CODE_BG, 10, LINE));
        big.setOnClickListener(v -> { copyText(fc); pulse(v); });
        c.addView(big, lp(F, W));
        gap(c, 12);
        LinearLayout actions = row();
        spacer(actions);
        actions.addView(chip("Copy code", () -> copyText(fc)));
        if (fu != null) {
            gap(actions, 8);
            actions.addView(primary("Open page", () -> {
                copyText(fc);
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(fu))); } catch (Exception ignored) {}
            }));
        }
        c.addView(actions, lp(F, W));
        codeCards.put(id, c);
        addToStream(c, margin(F, W, 0, 6, 0, 6));
        scrollDown();
        alertUser("Sign-in waiting", "Code " + fc + (fu == null ? "" : "  ·  " + fu), true);
    }
    /** The finished call replaces its live row. */
    void doneTool(String id) {
        View card = codeCards.remove(id);
        if (card != null && card.getParent() != null)
            ((ViewGroup) card.getParent()).removeView(card);
        Object[] l = liveTools.remove(id);
        if (l != null && ((View) l[0]).getParent() != null)
            ((ViewGroup) ((View) l[0]).getParent()).removeView((View) l[0]);
    }
    void clearLive() {
        for (Object[] l : liveTools.values())
            if (((View) l[0]).getParent() != null)
                ((ViewGroup) ((View) l[0]).getParent()).removeView((View) l[0]);
        liveTools.clear();
        subCards.clear();
        for (View card : codeCards.values())
            if (card.getParent() != null)
                ((ViewGroup) card.getParent()).removeView(card);
        codeCards.clear();
        ui.removeCallbacks(ticker);
        ticking = false;
    }
    Object[] runningView(String kind, String target, long start) {
        boolean shell = kind.equals("shell") || kind.equals("bash");
        String symbol = shell ? "terminal"
                : kind.equals("read") ? "file"
                : kind.equals("write") || kind.equals("edit") || kind.equals("patch") ? "edit"
                : kind.startsWith("web") || kind.startsWith("browser_") ? "globe"
                : kind.equals("question") ? "help" : "search";
        String verb = shell ? "Running command"
                : kind.equals("read") ? "Reading"
                : kind.equals("write") ? "Creating"
                : kind.equals("edit") || kind.equals("patch") ? "Editing"
                : kind.equals("glob") || kind.equals("grep") || kind.equals("list") ? "Searching"
                : kind.equals("webfetch") ? "Reading page"
                : kind.equals("websearch") ? "Searching the web"
                : kind.equals("question") ? "Waiting for your answer"
                : kind.startsWith("browser_") ? browserVerb(kind, false) : "Working";
        if (!shell) {
            int slash = target.lastIndexOf('/');
            if (slash >= 0 && slash < target.length() - 1)
                target = target.substring(slash + 1);
        }
        LinearLayout g = col();
        LinearLayout top = row();
        top.addView(ag(symbol, LINK, 15), lp(18, 28));
        gap(top, 8);
        top.addView(label(verb, ts(13.5f), NAV));
        if (!target.isEmpty()) {
            gap(top, 6);
            TextView cmd = shell ? mono(target, 12, CODE_FG) : label(target, ts(13.5f), muted());
            if (shell)
                cmd.setTextSize(ts(12.5f));
            oneLine(cmd);
            top.addView(cmd, weight(0, 28));
        } else
            spacer(top);
        gap(top, 6);
        TextView clock = label(duration(System.currentTimeMillis() - start), ts(12.5f), muted());
        top.addView(clock);
        View chev = ag("chevron", DIM, 14);
        chev.setRotation(-90);
        top.addView(chev, lp(16, 28));
        g.addView(top, lp(F, 30));
        LinearLayout detail = col();
        detail.setBackground(bg(CODE_BG, 10, LINE));
        pad(detail, 12, 10);
        TextView out = mono("No output yet", 12, NAV);
        out.setTextIsSelectable(true);
        out.setLineSpacing(dp(3), 1f);
        detail.addView(out);
        detail.setVisibility(View.GONE);
        g.addView(detail, margin(F, W, 26, 3, 0, 4));
        g.setPadding(dp(6), 0, dp(6), 0);
        press(g, 0, 10, 0, () -> {
            boolean expand = detail.getVisibility() != View.VISIBLE;
            detail.setVisibility(expand ? View.VISIBLE : View.GONE);
            chev.animate().rotation(expand ? 0 : -90).setDuration(150).setInterpolator(ease).start();
            if (expand)
                enter(detail, 0, -3, 160);
        });
        return new Object[] {g, out, clock, start};
    }
    /** A thinking model's reasoning ("seconds\ntext"): collapsed "Thought for 4s", tap to read it. */
    View thoughtRow(String value) {
        int nl = value.indexOf('\n');
        long secs = 0;
        try { secs = nl > 0 ? Long.parseLong(value.substring(0, nl).trim()) : 0; } catch (Exception ignored) {}
        String body = nl >= 0 ? value.substring(nl + 1).trim() : value.trim();
        LinearLayout g = col();
        LinearLayout head = row();
        head.addView(ag("sparkle", muted(), 15), lp(18, 26));
        gap(head, 6);
        head.addView(label(secs > 0 ? "Thought for " + duration(secs * 1000) : "Thought", ts(13.5f), muted()));
        gap(head, 4);
        View chev = ag("chevron", muted(), 15);
        chev.setRotation(-90);
        head.addView(chev, lp(16, 26));
        g.addView(head, lp(F, 30));
        TextView full = label(body, ts(13.5f), muted());
        full.setTextIsSelectable(true);
        full.setLineSpacing(dp(3), 1f);
        full.setPadding(dp(12), dp(2), 0, dp(4));
        full.setBackground(null);
        LinearLayout box = col();
        View bar = new View(this);
        bar.setBackgroundColor(LINE);
        LinearLayout inner = row();
        inner.addView(bar, lp(2, F));
        inner.addView(full, weight(0, W));
        box.addView(inner, lp(F, W));
        box.setVisibility(View.GONE);
        g.addView(box, margin(F, W, 8, 2, 0, 4));
        press(head, 0, 10, 0, () -> {
            boolean open = box.getVisibility() != View.VISIBLE;
            box.setVisibility(open ? View.VISIBLE : View.GONE);
            chev.animate().rotation(open ? 0 : -90).setDuration(150).setInterpolator(ease).start();
            if (open)
                enter(box, 0, -3, 145);
        });
        return g;
    }
    long msgTime, groupStart, groupEnd, toolT0, toolT1;
    static String duration(long ms) {
        long sec = Math.max(1, ms / 1000);
        if (sec < 60)
            return sec + "s";
        long m = sec / 60, r = sec % 60;
        if (m < 60)
            return r == 0 ? m + "m" : m + "m " + r + "s";
        return (m / 60) + "h " + (m % 60) + "m";
    }
    int lastContentIndex() {
        int n = stream.getChildCount() - 1;
        if (thinking != null && thinking.getParent() == stream)
            n = stream.indexOfChild(thinking) - 1;
        return n;
    }
    /** Words for the built-in browser's tools: done ("Clicked") or running ("Clicking"). */
    static String browserVerb(String kind, boolean done) {
        String t = kind.substring("browser_".length());
        switch (t) {
            case "goto": return done ? "Opened page" : "Opening page";
            case "markdown": case "tree": case "html": case "links": case "extract": return done ? "Read page" : "Reading page";
            case "interactiveElements": case "findElement": case "detectForms": return done ? "Looked at page" : "Looking at page";
            case "click": case "tap": return done ? "Clicked" : "Clicking";
            case "fill": case "type": return done ? "Typed" : "Typing";
            case "press": case "pressKey": return done ? "Pressed a key" : "Pressing a key";
            case "runScript": case "evaluate": return done ? "Ran a script on the page" : "Running a script on the page";
            case "goBack": case "back": return done ? "Went back" : "Going back";
            case "selectOption": case "setChecked": return done ? "Chose an option" : "Choosing an option";
            case "scroll": case "scrollPage": return done ? "Scrolled" : "Scrolling";
            case "screenshot": case "capture": return done ? "Took a screenshot" : "Taking a screenshot";
            case "handoff": return done ? "You finished on the page" : "Waiting for you on the page";
            case "waitForSelector": case "waitForState": return done ? "Waited for the page" : "Waiting for the page";
            default: return done ? "Used the browser" : "Using the browser";
        }
    }
    View toolView(String value) {
        int space = value.indexOf("  ");
        String kind = space < 0 ? "tool" : value.substring(0, space);
        String payload = space < 0 ? value : value.substring(space + 2);
        String[] parts = payload.split("\n", 2);
        String output = parts.length > 1 ? parts[1].trim() : "";
        boolean shell = kind.equals("shell") || kind.equals("bash"),
                failure = output.startsWith("Permission denied") || output.contains("declined this tool");
        LinearLayout g = col();
        LinearLayout top = row();
        String symbol = shell ? "terminal"
                : kind.equals("read") ? "file"
                : kind.equals("write") || kind.equals("edit") || kind.equals("patch") ? "edit"
                : kind.startsWith("web") || kind.startsWith("browser_") ? "globe"
                : kind.equals("todowrite") || kind.equals("todoread") ? "checklist"
                : kind.equals("question") ? "help"
                : "search";
        String verb = shell ? "Ran command"
                : kind.equals("read") ? "Read"
                : kind.equals("write") ? "Created"
                : kind.equals("edit") || kind.equals("patch") ? "Edited"
                : kind.equals("glob") || kind.equals("grep") || kind.equals("list") ? "Searched"
                : kind.equals("webfetch") ? "Read page"
                : kind.equals("websearch") ? "Searched the web"
                : kind.equals("todowrite") ? "Updated task list"
                : kind.equals("question") ? "Asked you"
                : kind.startsWith("browser_") ? browserVerb(kind, true)
                : kind.equals("tool") ? "Used a tool" : capitalize(kind);
        String target = parts[0].trim();
        if (!shell && (kind.equals("read") || kind.equals("write") || kind.equals("edit") || kind.equals("patch"))) {
            int slash = target.lastIndexOf('/');
            if (slash >= 0 && slash < target.length() - 1)
                target = target.substring(slash + 1);
        }
        top.addView(ag(symbol, failure ? RED : muted(), 15), lp(18, 28));
        gap(top, 8);
        TextView v = label(verb, ts(13.5f), failure ? RED : NAV);
        top.addView(v);
        if (!target.isEmpty() && !kind.equals("tool")) {
            gap(top, 6);
            TextView cmd = shell ? mono(target, 12, CODE_FG) : label(target, ts(13.5f), muted());
            if (shell)
                cmd.setTextSize(ts(12.5f));
            oneLine(cmd);
            top.addView(cmd, weight(0, 28));
        } else
            spacer(top);
        boolean empty = payload.trim().isEmpty() || (output.isEmpty() && target.isEmpty());
        View chev = ag("chevron", DIM, 14);
        chev.setRotation(-90);
        if (!empty)
            top.addView(chev, lp(16, 28));
        g.addView(top, lp(F, 30));
        if (empty) { // nothing to open (a question's answer is on its card): no empty box
            g.setPadding(dp(6), 0, dp(6), 0);
            return g;
        }
        if (!failure)
            imageStrip(g, payload);
        LinearLayout detail = col();
        detail.setBackground(bg(CODE_BG, 10, LINE));
        pad(detail, 12, 10);
        TextView full = mono(payload, 12, failure ? RED : NAV);
        full.setTextIsSelectable(true);
        full.setLineSpacing(dp(3), 1f);
        detail.addView(full);
        TextView copy = label("Copy", ts(12.5f), LINK);
        press(copy, 0, 5, 0, () -> { copyText(payload); pulse(copy); });
        detail.addView(copy, lp(W, 30));
        detail.setVisibility(View.GONE);
        g.addView(detail, margin(F, W, 26, 3, 0, 4));
        g.setPadding(dp(6), 0, dp(6), 0);
        press(g, 0, 10, 0, () -> {
            boolean expand = detail.getVisibility() != View.VISIBLE;
            detail.setVisibility(expand ? View.VISIBLE : View.GONE);
            chev.animate().rotation(expand ? 0 : -90).setDuration(150).setInterpolator(ease).start();
            if (expand)
                enter(detail, 0, -3, 160);
        });
        return g;
    }
    static String capitalize(String s) {
        return s == null || s.isEmpty() ? "Tool" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** An answer's text with its code blocks (the chat's own look), into box. */
    void richText(LinearLayout box, String text) {
        if (!text.contains("```")) {
            prose(box, text, false, false);
            return;
        }
            Matcher fence = Pattern.compile("(?s)```([^\\n]*)\\n(.*?)```").matcher(text);
            int at = 0;
            while (fence.find()) {
                prose(box, text.substring(at, fence.start()).trim(), false, false);
                String source = fence.group(2);
                LinearLayout block = col();
                block.setBackground(bg(CODE_BG, 12, LINE));
                LinearLayout bar = row();
                pad(bar, 12, 0);
                String lang = fence.group(1).trim();
                TextView name = mono(lang.isEmpty() ? "code" : lang, 12, muted());
                oneLine(name);
                bar.addView(name, weight(0, 34));
                View copy = ag("copy", muted(), 15);
                press(copy, 0, 12, 0, () -> { copyText(source); pulse(copy); });
                copy.setContentDescription("Copy code");
                bar.addView(copy, lp(34, 32));
                block.addView(bar);
                line(block);
                HorizontalScrollView scroll = new HorizontalScrollView(this);
                scroll.setHorizontalScrollBarEnabled(false);
                TextView code = mono(
                        source.endsWith("\n") ? source.substring(0, source.length() - 1) : source, 13, TEXT);
                code.setTextSize(sp(13));
                code.setTextIsSelectable(true);
                pad(code, 12, 11);
                scroll.addView(code);
                block.addView(scroll, lp(F, W));
                box.addView(block, margin(F, W, 0, 9, 0, 9));
                at = fence.end();
            }
            prose(box, text.substring(at).trim(), false, false);
    }
    void bubble(String role, String text) {
        if (stream == null)
            return;
        if (role.equals("tool")) {
            toolRow(redact(text));
            return;
        }
        if (role.equals("thought")) {
            addToStream(thoughtRow(text), margin(F, W, 0, 2, 0, 6));
            return;
        }
        if (role.equals("artifact")) {
            if (artifacts == null)
                return;
            Artifacts.Item it = artifacts.find(text);
            if (it != null)
                addToStream(artifacts.card(it, this::proceedPlan), margin(F, W, 0, 6, 0, 8));
            return;
        }
        if (role.equals("swarm") || role.equals("co")) {
            addToStream(coCard(text), margin(F, W, 0, 6, 0, 8));
            return;
        }
        if (role.equals("automation")) {
            addToStream(AutomationsScreen.inline(this, text), margin(F, W, 0, 6, 0, 8));
            return;
        }
        if (role.equals("subagent")) {
            addToStream(subCard(text), margin(F, W, 0, 4, 0, 6));
            return;
        }
        if (role.equals("compact")) {
            addToStream(compactRow(text), margin(F, W, 0, 10, 0, 10));
            return;
        }
        if (role.equals("resume")) {
            LinearLayout rr = row();
            TextView n = label(text, ts(13), muted());
            rr.addView(n, weight(0, W));
            gap(rr, 10);
            boolean pending = project != null && resumable(project.root.getName(), chatName);
            if (pending)
                rr.addView(primary("Resume", () -> resumeInterrupted(true)));
            addToStream(rr, margin(F, W, 0, 6, 0, 10));
            return;
        }
        if (role.equals("note")) {
            TextView n = label(text, sp(13), muted());
            addToStream(n, margin(F, W, 0, 6, 0, 10));
            return;
        }
        boolean me = role.equals("user"), error = role.equals("error");
        if (me && text.startsWith(PROCEED)) {
            LinearLayout pill = row();
            pill.setBackground(bg(ELEVATED, 22, STRONG_LINE));
            pad(pill, 14, 10);
            pill.addView(icon("check", TEXT, 16), lp(20, 20));
            gap(pill, 8);
            pill.addView(label("Proceeded with", sp(14.5f), TEXT));
            gap(pill, 6);
            pill.addView(ag("doc", LINK, 15), lp(18, 18));
            gap(pill, 3);
            pill.addView(label("Implementation Plan", sp(14.5f), LINK));
            addToStream(pill, margin(F, W, 0, 14, 0, 12));
            return;
        }
        LinearLayout box = col();
        if (me) {
            boolean beingEdited = editIdx >= 0 && editIdx == msgIndex && editing();
            box.setBackground(bg(ELEVATED, 16, beingEdited ? ACCENT : LINE));
            pad(box, 13, 9);
        }
        if (error) {
            box.addView(caps("Request stopped"));
            gap(box, 6);
        }
        String body = me ? attachedImages(box, text) : text;
        if (!me && !error && text.contains("```"))
            richText(box, text);
        else if (!body.isEmpty())
            prose(box, body, me, error);
        LinearLayout.LayoutParams p = margin(me ? W : F, W, me ? 48 : 0, me ? 14 : 4, 0, me ? 12 : 8);
        p.gravity = me ? Gravity.END : Gravity.START;
        addToStream(box, p);
        if (error && !text.trim().isEmpty()) {
            LinearLayout acts = row();
            TextView report = chip("Report", () -> {});
            press(report, CONTROL, 16, 0, () -> reportError(text, report));
            report.setContentDescription("Send this error with logs to GitHub");
            acts.addView(report);
            addToStream(acts, margin(W, W, 0, 0, 0, 10));
        }
        if (me) {
            // Your own messages: small time, then Copy / Retry / Edit / Branch; long-press adds Delete.
            int idx = msgIndex;
            long when = msgTime;
            LinearLayout acts = row();
            acts.setGravity(Gravity.CENTER_VERTICAL);
            if (when > 0) {
                TextView tm = label(msgClock(when), sp(11), DIM);
                tm.setPadding(0, 0, dp(4), 0);
                acts.addView(tm, lp(W, 30));
            }
            boolean busy = running && key(project.root.getName(), chatName).equals(runKey);
            JSONObject self = messages.optJSONObject(idx);
            String snap = self == null ? "" : self.optString("snap", "");
            String[][] items = {{"copy", "Copy"}, {"refresh", "Retry"}, {"edit", "Edit"}, {"split", "Branch to new chat"},
                    {"history", "Revert to before this message"}};
            for (String[] it : items) {
                String k = it[0];
                View sv = k.equals("history") ? sym("history", muted(), 15) : null;
                View b = sv != null ? sv : icon(it[0], muted(), 15);
                press(b, 0, 14, 0, () -> {
                    if (k.equals("copy")) { copyText(text); pulse(b); }
                    else if (k.equals("refresh")) retryFrom(idx);
                    else if (k.equals("edit")) editMessage(idx);
                    else if (k.equals("history")) revertTo(idx);
                    else branchFrom(idx);
                });
                b.setContentDescription(it[1]);
                if (busy && (k.equals("refresh") || k.equals("edit")))
                    b.setAlpha(.45f); // still tappable; asks to stop the run first
                acts.addView(b, lp(30, 30));
            }
            LinearLayout.LayoutParams ap = margin(W, W, 0, -10, 0, 6);
            ap.gravity = Gravity.END;
            addToStream(acts, ap);
            box.setOnLongClickListener(v -> {
                String[] lo = {"Copy", "Retry", "Edit", "Branch to new chat", "Revert", "Delete"};
                menu(null, lo, i -> {
                    String c = lo[i];
                    if (c.equals("Copy")) copyText(text);
                    else if (c.equals("Retry")) retryFrom(idx);
                    else if (c.equals("Edit")) editMessage(idx);
                    else if (c.startsWith("Branch")) branchFrom(idx);
                    else if (c.equals("Revert")) revertTo(idx);
                    else deleteMessage(idx);
                });
                return true;
            });
        }
    }
    /**
     * Your message's attached pictures ("📎 name" lines whose file is in the chat's uploads) as thumbnails at the top
     * of its bubble; returns the text without those lines. Other attachments stay as 📎 lines.
     */
    String attachedImages(LinearLayout box, String text) {
        if (text == null || !text.contains("\uD83D\uDCCE") || project == null || chatName.isEmpty())
            return text == null ? "" : text;
        File dir = new File(Artifacts.brain(chats(), chatName), "uploads");
        StringBuilder rest = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            String name = line.startsWith("\uD83D\uDCCE ") ? line.substring(3).trim() : null;
            File f = name == null ? null : new File(dir, name);
            if (f != null && f.isFile() && name.toLowerCase(Locale.ROOT).matches(".*\\.(png|jpe?g|webp|gif|bmp|heic)$")) {
                try {
                    android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    android.graphics.BitmapFactory.decodeFile(f.getPath(), o);
                    int max = dp(220), sample = 1;
                    while (o.outWidth / (sample * 2) >= max || o.outHeight / (sample * 2) >= max * 2) sample *= 2;
                    o = new android.graphics.BitmapFactory.Options();
                    o.inSampleSize = sample;
                    android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeFile(f.getPath(), o);
                    if (bm != null) {
                        ImageView iv = new ImageView(this);
                        iv.setImageBitmap(bm);
                        iv.setAdjustViewBounds(true);
                        iv.setMaxWidth(max);
                        iv.setMaxHeight(max * 2);
                        iv.setClipToOutline(true);
                        iv.setBackground(bg(0, 12, 0));
                        iv.setContentDescription(name);
                        box.addView(iv, margin(W, W, 0, 2, 0, 4));
                        continue;
                    }
                } catch (Throwable ignored) {
                }
            }
            rest.append(rest.length() == 0 ? "" : "\n").append(line);
        }
        return rest.toString().trim();
    }
    // ------------------------------------------------------------------ version history (built in, no git needed)
    /** Puts the project's files back to a saved version, after showing what changes; the current state is saved first. */
    void restoreTo(String snapId, String what) {
        if (running) {
            afterStop(() -> restoreTo(snapId, what));
            return;
        }
        if (!idle(() -> restoreTo(snapId, what)))
            return;
        History h = new History(project);
        History.Snap s = h.get(snapId);
        if (s == null) {
            alert("Restore", "This version is no longer kept.");
            return;
        }
        List<String> d;
        try {
            d = h.diff(s);
        } catch (IOException e) {
            alert("Restore", message(e));
            return;
        }
        if (d.isEmpty() && !project.pending()) {
            alert("Restore", "The files are already like this.");
            return;
        }
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < Math.min(12, d.size()); i++)
            b.append(d.get(i).startsWith("+ ") ? "Remove " : d.get(i).startsWith("- ") ? "Bring back " : "Change ")
             .append(d.get(i).substring(2)).append('\n');
        if (d.size() > 12) b.append("…and ").append(d.size() - 12).append(" more\n");
        b.append("\nThe current files are saved first, so this can be undone from History.");
        confirm("Restore files " + what + "?", b.toString().trim(), "Restore", () -> job("Restoring files", false,
                () -> h.restore(snapId), () -> {
                    changed = new ArrayList<>();
                    if (!chatName.isEmpty()) {
                        record("note", "↺ Files restored " + what);
                        saveChat();
                    }
                    render();
                }));
    }
    /** App-style checkbox row: rounded square that fills with a check, whole row tappable. */
    View checkRow(String text, String sub, boolean on, java.util.function.Consumer<Boolean> changed) {
        final boolean[] st = {on};
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        pad(r, 4, 10);
        FrameLayout box = new FrameLayout(this);
        View tick = icon("check", 0xff111114, 14);
        box.addView(tick, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        Runnable paint = () -> {
            box.setBackground(bg(st[0] ? 0xffffffff : 0, 6, st[0] ? 0 : STRONG_LINE));
            tick.setVisibility(st[0] ? View.VISIBLE : View.INVISIBLE);
        };
        paint.run();
        r.addView(box, lp(20, 20));
        gap(r, 12);
        LinearLayout t = col();
        t.addView(label(text, ts(14.5f), TEXT));
        if (sub != null && !sub.isEmpty()) {
            gap(t, 2);
            t.addView(label(sub, ts(12.5f), muted()));
        }
        r.addView(t, weight(0, W));
        r.setOnClickListener(v -> {
            st[0] = !st[0];
            paint.run();
            changed.accept(st[0]);
        });
        return r;
    }
    /**
     * Revert: the conversation goes back to before this message (it and everything after it are removed and its text
     * returns to the message box); with the box ticked the project's files go back to how they were then too.
     */
    void revertTo(int idx) {
        JSONObject m = messages.optJSONObject(idx);
        if (m == null)
            return;
        String snap = m.optString("snap", "");
        String text = m.optString("text").replaceAll("(?m)^📎 .*$", "").trim();
        final boolean[] files = {!snap.isEmpty()};
        LinearLayout body = col();
        if (!snap.isEmpty())
            body.addView(checkRow("Revert files too", "Project files go back to how they were before this message",
                    true, v -> files[0] = v));
        else
            body.addView(label("Files can't be reverted for this message (sent before history was kept).", ts(13), muted()));
        String key = key(project.root.getName(), chatName);
        dialog("Revert to before this message?", "This message and everything after it are removed from the chat. Its "
                        + "text goes back in the message box.", body, null, null, "Cancel", "Revert", true, () -> {
            Runnable go = () -> {
                if (!key(project.root.getName(), chatName).equals(key))
                    return;
                messages = before(idx);
                session = "";
                editIdx = -1;
                writeChatNow();
                draft = text;
                if (composer != null)
                    composer.setText(text);
                if (files[0] && !snap.isEmpty()) {
                    History h = new History(project);
                    job("Reverting files", false, () -> h.restore(snap), () -> {
                        changed = new ArrayList<>();
                        render();
                    });
                } else
                    render();
            };
            if (running)
                afterStop(go);
            else if (idle(go))
                go.run();
            return true;
        });
    }
    /** The project's saved versions, newest first; tap one to restore it. */
    void historySheet() {
        List<History.Snap> l = new History(project).list();
        if (l.isEmpty()) {
            alert("History", "No saved versions yet. One is kept before every agent turn and after each change.");
            return;
        }
        int n = Math.min(l.size(), 80);
        String[] opts = new String[n];
        java.text.DateFormat df = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT);
        for (int i = 0; i < n; i++) {
            History.Snap s = l.get(i);
            String lab = s.label.length() > 46 ? s.label.substring(0, 45) + "…" : s.label;
            opts[i] = df.format(new Date(s.t)) + "  ·  " + (lab.isEmpty() ? s.files.size() + " files" : lab);
        }
        menu("History · " + project.root.getName(), opts, i -> restoreTo(l.get(i).id, "to " + df.format(new Date(l.get(i).t))));
    }
    /** "14:59" today, "Yesterday 14:59", else "28 Dec 14:59". */
    String msgClock(long t) {
        java.util.Calendar now = java.util.Calendar.getInstance(), c = java.util.Calendar.getInstance();
        c.setTimeInMillis(t);
        String hm = new java.text.SimpleDateFormat(android.text.format.DateFormat.is24HourFormat(this) ? "HH:mm" : "h:mm a",
                Locale.getDefault()).format(new java.util.Date(t));
        int dn = now.get(java.util.Calendar.DAY_OF_YEAR), dc = c.get(java.util.Calendar.DAY_OF_YEAR);
        boolean sameYear = now.get(java.util.Calendar.YEAR) == c.get(java.util.Calendar.YEAR);
        if (sameYear && dn == dc) return hm;
        if (sameYear && dn - dc == 1) return "Yesterday " + hm;
        return new java.text.SimpleDateFormat(sameYear ? "d MMM" : "d MMM yyyy", Locale.getDefault())
                .format(new java.util.Date(t)) + " " + hm;
    }
    /** Run this message again: drop it and everything after, then send it fresh. */
    void retryFrom(int idx) {
        if (running) {
            afterStop(() -> retryFrom(idx));
            return;
        }
        if (!idle(() -> retryFrom(idx)))
            return;
        JSONObject m = messages.optJSONObject(idx);
        if (m == null) return;
        String text = m.optString("text").replaceAll("(?m)^📎 .*$", "").trim();
        if (text.isEmpty()) return;
        messages = before(idx);
        session = "";
        writeChatNow();
        submitText(text);
    }
    /** New chat holding the conversation up to this message and its reply; the original stays as it is. */
    void branchFrom(int idx) {
        if (chatName.isEmpty()) return;
        try {
            saveChat();
            int end = messages.length();
            for (int i = idx + 1; i < messages.length(); i++) {
                JSONObject m = messages.optJSONObject(i);
                if (m != null && "user".equals(m.optString("role"))) { end = i; break; }
            }
            JSONArray part = before(end);
            File dir = chats();
            JSONObject o = new JSONObject(Project.text(new File(dir, chatName)));
            String name = System.currentTimeMillis() + ".json";
            String t = chatTitle.isEmpty() ? "conversation" : chatTitle;
            o.put("title", "Branch of " + t);
            o.put("session", "");
            o.put("pinned", false);
            o.put("ctx", 0);
            o.put("messages", part);
            Project.write(new File(dir, name), o.toString());
            File from = Artifacts.brain(dir, chatName);
            if (from.isDirectory())
                copyDir(from, Artifacts.brain(dir, name));
            copyChatFiles(project.root.getName(), chatName, name);
            openConversation(project.root.getName(), name);
            {}
        } catch (Exception e) {
            alert("Branch", message(e));
        }
    }
    int msgIndex = -1;
    /** Runs fn once the run of the chat on screen has ended (immediately when it has none). */
    void afterRun(Runnable fn) {
        if (shownRun == null) { fn.run(); return; }
        shownRun.after.add(fn);
    }
    /** Stops the run of the chat on screen, then runs fn: actions on a chat never get blocked by "stop first". */
    void afterStop(Runnable fn) {
        if (shownRun == null) { fn.run(); return; }
        shownRun.after.add(fn);
        stopRun(shownRun);
    }
    JSONArray before(int idx) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < Math.min(idx, messages.length()); i++) out.put(messages.opt(i));
        return out;
    }
    void writeChatNow() {
        if (messages.length() > 0) {
            saveChat();
            return;
        }
        if (chatName.isEmpty())
            return;
        try {
            File f = Project.child(chats(), chatName);
            Project.write(f, new JSONObject().put("title", chatTitle).put("pinned", chatPinned)
                                     .put("preset", policy.override).put("session", "").put("messages", messages).toString());
        } catch (Exception ignored) {
        }
    }
    /**
     * Edit: no confirmation. The message text goes into the composer with an "Editing message · Cancel" bar; the
     * original and every later turn stay untouched until the edited text is sent. Cancel restores the draft.
     */
    int editIdx = -1;
    String editKey = "", editSavedDraft = "";
    boolean editing() {
        if (editIdx < 0)
            return false;
        if (project == null || !editKey.equals(key(project.root.getName(), chatName)) || editIdx >= messages.length()) {
            editIdx = -1;
            return false;
        }
        return true;
    }
    /** Opens the message in the composer. Nothing stops or changes until the edited message is sent. */
    void editMessage(int idx) {
        JSONObject m = messages.optJSONObject(idx);
        if (m == null)
            return;
        String text = m.optString("text").replaceAll("(?m)^📎 .*$", "").trim();
        if (!editing())
            editSavedDraft = composer != null ? composer.getText().toString() : draft;
        editIdx = idx;
        editKey = key(project.root.getName(), chatName);
        draft = text;
        if (composer != null)
            composer.setText(text);
        render();
        if (composer != null) {
            composer.setSelection(composer.getText().length());
            focus(composer);
        }
    }
    void cancelEdit() {
        editIdx = -1;
        draft = editSavedDraft;
        if (composer != null)
            composer.setText(editSavedDraft);
        editSavedDraft = "";
        hideIme();
        render();
    }
    View editBar() {
        LinearLayout bar = row();
        bar.setBackground(bg(0xff0f1522, 12, 0xff22304a));
        bar.setPadding(dp(12), 0, dp(6), 0);
        bar.addView(icon("edit", BLUE, 15), lp(18, 34));
        gap(bar, 8);
        bar.addView(label("Editing message", ts(13.5f), TEXT), weight(0, W));
        TextView cancel = label("Cancel", ts(13.5f), LINK);
        pad(cancel, 10, 6);
        press(cancel, 0, 12, 0, this::cancelEdit);
        bar.addView(cancel);
        return bar;
    }
    /** Delete one of your messages together with the agent's replies to it. */
    void deleteMessage(int idx) {
        if (running) {
            afterStop(() -> deleteMessage(idx));
            return;
        }
        confirm("Delete message?", "Your message and the agent’s replies to it are removed from this conversation.",
                "Delete", () -> {
                    JSONArray out = new JSONArray();
                    int end = nextUser(idx);
                    for (int i = 0; i < messages.length(); i++)
                        if (i < idx || i >= end)
                            out.put(messages.opt(i));
                    messages = out;
                    session = "";
                    writeChatNow();
                    render();
                });
    }
    int nextUser(int idx) {
        for (int i = idx + 1; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && "user".equals(m.optString("role")))
                return i;
        }
        return messages.length();
    }
    /** True while the app is on screen (Android lets only a visible app open the browser by itself). */
    static volatile boolean visible;
    /** Last chat the engine was warmed for, so opening/typing in it boots its server only once. */
    String warmedFor = "";
    /** Boots the OpenCode server for this chat before the first message, so that message starts at once. */
    /** Name a new chat will get when its first message is sent, so its engine can be warmed while it is typed. */
    String draftChat = "";
    void prewarmChat() {
        if (!online || running || busy || engine == null || project == null)
            return;
        if (chatName.isEmpty() && draftChat.isEmpty())
            draftChat = System.currentTimeMillis() + ".json";
        String name = chatName.isEmpty() ? draftChat : chatName;
        String k = key(project.root.getName(), name) + "|" + settings.id() + "|" + policy.preset();
        if (k.equals(warmedFor))
            return;
        warmedFor = k;
        try {
            File brain = Artifacts.brain(chats(), name);
            engine.prewarm(project, settings, false, policy, brain);
        } catch (Exception ignored) {
        }
    }
    /** Note recorded instead of "Resumed after restart" for the next resuming send. */
    String resumeNote;
    /** Pauses (s) before continuing a turn the model answered with nothing; grows so a busy gateway can recover. */
    static final int[] EMPTY_WAITS = {3, 8, 20, 45};
    static final String CONTINUE_EMPTY = "Your last reply came back empty. Continue exactly where you stopped "
            + "(check what you already did first) and finish what was asked.";
    static final String CONTINUE_LIMIT = "Your last turn stopped on the model's usage limit. Continue exactly where you "
            + "stopped (check what you already did first) and finish what was asked.";
    /**
     * The usage-limit line to show for a turn that got no answer, when the model is still limited: its remembered
     * reset time, a free model's check, or a usage-limit error that ended this chat's previous turn. Else null.
     * Blocking (may check the gateway); call off the UI thread.
     */
    static String stillLimited(Engine.Settings rs, JSONArray msgs) {
        // this turn's own lines are skipped; then the turn's start (a user message, or a Continue note that remembers
        // the limit line it replaced) and the error that ended the turn before it say whether a limit was on
        String before = null;
        boolean crossed = false;
        for (int i = msgs == null ? -1 : msgs.length() - 1; i >= 0; i--) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null)
                continue;
            String role = m.optString("role");
            if (role.equals("user") || role.equals("note") && !m.optString("limit").isEmpty()) {
                crossed = true;
                if (!m.optString("limit").isEmpty()) {
                    before = m.optString("limit");
                    break;
                }
                continue;
            }
            if (!crossed)
                continue;
            if (role.equals("error")) {
                if (CoMode.quota(m.optString("text")))
                    before = m.optString("text");
                break;
            }
            if (role.equals("assistant") || role.equals("tool"))
                break; // the model answered since: an older limit says nothing now
        }
        // only the gateway's own reset time (from a real limit answer) or the limit line before counts: an anonymous
        // probe can say "limited" while this chat's requests still go through
        boolean limited = Limits.resetAt(rs.id()) > 0;
        if (!limited && before == null)
            return null;
        return before != null ? before : "Usage limit reached for this model.";
    }
    /** The usage-limit line Continue replaced; kept on the Continue note so a still-limited model shows it again. */
    String resumeLimit;
    /** For the next turn started: go on in its session without a new message (see {@link Engine#resume}). */
    String pendingResume;
    /** An OpenCode turn that ended because the model kept answering nothing (only thoughts or empty replies). */
    static boolean emptyAnswer(String problem) {
        return problem != null && problem.toLowerCase(Locale.ROOT).contains("remained empty");
    }
    /** Drops the error and note lines a stopped turn left at the end of the chat (Continue replaces them). */
    void dropStopLines() {
        int end = messages.length();
        resumeLimit = null;
        while (end > 0) {
            JSONObject m = messages.optJSONObject(end - 1);
            String role = m == null ? "" : m.optString("role");
            if (!role.equals("error") && !role.equals("note"))
                break;
            if (resumeLimit == null && role.equals("error") && CoMode.quota(m.optString("text")))
                resumeLimit = m.optString("text");
            else if (resumeLimit == null && role.equals("note") && !m.optString("limit").isEmpty())
                resumeLimit = m.optString("limit");
            end--;
        }
        if (end < messages.length())
            messages = before(end);
    }
    /** Continue: resume the stopped turn in the same session instead of starting the request over. */
    void continueLast() {
        if (running) {
            afterStop(this::continueLast);
            return;
        }
        if (!idle(() -> continueLast()))
            return;
        // like a typed message: the edits the stopped turn left for review are kept, and the run goes on from them
        if (project.pending() && !stageBusy(project.id))
            try {
                project.accept();
                changed = new ArrayList<>();
            } catch (IOException e) {
                tip("Couldn’t apply earlier changes: " + message(e));
                return;
            }
        dropStopLines();
        resuming = true;
        resumeNote = "↻ Continued";
        pendingResume = session.isEmpty() ? null : "1"; // the stopped request again, exactly where it stopped
        try {
            send(session.isEmpty() ? "Your last turn stopped on the model's usage limit. Continue my last request from "
                    + "where the conversation above stopped (check what is already done first):\n\n" + lastUserText()
                                   : CONTINUE_LIMIT);
        } finally {
            resuming = false;
            pendingResume = null;
        }
    }
    String lastUserText() {
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && "user".equals(m.optString("role")))
                return m.optString("text").replaceAll("(?m)^📎 .*$", "").trim();
        }
        return "";
    }
    private static long freeProbedAt;
    /** Checks every free model's limit (at most every 10 minutes) for the picker. Blocking; call off the UI thread. */
    void probeFreeModels() {
        if (engine == null || System.currentTimeMillis() - freeProbedAt < 10 * 60_000L)
            return;
        freeProbedAt = System.currentTimeMillis();
        for (Catalog.Model m : new ArrayList<>(engine.catalog.all))
            if (m.free() && m.chat() && !m.retired())
                Limits.probe(m.provider.id, m.id);
    }
    /** Under a usage-limit error: when the model's limit resets, and Continue. */
    View limitRow() {
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView when = label("", ts(13), muted());
        oneLine(when);
        r.addView(when, weight(0, W));
        String full = settings.id();
        long[] probed = {0};
        Runnable show = () -> {
            long at = Math.max(Limits.resetAt(full), probed[0] > System.currentTimeMillis() ? probed[0] : 0);
            when.setText(at > 0 ? Limits.describe(at) : Limits.free(settings.provider, settings.model) ? "" : "Usage limit reached");
        };
        show.run();
        Thread t = new Thread(() -> {
            if (Limits.free(settings.provider, settings.model) && Limits.resetAt(full) == 0)
                probed[0] = Limits.probe(settings.provider, settings.model);
            runOnUiThread(show);
        }, "owl-limit");
        t.setDaemon(true);
        t.start();
        gap(r, 10);
        TextView sw = label("Switch model", ts(13.5f), TEXT);
        pad(sw, 14, 6);
        press(sw, 0, 16, STRONG_LINE, this::modelSheet);
        r.addView(sw, lp(W, W));
        gap(r, 8);
        TextView go = label("Continue", ts(13.5f), TEXT);
        pad(go, 14, 6);
        press(go, CONTROL, 16, STRONG_LINE, this::continueLast);
        go.setContentDescription("Continue the stopped request");
        r.addView(go, lp(W, W));
        return r;
    }
    /** Retry: rewind to the last prompt and run it again. */
    void retryLast() {
        if (running || !idle(() -> retryLast()))
            return;
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && "user".equals(m.optString("role"))) {
                String text = m.optString("text").replaceAll("(?m)^📎 .*$", "").trim();
                if (text.isEmpty())
                    return;
                messages = before(i);
                session = "";
                writeChatNow();
                submitText(text);
                return;
            }
        }
    }
    void prose(LinearLayout box, String text, boolean me, boolean error) {
        if (text.isEmpty())
            return;
        if (me || error || text.length() > 32000) {
            proseText(box, text, me, error, false);
            return;
        }
        // Block pass: GitHub tables and --- rules become native views; everything else is rendered text.
        String[] lines = text.split("\n", -1);
        StringBuilder chunk = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i];
            if (i + 1 < lines.length && ln.indexOf('|') >= 0 && lines[i + 1].indexOf('|') >= 0
                    && MD_TABLE_SEP.matcher(lines[i + 1]).matches()) {
                List<String> head = mdCells(ln);
                List<String> sep = mdCells(lines[i + 1]);
                if (!head.isEmpty() && sep.size() == head.size()) {
                    List<List<String>> rows = new ArrayList<>();
                    int j = i + 2;
                    while (j < lines.length && !lines[j].trim().isEmpty() && lines[j].indexOf('|') >= 0) {
                        rows.add(mdCells(lines[j]));
                        j++;
                    }
                    proseText(box, chunk.toString().trim(), false, false, true);
                    chunk.setLength(0);
                    box.addView(mdTable(head, sep, rows), margin(F, W, 0, 8, 0, 8));
                    i = j - 1;
                    continue;
                }
            }
            if (MD_RULE.matcher(ln).matches()) {
                // GFM would read "Text\n---" as a setext heading; agents mean a rule, so it is always a rule here.
                proseText(box, chunk.toString().trim(), false, false, true);
                chunk.setLength(0);
                View rule = new View(this);
                rule.setBackgroundColor(LINE);
                box.addView(rule, margin(F, 0, 0, 10, 0, 10));
                rule.getLayoutParams().height = Math.max(1, dp(.8f));
                continue;
            }
            chunk.append(ln).append('\n');
        }
        proseText(box, chunk.toString().trim(), false, false, true);
        imageStrip(box, text);
    }
    void proseText(LinearLayout box, String text, boolean me, boolean error, boolean md) {
        if (text.isEmpty())
            return;
        TextView v = label("", ts(14.5f), error ? RED : TEXT);
        v.setLineSpacing(dp(4), 1);
        v.setTextIsSelectable(!me); // your own bubbles: tap = actions, long-press = menu (Copy is there)
        if (md)
            v.setText(markdown(text));
        else {
            SpannableStringBuilder plain = new SpannableStringBuilder();
            linkText(plain, text);
            v.setText(plain);
        }
        mdLinks(v);
        box.addView(v);
    }

    // ------------------------------------------------------------------ markdown (chat)
    static final Pattern MD_TABLE_SEP =
            Pattern.compile("^\\s*\\|?\\s*:?-{1,}:?\\s*(\\|\\s*:?-{1,}:?\\s*)*\\|?\\s*$");
    static final Pattern MD_RULE = Pattern.compile("^\\s{0,3}([-*_])(\\s*\\1){2,}\\s*$");
    static final Pattern MD_INLINE = Pattern.compile("\u0060([^\u0060\\n]+)\u0060|\\*\\*(.+?)\\*\\*|__(.+?)__"
            + "|~~(.+?)~~|\\[([^\\]\\n]+)\\]\\(([^)\\s]+)\\)|(?<![\\w*])\\*(?![\\s*])([^*\\n]+?)(?<!\\s)\\*(?![\\w*])");

    /** Split a table row into cells: outer pipes dropped, \| kept literal, pipes inside `code` ignored. */
    static List<String> mdCells(String row) {
        String t = row.trim();
        if (t.startsWith("|"))
            t = t.substring(1);
        if (t.endsWith("|") && !t.endsWith("\\|"))
            t = t.substring(0, t.length() - 1);
        List<String> out = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean code = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '\\' && i + 1 < t.length() && t.charAt(i + 1) == '|') {
                cell.append('|');
                i++;
            } else if (c == '\u0060') {
                code = !code;
                cell.append(c);
            } else if (c == '|' && !code) {
                out.add(cell.toString().trim());
                cell.setLength(0);
            } else
                cell.append(c);
        }
        out.add(cell.toString().trim());
        return out;
    }
    /** Compact native GitHub table: scrolls sideways, medium header, hairline grid, rounded 12dp. */
    View mdTable(List<String> head, List<String> sep, List<List<String>> rows) {
        int cols = head.size();
        int[] align = new int[cols];
        for (int c = 0; c < cols; c++) {
            String s = sep.get(c).trim();
            boolean l = s.startsWith(":"), r = s.endsWith(":");
            align[c] = l && r ? Gravity.CENTER_HORIZONTAL : r ? Gravity.END : Gravity.START;
        }
        int px = Math.max(1, dp(.8f));
        TableLayout table = new TableLayout(this);
        table.setStretchAllColumns(true);
        GradientDrawable hl = new GradientDrawable();
        hl.setColor(LINE);
        hl.setSize(px, px);
        table.setDividerDrawable(hl);
        table.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        List<List<String>> all = new ArrayList<>();
        all.add(head);
        all.addAll(rows);
        for (int r = 0; r < all.size(); r++) {
            List<String> cells = all.get(r);
            boolean header = r == 0;
            TableRow tr = new TableRow(this);
            if (header)
                tr.setBackgroundColor(0xff151518);
            for (int c = 0; c < cols; c++) {
                String cell = c < cells.size() ? cells.get(c) : "";
                TextView t = label("", ts(13), header ? TEXT : NAV);
                SpannableStringBuilder sb = new SpannableStringBuilder();
                mdInline(sb, cell);
                t.setText(sb);
                if (header)
                    t.setTypeface(MEDIUM);
                t.setGravity(Gravity.TOP | align[c]);
                t.setLineSpacing(dp(2), 1);
                t.setMinWidth(dp(48));
                t.setMaxWidth(dp(240));
                t.setPadding(dp(10), dp(7), dp(10), dp(7));
                t.setTextIsSelectable(true);
                mdLinks(t);
                if (c < cols - 1) {
                    // right hairline only: stroke box pushed out on the other three sides
                    GradientDrawable edge = new GradientDrawable();
                    edge.setColor(0);
                    edge.setStroke(px, LINE);
                    t.setBackground(new android.graphics.drawable.InsetDrawable(edge, -px * 2, -px * 2, 0, -px * 2));
                }
                tr.addView(t, new TableRow.LayoutParams(W, F));
            }
            table.addView(tr, new TableLayout.LayoutParams(F, W));
        }
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setFillViewport(true);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        hs.addView(table, new HorizontalScrollView.LayoutParams(W, W));
        FrameLayout frame = new FrameLayout(this);
        frame.setBackground(bg(PANEL, 12, LINE));
        frame.setClipToOutline(true);
        frame.setPadding(px, px, px, px);
        frame.addView(hs, new FrameLayout.LayoutParams(F, W));
        return frame;
    }
    static final Pattern BARE_URL = Pattern.compile("(?i)\\b(https?://|www\\.)[^\\s<>\"'`]+");
    /** Plain text with any bare web address made tappable. */
    void linkText(SpannableStringBuilder out, String text) {
        Matcher u = BARE_URL.matcher(text);
        int last = 0;
        while (u.find()) {
            int end = u.end();
            while (end > u.start() && ".,;:!?)]}'\"".indexOf(text.charAt(end - 1)) >= 0) {
                if (text.charAt(end - 1) == ')' && text.substring(u.start(), end).contains("("))
                    break; // keep a balanced (…) inside a wiki-style address
                end--;
            }
            out.append(text, last, u.start());
            int s = out.length();
            String url = text.substring(u.start(), end);
            out.append(url);
            out.setSpan(linkSpan(url.toLowerCase(Locale.ROOT).startsWith("www.") ? "https://" + url : url), s,
                    out.length(), 17);
            last = end;
        }
        out.append(text, last, text.length());
    }
    ClickableSpan linkSpan(String url) {
        return new ClickableSpan() {
            public void onClick(View w) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception e) {
                    tip("Can’t open link");
                }
            }
            public void updateDrawState(TextPaint p) {
                p.setColor(LINK);
                p.setUnderlineText(false);
            }
        };
    }
    /** Inline markdown: `code`, **bold**, *italic*, ~~strike~~, [links](url). */
    void mdInline(SpannableStringBuilder out, String src) {
        Matcher m = MD_INLINE.matcher(src);
        int last = 0;
        while (m.find()) {
            linkText(out, src.substring(last, m.start()));
            int s = out.length();
            if (m.group(1) != null) {
                // inline code: hair spaces keep the drawn background off neighbouring letters
                out.append("\u200a");
                int cs = out.length();
                out.append(m.group(1));
                inlineCode(out, cs);
                out.append("\u200a");
            } else if (m.group(2) != null || m.group(3) != null) {
                mdInline(out, m.group(2) != null ? m.group(2) : m.group(3));
                out.setSpan(new TypefaceSpan(MEDIUM), s, out.length(), 17); // medium, never synthetic bold
            } else if (m.group(4) != null) {
                mdInline(out, m.group(4));
                out.setSpan(new StrikethroughSpan(), s, out.length(), 17);
            } else if (m.group(5) != null) {
                mdInline(out, m.group(5));
                String url = m.group(6);
                out.setSpan(new ClickableSpan() {
                    public void onClick(View w) {
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                        } catch (Exception e) {
                            tip("Can’t open link");
                        }
                    }
                    public void updateDrawState(TextPaint p) {
                        p.setColor(LINK);
                        p.setUnderlineText(false);
                    }
                }, s, out.length(), 17);
            } else {
                mdInline(out, m.group(7));
                out.setSpan(new StyleSpan(Typeface.ITALIC), s, out.length(), 17);
            }
            last = m.end();
        }
        linkText(out, src.substring(last));
    }
    /** Selectable text keeps long-press selection; a quick tap on a link opens it. */
    void mdLinks(TextView v) {
        CharSequence t = v.getText();
        if (!(t instanceof Spanned) || ((Spanned) t).getSpans(0, t.length(), ClickableSpan.class).length == 0)
            return;
        final float[] down = new float[3];
        v.setOnTouchListener((w, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                down[0] = e.getX();
                down[1] = e.getY();
                down[2] = e.getEventTime();
            } else if (e.getAction() == MotionEvent.ACTION_UP && e.getEventTime() - down[2] < 400
                    && Math.abs(e.getX() - down[0]) < dp(8) && Math.abs(e.getY() - down[1]) < dp(8)) {
                Layout l = v.getLayout();
                CharSequence txt = v.getText();
                if (l == null || !(txt instanceof Spanned))
                    return false;
                int x = (int) e.getX() - v.getTotalPaddingLeft() + v.getScrollX();
                int y = (int) e.getY() - v.getTotalPaddingTop() + v.getScrollY();
                int line = l.getLineForVertical(y);
                if (x < l.getLineLeft(line) || x > l.getLineRight(line))
                    return false;
                int off = l.getOffsetForHorizontal(line, x);
                ClickableSpan[] hit = ((Spanned) txt).getSpans(off, off, ClickableSpan.class);
                if (hit.length > 0) {
                    hit[0].onClick(v);
                    return true;
                }
            }
            return false;
        });
    }
    /** List marker drawn in the margin so wrapped lines hang cleanly under the text. */
    final class MdListSpan implements LeadingMarginSpan {
        final int indent, level;
        final String number;
        MdListSpan(int level, String number) {
            this.level = level;
            this.number = number;
            this.indent = dp(number == null ? 16 : 22) + level * dp(16);
        }
        public int getLeadingMargin(boolean first) {
            return indent;
        }
        public void drawLeadingMargin(Canvas c, Paint p, int x, int dir, int top, int baseline, int bottom,
                CharSequence text, int start, int end, boolean first, Layout layout) {
            if (!first || ((Spanned) text).getSpanStart(this) != start)
                return;
            Paint.Style st = p.getStyle();
            int col = p.getColor();
            p.setColor(muted());
            float left = x + dir * level * dp(16);
            if (number == null) {
                p.setStyle(Paint.Style.FILL);
                Paint.FontMetrics fm = p.getFontMetrics();
                float cy = baseline + (fm.ascent + fm.descent) / 2f;
                float r = level == 0 ? dp(2.4f) : dp(2f);
                if (level > 0) {
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(dp(1f));
                }
                c.drawCircle(left + dir * dp(5), cy, r, p);
            } else
                c.drawText(number, left, baseline, p);
            p.setStyle(st);
            p.setColor(col);
        }
    }
    final LinkedHashMap<String, CharSequence> mdCache = new LinkedHashMap<String, CharSequence>(64, .75f, true) {
        protected boolean removeEldestEntry(Map.Entry<String, CharSequence> e) {
            return size() > 160;
        }
    };
    CharSequence markdown(String source) {
        if (source == null)
            return "";
        CharSequence hit = mdCache.get(source);
        if (hit != null)
            return hit;
        CharSequence made = markdownNow(source);
        if (source.length() < 40000)
            mdCache.put(source, made);
        return made;
    }
    CharSequence markdownNow(String source) {
        if (source != null && source.contains("<speak")) // spoken copy for the call voice, never shown
            source = source.replaceAll("(?s)\\s*<speak[^>]*>.*?(</speak>|$)", "").trim();
        SpannableStringBuilder out = new SpannableStringBuilder();
        String[] lines = source.split("\n", -1);
        Pattern heading = Pattern.compile("^\\s{0,3}(#{1,6})\\s+(.*?)\\s*#*\\s*$");
        Pattern bullet = Pattern.compile("^(\\s*)[-*+]\\s+(.*)$");
        Pattern number = Pattern.compile("^(\\s*)(\\d{1,3})[.)]\\s+(.*)$");
        boolean fence = false, blank = false;
        int fenceStart = 0;
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i];
            int s = out.length();
            if (ln.trim().startsWith("\u0060\u0060\u0060")) {
                if (!fence) {
                    fence = true;
                    fenceStart = s;
                } else {
                    fence = false;
                    if (out.length() > fenceStart) {
                        int e = out.length() - (out.charAt(out.length() - 1) == '\n' ? 1 : 0);
                        out.setSpan(new TypefaceSpan("monospace"), fenceStart, e, 17);
                        out.setSpan(new ForegroundColorSpan(CODE_FG), fenceStart, e, 17);
                        out.setSpan(new BackgroundColorSpan(0xff17181b), fenceStart, e, 17);
                        out.setSpan(new RelativeSizeSpan(.92f), fenceStart, e, 17);
                    }
                }
                continue;
            }
            if (fence) {
                out.append(ln).append('\n');
                continue;
            }
            if (ln.trim().isEmpty()) {
                if (blank || out.length() == 0)
                    continue;
                blank = true;
                out.append('\n');
                out.setSpan(new RelativeSizeSpan(.5f), s, out.length(), 17);
                continue;
            }
            blank = false;
            if (MD_RULE.matcher(ln).matches())
                continue; // chat draws rules as views; elsewhere a blank gap is enough
            Matcher m;
            if ((m = heading.matcher(ln)).matches()) {
                mdInline(out, m.group(2));
                int lv = m.group(1).length();
                out.setSpan(new TypefaceSpan(MEDIUM), s, out.length(), 17);
                // Type scale against the 14.5 body: H1 18, H2 16.5, H3 15, H4+ body size
                float rel = lv == 1 ? 18f / 14.5f : lv == 2 ? 16.5f / 14.5f : lv == 3 ? 15f / 14.5f : 1f;
                out.setSpan(new RelativeSizeSpan(rel), s, out.length(), 17);
            } else if ((m = bullet.matcher(ln)).matches() && !MD_RULE.matcher(ln).matches()) {
                int level = Math.min(3, m.group(1).replace("\t", "  ").length() / 2);
                String body = m.group(2);
                if (body.startsWith("[ ] ") || body.startsWith("[x] ") || body.startsWith("[X] "))
                    body = (body.charAt(1) == ' ' ? "\u2610 " : "\u2611 ") + body.substring(4);
                mdInline(out, body);
                out.append('\n');
                out.setSpan(new MdListSpan(level, null), s, out.length(), 17);
                continue;
            } else if ((m = number.matcher(ln)).matches()) {
                int level = Math.min(3, m.group(1).replace("\t", "  ").length() / 2);
                mdInline(out, m.group(3));
                out.append('\n');
                out.setSpan(new MdListSpan(level, m.group(2) + "."), s, out.length(), 17);
                continue;
            } else if (ln.startsWith(">")) {
                mdInline(out, ln.replaceFirst("^>\\s?", ""));
                out.append('\n');
                out.setSpan(new QuoteSpan(STRONG_LINE, dp(2), dp(10)), s, out.length(), 17);
                out.setSpan(new ForegroundColorSpan(NAV), s, out.length(), 17);
                continue;
            } else
                mdInline(out, ln);
            out.append('\n');
        }
        while (out.length() > 0 && out.charAt(out.length() - 1) == '\n')
            out.delete(out.length() - 1, out.length());
        return out;
    }

    // ------------------------------------------------------------------ image previews
    static final Pattern IMAGE_REF = Pattern.compile(
            "(?i)(https?://[^\\s<>\"'`()\\[\\]]+?|[~./\\w-][^\\s<>\"'`()\\[\\]:*?|]*?)\\.(png|jpe?g|gif|webp|bmp)\\b");
    static final android.util.LruCache<String, Bitmap> THUMBS = new android.util.LruCache<String, Bitmap>(24 * 1024 * 1024) {
        protected int sizeOf(String k, Bitmap b) {
            return b.getByteCount();
        }
    };
    static final java.util.concurrent.ExecutorService PICS = java.util.concurrent.Executors.newFixedThreadPool(2);
    /** Image files or links mentioned in a reply or a command's output: thumbnails, tap for a full view. */
    void imageStrip(LinearLayout box, String text) {
        if (text == null || text.length() > 60000 || project == null)
            return;
        LinkedHashSet<String> refs = new LinkedHashSet<>();
        Matcher m = IMAGE_REF.matcher(text);
        while (m.find() && refs.size() < 6) {
            String ref = m.group().replaceAll("^[`'\"(]+", "");
            if (ref.toLowerCase(Locale.ROOT).startsWith("http")) {
                refs.add(ref);
                continue;
            }
            File f = imageFile(ref);
            if (f != null)
                refs.add(f.getAbsolutePath());
        }
        if (refs.isEmpty())
            return;
        LinearLayout strip = row();
        for (String ref : refs) {
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackground(bg(0xff17181b, 12, LINE));
            iv.setClipToOutline(true);
            iv.setContentDescription("Image preview");
            iv.setOnClickListener(v -> showImage(ref));
            strip.addView(iv, margin(120, 120, 0, 0, 8, 0));
            loadThumb(iv, ref, dp(240));
        }
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(strip);
        box.addView(hs, margin(F, W, 0, 8, 0, 4));
    }
    File imageFile(String ref) {
        try {
            if (ref.startsWith("~/"))
                ref = ref.substring(2);
            File f = new File(ref);
            File[] tries = f.isAbsolute() ? new File[] {f}
                    : new File[] {new File(project.files, ref), new File(project.stage, ref), new File(project.root, ref)};
            for (File t : tries)
                if (t.isFile() && t.length() > 0 && t.length() < 40L * 1024 * 1024)
                    return t;
        } catch (Exception ignored) {
        }
        return null;
    }
    void loadThumb(ImageView iv, String ref, int px) {
        String key = ref + "@" + px;
        Bitmap hit = THUMBS.get(key);
        if (hit != null) {
            iv.setImageBitmap(hit);
            return;
        }
        PICS.submit(() -> {
            Bitmap b = decodeImage(ref, px);
            if (b == null) {
                runOnUiThread(() -> {
                    View p = (View) iv.getParent();
                    if (p != null)
                        iv.setVisibility(View.GONE);
                });
                return;
            }
            THUMBS.put(key, b);
            runOnUiThread(() -> iv.setImageBitmap(b));
        });
    }
    /** A local file, or a web image fetched once into the cache folder; scaled down to about px wide. */
    Bitmap decodeImage(String ref, int px) {
        try {
            File f;
            if (ref.toLowerCase(Locale.ROOT).startsWith("http")) {
                f = new File(getCacheDir(), "img-" + Integer.toHexString(ref.hashCode()));
                if (!f.isFile()) {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(ref).openConnection();
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(15000);
                    c.setInstanceFollowRedirects(true);
                    if (c.getResponseCode() != 200 || c.getContentLength() > 15 * 1024 * 1024)
                        return null;
                    File part = new File(f.getPath() + ".part");
                    try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part)) {
                        byte[] buf = new byte[16384];
                        long total = 0;
                        for (int n; (n = in.read(buf)) > 0;) {
                            total += n;
                            if (total > 15L * 1024 * 1024)
                                return null;
                            out.write(buf, 0, n);
                        }
                    }
                    part.renameTo(f);
                }
            } else
                f = new File(ref);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            if (o.outWidth <= 0)
                return null;
            int sample = 1;
            while (o.outWidth / (sample * 2) >= px)
                sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            return BitmapFactory.decodeFile(f.getPath(), o);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }
    /** Full-screen view of one image; tap or swipe away to close. */
    void showImage(String ref) {
        Dialog d = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        FrameLayout f = new FrameLayout(this);
        f.setBackgroundColor(0xff000000);
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        f.addView(iv, new FrameLayout.LayoutParams(F, F));
        TextView name = label(ref.substring(ref.lastIndexOf('/') + 1), ts(13), 0xccffffff);
        oneLine(name);
        pad(name, 16, 12);
        f.addView(name, new FrameLayout.LayoutParams(F, W, Gravity.BOTTOM));
        float[] y0 = {0};
        f.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN)
                y0[0] = e.getRawY();
            else if (e.getAction() == MotionEvent.ACTION_MOVE)
                iv.setTranslationY(e.getRawY() - y0[0]);
            else if (e.getAction() == MotionEvent.ACTION_UP) {
                if (Math.abs(e.getRawY() - y0[0]) > dp(90) || Math.abs(e.getRawY() - y0[0]) < dp(6))
                    d.dismiss();
                else
                    iv.animate().translationY(0).setDuration(150).start();
            }
            return true;
        });
        d.setContentView(f);
        d.show();
        int px = getResources().getDisplayMetrics().widthPixels;
        PICS.submit(() -> {
            Bitmap b = decodeImage(ref, px);
            runOnUiThread(() -> {
                if (b != null)
                    iv.setImageBitmap(b);
                else
                    name.setText("Can’t open this image");
            });
        });
    }

    // ------------------------------------------------------------------ thinking line (shimmer)
    void showThinking() {
        if (stream == null)
            return;
        CoMode liveCo = CoMode.current;
        if (liveCo != null && liveCo.live && running && project != null
                && liveCo.chatKey.equals(key(project.root.getName(), chatName))) {
            hideThinking(); // the live Co card in the conversation shows the team's state
            return;
        }
        if (thinking == null) {
            TextView t = label(thinkingText, sp(14.5f), muted());
            ValueAnimator va = ValueAnimator.ofFloat(-.3f, 1.3f);
            va.setDuration(1500);
            va.setRepeatCount(ValueAnimator.INFINITE);
            va.addUpdateListener(a -> {
                float w = t.getWidth();
                if (w <= 0)
                    return;
                float f = (Float) a.getAnimatedValue();
                t.getPaint().setShader(new LinearGradient(w * f - w * .35f, 0, w * f + w * .35f, 0,
                        new int[] {muted(), 0xffffffff, muted()}, null, Shader.TileMode.CLAMP));
                t.invalidate();
            });
            t.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                public void onViewAttachedToWindow(View v) {
                    va.start();
                }
                public void onViewDetachedFromWindow(View v) {
                    va.cancel();
                }
            });
            thinking = t;
            stream.addView(t, margin(F, 32, 0, 4, 0, 10));
        }
        thinking.setText(Prefs.knowledgeWork() && !liveProgress.isEmpty() ? liveProgress : thinkingText);
    }
    void setThinking(String text) {
        thinkingText = text;
        if (VoiceCall.active != null)
            VoiceCall.active.onProgress(liveProgress.isEmpty() ? text : liveProgress);
        ChatRun r = shownRun;
        if (r != null) {
            r.status = liveProgress.isEmpty() ? text : liveProgress;
            if (!"co".equals(r.kind))
                serviceUpdate();
        }
        if (thinking != null)
            thinking.setText(Prefs.knowledgeWork() && !liveProgress.isEmpty() ? liveProgress : text);
    }
    void hideThinking() {
        if (thinking != null && thinking.getParent() == stream && stream != null)
            stream.removeView(thinking);
        thinking = null;
    }

    // ------------------------------------------------------------------ composer
    View sendButton;

    View composerCard(boolean home) {
        // Composer: an outer halo ring around the rounded message box.
        LinearLayout outer = col();
        outer.setBackground(bg(0xff0d0d11, 26, 0xff1b1b1d));
        outer.setPadding(dp(5), dp(5), dp(5), dp(5));
        LinearLayout panel = col();
        panel.setBackground(bg(0xff131317, 21, 0xff26262a));
        panel.setPadding(dp(12), dp(2), dp(8), dp(6));
        outer.addView(panel, lp(F, W));
        LinearLayout suggest = col();
        suggest.setVisibility(View.GONE);
        panel.addView(suggest, lp(F, W));
        if (!uploads.isEmpty()) {
            LinearLayout a = row();
            for (File f : new ArrayList<>(uploads)) {
                TextView chip = label(f.getName() + "  ×", sp(13), TEXT);
                pad(chip, 12, 6);
                press(chip, CONTROL, 14, 0, () -> {
                    uploads.remove(f);
                    render();
                });
                a.addView(chip, margin(W, W, 0, 0, 6, 0));
            }
            HorizontalScrollView hs = new HorizontalScrollView(this);
            hs.setHorizontalScrollBarEnabled(false);
            hs.addView(a);
            panel.addView(hs, margin(F, W, 4, 4, 4, 2));
        }
        EditText e = new EditText(this);
        composer = e;
        e.setHint("Ask anything, @ to mention, / for actions");
        e.setTextSize(ts(15.5f));
        e.setTypeface(SANS);
        e.setTextColor(TEXT);
        e.setHintTextColor(muted());
        e.setBackground(null);
        e.setSaveEnabled(false);
        boolean enterSends = Prefs.bool(Prefs.ENTER_SENDS, false);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | (enterSends ? 0 : InputType.TYPE_TEXT_FLAG_MULTI_LINE));
        e.setHorizontallyScrolling(false);
        e.setMaxLines(6);
        e.setGravity(Gravity.TOP | Gravity.START);
        if (enterSends) {
            e.setImeOptions(EditorInfo.IME_ACTION_SEND);
            e.setOnEditorActionListener((v, action, ev) -> {
                if (action == EditorInfo.IME_ACTION_SEND
                        || (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER && ev.getAction() == KeyEvent.ACTION_DOWN)) {
                    submit();
                    return true;
                }
                return false;
            });
        }
        e.setText(draft);
        e.setSelection(draft.length());
        e.setPadding(0, dp(10), 0, dp(6));
        e.setMinHeight(0);
        e.setMinimumHeight(0);
        panel.addView(e, lp(F, W));
        e.addTextChangedListener(new TextWatcher() {
            int start, count;
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                start = a;
                count = c;
            }
            public void afterTextChanged(Editable s) {
                String t = s.toString();
                updateSuggestions(suggest, t);
                if (!t.isEmpty() && chatName.isEmpty() && draftChat.isEmpty())
                    prewarmChat(); // a new chat: boot its engine while the first message is typed
                if (count == 1 && start < t.length() && t.charAt(start) == '@'
                        && (start == 0 || Character.isWhitespace(t.charAt(start - 1))))
                    e.post(() -> selectFile());
            }
        });
        LinearLayout bar = row();
        View add = ag("plus", NAV, 19);
        press(add, 0, 20, 0, () -> menu(null, new String[] {"Attach file", "Mention a project file",
                Prefs.fast() ? "Switch to Planning mode" : "Switch to Fast mode"}, i -> {
            if (i == 0)
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                               .setType("*/*")
                                               .addCategory(Intent.CATEGORY_OPENABLE),
                        ATTACH);
            else if (i == 1)
                selectFile();
            else {
                Prefs.put(Prefs.MODE, Prefs.fast() ? "planning" : "fast");
                refreshChips();
            }
        }));
        add.setContentDescription("Add context");
        bar.addView(add, lp(30, 36));
        gap(bar, 4);
        LinearLayout model = row();
        pad(model, 6, 0);
        model.addView(logo(14), lp(16, 16)); // OpenCode round O, same as the Co card
        gap(model, 6);
        TextView name = label(modelName(), ts(14.5f), TEXT);
        oneLine(name);
        // shrinks (ellipsizes) when the bar is tight, never grows: the buttons on the right always stay whole
        model.addView(name, new LinearLayout.LayoutParams(W, W, 1));
        String lvl = effortLabel(currentEffort());
        if (!lvl.isEmpty()) {
            gap(model, 4);
            TextView level = label(lvl, ts(14.5f), muted());
            oneLine(level);
            model.addView(level);
        }
        gap(model, 4);
        model.addView(ag("chevron", muted(), 15), lp(16, 28));
        press(model, 0, 14, 0, this::modelSheet);
        model.setContentDescription("Select model, current: " + modelName() + " " + lvl);
        FrameLayout modelBox = new FrameLayout(this);
        model.setGravity(Gravity.CENTER_VERTICAL);
        modelBox.addView(model, new FrameLayout.LayoutParams(W, dp(34), Gravity.CENTER_VERTICAL | Gravity.START));
        bar.addView(modelBox, weight(0, 34));
        VoiceCall vc = VoiceCall.active;
        if (vc != null && vc.dictate) {
            bar.addView(vc.dictationControls(), lp(W, 36));
        } else {
            if (Prefs.bool(Prefs.VOICE, true)) {
                View mic = ag("mic", NAV, 18);
                press(mic, 0, 18, 0, this::speak);
                mic.setContentDescription("Voice input");
                bar.addView(mic, lp(34, 36));
            }
            if (Prefs.bool(Prefs.CALL, true)) {
                View call = icon("call", NAV, 18);
                press(call, 0, 18, 0, () -> VoiceCall.start(this));
                call.setContentDescription("Voice call");
                bar.addView(call, lp(34, 36));
            }
        }
        gap(bar, 8);
        boolean live = !home && running; // Home's composer always starts a new chat, beside any running ones
        // While a run works the round button is Stop only while the box is empty; text or an attachment turns it
        // into Send (steer or queue, per "Messages while running").
        FrameLayout send = new FrameLayout(this);
        View stopIcon = ag("stopSquare", 0xff111114, 13), sendIcon = ag("arrowUp", 0xff111114, 17);
        send.addView(stopIcon, new FrameLayout.LayoutParams(F, F));
        send.addView(sendIcon, new FrameLayout.LayoutParams(F, F));
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xffffffff);
        send.setBackground(circle);
        Runnable sendState = () -> {
            boolean stop = live && e.getText().toString().trim().isEmpty() && uploads.isEmpty();
            stopIcon.setVisibility(stop ? View.VISIBLE : View.GONE);
            sendIcon.setVisibility(stop ? View.GONE : View.VISIBLE);
            send.setContentDescription(stop ? "Stop" : "Send message");
        };
        sendState.run();
        e.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                sendState.run();
            }
        });
        send.setOnClickListener(v -> {
            if (live && e.getText().toString().trim().isEmpty() && uploads.isEmpty())
                stopRun(shownRun); // this chat's run only
            else
                submit();
        });
        sendButton = send;
        bar.addView(send, lp(32, 32));
        panel.addView(bar, margin(F, 36, 0, 4, 0, 0));
        if (vc != null && !vc.dictate) { // the message box becomes the call bar
            e.setVisibility(View.GONE);
            bar.setVisibility(View.GONE);
            suggest.setVisibility(View.GONE);
            panel.addView(vc.callBar(), lp(F, W));
        }
        return outer;
    }
    static String effortLabel(String e) {
        if (e == null || e.isEmpty())
            return "";
        switch (e) {
            case "xhigh":
                return "Extra";
            case "minimal":
                return "Minimal";
            case "none":
                return "Off";
            default:
                return Character.toUpperCase(e.charAt(0)) + e.substring(1);
        }
    }
    static final String[] EFFORT_ORDER = {"none", "minimal", "low", "medium", "high", "xhigh", "max"};
    List<String> efforts(Catalog.Model m) {
        List<String> out = new ArrayList<>();
        if (m == null)
            return out;
        for (String e : EFFORT_ORDER)
            if (m.efforts.contains(e))
                out.add(e);
        for (String e : m.efforts)
            if (!out.contains(e))
                out.add(e);
        return out;
    }
    String defaultEffort(Catalog.Model m) {
        List<String> e = efforts(m);
        if (e.isEmpty())
            return "";
        if (e.contains("medium"))
            return "medium";
        if (e.contains("high"))
            return "high";
        return e.get(e.size() / 2);
    }
    String currentEffort() {
        Catalog.Model m = engine == null ? null : engine.catalog.lookup.get(settings.id());
        List<String> e = efforts(m);
        if (e.isEmpty())
            return "";
        if (!e.contains(settings.effort))
            settings.effort = defaultEffort(m);
        return settings.effort;
    }
    void selectModel(Catalog.Model m, String effort) {
        if (m == null)
            return;
        settings.effort = effort == null ? "" : effort;
        prefs.edit().putString("effort/" + m.full, settings.effort).apply();
        useModel(m.provider.id, m.id, m.provider.id.equals("studio") ? customUrl : "",
                m.free() ? "" : sessionKeys.getOrDefault(m.provider.id, ""));
    }
    /**
     * Model picker as a touch sheet: every usable model with its thinking level; tapping a model
     * that has several levels opens its level row (Low / Medium / High / Extra / Max), like the desktop submenu.
     */
    /**
     * Runs {@code then} on the UI thread as soon as the model list exists: instantly from the cached list, otherwise
     * when the engine has listed them. Never a "still loading" message (owner, 2026-12-30 19:31).
     */
    private volatile boolean waitingModels;
    void whenModels(Runnable then) {
        if (engine != null && !engine.catalog.all.isEmpty()) {
            then.run();
            return;
        }
        if (waitingModels)
            return;
        waitingModels = true;
        Thread t = new Thread(() -> {
            try {
                if (engine != null)
                    engine.quickCatalog();
                for (int i = 0; i < 600 && (engine == null || engine.catalog.all.isEmpty()); i++)
                    Thread.sleep(100);
            } catch (InterruptedException ignored) {
            } finally {
                waitingModels = false;
            }
            if (engine != null && !engine.catalog.all.isEmpty())
                runOnUiThread(() -> {
                    if (!isFinishing())
                        then.run();
                });
        }, "owl-models");
        t.setDaemon(true);
        t.start();
    }
    /** Limit labels of the open model sheet, refreshed in place by recheckLimits(). */
    final Map<String, TextView> limitLabels = new HashMap<>();
    void paintLimit(TextView lim, String full) {
        long at = Limits.resetAt(full);
        if (at > 0) {
            java.text.DateFormat tf = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT);
            lim.setText("Limit · back " + tf.format(new Date(at)));
            lim.setTextColor(RED);
        } else {
            lim.setText("Free");
            lim.setTextColor(DIM);
        }
    }
    /**
     * Limits belong to the network (IP) and reset on their own, so the remembered times go stale. Each time the
     * model sheet opens, every listed free model is asked again (an empty request, no tokens) in parallel and its
     * label is updated in place.
     */
    void recheckLimits(List<Catalog.Model> models, SheetDialog d) {
        // Labels come only from real usage-limit errors (cleared by the next successful reply), so nothing to ask.
    }
    void modelSheet() {
        providerModels();
        hideIme();
        limitLabels.clear();
        if (engine == null || engine.catalog.all.isEmpty()) {
            whenModels(this::modelSheet);
            return;
        }
        SheetDialog d = new SheetDialog();
        LinearLayout box = col();
        LinearLayout head = row();
        head.setPadding(dp(20), 0, dp(10), 0);
        head.addView(caps("Model"), weight(0, 34));
        box.addView(head, lp(F, 34));
        LinearLayout list = col();
        list.setPadding(dp(8), 0, dp(8), dp(4));
        List<Catalog.Model> models = new ArrayList<>();
        Catalog.Model current = engine.catalog.lookup.get(settings.id());
        if (current != null)
            models.add(current);
        Set<String> hiddenSet = hiddenModels();
        for (Catalog.Model m : engine.catalog.all)
            if (m != current && allowed(m.full) && m.chat() && !m.retired() && !hiddenSet.contains(m.full))
                models.add(m);
        for (Catalog.Model m : models) {
            boolean selected = m == current;
            LinearLayout item = col();
            LinearLayout r = row();
            r.setPadding(dp(12), 0, dp(10), 0);
            TextView n = label(m.name, ts(13.5f), selected ? TEXT : NAV);
            oneLine(n);
            r.addView(n, weight(0, 36));
            List<String> levels = efforts(m);
            String lv = selected ? currentEffort()
                                 : prefs.getString("effort/" + m.full, defaultEffort(m));
            if (!levels.contains(lv))
                lv = defaultEffort(m);
            // Fixed slots so every row lines up: [training mark] [Free / limit] [thinking level >]
            if (Privacy.trains(m)) { // OpenCode says this model's data may be used for training
                View tr = ag("brain", YELLOW, 15); // tap shows OpenCode's statement
                tr.setContentDescription(Privacy.label());
                press(tr, 0, 14, 0, () -> Privacy.show(this, m));
                r.addView(tr, lp(28, 28));
            } else
                r.addView(new View(this), lp(28, 28));
            gap(r, 4);
            TextView lim = label("", ts(11.5f), DIM); // "Limit · back 09:40" while limited, else "Free"
            lim.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            lim.setMinWidth(dp(34));
            if (m.free() || Limits.resetAt(m.full) > 0) {
                paintLimit(lim, m.full);
                limitLabels.put(m.full, lim);
            }
            r.addView(lim, lp(W, 28));
            gap(r, 8);
            LinearLayout eff = row();
            eff.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            if (!levels.isEmpty()) {
                eff.addView(label(effortLabel(lv), ts(12.5f), MUTED));
                gap(eff, 2);
                View ch = ag("chevron", MUTED, 16);
                ch.setRotation(-90);
                eff.addView(ch, lp(18, 28));
            } else if (selected)
                eff.addView(ag("check", TEXT, 16), lp(20, 28));
            r.addView(eff, lp(86, 28));
            item.addView(r, lp(F, 38));
            LinearLayout pills = row();
            pills.setPadding(dp(10), dp(2), dp(10), dp(10));
            pills.setVisibility(View.GONE);
            for (String e : levels) {
                boolean on = e.equals(lv);
                TextView pill = label(effortLabel(e), ts(12.5f), on ? TEXT : NAV);
                pill.setGravity(Gravity.CENTER);
                pad(pill, 12, 0);
                pill.setBackground(bg(on ? SEG_ON : 0, 16, on ? 0xff3a3b42 : STRONG_LINE));
                pill.setOnClickListener(v -> {
                    d.dismiss();
                    selectModel(m, e);
                });
                pills.addView(pill, margin(W, 28, 0, 0, 8, 0));
            }
            item.addView(pills, lp(F, W));
            item.setBackground(bg(selected ? NAV_SEL : 0, 14, 0));
            String lvFinal = lv;
            r.setOnClickListener(v -> {
                if (levels.size() < 2) {
                    d.dismiss();
                    selectModel(m, lvFinal);
                    return;
                }
                boolean open = pills.getVisibility() != View.VISIBLE;
                for (int i = 0; i < list.getChildCount(); i++) {
                    View o = list.getChildAt(i);
                    if (o instanceof LinearLayout && ((LinearLayout) o).getChildCount() > 1)
                        ((LinearLayout) o).getChildAt(1).setVisibility(View.GONE);
                }
                pills.setVisibility(open ? View.VISIBLE : View.GONE);
                if (open)
                    enter(pills, 0, -4, 140);
            });
            list.addView(item, margin(F, W, 0, 1, 0, 1));
        }
        recheckLimits(models, d);
        ScrollView sc = scroll(list);
        int rows = models.size();
        int max = (int) (screenHeight() * .55f);
        box.addView(sc, new LinearLayout.LayoutParams(F, Math.min(max, dp(40) * Math.max(1, rows) + dp(8))));
        View sep = new View(this);
        sep.setBackgroundColor(LINE);
        box.addView(sep, new LinearLayout.LayoutParams(F, 1));
        LinearLayout foot = col();
        foot.setPadding(dp(8), dp(4), dp(8), dp(12));
        foot.addView(sheetRow("speed", "View Usage", () -> {
            d.dismiss();
            new SettingsScreen(this).show("usage");
        }), lp(F, 38));
        foot.addView(sheetRow("tune", "Manage models and providers", () -> {
            d.dismiss();
            manageModels();
        }), lp(F, 38));
        box.addView(foot, lp(F, W));
        d.prepare(box, sc, 0xff151518, 0);
        d.show();
    }
    LinearLayout sheetRow(String icon, String text, Runnable fn) {
        LinearLayout r = row();
        r.setPadding(dp(12), 0, dp(12), 0);
        r.addView(ag(icon, NAV, 16), lp(20, 36));
        gap(r, 12);
        r.addView(label(text, ts(13.5f), NAV), weight(0, 36));
        press(r, 0, 12, 0, fn);
        return r;
    }
    String modelName() {
        Catalog.Model m = engine == null ? null : engine.catalog.lookup.get(settings.id());
        if (settings.model.equals(Engine.Settings.DEFAULT_MODEL))
            return "DeepSeek Flash";
        if (settings.model.equals("big-pickle"))
            return "Big Pickle";
        String key = "ag.modelName." + settings.id();
        if (m != null && m.name != null && !m.name.isEmpty()) {
            if (!m.name.equals(prefs.getString(key, "")))
                prefs.edit().putString(key, m.name).apply(); // shown at the next launch before the catalog loads
            return m.name;
        }
        String cached = prefs.getString(key, "");
        return cached.isEmpty() ? prettyModel(settings.model) : cached;
    }
    /** "mimo-v2.6-flash-free" → "Mimo V2.6 Flash Free" while the catalog's real name is not known yet. */
    static String prettyModel(String id) {
        StringBuilder b = new StringBuilder();
        for (String w : id.substring(id.lastIndexOf('/') + 1).split("[-_ ]+")) {
            if (w.isEmpty())
                continue;
            if (b.length() > 0)
                b.append(' ');
            b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return b.length() == 0 ? id : b.toString();
    }
    void updateSuggestions(LinearLayout suggest, String t) {
        suggest.removeAllViews();
        if (!t.startsWith("/") || t.contains(" ") || t.contains("\n")) {
            suggest.setVisibility(View.GONE);
            return;
        }
        String[][] cmds = {{"/plan", "Research and write an implementation plan, then pause"},
                {"/co", "Co mode: co-workers split the task, a verifier checks, live view"},
                {"/browser", "Use the web to complete the task"},
                {"/compact", "Start a fresh context, keeping this transcript"}};
        int shown = 0;
        for (String[] c : cmds) {
            if (!c[0].startsWith(t))
                continue;
            shown++;
            LinearLayout r = row();
            pad(r, 8, 6);
            r.addView(mono(c[0], 13, TEXT), lp(84, W));
            TextView d = label(c[1], sp(13), muted());
            oneLine(d);
            r.addView(d, weight(0, W));
            press(r, 0, 10, 0, () -> {
                composer.setText(c[0] + " ");
                composer.setSelection(composer.getText().length());
            });
            suggest.addView(r, lp(F, 40));
        }
        suggest.setVisibility(shown == 0 ? View.GONE : View.VISIBLE);
    }
    void presetSheet() {
        String fromSettings = "From settings (" + Prefs.presetLabel(Prefs.preset()) + ")";
        String[] opts = {fromSettings, "Request Review", "Auto", "Yolo"};
        String[] ids = {"", "review", "auto", "yolo"};
        int sel = 0;
        for (int i = 1; i < ids.length; i++)
            if (ids[i].equals(Prefs.norm(policy.override)))
                sel = i;
        choose("This Conversation", opts, sel, i -> {
            policy.override = ids[i];
            if (!chatName.isEmpty() && messages.length() > 0)
                saveChat();
            refreshChips();
        });
    }
    /** Mic button: on-device dictation into the message box (TinyASR, every installed pack, language detected). */
    void speak() {
        VoiceCall.start(this, true);
    }
    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null)
            return;
        if (request == SPEECH) {
            ArrayList<String> words = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (words != null && !words.isEmpty() && composer != null) {
                Editable e = composer.getText();
                String w = words.get(0);
                e.append(e.length() > 0 && !Character.isWhitespace(e.charAt(e.length() - 1)) ? " " + w : w);
                composer.setSelection(e.length());
                focus(composer);
            }
        } else if (request == ATTACH && data.getData() != null) {
            Uri uri = data.getData();
            String name = "file";
            try (android.database.Cursor c = getContentResolver().query(uri, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    if (i >= 0 && c.getString(i) != null)
                        name = c.getString(i).replaceAll("[/\\\\]", "_");
                }
            } catch (Exception ignored) {
            }
            File dir = new File(getCacheDir(), "uploads/" + System.currentTimeMillis());
            dir.mkdirs();
            File dest = new File(dir, name);
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null)
                    throw new IOException("Unable to read file");
                Project.receive(in, dest);
                if (composer != null)
                    draft = composer.getText().toString();
                uploads.add(dest);
                render();
            } catch (Exception e) {
                alert("Attach file", message(e));
            }
        }
    }

    // ------------------------------------------------------------------ overview
    void overview() {
        hideIme();
        SheetDialog d = new SheetDialog();
        LinearLayout c = col();
        c.setPadding(dp(10), 0, dp(10), dp(12));
        TextView h = label("Overview", sp(13.5f), muted());
        pad(h, 12, 6);
        c.addView(h);
        boolean kw = Prefs.knowledgeWork();
        if (!kw) {
            int[] counts = lineCounts();
            LinearLayout rv = overviewRow("review", "Review", () -> {
                d.dismiss();
                openReview();
            });
            if (counts[0] + counts[1] > 0) {
                rv.addView(label("+" + counts[0], sp(13.5f), GREEN));
                gap(rv, 6);
                rv.addView(label("−" + counts[1], sp(13.5f), RED));
            }
            c.addView(rv);
        }
        c.addView(overviewRow("file", "Files", () -> {
            d.dismiss();
            sub(FILES);
        }));
        if (!kw)
            c.addView(overviewRow("terminal", "Terminal", () -> {
                d.dismiss();
                sub(TERMINAL);
            }));
        LinearLayout pl = overviewRow("grid", "Plugins", () -> {
            d.dismiss();
            new PluginsScreen(this).show();
        });
        pl.addView(icon("right", muted(), 14), lp(18, 18));
        c.addView(pl);
        List<Artifacts.Item> items = artifacts == null ? new ArrayList<Artifacts.Item>() : artifacts.list();
        if (!items.isEmpty()) {
            sectionDivider(c);
            LinearLayout sh = row();
            pad(sh, 12, 6);
            sh.addView(label("Artifacts", sp(13.5f), muted()));
            gap(sh, 8);
            TextView badge = label("" + items.size(), sp(11.5f), muted());
            pad(badge, 6, 2);
            badge.setBackground(bg(CONTROL, 8, 0));
            sh.addView(badge);
            c.addView(sh);
            for (int i = 0; i < Math.min(4, items.size()); i++) {
                Artifacts.Item it = items.get(i);
                c.addView(overviewRow("plan".equals(it.kind) ? "doc" : "walkthrough".equals(it.kind) ? "book" : "doc",
                        it.title == null || it.title.isEmpty() ? it.name : it.title, () -> {
                            d.dismiss();
                            artifacts.open(it, this::proceedPlan);
                        }));
            }
            if (items.size() > 4) {
                TextView all = label("See all", sp(14), LINK);
                pad(all, 14, 8);
                all.setOnClickListener(v -> {
                    d.dismiss();
                    String[] names = new String[items.size()];
                    for (int i = 0; i < names.length; i++)
                        names[i] = items.get(i).title == null || items.get(i).title.isEmpty() ? items.get(i).name
                                                                                               : items.get(i).title;
                    menu("Artifacts", names, i -> artifacts.open(items.get(i), this::proceedPlan));
                });
                c.addView(all);
            }
        }
        if (!changed.isEmpty() && !kw) {
            sectionDivider(c);
            TextView mh = label("Modified Files", sp(13.5f), muted());
            pad(mh, 12, 6);
            c.addView(mh);
            for (int i = 0; i < Math.min(changed.size(), 8); i++) {
                String path = changed.get(i);
                boolean added = !new File(project.files, path).isFile(), del = !new File(project.stage, path).isFile();
                LinearLayout r = overviewRow("file", path, () -> {
                    d.dismiss();
                    if (tab == HOME || tab == AGENT)
                        returnTab = tab;
                    review = path;
                    tab = CHANGES;
                    render();
                });
                r.addView(label(added ? "A" : del ? "D" : "M", sp(13), added ? GREEN : del ? RED : YELLOW));
                c.addView(r);
            }
            if (changed.size() > 8) {
                TextView all = label("See all", sp(14), LINK);
                pad(all, 14, 8);
                all.setOnClickListener(v -> {
                    d.dismiss();
                    openReview();
                });
                c.addView(all);
            }
        }
        ScrollView s = scroll(c);
        s.setFillViewport(false);
        d.prepare(s, s, ELEVATED, 0);
        d.show();
    }
    void sectionDivider(LinearLayout c) {
        View v = new View(this);
        v.setBackgroundColor(STRONG_LINE);
        c.addView(v, margin(F, 1, 4, 8, 4, 8));
    }
    LinearLayout overviewRow(String kind, String text, Runnable fn) {
        LinearLayout r = row();
        pad(r, 12, 0);
        View ic = ag(kind, NAV, 18);
        r.addView(ic, lp(22, 44));
        gap(r, 12);
        TextView t = label(text, sp(15.5f), TEXT);
        oneLine(t);
        r.addView(t, weight(0, 46));
        press(r, 0, 12, 0, fn);
        return r;
    }
    int[] lineCounts() {
        int add = 0, del = 0;
        for (String path : changed) {
            if (Project.bulky(path))
                continue; // dependency files: not counted (reading thousands of them here would stall)
            try {
                File a = new File(project.files, path), b = new File(project.stage, path);
                Map<String, Integer> bag = new HashMap<>();
                if (a.isFile())
                    for (String l : Project.read(a).split("\n", -1)) bag.put(l, bag.getOrDefault(l, 0) + 1);
                if (b.isFile())
                    for (String l : Project.read(b).split("\n", -1)) {
                        Integer n = bag.get(l);
                        if (n != null && n > 0)
                            bag.put(l, n - 1);
                        else
                            add++;
                    }
                for (int n : bag.values()) del += n;
            } catch (Exception ignored) {
            }
        }
        return new int[] {add, del};
    }

    // ------------------------------------------------------------------ chat persistence
    File chats() {
        return new File(project.root, "chats");
    }
    @Override
    void projectOpened() {
        resetChat();
    }
    void readChat(String name) {
        ChatRun live = runs.get(key(project.root.getName(), name));
        if (live != null) { // a live run keeps this conversation (newer than its file)
            resetChat();
            restoreShown(live);
            prefs.edit().putString("chat/" + project.root.getName(), name).apply();
            return;
        }
        try {
            JSONObject o = new JSONObject(new String(
                    java.nio.file.Files.readAllBytes(Project.child(chats(), name).toPath()), "UTF-8"));
            resetChat();
            messages = o.getJSONArray("messages");
            session = o.optString("session");
            ctxTokens = o.optLong("ctx", 0);
            chatTitle = o.optString("title", "");
            chatAutomation = o.optString("automation", "");
            coSticky = o.optBoolean("co", false);
            chatPinned = o.optBoolean("pinned");
            policy.override = o.optString("preset", "");
            chatName = name;
            scope();
            Artifacts made = new Artifacts(this, Artifacts.brain(chats(), chatName));
            made.onCommentsChanged = this::render;
            artifacts = made;
            prefs.edit().putString("chat/" + project.root.getName(), name).apply();
        } catch (Exception e) {
            tip("Couldn’t load chat");
        }
    }
    long prompted;
    void saveChat() {
        if (messages.length() == 0)
            return;
        try {
            if (chatName.isEmpty())
                chatName = System.currentTimeMillis() + ".json";
            scope();
            writeChat(chats(), chatName, chatTitle, coSticky, chatAutomation, chatPinned, prompted, policy.override,
                    session, ctxTokens, messages);
            prefs.edit().putString("chat/" + project.root.getName(), chatName).apply();
        } catch (Exception e) {
            tip("Couldn’t save chat");
        }
    }
    /** Writes one conversation file (where the agent moved it, when it did). */
    void writeChat(File chatsDir, String name, String title, boolean co, String automation, boolean pinned,
            long promptedAt, String preset, String sid, long ctx, JSONArray msgs) throws Exception {
        File f = Project.child(chatsDir, name);
        // the agent moved this chat to another project (owlbit_chat_move): keep saving it there
        File moved = new File(chatsDir, name.replace(".json", "") + ".moved");
        if (moved.isFile()) {
            String to = new String(readAll(new FileInputStream(moved)), "UTF-8").trim();
            if (Project.valid(to))
                f = Project.child(new File(new File(projects, to), "chats"), name);
        }
        long p = promptedAt;
        if (p == 0 && f.isFile())
            p = meta(f).prompted;
        JSONObject o = new JSONObject();
        if (!title.isEmpty())
            o.put("title", title);
        if (co)
            o.put("co", true);
        if (!automation.isEmpty())
            o.put("automation", automation);
        o.put("pinned", pinned).put("prompted", p == 0 ? System.currentTimeMillis() : p)
                .put("preset", preset).put("session", sid).put("ctx", ctx).put("messages", msgs);
        Project.write(f, o.toString());
    }
    @Override
    void onRejected() {
        session = "";
        record("note", "Proposal discarded · next message starts a fresh session");
        saveChat();
    }
    void record(String role, String text) {
        try {
            messages.put(new JSONObject().put("role", role).put("text", text).put("t", System.currentTimeMillis()));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
    void append(String role, String text) {
        record(role, text);
        if (role.equals("tool") && toolT0 > 0)
            try {
                messages.getJSONObject(messages.length() - 1).put("t0", toolT0).put("t1", toolT1);
            } catch (JSONException ignored) {
            }
        msgTime = System.currentTimeMillis();
        msgIndex = messages.length() - 1;
        if (stream == null || !key(project.root.getName(), chatName).equals(runKey))
            return;
        int before = stream.getChildCount();
        bubble(role, text);
        if (stream.getChildCount() > before) {
            int at = lastContentIndex();
            if (at >= 0)
                enter(stream.getChildAt(at), 0, 10, 190);
        }
        scrollDown();
    }
    String redact(String s) {
        return redactWith(settings.key, project.stage, s);
    }
    static String redactWith(String key, File stage, String s) {
        String clean = key == null || key.isEmpty() ? s : s.replace(key, "[hidden]");
        String path = stage.getAbsolutePath();
        String alias = path.replace("/data/user/0/", "/data/data/");
        return clean.replace(path + "/", "").replace(alias + "/", "").replace(path, ".").replace(alias, ".");
    }

    // ------------------------------------------------------------------ submit / send
    void submit() {
        if (VoiceCall.active != null && VoiceCall.active.dictate)
            VoiceCall.active.stopQuiet();
        if (composer == null)
            return;
        String text = composer.getText().toString().trim();
        if (text.isEmpty() && uploads.isEmpty()) {
            focus(composer);
            return;
        }
        hideIme(); // after sending, the reply gets the whole screen
        if (tab == HOME) { // a new chat starts right away, beside any chats that are running
            String target = prefs.getString("ag.homeProject", project.root.getName());
            if (!new File(projects, target).isDirectory())
                target = SCRATCH;
            List<File> keep = new ArrayList<>(uploads);
            List<String> men = new ArrayList<>(mentions);
            composer.setText("");
            draft = "";
            if (!openNew(target))
                return;
            uploads.addAll(keep);
            mentions.addAll(men);
            submitText(text);
            return;
        }
        if (editing() && running) {
            // the edit is confirmed: stop the current reply, then rewind and send
            int idx = editIdx;
            String key0 = editKey;
            composer.setText("");
            draft = "";
            afterStop(() -> {
                if (project == null || !key0.equals(key(project.root.getName(), chatName))) return;
                editIdx = idx;
                editKey = key0;
                draft = text;
                if (composer != null) composer.setText(text);
                submit();
            });
            return;
        }
        if (editing() && !running) {
            int idx = editIdx;
            editIdx = -1;
            editSavedDraft = "";
            messages = before(idx);
            session = "";
            ctxTokens = 0;
            changed.clear();
            writeChatNow();
            composer.setText("");
            draft = "";
            submitText(text);
            return;
        }
        if (running) {
            // Attachments go with the message: copied next to the chat, named in the prompt (as a normal turn does).
            String sent = withUploads(text);
            composer.setText("");
            draft = "";
            if (steerNow(sent))
                return;
            CoMode liveCo = CoMode.current;
            boolean coRun = liveCo != null && liveCo.live && shownRun != null && liveCo.chatKey.equals(shownRun.key);
            if ("now".equals(Prefs.str(Prefs.QUEUE, "steer")) && !coRun) {
                queued.add(0, sent);
                stopRun(shownRun);
            } else
                queued.add(sent);
            render();
            return;
        }
        submitText(text);
    }
    /**
     * Steering (default "Queued messages" mode): while a reply runs in this chat, the message goes straight into the
     * running OpenCode session as the user's next message (Co mode: to the coordinator) without stopping the run. Its
     * bubble shows at once. Returns false when it cannot steer; the caller then queues the message as before.
     */
    /**
     * The message typed while a run works, with the composer's attachments folded in: each file is copied into the
     * chat's folder and named on an "Attached file:" line (the agent reads it from there); the composer's
     * attachments are cleared. Queued messages carry the same lines to the next turn.
     */
    String withUploads(String text) {
        if (uploads.isEmpty() || project == null)
            return text;
        StringBuilder b = new StringBuilder(text);
        File brain = Artifacts.brain(chats(), chatName.isEmpty() ? (chatName = System.currentTimeMillis() + ".json") : chatName);
        scope();
        for (File f : new ArrayList<>(uploads)) {
            File dest = new File(brain, "uploads/" + f.getName());
            try {
                Project.mkdir(dest.getParentFile());
                java.nio.file.Files.copy(f.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ex) {
                dest = f;
            }
            b.append(b.length() == 0 ? "" : "\n\n").append(ATTACHED).append(dest.getAbsolutePath());
        }
        uploads.clear();
        return b.toString();
    }
    static final String ATTACHED = "Attached file: ";
    /** How a message with "Attached file:" lines is shown in its bubble: each file as a 📎 line with its name. */
    static String shownText(String text) {
        if (text == null || !text.contains(ATTACHED))
            return text;
        StringBuilder b = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            if (line.startsWith(ATTACHED)) {
                String path = line.substring(ATTACHED.length()).trim();
                line = "\uD83D\uDCCE " + path.substring(path.lastIndexOf('/') + 1);
            }
            b.append(b.length() == 0 ? "" : "\n").append(line);
        }
        return b.toString().replaceAll("\n{3,}", "\n\n").trim();
    }
    boolean steerNow(String text) {
        if (text.isEmpty() || project == null || shownRun == null)
            return false;
        ChatRun r = shownRun;
        CoMode co = CoMode.current;
        boolean team = co != null && co.live && co.chatKey.equals(r.key);
        String typed = text, cmd = team ? coCommand(text) : null;
        if (cmd != null) // "/co …" while this chat's team works: the same team takes it now, not a new run later
            text = text.substring(cmd.length()).trim();
        if (text.isEmpty() || text.startsWith("/"))
            return false;
        if (team) {
            // a live team: the coordinator (this conversation's agent) takes every message at once, awake or asleep
            if (!co.userMessage(text))
                return false;
        } else if (!"steer".equals(Prefs.str(Prefs.QUEUE, "steer")) || !r.steerable || r.engine == null
                || !r.engine.steer(text))
            return false;
        mentions.clear();
        append("user", shownText(typed));
        saveChat();
        render();
        return true;
    }
    /** The "waits for the background automation" tip was shown for this message. */
    String headlessWaitTipped = "";
    void submitText(String text) {
        // A headless automation run works in this project's staging folder: never start a second run over it.
        if (project != null && HeadlessRunner.busyIn(project.root.getName())) {
            String k = key(project.root.getName(), chatName);
            if (composer != null)
                composer.setText("");
            draft = "";
            if (!text.equals(headlessWaitTipped)) {
                headlessWaitTipped = text;
                tip("An automation is running in this project \u00b7 your message sends when it finishes");
            }
            MAIN_HANDLER.postDelayed(() -> {
                if (isDestroyed() || project == null)
                    return;
                if (key(project.root.getName(), chatName).equals(k)) {
                    submitText(text);
                } else { // the user moved on: give the text back instead of sending it somewhere else
                    draft = text;
                    if (composer != null && composer.getText().length() == 0)
                        composer.setText(text);
                    tip("Message not sent: an automation was running");
                }
            }, 3000);
            return;
        }
        headlessWaitTipped = "";
        if (coCommand(text) != null) {
            startCo(text);
            return;
        }
        // Sticky Co mode: follow-ups in a /co conversation go to the team (other slash commands keep working).
        if (coSticky && !text.startsWith("/") && editIdx < 0) {
            startCo("/co " + text);
            return;
        }
        if (text.equals("/compact")) {
            if (composer != null)
                composer.setText("");
            draft = "";
            compact(false);
            return;
        }
        if (!idle(() -> submitText(text)))
            return;
        // Agent edits apply directly; sending again means the previous edits are kept (no
        // "review first" popup). They stay visible in the conversation's changes card / Review.
        if (project.pending()) {
            try {
                project.accept();
            } catch (IOException e) {
                tip("Couldn’t apply earlier changes: " + message(e));
                return;
            }
        }
        if (!online) {
            // Engine still starting: send as soon as it is up, without a status row.
            pendingSubmit = text;
            if (composer != null)
                composer.setText("");
            draft = "";
            boot();
            return;
        }
        if (text.length() > 24000) {
            tip("Keep the prompt under 24,000 characters");
            return;
        }
        if (!settings.custom() && !allowed(settings.id())) {
            tip("Enter a provider key for this session");
            configure();
            return;
        }
        String endpoint = settings.custom() ? settings.url : providerName();
        String destination = endpoint + "/" + settings.model;
        send(text);
    }
    void proceedPlan() {
        if (running) {
            queued.add(PROCEED);
            render();
            return;
        }
        if (tab != AGENT) {
            tab = AGENT;
            render();
        }
        submitText(PROCEED);
    }
    void drainQueue() {
        if (running) // this chat answers again already: the rest waits for that turn
            return;
        if (!unsent.isEmpty() && !busy) {
            unsentNow = unsent.remove(0);
            submitText(unsentNow);
            unsentNow = null;
            return;
        }
        if (!queued.isEmpty() && !busy) {
            String next = queued.remove(0);
            submitText(next);
        }
    }
    String transcript() {
        return transcript(messages);
    }
    /** The conversation as "User: …/Assistant: …" text (after the last compaction summary), at most 12,000 chars. */
    static String transcript(JSONArray messages) {
        StringBuilder b = new StringBuilder();
        int from = 0;
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && "compact".equals(m.optString("role")) && m.optString("text").length() > 80) {
                b.append("Summary of the earlier conversation:\n").append(m.optString("text")).append("\n\n");
                from = i + 1;
                break;
            }
        }
        for (int i = from; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null)
                continue;
            String r = m.optString("role");
            if (r.equals("user") || r.equals("assistant"))
                b.append(r.equals("user") ? "User: " : "Assistant: ").append(m.optString("text")).append("\n\n");
        }
        String s = b.toString();
        return s.length() > 12000 ? s.substring(s.length() - 12000) : s;
    }
    void askNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && Prefs.bool(Prefs.NOTIFY, true) && !prefs.getBoolean("ag.askedNotify", false)
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("ag.askedNotify", true).apply();
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 41);
        }
    }

    /** A run's preset: its chat's own, live from the composer chip while that chat is on screen. */
    Policy policyOf(ChatRun r) {
        r.policy.override = shown(r) ? policy.override : r.preset;
        return r.policy;
    }
    // Called on the run's engine thread. Only the current request ID can receive this decision.
    boolean permission(ChatRun r, JSONObject event) {
        return permission(r, event, r.brain);
    }
    boolean permission(ChatRun r, JSONObject event, File brain) {
        if ("form".equals(event.optString("type")))
            return form(r, event, brain);
        String action = event.optString("action");
        JSONArray items = event.optJSONArray("resources");
        if (items == null || items.length() == 0)
            return false;
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < items.length(); i++) text.append(items.optString(i)).append('\n');
        String details = text.toString().trim();
        if (details.isEmpty())
            return false;
        int decision = policyOf(r).decide(action, details, brain);
        if (decision == Policy.ALLOW)
            return true;
        if (decision == Policy.DENY)
            return false;
        if (allowedFor(r, action + "\n" + details))
            return true;
        Approval ap = new Approval();
        ap.action = action;
        ap.details = details;
        ap.title = action.equals("shell") || action.equals("bash") ? "Run command?"
                : action.equals("external_directory")              ? "Allow access outside workspace?"
                : action.startsWith("web")                         ? "Allow access to this URL?"
                                                                   : "Allow " + action + "?";
        return await(r, ap);
    }
    /** "Allow for this session" answers of the run's chat. */
    boolean allowedFor(ChatRun r, String what) {
        java.util.concurrent.FutureTask<Boolean> t = new java.util.concurrent.FutureTask<>(
                () -> (shown(r) ? sessionAllow : r.sessionAllow).contains(what));
        runOnUiThread(t);
        try {
            return t.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            return false;
        }
    }
    /** Shows the approval/question card in the running chat and blocks the engine thread until it is answered. */
    boolean await(ChatRun r, Approval ap) {
        String details = ap.details;
        ap.answer = new java.util.concurrent.CompletableFuture<>();
        runOnUiThread(() -> {
            if (isDestroyed() || isFinishing()) {
                ap.answer.complete(false);
                return;
            }
            if (shown(r))
                approval = ap;
            else
                r.approval = ap; // shown when its chat is opened
            think(r, "Waiting for approval…");
            if (shown(r) && stream != null && tab == AGENT) {
                addToStream(approvalCard(ap), margin(F, W, 0, 6, 0, 6));
                scrollDown();
            }
            alertUser("Approval needed", ap.title + "  " + firstLine(details), true, r.project, r.chat,
                    notifyId(6, r.key));
        });
        Engine.HOLDS.incrementAndGet(); // the user thinking is not a dead run
        try {
            return ap.answer.get(ap.form != null ? 1800 : 600, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            ap.answer.complete(false);
            return false;
        } finally {
            Engine.HOLDS.decrementAndGet();
            runOnUiThread(() -> {
                if (approval == ap)
                    approval = null;
                if (r.approval == ap)
                    r.approval = null;
                think(r, "Working…");
            });
        }
    }
    /**
     * OpenCode form bridged from the CLI. Web search provider forms follow the web policy (Yolo / "Always proceed"
     * answer them automatically; Deny skips); everything else (the question tool…) becomes an interactive card.
     * Returns true with event["answer"] set, or false to skip the form (the run continues, no failure).
     */
    boolean form(ChatRun r, JSONObject event, File brain) {
        JSONArray fields = event.optJSONArray("fields");
        if (fields == null || fields.length() == 0)
            return false;
        JSONObject meta = event.optJSONObject("metadata");
        String kind = meta == null ? "" : meta.optString("kind", "");
        try {
            if (kind.startsWith("websearch")) {
                int d = policyOf(r).decide("websearch", "*", brain);
                if (d == Policy.DENY)
                    return false;
                if (d == Policy.ALLOW) {
                    JSONObject auto = autoAnswer(fields);
                    if (auto != null) {
                        event.put("answer", auto);
                        return true;
                    }
                }
            }
            Approval ap = new Approval();
            ap.action = kind.isEmpty() ? "question" : kind;
            ap.form = event;
            ap.title = event.optString("title", "").trim();
            if (ap.title.isEmpty())
                ap.title = "Question";
            StringBuilder d = new StringBuilder();
            for (int i = 0; i < fields.length(); i++) {
                JSONObject f = fields.optJSONObject(i);
                if (f != null)
                    d.append(f.optString("description", f.optString("title", f.optString("key")))).append('\n');
            }
            ap.details = d.toString().trim();
            if (!await(r, ap) || ap.result == null)
                return false;
            event.put("answer", ap.result);
            return true;
        } catch (JSONException e) {
            return false;
        }
    }
    /** Answer for an allowed web-search form: the "allow" option of each choice (or its first option). */
    static JSONObject autoAnswer(JSONArray fields) throws JSONException {
        JSONObject out = new JSONObject();
        for (int i = 0; i < fields.length(); i++) {
            JSONObject f = fields.optJSONObject(i);
            if (f == null)
                continue;
            String key = f.optString("key");
            JSONArray opts = f.optJSONArray("options");
            if ("boolean".equals(f.optString("type"))) {
                out.put(key, true);
            } else if (opts != null && opts.length() > 0) {
                String pick = null;
                for (int j = 0; j < opts.length(); j++) {
                    String v = optionValue(opts.opt(j));
                    if (pick == null)
                        pick = v;
                    if ("allow".equals(v)) {
                        pick = v;
                        break;
                    }
                }
                out.put(key, pick);
            } else if (f.optBoolean("required", false))
                return null;
        }
        return out;
    }
    static String optionValue(Object o) {
        if (o instanceof JSONObject)
            return ((JSONObject) o).optString("value", ((JSONObject) o).optString("label"));
        return String.valueOf(o);
    }
    static String optionLabel(Object o) {
        if ("true".equals(o))
            return "Yes";
        if ("false".equals(o))
            return "No";
        if (o instanceof JSONObject)
            return ((JSONObject) o).optString("label", ((JSONObject) o).optString("value"));
        return String.valueOf(o);
    }

    /**
     * The agent's browser hands a page to the user (log in, captcha, approval): a full-screen in-app browser with the
     * agent's reason and Done. Completes with the page the user finished on, or null when they close it.
     */
    java.util.concurrent.CompletableFuture<String> handoffPage(String url, String reason) {
        return handoffPage(url, reason, null);
    }
    /** onPage sees every page the user reaches; when it answers true the page is done (its url completes the future). */
    java.util.concurrent.CompletableFuture<String> handoffPage(String url, String reason,
            java.util.function.BiPredicate<android.webkit.WebView, String> onPage) {
        java.util.concurrent.CompletableFuture<String> done = new java.util.concurrent.CompletableFuture<>();
        runOnUiThread(() -> {
            try {
                Dialog d = new Dialog(this, android.R.style.Theme_Black_NoTitleBar);
                Window w = d.getWindow();
                if (w != null) {
                    w.setStatusBarColor(BG);
                    w.setNavigationBarColor(BG);
                    if (Build.VERSION.SDK_INT >= 30)
                        w.setDecorFitsSystemWindows(false);
                    w.setWindowAnimations(sheetAnim());
                }
                LinearLayout box = col();
                box.setBackgroundColor(BG);
                box.setOnApplyWindowInsetsListener((v, insets) -> {
                    int[] i = insetsOf(insets, true);
                    v.setPadding(i[0], i[1], i[2], i[3]);
                    return Build.VERSION.SDK_INT >= 30 ? WindowInsets.CONSUMED : insets.consumeSystemWindowInsets();
                });
                LinearLayout bar = row();
                bar.setGravity(Gravity.CENTER_VERTICAL);
                bar.setPadding(dp(6), dp(6), dp(12), dp(8));
                View close = iconButton("close", "Close", () -> {
                    if (!done.isDone())
                        done.complete(null);
                    d.dismiss();
                });
                bar.addView(close, lp(42, 42));
                gap(bar, 4);
                LinearLayout txt = col();
                TextView why = label(reason.isEmpty() ? "The agent needs you on this page" : reason, ts(14), TEXT);
                why.setMaxLines(2);
                why.setEllipsize(TextUtils.TruncateAt.END);
                txt.addView(why);
                gap(txt, 2);
                TextView where = label(Uri.parse(url).getHost() == null ? url : Uri.parse(url).getHost(), ts(12), MUTED);
                oneLine(where);
                txt.addView(where);
                bar.addView(txt, weight(0, W));
                gap(bar, 10);
                android.webkit.WebView web = new android.webkit.WebView(this);
                TextView ok = primary("Done", () -> {
                    String at = web.getUrl();
                    if (!done.isDone())
                        done.complete(at == null || at.isEmpty() ? url : at);
                    d.dismiss();
                });
                bar.addView(ok);
                box.addView(bar, lp(F, W));
                FrameLayout track = new FrameLayout(this);
                track.setBackgroundColor(LINE);
                View progress = new View(this);
                progress.setBackgroundColor(ACCENT);
                track.addView(progress, new FrameLayout.LayoutParams(0, F));
                box.addView(track, lp(F, 2));
                android.webkit.WebSettings ws = web.getSettings();
                ws.setJavaScriptEnabled(true);
                ws.setDomStorageEnabled(true);
                ws.setDatabaseEnabled(true);
                ws.setLoadWithOverviewMode(true);
                ws.setUseWideViewPort(true);
                ws.setBuiltInZoomControls(true);
                ws.setDisplayZoomControls(false);
                ws.setSupportMultipleWindows(false);
                // same identity as the agent's browser: Google ties a sign-in to the browser that started it
                ws.setUserAgentString(WebAgent.ua(ws.getUserAgentString()));
                android.webkit.CookieManager.getInstance().setAcceptCookie(true);
                android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
                web.setBackgroundColor(0xffffffff);
                web.setWebViewClient(new android.webkit.WebViewClient() {
                    @Override
                    public void onPageStarted(android.webkit.WebView v, String u, Bitmap f) {
                        Uri p = Uri.parse(u);
                        where.setText(p.getHost() == null ? u : p.getHost());
                    }
                    @Override
                    public boolean shouldOverrideUrlLoading(android.webkit.WebView v, android.webkit.WebResourceRequest r) {
                        return AppLinks.override(MainActivity.this, v, r); // bankid:, intent://, app links → their app
                    }
                    @Override
                    public void onPageFinished(android.webkit.WebView v, String u) {
                        seen(v, u);
                    }
                    @Override
                    public void doUpdateVisitedHistory(android.webkit.WebView v, String u, boolean reload) {
                        seen(v, u); // single-page sites (GitHub) change pages without a new load
                    }
                    void seen(android.webkit.WebView v, String u) {
                        if (onPage == null || done.isDone() || u == null) return;
                        if (onPage.test(v, u)) {
                            android.webkit.CookieManager.getInstance().flush();
                            done.complete(u);
                            v.postDelayed(d::dismiss, 900);
                        }
                    }
                });
                web.setWebChromeClient(new android.webkit.WebChromeClient() {
                    @Override
                    public void onProgressChanged(android.webkit.WebView v, int pct) {
                        int target = track.getWidth() * pct / 100;
                        ValueAnimator a = ValueAnimator.ofInt(progress.getWidth(), target);
                        a.setDuration(180);
                        a.addUpdateListener(x -> {
                            ViewGroup.LayoutParams lp = progress.getLayoutParams();
                            lp.width = (int) x.getAnimatedValue();
                            progress.setLayoutParams(lp);
                        });
                        a.start();
                        progress.animate().alpha(pct >= 100 ? 0f : 1f).setDuration(pct >= 100 ? 400 : 120).start();
                    }
                });
                box.addView(web, weight(F, 0));
                d.setContentView(box);
                d.setOnKeyListener((dlg, key, ev) -> {
                    if (key == KeyEvent.KEYCODE_BACK && ev.getAction() == KeyEvent.ACTION_UP) {
                        if (web.canGoBack())
                            web.goBack();
                        else {
                            if (!done.isDone())
                                done.complete(null);
                            d.dismiss();
                        }
                        return true;
                    }
                    return false;
                });
                d.setOnDismissListener(x -> {
                    if (!done.isDone())
                        done.complete(null);
                    web.stopLoading();
                    web.destroy();
                });
                web.loadUrl(url);
                d.show();
                enter(bar, 0, -6, 260);
                if (onPage == null)
                    alertUser("Your turn in the browser", reason.isEmpty() ? Uri.parse(url).getHost() : reason, true);
            } catch (Exception e) {
                done.complete(null);
            }
        });
        return done;
    }
    /** Sends a failed request's error and logs to Owlbit's GitHub issues from the in-app browser (signed in once). */
    void reportError(String error, TextView chip) {
        if (chip.getTag() != null) return;
        String model = settings.provider + "/" + settings.model;
        String endpoint = settings.custom() ? Engine.baseUrl(settings.url) : "";
        // what to share: asked once per report, the last choices remembered
        boolean[] share = {prefs.getBoolean("report.url", true), prefs.getBoolean("report.model", true),
                prefs.getBoolean("report.device", true), prefs.getBoolean("report.logs", true)};
        LinearLayout c = col();
        Dialog d = sheet("Send report", c);
        c.addView(label("Goes to github.com/" + Reporter.REPO + " as a public issue. Keys, tokens and emails are always removed.",
                ts(13), MUTED));
        gap(c, 6);
        if (!endpoint.isEmpty())
            c.addView(settingRow("Endpoint URL", endpoint, toggle(share[0], v -> share[0] = v)));
        c.addView(settingRow("Model ID", model, toggle(share[1], v -> share[1] = v)));
        c.addView(settingRow("Device details", Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE,
                toggle(share[2], v -> share[2] = v)));
        c.addView(settingRow("Logs", "Engine errors and recent app log", toggle(share[3], v -> share[3] = v)));
        gap(c, 12);
        c.addView(button("Send report", true, () -> {
            d.dismiss();
            prefs.edit().putBoolean("report.url", share[0]).putBoolean("report.model", share[1])
                    .putBoolean("report.device", share[2]).putBoolean("report.logs", share[3]).apply();
            sendReport(error, chip, model, share[0] ? endpoint : "", share[2], share[3], share[1]);
        }), lp(F, 48));
        gap(c, 8);
        // passkeys only work in a real browser: Chrome opens the filled issue, one tap on Create there
        c.addView(button("Send with Chrome (passkey)", false, () -> {
            d.dismiss();
            prefs.edit().putBoolean("report.url", share[0]).putBoolean("report.model", share[1])
                    .putBoolean("report.device", share[2]).putBoolean("report.logs", share[3]).apply();
            new Thread(() -> {
                String body = Reporter.body(this, error, model, share[0] ? endpoint : "", share[2], share[3], share[1]);
                String link = Reporter.prefilled(Reporter.title(error), body);
                runOnUiThread(() -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    } catch (Exception e) {
                        alert("Couldn\u2019t open a browser", String.valueOf(e.getMessage()));
                    }
                });
            }, "owl-report").start();
        }), lp(F, 48));
        d.show();
    }
    /** Removes github.com cookies from the app's browser (the next report asks for sign-in again). */
    boolean githubSignedIn() {
        String c = android.webkit.CookieManager.getInstance().getCookie("https://github.com");
        return c != null && c.contains("logged_in=yes");
    }
    boolean githubSignOut() {
        android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
        for (String u : new String[] {"https://github.com", "https://www.github.com", "https://api.github.com",
                "https://avatars.githubusercontent.com"}) {
            String all = cm.getCookie(u);
            if (all == null) continue;
            for (String kv : all.split(";")) {
                String name = kv.split("=", 2)[0].trim();
                if (name.isEmpty()) continue;
                for (String dom : new String[] {"", "; Domain=.github.com", "; Domain=github.com"})
                    for (String path : new String[] {"; Path=/"}) {
                        String pre = name.startsWith("__Host-") ? "" : dom;
                        cm.setCookie(u, name + "=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT" + path + pre
                                + (name.startsWith("__Host-") || name.startsWith("__Secure-") ? "; Secure" : ""));
                    }
            }
        }
        cm.flush();
        String left = cm.getCookie("https://github.com");
        return left == null || !left.contains("logged_in=yes");
    }
    void sendReport(String error, TextView chip, String model, String endpoint, boolean device, boolean logs,
            boolean showModel) {
        chip.setTag("busy");
        chip.setText("Preparing…");
        new Thread(() -> {
            String title = Reporter.title(error),
                   body = Reporter.body(this, error, model, endpoint, device, logs, showModel);
            String js = Reporter.fillScript(title, body);
            runOnUiThread(() -> {
                chip.setText("Report");
                handoffPage(Reporter.url(error), "Sign in to GitHub once; the report sends itself", (web, u) -> {
                    Uri p = Uri.parse(u);
                    String path = p.getPath() == null ? "" : p.getPath();
                    if (!"github.com".equals(p.getHost())) return false;
                    if (path.matches("/" + Reporter.REPO + "/issues/\\d+/?")) return true;
                    if (path.startsWith("/" + Reporter.REPO + "/issues/new")) web.evaluateJavascript(js, null);
                    return false;
                }).thenAccept(u -> runOnUiThread(() -> {
                    Matcher m = u == null ? null : Pattern.compile("/issues/(\\d+)").matcher(u);
                    if (m != null && m.find()) {
                        chip.setText("Reported #" + m.group(1));
                        chip.setTag("done");
                        String link = u;
                        press(chip, CONTROL, 16, 0, () -> startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link))));
                    } else {
                        chip.setTag(null);
                    }
                }));
            });
        }, "owl-report").start();
    }
    /** Selection mark drawn like the app's radio sheet (circle) or checkbox (rounded square with a tick). */
    View selMark(boolean multi, boolean[] on) {
        return new View(this) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override
            protected void onDraw(Canvas c) {
                float cx = getWidth() / 2f, cy = getHeight() / 2f;
                if (multi) {
                    float h = dp(9);
                    RectF r = new RectF(cx - h, cy - h, cx + h, cy + h);
                    if (on[0]) {
                        p.setStyle(Paint.Style.FILL);
                        p.setColor(0xffffffff);
                        c.drawRoundRect(r, dp(5), dp(5), p);
                        p.setStyle(Paint.Style.STROKE);
                        p.setStrokeWidth(dp(2));
                        p.setStrokeCap(Paint.Cap.ROUND);
                        p.setStrokeJoin(Paint.Join.ROUND);
                        p.setColor(0xff111114);
                        Path t = new Path();
                        t.moveTo(cx - dp(4.5f), cy + dp(0.2f));
                        t.lineTo(cx - dp(1.2f), cy + dp(3.4f));
                        t.lineTo(cx + dp(4.8f), cy - dp(3.4f));
                        c.drawPath(t, p);
                    } else {
                        p.setStyle(Paint.Style.STROKE);
                        p.setStrokeWidth(dp(1.6f));
                        p.setColor(0xff9a9ba1);
                        c.drawRoundRect(r, dp(5), dp(5), p);
                    }
                } else {
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(dp(2));
                    p.setColor(on[0] ? 0xffe3e3ff : 0xff9a9ba1);
                    c.drawCircle(cx, cy, dp(9), p);
                    if (on[0]) {
                        p.setStyle(Paint.Style.FILL);
                        c.drawCircle(cx, cy, dp(4.5f), p);
                    }
                }
            }
        };
    }
    static String optionHint(Object o) {
        return o instanceof JSONObject ? ((JSONObject) o).optString("description", "") : "";
    }
    /**
     * Interactive card for an OpenCode form (question tool…). One question per step: tapping an option only selects
     * it (radio for single choice, checkbox for multiple); Next/Submit sends. Several questions get "1 of 3",
     * a step bar and Back, so every answer can be changed before the form is sent.
     */
    View formCard(Approval ap) {
        LinearLayout c = col();
        c.setBackground(bg(ELEVATED, 16, STRONG_LINE));
        pad(c, 16, 14);
        JSONArray all = ap.form.optJSONArray("fields");
        List<JSONObject> fs = new ArrayList<>();
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject f = all.optJSONObject(i);
            if (f != null && !f.optBoolean("hidden", false))
                fs.add(f);
        }
        int n = fs.size();
        List<Set<String>> picked = new ArrayList<>();
        String[] typed = new String[n];
        for (int i = 0; i < n; i++) {
            picked.add(new LinkedHashSet<>());
            typed[i] = "";
        }
        int[] step = {0};
        JSONObject answer = new JSONObject();
        Runnable[] show = new Runnable[1];
        Runnable finish = () -> {
            StringBuilder sum = new StringBuilder();
            try {
                for (int i = 0; i < n; i++) {
                    JSONObject f = fs.get(i);
                    String key = f.optString("key"), type = f.optString("type", "string");
                    Set<String> p = picked.get(i);
                    boolean multi = type.contains("array") || type.contains("multi") || f.optBoolean("multiple", false);
                    List<String> labels = new ArrayList<>();
                    JSONArray opts = f.optJSONArray("options");
                    for (int j = 0; opts != null && j < opts.length(); j++)
                        if (p.contains(optionValue(opts.opt(j))))
                            labels.add(optionLabel(opts.opt(j)));
                    if ("boolean".equals(type)) {
                        if (!p.isEmpty())
                            answer.put(key, "true".equals(p.iterator().next()));
                        labels.clear();
                        if (!p.isEmpty())
                            labels.add("true".equals(p.iterator().next()) ? "Yes" : "No");
                    } else if (multi) {
                        JSONArray arr = new JSONArray(p);
                        if (!typed[i].isEmpty()) {
                            arr.put(typed[i]);
                            labels.add(typed[i]);
                        }
                        if (arr.length() > 0)
                            answer.put(key, arr);
                    } else if (!typed[i].isEmpty()) {
                        answer.put(key, typed[i]);
                        labels.clear();
                        labels.add(typed[i]);
                    } else if (!p.isEmpty())
                        answer.put(key, p.iterator().next());
                    if (!labels.isEmpty())
                        sum.append(sum.length() > 0 ? " · " : "").append(TextUtils.join(", ", labels));
                }
            } catch (JSONException ignored) {
            }
            ap.summary = sum.toString();
            ap.result = answer;
            ap.answer.complete(true);
        };
        show[0] = () -> {
            c.removeAllViews();
            int s = step[0];
            JSONObject f = fs.get(s);
            String type = f.optString("type", "string");
            JSONArray opts = f.optJSONArray("options");
            if ("boolean".equals(type))
                opts = new JSONArray().put("true").put("false");
            boolean multi = type.contains("array") || type.contains("multi") || f.optBoolean("multiple", false);
            boolean hasOpts = opts != null && opts.length() > 0;
            boolean custom = !hasOpts || f.optBoolean("custom", false);
            Set<String> p = picked.get(s);
            LinearLayout top = row();
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(ag("help", NAV, 17), lp(20, 20));
            gap(top, 10);
            String head = f.optString("title", "").trim();
            if (head.isEmpty() || n == 1)
                head = ap.title;
            TextView ht = label(head, ts(14.5f), TEXT);
            oneLine(ht);
            top.addView(ht, weight(0, W));
            if (n > 1) {
                gap(top, 8);
                top.addView(label((s + 1) + " of " + n, ts(12), MUTED));
            }
            c.addView(top);
            if (n > 1) {
                gap(c, 10);
                LinearLayout bar = row();
                for (int i = 0; i < n; i++) {
                    View seg = new View(this);
                    boolean done = i < s || !picked.get(i).isEmpty() || !typed[i].isEmpty();
                    seg.setBackground(bg(i == s ? ACCENT : done ? 0xff3d5f9c : STRONG_LINE, 2, 0));
                    LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(0, dp(3), 1);
                    if (i > 0)
                        sl.leftMargin = dp(4);
                    bar.addView(seg, sl);
                }
                c.addView(bar, lp(F, 3));
            }
            String desc = f.optString("description", "").trim();
            if (!desc.isEmpty() && !desc.equals(head)) {
                gap(c, 10);
                TextView dv = label(desc, ts(14), NAV);
                dv.setLineSpacing(dp(2), 1);
                c.addView(dv);
            }
            gap(c, 10);
            TextView next = primary(s == n - 1 ? "Submit" : "Next", () -> {});
            next.setFilterTouchesWhenObscured(true);
            boolean required = f.optBoolean("required", hasOpts);
            Runnable refresh = () -> {
                boolean ok = !required || !p.isEmpty() || !typed[s].isEmpty();
                next.setEnabled(ok);
                next.setAlpha(ok ? 1f : .4f);
            };
            EditText[] in = new EditText[1];
            List<boolean[]> marks = new ArrayList<>();
            List<View> markViews = new ArrayList<>();
            List<LinearLayout> rowViews = new ArrayList<>();
            JSONArray o = opts;
            Runnable paint = () -> {
                for (int k = 0; k < rowViews.size(); k++) {
                    boolean on = p.contains(optionValue(o.opt(k)));
                    marks.get(k)[0] = on;
                    markViews.get(k).invalidate();
                    LinearLayout rv = rowViews.get(k);
                    rv.setBackground(new android.graphics.drawable.RippleDrawable(
                            android.content.res.ColorStateList.valueOf(0x22ffffff),
                            bg(on ? SEL_BG : 0, 12, on ? SEL_EDGE : STRONG_LINE), bg(0xffffffff, 12, 0)));
                }
            };
            for (int j = 0; hasOpts && j < o.length(); j++) {
                String value = optionValue(o.opt(j)), hint = optionHint(o.opt(j));
                LinearLayout r = row();
                r.setGravity(Gravity.CENTER_VERTICAL);
                pad(r, 12, hint.isEmpty() ? 11 : 10);
                boolean[] on = {p.contains(value)};
                View m = selMark(multi, on);
                r.addView(m, lp(22, 22));
                gap(r, 12);
                LinearLayout t = col();
                t.addView(label(optionLabel(o.opt(j)), ts(14), TEXT));
                if (!hint.isEmpty()) {
                    gap(t, 2);
                    TextView hv = label(hint, ts(12.5f), MUTED);
                    hv.setLineSpacing(dp(1), 1);
                    t.addView(hv);
                }
                r.addView(t, weight(0, W));
                r.setClickable(true);
                r.setOnClickListener(v -> {
                    if (multi) {
                        if (!p.remove(value))
                            p.add(value);
                    } else {
                        p.clear();
                        p.add(value);
                        if (in[0] != null && in[0].length() > 0) {
                            typed[s] = "";
                            in[0].setText("");
                        }
                    }
                    paint.run();
                    refresh.run();
                });
                marks.add(on);
                markViews.add(m);
                rowViews.add(r);
                c.addView(r, margin(F, W, 0, 0, 0, 6));
            }
            paint.run();
            if (custom) {
                EditText e = input(hasOpts ? "Or type your own answer" : "Your answer");
                e.setText(typed[s]);
                e.addTextChangedListener(new TextWatcher() {
                    public void beforeTextChanged(CharSequence a, int b, int x, int y) {}
                    public void onTextChanged(CharSequence a, int b, int x, int y) {}
                    public void afterTextChanged(Editable a) {
                        typed[s] = a.toString().trim();
                        if (!multi && !typed[s].isEmpty() && !p.isEmpty()) {
                            p.clear();
                            paint.run();
                        }
                        refresh.run();
                    }
                });
                in[0] = e;
                c.addView(e, margin(F, W, 0, hasOpts ? 2 : 0, 0, 0));
            }
            gap(c, 12);
            LinearLayout actions = row();
            actions.setGravity(Gravity.CENTER_VERTICAL);
            actions.addView(chip("Skip", () -> ap.answer.complete(false)));
            spacer(actions);
            if (s > 0) {
                actions.addView(chip("Back", () -> {
                    step[0]--;
                    show[0].run();
                }));
                gap(actions, 8);
            }
            next.setOnClickListener(v -> {
                if (!next.isEnabled())
                    return;
                hideIme();
                if (s < n - 1) {
                    step[0]++;
                    show[0].run();
                } else
                    finish.run();
            });
            actions.addView(next);
            c.addView(actions, lp(F, W));
            refresh.run();
            for (int k = 1; k < c.getChildCount(); k++) // each step slides in softly
                enter(c.getChildAt(k), 0, 6, 160 + Math.min(k, 6) * 25);
        };
        if (n == 0) {
            ap.answer.complete(false);
            return c;
        }
        show[0].run();
        ap.answer.whenComplete((v, e) -> runOnUiThread(() -> {
            c.removeAllViews();
            boolean ok = Boolean.TRUE.equals(v) && ap.result != null;
            LinearLayout done = row();
            done.setGravity(Gravity.CENTER_VERTICAL);
            done.addView(icon(ok ? "check" : "close", ok ? GREEN : MUTED, 15), lp(18, 18));
            gap(done, 8);
            String what = ok ? (ap.summary.isEmpty() ? "Answered" : ap.summary) : "Skipped";
            TextView t = label(ap.title + " · " + what, ts(12.5f), muted());
            oneLine(t);
            done.addView(t, weight(0, W));
            c.addView(done);
            c.setBackground(null);
            c.setPadding(dp(6), dp(2), dp(6), dp(2));
            enter(done, 0, -4, 200);
        }));
        return c;
    }
    static String firstLine(String s) {
        int n = s.indexOf('\n');
        String f = n < 0 ? s : s.substring(0, n);
        return f.length() > 120 ? f.substring(0, 120) + "…" : f;
    }
    View approvalCard(Approval ap) {
        if (ap.form != null)
            return formCard(ap);
        LinearLayout c = col();
        c.setBackground(bg(ELEVATED, 16, STRONG_LINE));
        pad(c, 16, 14);
        LinearLayout top = row();
        top.addView(ap.action.equals("shell") || ap.action.equals("bash") ? icon("terminal", TEXT, 18) : ag("lock", TEXT, 18),
                lp(22, 22));
        gap(top, 10);
        top.addView(label(ap.title, sp(16), TEXT), weight(0, W));
        c.addView(top);
        gap(c, 4);
        c.addView(label(projectLabel() + "  ·  " + ap.action, sp(13), muted()));
        gap(c, 10);
        TextView code = mono(redact(ap.details), 13, CODE_FG);
        code.setTextSize(sp(13));
        code.setTextIsSelectable(true);
        pad(code, 12, 10);
        code.setBackground(bg(CODE_BG, 10, LINE));
        c.addView(code, lp(F, W));
        gap(c, 12);
        LinearLayout actions = row();
        spacer(actions);
        TextView deny = chip("Deny", () -> ap.answer.complete(false));
        actions.addView(deny);
        gap(actions, 8);
        TextView always = chip("Always allow", () -> {
            alwaysAllow(ap.action, ap.details);
            ap.answer.complete(true);
        });
        actions.addView(always);
        gap(actions, 8);
        TextView allow = primary("Allow", () -> ap.answer.complete(true));
        allow.setFilterTouchesWhenObscured(true);
        actions.addView(allow);
        c.addView(actions, lp(F, W));
        ap.answer.whenComplete((v, e) -> runOnUiThread(() -> {
            c.removeAllViews();
            boolean ok = Boolean.TRUE.equals(v);
            LinearLayout done = row();
            done.addView(icon(ok ? "check" : "close", ok ? GREEN : RED, 15), lp(18, 18));
            gap(done, 8);
            TextView t = mono((ok ? "Allowed  " : "Denied  ") + firstLine(redact(ap.details)), 12, muted());
            oneLine(t);
            done.addView(t, weight(0, W));
            c.addView(done);
            c.setBackground(null);
            c.setPadding(dp(6), dp(2), dp(6), dp(2));
        }));
        return c;
    }
    void alwaysAllow(String action, String details) {
        sessionAllow.add(action + "\n" + details);
        String kind = action.equals("shell") || action.equals("bash") ? "command"
                : action.startsWith("web")                            ? "url"
                : action.equals("read")                               ? "read"
                : action.equals("edit") || action.equals("external_directory") ? "write"
                                                                      : "mcp";
        try {
            JSONArray rules = new JSONArray(Prefs.str(Prefs.RULES, "[]"));
            for (String line : details.split("\n")) {
                String v = line.trim();
                if (v.isEmpty())
                    continue;
                rules.put(new JSONObject().put("kind", kind).put("effect", "allow").put("value", v));
            }
            Prefs.put(Prefs.RULES, rules.toString());
        } catch (JSONException ignored) {
        }
    }

    // ------------------------------------------------------------------ automation run results
    static final Object AUTOMATIONS_LOCK = new Object();
    /**
     * A run ended in {@code proj}/{@code chat}: when that conversation is an automation's run, records its result on
     * the automation and posts one notification (automation name + summary) that opens the conversation. Returns
     * false for a normal chat, so the caller posts its generic alert instead.
     */
    boolean automationFinished(String proj, String chat, boolean failed, String problem) {
        if (proj == null || chat == null || proj.isEmpty() || chat.isEmpty())
            return false;
        try {
            boolean same = project != null && project.root.getName().equals(proj) && chatName.equals(chat);
            String id = same ? chatAutomation : "";
            JSONArray msgs = same ? messages : null;
            File f = Project.child(new File(new File(projects, proj), "chats"), chat);
            if ((id.isEmpty() || msgs == null) && f.isFile()) {
                JSONObject o = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"));
                if (id.isEmpty())
                    id = o.optString("automation", "");
                if (msgs == null)
                    msgs = o.optJSONArray("messages");
            }
            if (id.isEmpty())
                return false;
            String summary = "";
            if (failed)
                summary = problem == null ? "" : problem;
            else if (msgs != null)
                for (int i = msgs.length() - 1; i >= 0; i--) {
                    JSONObject x = msgs.optJSONObject(i);
                    if (x == null)
                        continue;
                    String role = x.optString("role");
                    if (role.equals("user"))
                        break;
                    if (role.equals("assistant") && !x.optString("text").trim().isEmpty()) {
                        summary = x.optString("text");
                        break;
                    }
                }
            // watch: counts the run, stops it after maxRuns or a reply with [done] (marker stripped from card/notification)
            boolean watchStopped = AutomationRun.finished(this, id, failed ? "" : summary);
            summary = AutomationRun.stripDone(summary);
            // NO_REPLY = nothing new: recorded in the chat, card says so, no notification; [urgent]/[low] tags stripped
            AutomationNotify.Parsed parsed = AutomationNotify.parse(summary);
            boolean quiet = !failed && parsed.silent;
            String card = (failed ? summary : parsed.text).replaceAll("\\s+", " ").trim();
            if (quiet)
                card = "Nothing new";
            if (watchStopped)
                card = card.isEmpty() ? "Stopped watching" : card + " \u00b7 stopped watching";
            if (card.length() > 120)
                card = card.substring(0, 119).trim() + "\u2026";
            markAutomationResult(id, failed ? "failed" : quiet ? "quiet" : "ok", card);
            if (quiet)
                return true;
            JSONObject auto = AutomationReceiver.find(this, id);
            String name = auto == null ? "Automation" : auto.optString("name", "Automation");
            // the result is on screen already; not when the notification shade or another window covers it
            // (a notification Reply opens the app behind the shade: its answer still gets a notification)
            if (resumed && same && tab == AGENT && hasWindowFocus())
                return true;
            AutomationNotify.post(this, id, proj, chat, name, summary, failed);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
    /**
     * HeadlessRunner wrote {@code proj}/{@code chat} on disk (and already added it to the stored unread set): bring an
     * open window up to date, so its in-memory copy never overwrites the headless result on its next save.
     */
    static void headlessWrote(String proj, String chat) {
        MAIN_HANDLER.post(() -> {
            MainActivity a = live;
            if (a == null || a.isDestroyed() || a.prefs == null)
                return;
            boolean viewing = a.resumed && a.tab == AGENT && a.project != null && a.project.root.getName().equals(proj)
                    && a.chatName.equals(chat);
            if (viewing ? a.unread().remove(key(proj, chat)) : a.unread().add(key(proj, chat)))
                a.saveUnread();
            if (a.project != null && a.project.root.getName().equals(proj) && a.chatName.equals(chat) && !a.running
                    && !a.busy) {
                a.readChat(chat);
                if (a.tab == AGENT || a.tab == HOME)
                    a.render();
            }
        });
    }
    /** Writes the result of an automation's last run onto it (lastStatus, lastEnded, lastSummary). */
    private void markAutomationResult(String id, String status, String summary) {
        long now = System.currentTimeMillis();
        AutomationStore.mutate(this, id, a -> a.put("lastStatus", status).put("lastEnded", now).put("lastSummary", summary));
    }

    // ------------------------------------------------------------------ notifications
    void alertUser(String title, String text, boolean approvalNeeded) {
        alertUser(title, text, approvalNeeded, lastRunProject, lastRunChat, approvalNeeded ? 2 : 1);
    }
    void alertUser(String title, String text, boolean approvalNeeded, String openProject, String openChat, int id) {
        if (Prefs.bool(Prefs.SOUND, false))
            try {
                Ringtone r = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION));
                if (r != null) {
                    r.setVolume(Math.max(0, Math.min(100, Prefs.num(Prefs.VOLUME, 100))) / 100f);
                    r.play();
                }
            } catch (Exception ignored) {
            }
        if (resumed || !Prefs.bool(Prefs.NOTIFY, true))
            return;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel("agent") == null)
                nm.createNotificationChannel(
                        new NotificationChannel("agent", "Agent", NotificationManager.IMPORTANCE_HIGH));
            PendingIntent pi = PocketService.openIntent(this, openProject, openChat);
            Notification n = new Notification.Builder(this, "agent")
                                     .setSmallIcon(PocketService.smallIcon(this))
                                     .setColor(ACCENT)
                                     .setContentTitle(title)
                                     .setContentText(NotifyText.line(text))
                                     .setStyle(new Notification.BigTextStyle().bigText(NotifyText.rich(text)))
                                     .setContentIntent(pi)
                                     .setAutoCancel(true)
                                     .build();
            nm.notify(id, n);
        } catch (Exception ignored) {
        }
    }

    File currentBrain;

    void send(String text) {
        if (!idle(() -> send(text)))
            return;
        pinned = true;
        hideIme();
        String[] tb = turnBody(text);
        boolean planFlag = !tb[0].isEmpty();
        String body = tb[1];
        if (draftFor != null) { // the composer's text was sent (drop its saved draft) or is still unsent there (keep it)
            String typed = composer != null ? composer.getText().toString() : draft;
            storeDraft(draftFor, typed.trim().equals(text.trim()) ? "" : typed);
        }
        if (chatName.isEmpty())
        {
            draftFor = null; // the chat gets its name now: its (empty) draft is picked up on the next render
            chatName = draftChat.isEmpty() ? System.currentTimeMillis() + ".json" : draftChat; // the name its engine was warmed for
            draftChat = "";
        }
        scope();
        File brain = Artifacts.brain(chats(), chatName);
        brain.mkdirs();
        currentBrain = brain;
        if (artifacts == null || !brain.equals(artifacts.brain)) {
            Artifacts made = new Artifacts(this, brain);
            made.onCommentsChanged = this::render;
            artifacts = made;
        }
        final Artifacts art = artifacts;
        StringBuilder prompt = new StringBuilder();
        if (session.isEmpty() && messages.length() > 0) {
            String t = transcript();
            if (!t.isEmpty())
                prompt.append("Context from earlier in this conversation:\n").append(t).append("\n---\n\n");
        }
        boolean auto = takeAutoHeader(text, prompt);
        prompt.append(body);
        for (String m : mentions)
            if (text.contains("@" + m))
                prompt.append("\n\nUse the project file @").append(m).append(" for context.");
        List<File[]> copies = new ArrayList<>();
        StringBuilder shown = new StringBuilder(shownText(text));
        for (File f : uploads) {
            File dest = new File(brain, "uploads/" + f.getName());
            copies.add(new File[] {f, dest});
            prompt.append("\n\nAttached file: ").append(dest.getAbsolutePath());
            shown.append(shown.length() == 0 ? "" : "\n").append("📎 ").append(f.getName());
        }
        if (!art.comments.isEmpty()) {
            prompt.append("\n\nComments on artifacts:");
            for (String cmt : art.comments) prompt.append("\n- ").append(cmt);
            art.comments.clear();
        }
        mentions.clear();
        uploads.clear();
        draft = attachment = "";
        composer = null;
        if (resuming) {
            record("note", resumeNote != null ? resumeNote : "↻ Resumed after restart");
            if (resumeLimit != null)
                try {
                    messages.getJSONObject(messages.length() - 1).put("limit", resumeLimit);
                } catch (JSONException ignored) {
                }
            resumeNote = resumeLimit = null;
        }
        else if (text.equals(unsentNow))
            unsentNow = null; // a steered message the last turn could not take: its bubble is already there
        else
            record("user", shown.toString());
        // the message the "before this turn" version of the files belongs to (for Restore)
        final JSONObject snapFor = resuming ? null : messages.optJSONObject(messages.length() - 1);
        prompted = System.currentTimeMillis();
        saveChat();
        prompted = 0;
        ChatRun r = beginRun("chat");
        r.brain = brain;
        r.artifacts = art;
        if (auto || autoStarting)
            markAutomation(r);
        autoStarting = false;
        startTurn(r, text, prompt.toString(), planFlag, copies, snapFor);
    }
    /** {plan flag ("1" or ""), the prompt body}: /plan and /browser become instructions for the agent. */
    static String[] turnBody(String text) {
        boolean planFlag = false;
        String body = text;
        if (body.startsWith("/plan")) {
            planFlag = true;
            body = body.substring(5).trim();
            if (body.isEmpty())
                body = "Research the project and write an implementation plan for the next step.";
        } else if (body.startsWith("/browser")) {
            body = "Use the built-in browser (browser_* tools) and websearch to work on the web as needed for this task.\n\n"
                    + body.substring(8).trim();
        }
        return new String[] {planFlag ? "1" : "", body};
    }
    /** The automation run's header goes in front of its prompt (engine only); true when this is that prompt. */
    boolean takeAutoHeader(String text, StringBuilder prompt) {
        if (autoHeader.isEmpty() || !text.equals(autoHeaderFor))
            return false;
        if (System.currentTimeMillis() - autoHeaderAt < 30 * 60_000L)
            prompt.append(autoHeader);
        autoHeader = autoHeaderFor = "";
        return true;
    }
    /**
     * Sends a message in a conversation that is not on screen (an automation, a reply from a notification or the
     * next queued message while the user works in another live chat): it runs there in the background like a turn
     * sent from its own screen. {@code bubble} false = the message is on screen already (a steered message the last
     * turn could not take, or a resumed turn with its note). Null when it could not start.
     */
    ChatRun sendAside(String name, String chat, String text, String title, String note, String automation,
            boolean bubble, String sessionOverride) {
        try {
            if (chat == null || chat.isEmpty())
                chat = System.currentTimeMillis() + ".json";
            if (runs.containsKey(key(name, chat)))
                return null;
            Project p = project != null && project.root.getName().equals(name)
                            && project.space.equals(Project.spaceOf(project.root, chat))
                    ? project
                    : new Project(projects, name, chat);
            File dir = new File(p.root, "chats");
            Project.mkdir(dir);
            File f = Project.child(dir, chat);
            JSONObject o = f.isFile()
                    ? new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"))
                    : new JSONObject();
            if (p.pending() && !stageBusy(p.id)) { // like a message sent on screen: the earlier edits are kept
                p.accept();
                if (project != null && project.id.equals(p.id))
                    changed = new ArrayList<>();
            }
            ChatRun r = new ChatRun("chat", p, chat, policy, settings);
            JSONArray msgs = o.optJSONArray("messages");
            r.messages = msgs == null ? new JSONArray() : msgs;
            r.session = sessionOverride != null && !sessionOverride.isEmpty() ? sessionOverride : o.optString("session");
            r.ctxTokens = o.optLong("ctx", 0);
            r.chatTitle = o.optString("title", title == null ? "" : title);
            r.chatAutomation = automation != null && !automation.isEmpty() ? automation : o.optString("automation", "");
            r.coSticky = o.optBoolean("co", false);
            r.chatPinned = o.optBoolean("pinned");
            r.preset = o.optString("preset", "");
            r.policy.override = r.preset;
            if (note != null && !note.isEmpty())
                recordInto(r.messages, "note", note, 0, 0);
            String[] tb = turnBody(text);
            StringBuilder prompt = new StringBuilder();
            if (r.session.isEmpty() && r.messages.length() > 0) {
                String t = transcript(r.messages);
                if (!t.isEmpty())
                    prompt.append("Context from earlier in this conversation:\n").append(t).append("\n---\n\n");
            }
            boolean auto = takeAutoHeader(text, prompt);
            prompt.append(tb[1]);
            if (bubble)
                recordInto(r.messages, "user", text, 0, 0);
            JSONObject snapFor = bubble ? r.messages.optJSONObject(r.messages.length() - 1) : null;
            r.brain = Artifacts.brain(dir, chat);
            r.brain.mkdirs();
            Artifacts made = new Artifacts(this, r.brain);
            made.onCommentsChanged = this::render;
            r.artifacts = made;
            writeChat(dir, chat, r.chatTitle, r.coSticky, r.chatAutomation, r.chatPinned, System.currentTimeMillis(),
                    r.preset, r.session, r.ctxTokens, r.messages);
            metas.remove(f.getPath());
            runs.put(r.key, r);
            if (auto || (automation != null && !automation.isEmpty()))
                markAutomation(r);
            startTurn(r, text, prompt.toString(), !tb[0].isEmpty(), new ArrayList<File[]>(), snapFor);
            return r;
        } catch (Exception e) {
            tip("Couldn\u2019t send: " + message(e));
            return null;
        }
    }
    /** Can {@code text} be sent in that conversation without showing it (not a Co mode team, compaction…)? */
    boolean canAside(String name, String chat, String text) {
        if (text == null || text.trim().isEmpty() || coCommand(text) != null || text.trim().equals("/compact")
                || HeadlessRunner.busyIn(name) || !online)
            return false;
        if (!settings.custom() && !allowed(settings.id()))
            return false;
        if (chat == null || chat.isEmpty())
            return true;
        try {
            File f = Project.child(new File(new File(projects, name), "chats"), chat);
            if (!f.isFile())
                return true;
            JSONObject o = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"));
            return !o.optBoolean("co", false);
        } catch (Exception e) {
            return false;
        }
    }
    /** The user is watching another conversation's live run: a new run elsewhere must not take the screen. */
    boolean watchingLive(String name, String chat) {
        return tab == AGENT && running && project != null
                && !(project.root.getName().equals(name) && chatName.equals(chat == null ? "" : chat));
    }
    /** Starts one chat turn of {@code r} on its own thread with its own engine. */
    void startTurn(ChatRun r, String text, String finalPrompt, boolean readOnly, List<File[]> copies, JSONObject snapFor) {
        final Project snapProject = r.proj;
        final String snapChat = r.chat, snapLabel = firstLine(text);
        final Artifacts art = r.artifacts;
        final Map<String, Long> before = new HashMap<>();
        if (art != null)
            for (Artifacts.Item it : art.list()) before.put(it.name, it.updated);
        final Set<String> shownArtifacts = new HashSet<>();
        String previous = sess(r);
        String runProject = r.project, runChat = r.chat;
        markRun("chat", runProject, runChat, "", text, readOnly, previous);
        r.engine = engine.fork();
        r.engine.resume = pendingResume;
        pendingResume = null;
        r.title = "Responding\u2026";
        r.name = titleFrom(text);
        r.status = "";
        progress(r, "");
        if (shown(r))
            thinkingText = readOnly ? "Planning…" : "Thinking…";
        else
            r.thinkingText = readOnly ? "Planning…" : "Thinking…";
        if (Prefs.bool(Prefs.PREVENT_SLEEP, false))
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String brainPath = r.brain.getAbsolutePath();
        String brainAlias = brainPath.replace("/data/user/0/", "/data/data/");
        File brain = r.brain;
        Engine.Settings rs = r.settings;
        String[] result = {""};
        List<String> changes = new ArrayList<>();
        boolean[] answered = {false};
        boolean[] sawCompaction = {false};
        boolean[] firstFresh = {previous.isEmpty()};
        if (shown(r) || tab == HOME)
            render();
        serviceStart(r);
        // like OpenCode: name an untitled conversation right away, in parallel with the reply
        if (titleOf(r).isEmpty() && !text.trim().startsWith("/"))
            titleWith(runProject, runChat, text, "");
        List<String> missed = new ArrayList<>();
        r.steerable = true;
        runPool.execute(() -> {
                    boolean staged = false;
                    Engine eng = r.engine;
                    try {
                        eng.ready();
                        for (File[] cp : copies) {
                            cp[1].getParentFile().mkdirs();
                            java.nio.file.Files.copy(cp[0].toPath(), cp[1].toPath(),
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        }
                        stageIn(r.proj);
                        staged = true;
                        String[] seenSession = {previous};
                        java.util.function.Consumer<String> sink = line -> {
                            try {
                                JSONObject event = new JSONObject(line);
                                String type = event.optString("type"), id = event.optString("sessionID");
                                if (!id.isEmpty())
                                    seenSession[0] = id;
                                JSONObject part = event.optJSONObject("part");
                                if (!id.isEmpty())
                                    runOnUiThread(() -> {
                                        if (!id.equals(sess(r)))
                                            runSession(runProject, runChat, id);
                                        sess(r, id);
                                    });
                                if ("step_finish".equals(type)) {
                                    policy.usage(event);
                                    long used = contextOf(event);
                                    if (used > 0 && firstFresh[0]) {
                                        // learn what a fresh session costs before any conversation (instructions + tools)
                                        firstFresh[0] = false;
                                        long base = used - estTokens(finalPrompt) - 400;
                                        if (base > 800 && base < 60000) Prefs.put("ctx.base", (int) base);
                                    }
                                    if (used > 0)
                                        runOnUiThread(() -> ctx(r, used));
                                }
                                if (type.contains("compact") || part != null && part.optString("type").contains("compact")) {
                                    sawCompaction[0] = true;
                                    runOnUiThread(() -> think(r, "Compacting conversation…"));
                                }
                                if ("reasoning".equals(type) && part != null) {
                                    String thought = redact(r, part.optString("text")).trim();
                                    JSONObject tm = part.optJSONObject("time");
                                    long secs = tm == null ? 0 : Math.max(0, (tm.optLong("end") - tm.optLong("start")) / 1000);
                                    if (!thought.isEmpty())
                                        runOnUiThread(() -> put(r, "thought", secs + "\n" + thought));
                                } else if ("text".equals(type) && part != null) {
                                    String answer = redact(r, part.optString("text")).trim();
                                    if (!answer.isEmpty()) {
                                        answered[0] = true;
                                        runOnUiThread(() -> {
                                            put(r, "assistant", answer);
                                            if (shown(r) && VoiceCall.active != null)
                                                VoiceCall.active.onText(answer);
                                        });
                                    }
                                } else if ("tool_use".equals(type) && part != null && "subagent".equals(part.optString("tool"))
                                        && subagentCall(r, part)) {
                                    // shown as its own live card (subCard), not as a tool row
                                } else if ("subagent_job".equals(type)) {
                                    JSONObject info = event.optJSONObject("info");
                                    if (info != null)
                                        runOnUiThread(() -> subJob(r, info));
                                } else if ("subagent_step".equals(type)) {
                                    JSONObject in = event.optJSONObject("input");
                                    String tool = event.optString("tool"), child = event.optString("sessionID");
                                    String target = in == null ? ""
                                            : in.optString("command", in.optString("filePath", in.optString("path",
                                                    in.optString("pattern", in.optString("url", in.optString("query", ""))))));
                                    String own = agentStatus(tool, in);
                                    String step = own != null ? own : redact(r, progressLine(tool, tool + "  " + target));
                                    runOnUiThread(() -> subUpdate(r, child, x -> {
                                        if (own != null) jput(x, "said", true);
                                        if (own != null || !x.optBoolean("said")) jput(x, "step", step);
                                    }));
                                } else if ("tool_use".equals(type) && part != null) {
                                    JSONObject state = part.optJSONObject("state");
                                    String path = "", error = "", rawPath = "";
                                    if (state != null) {
                                        JSONObject input = state.optJSONObject("input");
                                        if (input != null) {
                                            rawPath = input.optString("filePath", input.optString("path", ""));
                                            path = input.optString("command",
                                                    input.optString("path",
                                                            input.optString("filePath",
                                                                    input.optString("pattern", input.optString("url", "")))));
                                        }
                                        error = state.optString("error");
                                        String tool = part.optString("tool");
                                        if ("shell".equals(tool) || "bash".equals(tool)) {
                                            String output = state.optString("output", "").trim();
                                            if (output.length() > 1800)
                                                output = output.substring(0, 1800) + "…";
                                            if (!output.isEmpty())
                                                path += "\n" + output;
                                        }
                                    }
                                    String tool = part.optString("tool");
                                    String own = agentStatus(tool, state == null ? null : state.optJSONObject("input"));
                                    if (own != null) { // the agent's own status line: no tool row, just the live line
                                        r.said = own;
                                        String pid0 = part.optString("id");
                                        runOnUiThread(() -> { doneToolOf(r, pid0); progress(r, own); });
                                        return;
                                    }
                                    String desc = redact(r, tool + "  " + path + (error.isEmpty() ? "" : "\n" + error));
                                    // the agent made or changed an automation: show it as an editable card in the chat
                                    String autoId = "";
                                    if (error.isEmpty() && state != null && tool.matches("owlbit_automation_(create|update)")) {
                                        Matcher am = Pattern.compile("(?m)^(a\\d{9,})\\s").matcher(state.optString("output", ""));
                                        if (am.find())
                                            autoId = am.group(1);
                                    }
                                    String shownAuto = autoId;
                                    JSONObject took = state == null ? null : state.optJSONObject("time");
                                    long t0 = took == null ? 0 : took.optLong("start", 0), t1 = took == null ? 0 : took.optLong("end", 0);
                                    String partId = part.optString("id");
                                    String brainFile = rawPath.startsWith(brainPath + "/")
                                            ? rawPath.substring(brainPath.length() + 1)
                                            : rawPath.startsWith(brainAlias + "/") ? rawPath.substring(brainAlias.length() + 1) : "";
                                    runOnUiThread(() -> {
                                        doneToolOf(r, partId);
                                        putTool(r, desc, t0, t1);
                                        if (!shownAuto.isEmpty())
                                            put(r, "automation", shownAuto);
                                        progress(r, r.said.isEmpty() ? progressLine(tool, desc) : r.said);
                                        think(r, "Working…");
                                        if (!brainFile.isEmpty() && art != null) {
                                            Artifacts.Item it = art.find(brainFile);
                                            if (it != null && shownArtifacts.add(it.name))
                                                put(r, "artifact", it.name);
                                        }
                                    });
                                } else if ("tool_done".equals(type) && part != null) {
                                    String pid = part.optString("id");
                                    runOnUiThread(() -> doneToolOf(r, pid));
                                } else if ("tool_running".equals(type) && part != null) {
                                    JSONObject st = part.optJSONObject("state");
                                    JSONObject in = st == null ? null : st.optJSONObject("input");
                                    String tool = part.optString("tool");
                                    String target = in == null ? ""
                                            : in.optString("command", in.optString("filePath", in.optString("path",
                                                    in.optString("pattern", in.optString("url", in.optString("query", ""))))));
                                    JSONObject md = st == null ? null : st.optJSONObject("metadata");
                                    String out = md == null ? "" : md.optString("output", md.optString("stdout", ""));
                                    if (out.length() > 4000)
                                        out = out.substring(out.length() - 4000);
                                    JSONObject tm = st == null ? null : st.optJSONObject("time");
                                    long start = tm == null ? 0 : tm.optLong("start", 0);
                                    String pid = part.optString("id"), shownTarget = redact(r, target), shownOut = redact(r, out);
                                    if (agentStatus(tool, in) != null) return;
                                    runOnUiThread(() -> {
                                        liveToolOf(r, pid, tool, shownTarget, shownOut, start);
                                        progress(r, r.said.isEmpty() ? progressLine(tool, tool + "  " + shownTarget) : r.said);
                                        think(r, "Working…");
                                    });
                                } else if ("error".equals(type) || "retry".equals(type)) {
                                    JSONObject err = event.optJSONObject("error");
                                    long after = err == null ? 0 : err.optLong("retryAfterMs", 0);
                                    if (after > 0) // the gateway's reset time for this model
                                        Limits.remember(rs.id(), System.currentTimeMillis() + after);
                                    String msg =
                                            redact(r, err == null ? event.optString("error", "Request failed")
                                                               : err.optString("message", err.toString()));
                                    boolean empty = err != null && "empty-response".equals(err.optString("type"));
                                    if (type.equals("retry"))
                                        runOnUiThread(() -> think(r, empty ? "No reply yet · asking again…" : "Retrying · " + msg));
                                    else
                                        result[0] = msg;
                                }
                            } catch (JSONException ignored) {
                            }
                        };
                        // version history: the files as they were before this turn
                        String snapId = new History(snapProject).snapshot("Before: " + snapLabel, snapChat);
                        if (snapFor != null && !snapId.isEmpty() && "user".equals(snapFor.optString("role")))
                            try { snapFor.put("snap", snapId); } catch (JSONException ignored) {}
                        // Usage limit / rate limit: wait and try again (30 s, 1 min, 2 min), continuing the session.
                        String askPrompt = finalPrompt, askSession = previous;
                        int empties = 0;
                        for (int attempt = 0;; attempt++) {
                            try {
                                eng.ask(r.proj, rs, askPrompt, askSession, readOnly, r.policy, brain,
                                        ev -> permission(r, ev), sink);
                                if (!online) { // a run went through: the engine is clearly up
                                    online = true;
                                    diagnostic = "";
                                }
                            } catch (java.io.IOException io) {
                                if (eng.isCancelled() || !CoMode.quota(message(io)) || attempt >= Engine.RETRY_WAITS.length)
                                    throw io;
                                if (result[0].isEmpty())
                                    result[0] = redact(r, message(io));
                            }
                            // the model sometimes answers nothing a few times in a row (empty replies from the
                            // gateway): continue the same session after a short pause instead of stopping the task
                            if (emptyAnswer(result[0]) && !eng.isCancelled() && empties < EMPTY_WAITS.length
                                    && seenSession[0] != null && !seenSession[0].isEmpty()) {
                                int wait = EMPTY_WAITS[empties++];
                                for (int left = wait; left > 0 && !eng.isCancelled(); left--) {
                                    int l = left;
                                    runOnUiThread(() -> think(r, "No reply yet · trying again in " + l + "s"));
                                    Thread.sleep(1000);
                                }
                                if (eng.isCancelled())
                                    throw new java.io.IOException("Stopped");
                                result[0] = "";
                                attempt--; // not a usage-limit retry
                                runOnUiThread(() -> think(r, "Retrying…"));
                                askSession = seenSession[0];
                                askPrompt = CONTINUE_EMPTY; // only if the session can't be resumed as it is
                                eng.resume = "1"; // the same request again, no new message
                                continue;
                            }
                            if (attempt >= Engine.RETRY_WAITS.length || eng.isCancelled() || !CoMode.quota(result[0]))
                                break;
                            {
                                // the limit resets on the provider's clock: when that is far away, short retries can't help
                                long at = Limits.resetAt(rs.id());
                                if (at == 0 && Limits.free(rs.provider, rs.model))
                                    at = Limits.probe(rs.provider, rs.model);
                                if (at - System.currentTimeMillis() > 150_000)
                                    break;
                            }
                            int n = attempt + 1;
                            for (int left = Engine.RETRY_WAITS[attempt]; left > 0 && !eng.isCancelled(); left--) {
                                int l = left;
                                runOnUiThread(() -> think(r, "Usage limit · retry " + n + "/" + Engine.RETRY_WAITS.length
                                        + " in " + l + "s"));
                                Thread.sleep(1000);
                            }
                            if (eng.isCancelled())
                                throw new java.io.IOException("Stopped");
                            result[0] = "";
                            runOnUiThread(() -> think(r, "Retrying…"));
                            if (seenSession[0] != null && !seenSession[0].isEmpty()) {
                                askSession = seenSession[0];
                                askPrompt = "Your last turn stopped on the model's usage limit. Continue from where you "
                                        + "stopped and finish what was asked.";
                                eng.resume = "1"; // the request that hit the limit again, no new message
                            }
                        }
                        missed.addAll(eng.takeUnsteered());
                        if (!answered[0] && result[0].isEmpty())
                            result[0] = "No reply. Check the provider and model settings.";
                        changes.addAll(stageOut(r.proj, !readOnly));
                    } catch (Exception e) {
                        missed.addAll(eng.takeUnsteered());
                        boolean userStop = eng.isCancelled();
                        if (userStop)
                            result[0] = STOPPED;
                        else if (result[0].isEmpty())
                            result[0] = redact(r, message(e));
                        // a stop or an error keeps the work done so far (reviewed under Changes, or Continue goes on);
                        // a plan's read-only folder is dropped
                        try {
                            if (staged)
                                changes.addAll(stageOut(r.proj, userStop || !readOnly));
                            else
                                changes.addAll(stageFallback(r.proj, userStop || !readOnly));
                        } catch (Exception ignored) {
                        }
                    }
                    // a turn that got no answer (or ended on empty answers) while the model is still limited (free
                    // models often answer empty then) shows the same usage-limit line again, so Continue stays
                    if ((!answered[0] || emptyAnswer(result[0])) && !result[0].isEmpty() && !STOPPED.equals(result[0])
                            && !CoMode.quota(result[0])) {
                        String limit = null;
                        try {
                            limit = stillLimited(rs, r.messages);
                        } catch (RuntimeException ignored) { // the chat changed under the check: keep the error as is
                        }
                        if (limit != null)
                            result[0] = limit;
                    }
                    runOnUiThread(() -> {
                        r.steerable = false;
                        if (isDestroyed()) {
                            detachedRun(r, result[0]);
                            return;
                        }
                        if (!missed.isEmpty())
                            (shown(r) ? unsent : r.unsent).addAll(missed);
                        if (sawCompaction[0])
                            rec(r, "compact", "OpenCode compacted this session automatically to stay within the model's "
                                    + "context window.");
                        finishRun(r, result[0], changes, before, shownArtifacts);
                    });
                });
    }
    String progressLine(String tool, String desc) {
        String first = firstLine(desc);
        int sp = first.indexOf("  ");
        String what = sp < 0 ? first : first.substring(sp + 2);
        if (tool.equals("read"))
            return "Reading " + what;
        if (tool.equals("edit") || tool.equals("write"))
            return "Editing " + what;
        if (tool.equals("shell") || tool.equals("bash"))
            return "Running " + what;
        if (tool.startsWith("web"))
            return "Browsing " + what;
        return "Working · " + what;
    }
    static final String STOPPED = "\u0000stopped";
    /** Files the finished turn (last user message + the replies after it, verbatim) in the memory palace. */
    /** Files everything said since the last filed point of this chat (every user message, including ones sent while the
     *  agent was still working, and every reply, verbatim) in the memory palace. Runs after any end of a run, stopped or
     *  failed too, so nothing the user said is lost. */
    void palaceTurn(JSONArray msgs, String proj, String title, String chat) {
        try {
            android.content.SharedPreferences marks = getSharedPreferences("palace_marks", MODE_PRIVATE);
            String key = proj + "/" + chat;
            int n = msgs.length(), from = marks.getInt(key, -1);
            if (from < 0) from = 0; // first time for this chat: file the whole conversation so far
            else if (from > n) { // the chat was cut back (edit / retry): file from its last user message
                from = 0;
                for (int i = n - 1; i >= 0; i--) {
                    JSONObject o = msgs.optJSONObject(i);
                    if (o != null && "user".equals(o.optString("role"))) { from = i; break; }
                }
            }
            StringBuilder text = new StringBuilder();
            String last = "";
            for (int i = from; i < n; i++) {
                JSONObject o = msgs.optJSONObject(i);
                if (o == null) continue;
                String role = o.optString("role"), t = o.optString("text").trim();
                if (t.isEmpty() || !(role.equals("user") || role.equals("assistant"))) continue;
                String who = role.equals("user") ? "User" : "Assistant";
                if (who.equals(last)) text.append("\n\n").append(t);
                else text.append(text.length() > 0 ? "\n\n" : "").append(who).append(": ").append(t);
                last = who;
            }
            marks.edit().putInt(key, n).apply();
            if (text.length() > 0) Palace.saveText(this, proj, title, chat, text.toString());
        } catch (Exception ignored) {
        }
    }
    void finishRun(ChatRun r, String problemText, List<String> changes, Map<String, Long> before,
            Set<String> shownArtifacts) {
        String runProject = r.project, runChat = r.chat;
        boolean same = shown(r);
        if (same)
            clearLive();
        clearRun(runProject, runChat);
        if (same && VoiceCall.active != null)
            getWindow().getDecorView().post(() -> {
                if (VoiceCall.active != null)
                    VoiceCall.active.onReply(problemText != null && !problemText.isEmpty() && !STOPPED.equals(problemText)
                            ? problemText : lastReply());
            });
        if (problemText != null && problemText.isEmpty())
            Limits.remember(r.settings.id(), 0); // the model answered: it is not limited (any more)
        if (same)
            changed = changes;
        if (r.artifacts != null)
            for (Artifacts.Item it : r.artifacts.list()) {
                Long old = before.get(it.name);
                if ((old == null || it.updated > old) && !shownArtifacts.contains(it.name))
                    rec(r, "artifact", it.name);
            }
        if (STOPPED.equals(problemText)) {
            if (queueOf(r).isEmpty())
                rec(r, "note", "Stopped. You can continue this conversation.");
        } else if (!problemText.isEmpty()) {
            String problem = problemText.length() > 1200 ? problemText.substring(0, 1200) + "…" : problemText;
            if (problem.toLowerCase(Locale.ROOT).contains("session interrupted"))
                rec(r, "note", "Turn stopped. You can continue this conversation.");
            else {
                rec(r, "error", problem);
                if (!CoMode.quota(problem)) // after a usage limit the session stays, so Continue resumes it
                    sess(r, "");
            }
        }
        saveRun(r);
        metas.remove(new File(new File(new File(projects, runProject), "chats"), runChat).getPath());
        String k = r.key;
        boolean viewing = resumed && tab == AGENT && same;
        if (!viewing) {
            unread().add(k);
            saveUnread();
        }
        // what the next turn of this chat needs, when it is not on screen
        List<String> leftUnsent = same ? new ArrayList<String>() : new ArrayList<>(r.unsent);
        List<String> leftQueued = same ? new ArrayList<String>() : new ArrayList<>(r.queued);
        endRun(r);
        if (problemText.isEmpty())
            autoTitle(runProject, runChat);
        Meta m = meta(new File(new File(new File(projects, runProject), "chats"), runChat));
        if (!r.automation && !r.kind.equals("co"))
            palaceTurn(same ? messages : r.messages, runProject, m.title, runChat);
        if (!automationFinished(runProject, runChat, !problemText.isEmpty() && !STOPPED.equals(problemText),
                    STOPPED.equals(problemText) ? "Stopped" : problemText))
            alertUser(problemText.isEmpty() ? "Agent finished" : "Agent stopped", m.title, false, runProject, runChat,
                    notifyId(5, k));
        if (tab == HOME || tab == AGENT)
            render();
        if ((!queued.isEmpty() || !unsent.isEmpty()) && same)
            root.post(this::drainQueue);
        else if (!same && (!leftUnsent.isEmpty() || !leftQueued.isEmpty()))
            root.post(() -> continueAside(runProject, runChat, leftUnsent, leftQueued));
        else if (same && problemText.isEmpty() && ctxTokens > contextLimit() * 0.85 && pendingRun == null)
            root.post(() -> compact(true));
        else
            root.post(this::drainPending);
        onRunEndedForAutomations();
    }
    /**
     * Messages the user queued in a chat (or that its turn could not take) while it ran off screen: its next turn
     * starts there in the background, the rest stay queued on it.
     */
    void continueAside(String name, String chat, List<String> unsentLeft, List<String> queuedLeft) {
        if (runs.containsKey(key(name, chat)))
            return;
        if (project != null && project.root.getName().equals(name) && chatName.equals(chat)) {
            unsent.addAll(unsentLeft); // the user opened it meanwhile: it continues on screen
            queued.addAll(queuedLeft);
            render();
            drainQueue();
            return;
        }
        boolean fromUnsent = !unsentLeft.isEmpty();
        String next = fromUnsent ? unsentLeft.remove(0) : queuedLeft.remove(0);
        ChatRun r = canAside(name, chat, next) ? sendAside(name, chat, next, "", null, "", !fromUnsent, null) : null;
        if (r == null) { // can't run in the background (Co mode team, a command…): it is sent there when that chat is free
            FollowUps.add(this, name, chat, next);
            for (String s : unsentLeft) FollowUps.add(this, name, chat, s);
            for (String s : queuedLeft) FollowUps.add(this, name, chat, s);
            drainFollowUps();
            return;
        }
        r.unsent.addAll(unsentLeft);
        r.queued.addAll(queuedLeft);
        if (tab == HOME || tab == AGENT)
            render();
    }
    /** A run finished after this window was destroyed (the foreground service kept it going). */
    void detachedRun(ChatRun r, String problem) {
        try {
            if (STOPPED.equals(problem))
                rec(r, "note", "Stopped. You can continue this conversation.");
            else if (problem != null && !problem.isEmpty())
                rec(r, "error", problem.length() > 1200 ? problem.substring(0, 1200) + "…" : problem);
            saveRun(r);
        } catch (Exception ignored) {
        }
        clearRun(r.project, r.chat);
        endRun(r);
        boolean failed = problem != null && !problem.isEmpty() && !STOPPED.equals(problem);
        if (!automationFinished(r.project, r.chat, failed, failed ? problem : ""))
            alertUser("Agent finished", "Open the conversation to see the result.", false, r.project, r.chat,
                    notifyId(5, r.key));
    }

    String providerName() {
        if (settings.custom())
            return "OpenAI compatible";
        return engine.catalog.provider(settings.provider).name;
    }
    final Map<String, String> sessionKeys = new HashMap<>();
    final Map<String, Set<String>> enabled = new HashMap<>();
    String customModel = "", customUrl = "";
    static final String PROVIDERS = "providers.v1";
    /**
     * Connected providers survive restarts: their keys (encrypted with the phone's Keystore), the models loaded for
     * them and the custom endpoint. Written whenever one is connected, changed or disconnected.
     */
    void saveProviders() {
        try {
            JSONObject keys = new JSONObject(), models = new JSONObject();
            for (Map.Entry<String, String> e : sessionKeys.entrySet()) {
                String sealed = e.getValue().isEmpty() ? "" : Secrets.seal(e.getValue());
                if (sealed != null)
                    keys.put(e.getKey(), sealed);
            }
            for (Map.Entry<String, Set<String>> e : enabled.entrySet())
                models.put(e.getKey(), new JSONArray(e.getValue()));
            prefs.edit().putString(PROVIDERS, new JSONObject().put("keys", keys).put("models", models)
                                                      .put("customUrl", customUrl).put("customModel", customModel)
                                                      .toString()).apply();
        } catch (JSONException ignored) {
        }
    }
    void restoreProviders() {
        try {
            String raw = prefs.getString(PROVIDERS, "");
            if (raw.isEmpty())
                return;
            JSONObject o = new JSONObject(raw), keys = o.optJSONObject("keys"), models = o.optJSONObject("models");
            if (keys != null)
                for (Iterator<String> it = keys.keys(); it.hasNext();) {
                    String id = it.next(), sealed = keys.optString(id);
                    String secret = sealed.isEmpty() ? "" : Secrets.open(sealed);
                    if (secret != null)
                        sessionKeys.put(id, secret);
                }
            if (models != null)
                for (Iterator<String> it = models.keys(); it.hasNext();) {
                    String id = it.next();
                    JSONArray a = models.optJSONArray(id);
                    Set<String> set = new HashSet<>();
                    for (int i = 0; a != null && i < a.length(); i++) set.add(a.optString(i));
                    if (sessionKeys.containsKey(id))
                        enabled.put(id, set);
                }
            if (customUrl.isEmpty() && sessionKeys.containsKey("studio")) {
                customUrl = o.optString("customUrl", "");
                customModel = o.optString("customModel", "");
            }
            providerModels();
            if (settings.key.isEmpty())
                settings.key = sessionKeys.getOrDefault(settings.provider, "");
        } catch (JSONException ignored) {
        }
    }
    /** Puts the connected providers' models back in the catalog (it is rebuilt when the model list refreshes). */
    void providerModels() {
        for (Map.Entry<String, Set<String>> e : enabled.entrySet())
            for (String path : e.getValue())
                if (path.startsWith(e.getKey() + "/") && !engine.catalog.lookup.containsKey(path)) {
                    Catalog.Model m = engine.catalog.add(e.getKey(), path.substring(e.getKey().length() + 1));
                    m.query = path.toLowerCase(Locale.ROOT);
                }
    }
    boolean allowed(String id) {
        Catalog.Model m = engine.catalog.lookup.get(id);
        if (m == null && id.contains("/")
                && enabled.getOrDefault(id.substring(0, id.indexOf('/')), Collections.emptySet()).contains(id)) {
            providerModels(); // the model list was rebuilt since the provider was connected
            m = engine.catalog.lookup.get(id);
        }
        return m != null && m.chat() && !m.retired()
                && (m.available || enabled.getOrDefault(m.provider.id, Collections.emptySet()).contains(id));
    }
    void selectDefault() {
        for (Catalog.Model m : engine.catalog.all)
            if (m.free()) {
                useModel(m.provider.id, m.id, "", "");
                return;
            }
    }
    void enable(String provider, String secret, String preferred) {
        enable(provider, secret, preferred, null, null);
    }
    /** Loads a provider's models on a side thread. done runs before the result shows; failed gets the error text. */
    void enable(String provider, String secret, String preferred, Runnable done,
            java.util.function.Consumer<String> failed) {
        ArrayList<String> ids = new ArrayList<>();
        if (done == null)
            {}
        side.execute(() -> {
            String err = null;
            try {
                ids.addAll(engine.discover(provider, secret));
            } catch (Exception e) {
                err = message(e);
            }
            String error = err;
            runOnUiThread(() -> {
                if (isDestroyed())
                    return;
                if (error != null) {
                    if (failed != null) failed.accept(error);
                    else alert("Load models", error);
                    return;
                }
                if (done != null)
                    done.run();
                enabledDone(provider, secret, preferred, ids);
            });
        });
    }
    void enabledDone(String provider, String secret, String preferred, ArrayList<String> ids) {
        {
            sessionKeys.put(provider, secret);
            enabled.put(provider, new HashSet<>(ids));
            saveProviders();
            for (String path : ids)
                if (!engine.catalog.lookup.containsKey(path)) {
                    Catalog.Model m = engine.catalog.add(provider, path.substring(provider.length() + 1));
                    m.query = path.toLowerCase(Locale.ROOT);
                }
            if (!preferred.isEmpty() && allowed(provider + "/" + preferred))
                useModel(provider, preferred, "", secret);
            else {
                {}
                modelSheet();
            }
        }
    }
    static final int[] AVATAR = {0xff8ab4f8, 0xff81c995, 0xfffdd663, 0xfff28b82, 0xffc58af9, 0xff78d9ec, 0xfffcad70, 0xffff8bcb};
    /** Round letter badge for a provider, colour picked from its id. */
    View providerBadge(String id, String name, int side) {
        TextView v = strong(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT), side * .42f, 0xff0d0d10);
        v.setGravity(Gravity.CENTER);
        v.setIncludeFontPadding(false);
        int col = AVATAR[Math.abs(id.hashCode()) % AVATAR.length];
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(col);
        v.setBackground(g);
        return v;
    }
    int modelCount(String provider) {
        int n = 0;
        for (Catalog.Model m : engine.catalog.all)
            if (m.provider.id.equals(provider) && allowed(m.full))
                n++;
        return n;
    }
    /** Connect provider: searchable sheet with Connected, Popular and A to Z sections. */
    void providers() {
        hideIme();
        List<String> ids = new ArrayList<>();
        for (Catalog.Provider p : engine.catalog.providers.values())
            if (!p.key.isEmpty() && !p.id.equals("studio"))
                ids.add(p.id);
        Collections.sort(ids, (x, y) -> engine.catalog.provider(x).name.compareToIgnoreCase(engine.catalog.provider(y).name));
        List<String> popular = new ArrayList<>();
        for (String id : Arrays.asList("opencode", "openrouter", "anthropic", "openai", "google", "deepseek", "groq",
                     "mistral", "xai", "opencode-go"))
            if (ids.contains(id))
                popular.add(id);
        SheetDialog d = new SheetDialog();
        LinearLayout c = col();
        c.setPadding(dp(14), 0, dp(14), 0);
        LinearLayout head = row();
        head.setPadding(dp(6), 0, 0, 0);
        head.addView(title("Connect provider"), weight(0, 44));
        head.addView(iconButton("close", "Close", d::dismiss), lp(42, 44));
        c.addView(head);
        gap(c, 6);
        EditText search = input("Search " + ids.size() + " providers");
        search.setBackground(bg(0xff0f0f12, 22, LINE));
        search.setTextSize(14);
        pad(search, 16, 9);
        c.addView(search, lp(F, 42));
        gap(c, 8);
        ListView list = new ListView(this);
        list.setDivider(null);
        list.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        list.setVerticalScrollBarEnabled(false);
        list.setClipToPadding(false);
        list.setPadding(0, 0, 0, dp(12));
        c.addView(list, weight(F, 0));
        ArrayList<String> rows = new ArrayList<>(); // "#Header", "@custom" or a provider id
        BaseAdapter adapter = new BaseAdapter() {
            public int getCount() { return rows.size(); }
            public Object getItem(int i) { return rows.get(i); }
            public long getItemId(int i) { return i; }
            public int getViewTypeCount() { return 2; }
            public int getItemViewType(int i) { return rows.get(i).startsWith("#") ? 0 : 1; }
            public boolean isEnabled(int i) { return !rows.get(i).startsWith("#"); }
            public View getView(int i, View recycled, ViewGroup parent) {
                String r = rows.get(i);
                if (r.startsWith("#")) {
                    TextView h = caps(r.substring(1));
                    h.setPadding(dp(10), dp(i == 0 ? 6 : 16), 0, dp(6));
                    return h;
                }
                boolean custom = r.equals("@custom");
                String id = custom ? "studio" : r;
                String name = custom ? "Custom endpoint" : engine.catalog.provider(id).name;
                boolean on = sessionKeys.containsKey(id);
                LinearLayout h = row();
                h.setPadding(dp(10), 0, dp(10), 0);
                if (custom) {
                    FrameLayout fb = new FrameLayout(MainActivity.this);
                    GradientDrawable g = new GradientDrawable();
                    g.setShape(GradientDrawable.OVAL);
                    g.setColor(0xff1c1c20);
                    fb.setBackground(g);
                    View ic = ag("terminal", TEXT, 16);
                    fb.addView(ic, new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER));
                    h.addView(fb, lp(30, 30));
                } else
                    h.addView(providerBadge(id, name, 30), lp(30, 30));
                gap(h, 12);
                LinearLayout t = col();
                TextView n = label(name, ts(14), TEXT);
                oneLine(n);
                t.addView(n);
                TextView sub = label(custom ? "Any OpenAI-compatible server or local model"
                        : on ? modelCount(id) + " models ready" : id, ts(11.5f), on ? GREEN : DIM);
                oneLine(sub);
                t.addView(sub);
                h.addView(t, weight(0, W));
                gap(h, 8);
                if (on) {
                    TextView ok = strong("Connected", ts(11), GREEN);
                    pad(ok, 8, 3);
                    ok.setBackground(bg(0xff17271f, 10, 0));
                    h.addView(ok);
                } else {
                    View ch = ag("right", DIM, 18);
                    h.addView(ch, lp(18, 18));
                }
                press(h, 0, 14, 0, () -> {
                    d.dismiss();
                    if (custom)
                        configure("studio", customModel);
                    else
                        configure(id, "");
                });
                h.setMinimumHeight(dp(54));
                return h;
            }
        };
        list.setAdapter(adapter);
        Runnable update = () -> {
            String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            rows.clear();
            if (q.isEmpty()) {
                if (!sessionKeys.containsKey("studio"))
                    rows.add("@custom"); // always first: any OpenAI-compatible server
                List<String> conn = new ArrayList<>();
                for (String id : ids)
                    if (sessionKeys.containsKey(id))
                        conn.add(id);
                if (sessionKeys.containsKey("studio"))
                    conn.add(0, "@custom");
                if (!conn.isEmpty()) {
                    rows.add("#Connected");
                    rows.addAll(conn);
                }
                rows.add("#Popular");
                for (String id : popular)
                    if (!sessionKeys.containsKey(id))
                        rows.add(id);
                rows.add("#All providers");
                for (String id : ids)
                    if (!popular.contains(id) && !sessionKeys.containsKey(id))
                        rows.add(id);
            } else {
                if ("custom endpoint openai compatible local api url".contains(q) || q.startsWith("http"))
                    rows.add("@custom");
                for (String id : ids)
                    if (id.contains(q) || engine.catalog.provider(id).name.toLowerCase(Locale.ROOT).contains(q))
                        rows.add(id);
                if (rows.isEmpty())
                    rows.add("#No provider matches \u201c" + q + "\u201d");
            }
            adapter.notifyDataSetChanged();
            list.setSelection(0);
        };
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence x, int p, int n, int a) {}
            public void onTextChanged(CharSequence x, int p, int b, int n) {}
            public void afterTextChanged(Editable x) { update.run(); }
        });
        update.run();
        d.prepare(c, list, PANEL, (int) (screenHeight() * .8f));
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        d.show();
    }
    Set<String> hiddenModels() {
        return new HashSet<>(prefs.getStringSet("hiddenModels", new HashSet<String>()));
    }
    /** Manage: providers you use, and which models appear in the quick model menu. */
    void manageModels() {
        hideIme();
        SheetDialog d = new SheetDialog();
        LinearLayout c = col();
        c.setPadding(dp(14), 0, dp(14), 0);
        LinearLayout head = row();
        head.setPadding(dp(6), 0, 0, 0);
        head.addView(title("Manage models"), weight(0, 44));
        head.addView(iconButton("refresh", "Refresh model catalog", () -> {
            d.dismiss();
            sideJob("Refreshing OpenCode models", engine::refresh, () -> {
                addCustom();
                {}
                manageModels();
            });
        }), lp(42, 44));
        head.addView(iconButton("close", "Close", d::dismiss), lp(42, 44));
        c.addView(head);
        LinearLayout body = col();
        ScrollView sc = scroll(body);
        c.addView(sc, weight(F, 0));
        // Providers
        TextView ph = caps("Providers");
        ph.setPadding(dp(10), dp(6), 0, dp(6));
        body.addView(ph);
        LinearLayout pc = col();
        pc.setBackground(bg(0xff0f0f12, 16, LINE));
        List<String> used = new ArrayList<>();
        used.add("opencode");
        for (String k : sessionKeys.keySet())
            if (!used.contains(k))
                used.add(k);
        for (String id : used) {
            boolean custom = id.equals("studio");
            String name = custom ? "Custom endpoint" : engine.catalog.provider(id).name;
            LinearLayout r = row();
            r.setPadding(dp(12), 0, dp(10), 0);
            r.addView(providerBadge(id, name, 28), lp(28, 28));
            gap(r, 12);
            LinearLayout t = col();
            t.addView(label(name, ts(14), TEXT));
            int n = modelCount(id);
            t.addView(label(id.equals("opencode") && !sessionKeys.containsKey(id) ? n + " free models, no key needed"
                    : n + " models", ts(11.5f), MUTED));
            r.addView(t, weight(0, W));
            if (!id.equals("opencode") || sessionKeys.containsKey(id))
                r.addView(label("Edit", ts(12.5f), NAV));
            r.setMinimumHeight(dp(52));
            press(r, 0, 16, 0, () -> {
                d.dismiss();
                configure(id, custom ? customModel : "");
            });
            pc.addView(r);
            View dv = new View(this);
            dv.setBackgroundColor(LINE);
            pc.addView(dv, margin(F, 1, 52, 0, 0, 0));
        }
        LinearLayout add = row();
        add.setPadding(dp(12), 0, dp(10), 0);
        FrameLayout plus = new FrameLayout(this);
        plus.setBackground(bg(0xff1c1c20, 14, 0));
        plus.addView(ag("add", TEXT, 16), new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER));
        add.addView(plus, lp(28, 28));
        gap(add, 12);
        add.addView(label("Connect a provider", ts(14), ACCENT), weight(0, W));
        add.setMinimumHeight(dp(50));
        press(add, 0, 16, 0, () -> {
            d.dismiss();
            providers();
        });
        pc.addView(add);
        body.addView(pc, lp(F, W));
        // Models shown in the menu
        TextView mh = caps("Show in model menu");
        mh.setPadding(dp(10), dp(20), 0, dp(4));
        body.addView(mh);
        TextView hint = label("Turn off models you never use so the menu stays short.", ts(12), DIM);
        hint.setPadding(dp(10), 0, dp(10), dp(8));
        body.addView(hint);
        EditText search = input("Search models");
        search.setBackground(bg(0xff0f0f12, 22, LINE));
        search.setTextSize(14);
        pad(search, 16, 9);
        body.addView(search, lp(F, 42));
        gap(body, 8);
        LinearLayout mc = col();
        mc.setBackground(bg(0xff0f0f12, 16, LINE));
        body.addView(mc, margin(F, W, 0, 0, 0, 16));
        Set<String> hidden = hiddenModels();
        Runnable fill = () -> {
            mc.removeAllViews();
            String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            String lastProv = null;
            int shown = 0;
            for (Catalog.Model m : engine.catalog.all) {
                if (!allowed(m.full) || (!q.isEmpty() && !m.query.contains(q)))
                    continue;
                if (!m.provider.id.equals(lastProv)) {
                    lastProv = m.provider.id;
                    TextView g = label(m.provider.name, ts(11.5f), MUTED);
                    g.setPadding(dp(14), dp(shown == 0 ? 10 : 14), 0, dp(2));
                    mc.addView(g);
                }
                LinearLayout r = row();
                r.setPadding(dp(14), 0, dp(12), 0);
                LinearLayout t = col();
                TextView n = label(m.name, ts(13.5f), TEXT);
                oneLine(n);
                t.addView(n);
                if (m.free()) {
                    TextView fr = label("Free", ts(11), GREEN);
                    t.addView(fr);
                }
                r.addView(t, weight(0, W));
                boolean cur = m.full.equals(settings.id());
                View tg = toggle(cur || !hidden.contains(m.full), on -> {
                    if (on) hidden.remove(m.full); else hidden.add(m.full);
                    prefs.edit().putStringSet("hiddenModels", new HashSet<>(hidden)).apply();
                });
                if (cur) tg.setAlpha(.45f);
                tg.setEnabled(!cur);
                r.addView(tg);
                r.setMinimumHeight(dp(46));
                mc.addView(r);
                shown++;
                if (shown >= 400)
                    break;
            }
            if (shown == 0) {
                TextView e = label("No models match", ts(13), DIM);
                e.setPadding(dp(14), dp(14), 0, dp(14));
                mc.addView(e);
            }
        };
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence x, int p, int n, int a) {}
            public void onTextChanged(CharSequence x, int p, int b, int n) {}
            public void afterTextChanged(Editable x) { fill.run(); }
        });
        fill.run();
        d.prepare(c, sc, PANEL, (int) (screenHeight() * .85f));
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        d.show();
    }

    void modelPicker() {
        hideIme();
        SheetDialog d = new SheetDialog();
        LinearLayout c = col();
        c.setPadding(dp(14), 0, dp(14), dp(10));
        LinearLayout head = row();
        head.addView(title("Models"), weight(0, 44));
        head.addView(iconButton("history", "Refresh OpenCode catalog", () -> {
            d.dismiss();
            sideJob("Refreshing OpenCode models", engine::refresh, () -> {
                addCustom();
                {}
                modelPicker();
            });
        }), lp(42, 44));
        head.addView(iconButton("settings", "Configure provider", () -> {
            d.dismiss();
            providers();
        }), lp(42, 44));
        head.addView(iconButton("close", "Close", d::dismiss), lp(42, 44));
        c.addView(head);
        gap(c, 9);
        EditText search = input("Search models or providers");
        search.setBackground(bg(BG, 12, LINE));
        c.addView(search, lp(F, 47));
        gap(c, 12);
        LinearLayout filters = row();
        c.addView(filters, lp(F, 35));
        gap(c, 10);
        TextView summary = label("", 12, MUTED);
        c.addView(summary, margin(F, 23, 4, 0, 0, 5));
        line(c);
        ListView list = new ListView(this);
        list.setDivider(null);
        list.setFastScrollEnabled(true);
        list.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        c.addView(list, weight(F, 0));
        ArrayList<Catalog.Model> visible = new ArrayList<>();
        int[] filter = {0};
        String[] names = {"Available", "Free", "Connected"};
        BaseAdapter adapter = new BaseAdapter() {
            public int getCount() {
                return visible.size();
            }
            public Object getItem(int i) {
                return visible.get(i);
            }
            public long getItemId(int i) {
                return i;
            }
            public View getView(int i, View recycled, ViewGroup parent) {
                Catalog.Model m = visible.get(i);
                boolean selected = m.full.equals(settings.id());
                LinearLayout h = row();
                pad(h, 8, 7);
                LinearLayout info = col();
                TextView name = strong((selected ? "✓  " : "") + m.name, 14.5f,
                        selected              ? ACCENT
                                : m.retired() ? DIM
                                              : TEXT);
                oneLine(name);
                info.addView(name, lp(F, 23));
                TextView id = label(m.full, 12, MUTED);
                oneLine(id);
                info.addView(id, lp(F, 20));
                if (Privacy.trains(m)) { // from OpenCode's own privacy notes, refreshed automatically
                    TextView tr = label(Privacy.label() + "  \u24d8", 11.5f, YELLOW);
                    oneLine(tr);
                    press(tr, 0, 6, 0, () -> Privacy.show(MainActivity.this, m));
                    info.addView(tr, lp(W, 18));
                }
                h.addView(info, weight(0, W));
                gap(h, 5);
                TextView badge = strong(m.available ? m.badge() : "Connected", 11,
                        m.free()                           ? GREEN
                                : m.chat() && !m.retired() ? ACCENT
                                                           : MUTED);
                pad(badge, 7, 5);
                badge.setBackground(bg(m.free() ? 0xff20362e : LIGHT, 8, 0));
                h.addView(badge);
                press(h, selected ? 0xff21362f : 0, 12, 0, () -> {
                    if (m.retired() || !m.chat()) {
                        alert(m.name,
                                m.full + "\n\n"
                                        + (m.retired() ? "OpenCode marks this model as retired."
                                                       : "This " + m.kind
                                                                + (" model cannot be used in coding "
                                                                        + "chats.")));
                        return;
                    }
                    d.dismiss();
                    useModel(m.provider.id, m.id, m.provider.id.equals("studio") ? customUrl : "",
                            m.free() ? "" : sessionKeys.getOrDefault(m.provider.id, ""));
                });
                return h;
            }
        };
        list.setAdapter(adapter);
        Runnable update = () -> {
            String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            String[] words = query.split("\\s+");
            visible.clear();
        outer:
            for (Catalog.Model m : engine.catalog.all) {
                if (!allowed(m.full))
                    continue;
                if (filter[0] == 1 && !m.free())
                    continue;
                if (filter[0] == 2 && m.free())
                    continue;
                for (String word : words)
                    if (!m.query.contains(word))
                        continue outer;
                visible.add(m);
            }
            for (int i = 0; i < filters.getChildCount(); i++) {
                TextView chip = (TextView) filters.getChildAt(i);
                chip.setTextColor(i == filter[0] ? BG : MUTED);
                chip.setBackground(bg(i == filter[0] ? ACCENT : LIGHT, 10, 0));
            }
            summary.setText(visible.isEmpty()
                            ? "No matching models"
                            : String.format(Locale.US, "%,d %s  ·  available", visible.size(),
                                      visible.size() == 1 ? "model" : "models"));
            adapter.notifyDataSetChanged();
            list.setSelection(0);
        };
        for (int i = 0; i < names.length; i++) {
            int index = i;
            TextView t = strong(names[i], 12, MUTED);
            t.setGravity(Gravity.CENTER);
            t.setOnClickListener(v -> {
                filter[0] = index;
                update.run();
            });
            LinearLayout.LayoutParams p = weight(0, F);
            p.weight = i == 1 ? 1.55f : 1f;
            p.leftMargin = i == 0 ? 0 : dp(6);
            filters.addView(t, p);
        }
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int p, int c, int a) {}
            public void onTextChanged(CharSequence s, int p, int b, int c) {}
            public void afterTextChanged(Editable s) {
                update.run();
            }
        });
        update.run();
        d.prepare(c, list, PANEL, (int) (screenHeight() * .83f));
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        d.show();
    }
    void useModel(String provider, String id, String url, String key) {
        if (!(provider + "/" + id).equals(settings.id()))
            settings.effort = prefs.getString("effort/" + provider + "/" + id, "");
        settings.provider = provider;
        settings.model = id;
        settings.url = url;
        settings.key = key;
        prefs.edit().putString("providerID", provider).putString("model", id).putString("url", url).apply();
        if (tab == AGENT || tab == HOME)
            render();
        String lv = effortLabel(currentEffort());
        {}
        if (Onboarding.showing != null)
            Onboarding.showing.refresh();
    }
    void addCustom() {
        if (customModel.isEmpty())
            return;
        // the endpoint's own model list (fetched from /models) shows in the picker, plus the one typed by hand
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        ids.add(customModel);
        for (String x : prefs.getString("custom.models", "").split("\n"))
            if (!x.trim().isEmpty()) ids.add(x.trim());
        Set<String> paths = new LinkedHashSet<>();
        for (String id : ids) {
            String path = "studio/" + id;
            paths.add(path);
            if (!engine.catalog.lookup.containsKey(path)) {
                Catalog.Model m = engine.catalog.add("studio", id);
                m.query = path.toLowerCase(Locale.ROOT);
            }
        }
        enabled.put("studio", paths);
    }
    /** GET {base}/models of an OpenAI-compatible server: the model IDs it offers. */
    void fetchCustomModels(String base, String key, java.util.function.Consumer<List<String>> ok,
            java.util.function.Consumer<String> err) {
        new Thread(() -> {
            try {
                java.net.HttpURLConnection h = (java.net.HttpURLConnection) new java.net.URL(Engine.baseUrl(base) + "/models")
                        .openConnection();
                h.setConnectTimeout(8000);
                h.setReadTimeout(15000);
                h.setRequestProperty("Accept", "application/json");
                if (!key.isEmpty()) {
                    h.setRequestProperty("Authorization", "Bearer " + key);
                    h.setRequestProperty("x-api-key", key);
                }
                int code = h.getResponseCode();
                InputStream in = code < 400 ? h.getInputStream() : h.getErrorStream();
                String text = in == null ? "" : new String(readAll(in), "UTF-8");
                if (code >= 400) throw new Exception("HTTP " + code + (text.isEmpty() ? "" : ": " + text.substring(0, Math.min(200, text.length()))));
                JSONObject o = text.trim().startsWith("[") ? new JSONObject().put("data", new JSONArray(text)) : new JSONObject(text);
                JSONArray a = o.optJSONArray("data");
                if (a == null) a = o.optJSONArray("models");
                List<String> ids = new ArrayList<>();
                for (int i = 0; a != null && i < a.length(); i++) {
                    Object x = a.get(i);
                    String id = x instanceof JSONObject ? ((JSONObject) x).optString("id", ((JSONObject) x).optString("name")) : String.valueOf(x);
                    if (id.startsWith("models/")) id = id.substring(7);
                    if (!id.isEmpty() && !id.contains(" ")) ids.add(id);
                }
                Collections.sort(ids, String::compareToIgnoreCase);
                if (ids.isEmpty()) throw new Exception("The endpoint listed no models. Type the model ID instead.");
                runOnUiThread(() -> ok.accept(ids));
            } catch (Exception e) {
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                runOnUiThread(() -> err.accept(m));
            }
        }, "owl-models").start();
    }
    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        for (int n; (n = in.read(b)) > 0;) o.write(b, 0, n);
        in.close();
        return o.toByteArray();
    }
    void configure() {
        configure(settings.provider, settings.model);
    }
    /** Fetch the endpoint's models and let the user pick one into the Model ID field (typing by hand still works). */
    void pickCustom(EditText model, EditText url, EditText key, Runnable then) {
        String base = url.getText().toString().trim(), secret = key.getText().toString().trim();
        if (base.isEmpty()) {
            tip("Enter the base URL first");
            return;
        }
        fetchCustomModels(base, secret, ids -> {
            prefs.edit().putString("custom.models", String.join("\n", ids)).apply();
            choose("Models at " + Uri.parse(Engine.baseUrl(base)).getHost(), ids.toArray(new String[0]),
                    ids.indexOf(model.getText().toString().trim()), i -> {
                        model.setText(ids.get(i));
                        if (then != null) then.run();
                    });
        }, e -> alert("Couldn\u2019t load models", e + "\nYou can type the model ID yourself."));
    }
    void configure(String provider, String id) {
        boolean custom = provider.equals("studio");
        Catalog.Provider p = engine.catalog.provider(provider);
        boolean same = settings.provider.equals(provider);
        LinearLayout c = col();
        Dialog d = sheet(custom ? "OpenAI compatible" : p.name, c);
        EditText model = input("Model ID"), url = input("Base URL ending in /v1"), key = input("API key");
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        key.setText(sessionKeys.getOrDefault(provider, ""));
        model.setText(id);
        url.setText(custom ? customUrl : "");
        if (custom)
            c.addView(model, lp(F, 49));
        gap(c, 10);
        if (custom)
            c.addView(url, margin(F, 49, 0, 0, 0, 10));
        c.addView(key, lp(F, 49));
        gap(c, 12);
        String note = custom ? "Leave the key blank for a local server."
                : p.key.isEmpty()
                ? "This provider needs separate setup. It may require sign-in or a specific endpoint."
                : "Provider credential · " + p.key;
        c.addView(label(note + "\nSaved on this phone, encrypted.", 13, MUTED));
        gap(c, 16);
        if (sessionKeys.containsKey(provider))
            c.addView(button("Disconnect", false, () -> {
                sessionKeys.remove(provider);
                enabled.remove(provider);
                if (custom) {
                    customModel = "";
                    customUrl = "";
                }
                saveProviders();
                if (settings.provider.equals(provider))
                    selectDefault();
                d.dismiss();
                modelSheet();
            }));
        TextView[] loadBtn = {null};
        TextView lb = button(custom ? "Use model" : "Load models", true, () -> {
            String name = model.getText().toString().trim(), base = url.getText().toString().trim(),
                   secret = key.getText().toString().trim();
            if (!custom) {
                if (secret.isEmpty()) {
                    tip("Enter your provider key");
                    return;
                }
                if (loadBtn[0] != null) {
                    loadBtn[0].setText("Loading models\u2026");
                    loadBtn[0].setEnabled(false);
                    loadBtn[0].setAlpha(.6f);
                }
                enable(provider, secret, id, d::dismiss, err -> {
                    if (loadBtn[0] != null) {
                        loadBtn[0].setText("Load models");
                        loadBtn[0].setEnabled(true);
                        loadBtn[0].setAlpha(1f);
                    }
                    alert("Couldn\u2019t load models", err);
                });
                return;
            }
            if (name.isEmpty() && !base.isEmpty()) { // no model typed: take it from the endpoint's list
                pickCustom(model, url, key, () -> loadBtn[0].performClick());
                return;
            }
            if (name.isEmpty() || name.contains(" ") || name.startsWith("-") || name.contains("\n")) {
                tip("Enter the model ID");
                return;
            }
            if (custom)
                try {
                    URI u = new URI(base);
                    if (u.getHost() == null || u.getUserInfo() != null || u.getQuery() != null
                            || !("https".equals(u.getScheme())
                                    || ("http".equals(u.getScheme())
                                            && ("127.0.0.1".equals(u.getHost())
                                                    || "localhost".equals(u.getHost())))))
                        throw new Exception();
                } catch (Exception e) {
                    tip("Enter an HTTPS endpoint or a local http://127.0.0.1 address");
                    return;
                }
            d.dismiss();
            sessionKeys.put(provider, secret);
            customUrl = base;
            customModel = name;
            addCustom();
            saveProviders();
            useModel(provider, name, base, secret);
        });
        loadBtn[0] = lb;
        c.addView(lb, lp(F, 48));
        gap(c, 7);
        if (custom)
            c.addView(item("search", "Fetch models from endpoint", ACCENT, () -> pickCustom(model, url, key, null)));
        c.addView(item("search", "Available models", ACCENT, () -> {
            d.dismiss();
            modelSheet();
        }));
        if (!custom)
            c.addView(item("add", "Custom endpoint", ACCENT, () -> {
                d.dismiss();
                configure("studio", "");
            }));
        d.show();
    }

    // ------------------------------------------------------------------ menus & icons (shell-local)
    /** Plain action list sheet (no radios), rounded popup. */
    void menu(String title, String[] options, java.util.function.IntConsumer picked) {
        SheetDialog d = new SheetDialog();
        LinearLayout box = col();
        box.setPadding(0, 0, 0, dp(8));
        if (title != null) {
            TextView t = label(title, ts(13), muted());
            oneLine(t);
            pad(t, 20, 10);
            box.addView(t);
        }
        for (int i = 0; i < options.length; i++) {
            int index = i;
            boolean danger = options[i].equals("Delete");
            TextView r = label(options[i], ts(14.5f), danger ? RED : TEXT);
            pad(r, 20, 12);
            r.setOnClickListener(v -> {
                d.dismiss();
                picked.accept(index);
            });
            box.addView(r, lp(F, W));
        }
        ScrollView sc = scroll(box);
        d.prepare(sc, sc, 0xff1d1e22, 0);
        d.show();
    }

    /** Outline icons Ui.icon has no symbol for; falls back to Ui.icon. */
    View ag(String kind, int color, int side) {
        if (!kind.equals("sparkle") && !kind.equals("stopSquare") && Ui.SYMBOLS.containsKey(kind)) {
            View v = sym(Ui.SYMBOLS.get(kind), color, side); // the app's Lucide icon set first
            if (v != null)
                return v;
        }
        switch (kind) {
            case "file":
            case "terminal":
            case "check":
            case "close":
            case "right":
            case "code":
            case "copy":
                return icon(kind, color, side);
            default:
                break;
        }
        return new View(this) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            void trace(Canvas c, float... xy) {
                Path path = new Path();
                path.moveTo(xy[0], xy[1]);
                for (int i = 2; i < xy.length; i += 2) path.lineTo(xy[i], xy[i + 1]);
                c.drawPath(path, p);
            }
            @Override
            protected void onDraw(Canvas c) {
                float s = dp(side) / 24f;
                c.translate(getWidth() / 2f - s * 12, getHeight() / 2f - s * 12);
                c.scale(s, s);
                p.setStyle(Paint.Style.STROKE);
                p.setColor(color);
                p.setStrokeWidth(1.6f);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeJoin(Paint.Join.ROUND);
                switch (kind) {
                    case "search":
                        c.drawCircle(10, 10, 6.5f, p);
                        trace(c, 15, 15, 20.5f, 20.5f);
                        break;
                    case "gear": {
                        Path g = new Path();
                        for (int i = 0; i < 32; i++) {
                            double a = Math.PI * 2 * i / 32 - Math.PI / 32;
                            float r = (i / 2) % 2 == 0 ? 10.2f : 8f;
                            float x = 12 + (float) Math.cos(a) * r, y = 12 + (float) Math.sin(a) * r;
                            if (i == 0)
                                g.moveTo(x, y);
                            else
                                g.lineTo(x, y);
                        }
                        g.close();
                        c.drawPath(g, p);
                        c.drawCircle(12, 12, 3.2f, p);
                        break;
                    }
                    case "clock":
                        c.drawCircle(12, 12, 9, p);
                        trace(c, 12, 7, 12, 12, 15.5f, 14);
                        break;
                    case "grid":
                        c.drawRect(4, 4, 10, 10, p);
                        c.drawRect(14, 4, 20, 10, p);
                        c.drawRect(4, 14, 10, 20, p);
                        trace(c, 17, 13.5f, 17, 20.5f);
                        trace(c, 13.5f, 17, 20.5f, 17);
                        break;
                    case "folderOutline":
                        trace(c, 3, 18.5f, 3, 6, 4, 5, 9, 5, 11, 7, 20, 7, 21, 8, 21, 18.5f, 20, 19.5f, 4, 19.5f, 3, 18.5f);
                        break;
                    case "folderOpen":
                        trace(c, 3, 18.5f, 3, 6, 4, 5, 9, 5, 11, 7, 18, 7, 19, 8, 19, 10);
                        trace(c, 3, 18.5f, 6, 10.5f, 21.5f, 10.5f, 18.5f, 19.5f, 4, 19.5f, 3, 18.5f);
                        break;
                    case "folderPlus":
                        trace(c, 12, 19.5f, 4, 19.5f, 3, 18.5f, 3, 6, 4, 5, 9, 5, 11, 7, 20, 7, 21, 8, 21, 12);
                        trace(c, 18, 14.5f, 18, 21.5f);
                        trace(c, 14.5f, 18, 21.5f, 18);
                        break;
                    case "filter":
                        trace(c, 3, 7, 21, 7);
                        trace(c, 6, 12, 18, 12);
                        trace(c, 9.5f, 17, 14.5f, 17);
                        break;
                    case "plus":
                        trace(c, 5, 12, 19, 12);
                        trace(c, 12, 5, 12, 19);
                        break;
                    case "chevron":
                        trace(c, 6, 9, 12, 15, 18, 9);
                        break;
                    case "pin":
                        trace(c, 9, 3, 15, 3);
                        trace(c, 10, 3, 10, 9, 7, 13, 17, 13, 14, 9, 14, 3);
                        trace(c, 12, 13, 12, 21);
                        break;
                    case "dots":
                        p.setStyle(Paint.Style.FILL);
                        c.drawCircle(12, 5.5f, 1.6f, p);
                        c.drawCircle(12, 12, 1.6f, p);
                        c.drawCircle(12, 18.5f, 1.6f, p);
                        break;
                    case "overview":
                        c.drawRoundRect(4, 3, 20, 21, 2.5f, 2.5f, p);
                        trace(c, 8, 8, 16, 8);
                        trace(c, 8, 12, 16, 12);
                        trace(c, 8, 16, 13, 16);
                        break;
                    case "review":
                        c.drawRoundRect(5, 3, 19, 21, 2, 2, p);
                        trace(c, 12, 7, 12, 13);
                        trace(c, 9, 10, 15, 10);
                        trace(c, 9, 17, 15, 17);
                        break;
                    case "doc":
                        trace(c, 6, 3, 14, 3, 19, 8, 19, 21, 6, 21, 6, 3);
                        trace(c, 14, 3, 14, 8, 19, 8);
                        trace(c, 9, 13, 16, 13);
                        trace(c, 9, 17, 14, 17);
                        break;
                    case "book":
                        trace(c, 12, 6, 12, 20);
                        trace(c, 12, 6, 9, 4.5f, 3, 4.5f, 3, 18.5f, 9, 18.5f, 12, 20, 15, 18.5f, 21, 18.5f, 21, 4.5f, 15, 4.5f, 12, 6);
                        break;
                    case "lock":
                        c.drawRoundRect(5, 10.5f, 19, 21, 2.5f, 2.5f, p);
                        Path arc = new Path();
                        arc.moveTo(8, 10.5f);
                        arc.lineTo(8, 7.5f);
                        arc.cubicTo(8, 2.5f, 16, 2.5f, 16, 7.5f);
                        arc.lineTo(16, 10.5f);
                        c.drawPath(arc, p);
                        break;
                    case "mic":
                        c.drawRoundRect(9, 3, 15, 14.5f, 3, 3, p);
                        Path cup = new Path();
                        cup.moveTo(5.5f, 11);
                        cup.cubicTo(5.5f, 19.5f, 18.5f, 19.5f, 18.5f, 11);
                        c.drawPath(cup, p);
                        trace(c, 12, 17.5f, 12, 21);
                        break;
                    case "globe":
                        c.drawCircle(12, 12, 9, p);
                        c.drawOval(8, 3, 16, 21, p);
                        trace(c, 3, 12, 21, 12);
                        break;
                    case "thumbUp":
                        c.drawRoundRect(3, 10, 7, 20, 1, 1, p);
                        trace(c, 7, 10.5f, 11, 3.5f, 13, 4.5f, 12.5f, 9, 19, 9, 20.5f, 10.5f, 19, 18.5f, 17.5f, 20, 7, 20);
                        break;
                    case "thumbDown":
                        c.drawRoundRect(3, 4, 7, 14, 1, 1, p);
                        trace(c, 7, 13.5f, 11, 20.5f, 13, 19.5f, 12.5f, 15, 19, 15, 20.5f, 13.5f, 19, 5.5f, 17.5f, 4, 7, 4);
                        break;
                    case "arrowUp":
                        p.setStrokeWidth(2.4f);
                        trace(c, 12, 19, 12, 5);
                        trace(c, 6, 11, 12, 5, 18, 11);
                        break;
                    case "stopSquare":
                        p.setStyle(Paint.Style.FILL);
                        c.drawRoundRect(7, 7, 17, 17, 2, 2, p);
                        break;
                    case "sparkle": {
                        p.setStyle(Paint.Style.FILL);
                        p.setColor(0xffffffff);
                        p.setShader(new LinearGradient(3, 3, 21, 21,
                                new int[] {0xff4285f4, 0xff9b72cb, 0xffd96570, 0xfff4b400}, null, Shader.TileMode.CLAMP));
                        Path sp = new Path();
                        sp.moveTo(12, 2);
                        sp.quadTo(13, 11, 22, 12);
                        sp.quadTo(13, 13, 12, 22);
                        sp.quadTo(11, 13, 2, 12);
                        sp.quadTo(11, 11, 12, 2);
                        c.drawPath(sp, p);
                        p.setShader(null);
                        break;
                    }
                }
            }
        };
    }
}
