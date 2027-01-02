package dev.pocketcode.studio;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import org.json.*;

/**
 * Runs queued automations (AutomationQueue) with no window, on one background thread owned by PocketService
 * (started with {@link PocketService#ACTION_RUN}). Android 15+ blocks most background activity starts, so an alarm
 * that fires while the app is off screen starts the foreground service instead and the run happens here.
 *
 * <p>One entry at a time: the same Engine path as the app (Engine.start, then Engine.ask on the warm server), into
 * the conversation MainActivity.runPrompt would use (the automation's chat when "same" and it still exists, else a new
 * chat named after the automation, remembered on the automation). The "Automation · name" note, the prompt and the
 * reply (thoughts, tool steps, answer, artifacts, error) are written to the chat JSON in the format MainActivity.saveChat
 * writes; the chat is marked unread, the automation gets lastRun/lastStatus/lastEnded/lastSummary, a result
 * notification is posted (AutomationNotify) and only then is the queue entry removed.
 *
 * <p>Never runs while the window is on screen or busy: the app and this runner share one claim ({@link #claim}); the
 * window's drainAutomations waits while {@link #active}. A run is capped at 10 minutes.
 */
final class HeadlessRunner {
    static final long CAP = 10 * 60_000L;
    /** True from start() until the runner has finished (PocketService keeps the service while it is). */
    static volatile boolean active;
    /** The run in progress, for the service notification and the app's "busy in this project" check. */
    static volatile String runningProject = "", runningChat = "", title = "Automation",
            status = "Running in the background\u2026";

    private static final Object CLAIM = new Object();
    private static String owner; // "app" | "headless" | null
    private static volatile boolean kicked, halt;
    private static volatile String stopReason = "";
    private static volatile Engine engine;
    private static final Object CHAT_FILE = new Object();
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor();

    private HeadlessRunner() {}

    // ------------------------------------------------------------------ shared claim (app window vs headless)
    /** Takes the automation claim for {@code who} ("app" or "headless"); false while the other side holds it. */
    static boolean claim(String who) {
        synchronized (CLAIM) {
            if (owner == null || owner.equals(who)) {
                owner = who;
                return true;
            }
            return false;
        }
    }
    static void release(String who) {
        synchronized (CLAIM) {
            if (who.equals(owner))
                owner = null;
        }
    }
    /** A headless run is working in this project right now (its staging folder is in use). */
    static boolean busyIn(String project) {
        return active && project != null && !runningProject.isEmpty() && project.equals(runningProject);
    }

    // ------------------------------------------------------------------ lifecycle (called by PocketService)
    static void start(Context c) {
        Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        synchronized (PocketService.class) {
            if (active) {
                kicked = true; // a new entry while draining: look at the queue once more before stopping
                return;
            }
            active = true;
            kicked = false;
            halt = false;
            stopReason = "";
        }
        Thread t = new Thread(() -> {
            try {
                do {
                    try {
                        drain(app);
                    } catch (Throwable e) {
                        android.util.Log.w("Owlbit", "headless automation runner", e);
                    }
                } while (!finish(app));
            } finally {
                runningProject = runningChat = "";
            }
        }, "owl-headless");
        t.setDaemon(true);
        t.start();
    }
    /** Ends the runner (stopping the service unless the window uses it); false = a kick came in, drain again. */
    private static boolean finish(Context c) {
        synchronized (PocketService.class) {
            if (kicked && !halt) {
                kicked = false;
                return false;
            }
            active = false;
        }
        Engine e = engine;
        engine = null;
        if (e != null)
            e.close();
        PocketService.runnerDone(c);
        return true;
    }
    /** The notification's Stop: the current run stops (recorded as stopped) and the rest waits for the app. */
    static void stopRequested() {
        if (!active)
            return;
        halt = true;
        stopReason = "Stopped";
        Engine e = engine;
        if (e != null)
            e.cancel();
    }
    /** Android's foreground-service time limit (onTimeout): the current run fails, nothing more starts. */
    static void timedOut() {
        if (!active)
            return;
        halt = true;
        stopReason = "Android stopped the background run (time limit for background work reached)";
        Engine e = engine;
        if (e != null)
            e.cancel();
    }
    /** The service could not go foreground: fall back to the "Automation due — tap to run" notification. */
    static void couldNotStart(Context c) {
        try {
            JSONObject head = AutomationQueue.peek(c);
            if (head != null)
                AutomationReceiver.notifyDue(c, head.optString("id", ""), head.optLong("due", 0));
        } catch (Exception ignored) {
        }
    }

    private static boolean onScreen() {
        MainActivity a = MainActivity.live;
        return MainActivity.visible && a != null && a.resumed;
    }
    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    // ------------------------------------------------------------------ queue
    private static void drain(Context c) {
        if (Prefs.p == null)
            Prefs.p = c.getSharedPreferences("studio", Context.MODE_PRIVATE);
        long waitedSince = 0;
        while (!halt) {
            if (onScreen())
                return; // the window runs the rest (drainAutomations)
            JSONObject head = AutomationQueue.peek(c);
            if (head == null)
                return;
            MainActivity a = MainActivity.live;
            // the window's own chats keep running beside it: wait only for an engine job, the window's automation
            // (one at a time) or a run working in the same project (one staging folder)
            boolean appBusy = (a != null && a.busy) || MainActivity.appAutomations > 0
                    || MainActivity.stageBusy(projectOf(c, head));
            if (appBusy || !claim("headless")) {
                // the window (in the background) is still working: wait for it, at most 30 minutes
                long now = System.currentTimeMillis();
                if (waitedSince == 0)
                    waitedSince = now;
                if (now - waitedSince > 30 * 60_000L)
                    return;
                status = "Waiting for the current task\u2026";
                PocketService.update(c, null, status);
                sleep(3000);
                continue;
            }
            waitedSince = 0;
            try {
                if (!runOne(c, head))
                    return; // can't run headless: left in the queue for the app
            } catch (Exception ex) {
                giveUp(c, head, ex);
            } finally {
                runningProject = runningChat = "";
                release("headless");
            }
        }
    }

    /** The project an entry runs in (as runOne picks it). */
    private static String projectOf(Context c, JSONObject head) {
        JSONObject auto = AutomationStore.find(c, head.optString("id", ""));
        String pn = auto == null ? "" : auto.optString("project", "").trim();
        return pn.isEmpty() || !Project.valid(pn) ? MainActivity.SCRATCH : pn;
    }
    /** An entry that broke before it could run (bad chat name, unwritable files…): failed, never retried forever. */
    private static void giveUp(Context c, JSONObject head, Exception ex) {
        android.util.Log.w("Owlbit", "headless automation run failed", ex);
        String id = head.optString("id", "");
        long due = head.optLong("due", 0);
        String why = Ui.message(ex);
        String sum = why.length() > 120 ? why.substring(0, 119).trim() + "\u2026" : why;
        long ended = System.currentTimeMillis();
        JSONObject auto = AutomationStore.mutate(c, id, x -> x.put("lastStatus", "failed").put("lastEnded", ended)
                .put("lastSummary", sum));
        try {
            if (auto != null)
                AutomationNotify.post(c, id, auto.optString("project", ""), auto.optString("chat", ""),
                        auto.optString("name", "Automation"), sum.isEmpty() ? "The run failed." : sum, true);
        } catch (Exception ignored) {
        }
        AutomationQueue.remove(c, id, due);
    }

    /** Runs one queued entry; false when it can't run without the window (left queued, "tap to run" posted). */
    private static boolean runOne(Context c, JSONObject head) throws Exception {
        String id = head.optString("id", "");
        long due = head.optLong("due", 0);
        JSONObject auto = AutomationStore.find(c, id);
        String text = auto == null ? "" : auto.optString("prompt", "").trim();
        if (auto == null || text.isEmpty()) { // deleted or empty: drop it (like drainAutomationsNow)
            AutomationQueue.remove(c, id, due);
            return true;
        }
        String autoName = auto.optString("name", "Automation");
        File projects = new File(c.getFilesDir(), "projects");
        String pn = auto.optString("project", "").trim();
        String name = pn.isEmpty() || !Project.valid(pn) ? MainActivity.SCRATCH : pn;
        String wanted = "new".equals(auto.optString("runsIn", "same")) ? "" : auto.optString("chat", "");
        File chats = new File(new File(projects, name), "chats");
        boolean exists = !wanted.isEmpty() && new File(chats, wanted).isFile();
        JSONObject existing = exists ? readJson(Project.child(chats, wanted)) : null;
        if (exists && existing == null)
            exists = false; // unreadable: a new conversation, like a missing one
        // Co mode / slash commands that need the window (team runs, compaction) stay for the app
        if (MainActivity.coCommand(text) != null || text.equals("/compact")
                || (existing != null && existing.optBoolean("co", false))) {
            AutomationReceiver.notifyDue(c, id, due);
            halt = true;
            return false;
        }
        text = AutomationQueue.withContext(text, head); // e.g. the notification that triggered it
        Project.mkdir(chats);
        String chat = exists ? wanted : System.currentTimeMillis() + ".json";
        Project project = new Project(projects, name, chat);
        File file = Project.child(chats, chat);
        long startedAt = System.currentTimeMillis();
        String runHeader = AutomationRun.header(auto, auto.optLong("lastRun", 0)); // before this run stamps lastRun
        String fname = name, fchat = chat;
        AutomationStore.mutate(c, id, x -> x.put("lastRun", startedAt).put("project", fname).put("chat", fchat));
        AutomationReceiver.clearNotification(c, id);
        runningProject = name;
        runningChat = chat;
        title = autoName;
        status = "Running in the background\u2026";
        synchronized (PocketService.class) {
            if (!PocketService.appActive) {
                PocketService.title = "Automation \u00b7 " + autoName;
                PocketService.text = status;
                PocketService.openProject = name;
                PocketService.openChat = chat;
            }
        }
        PocketService.update(c, "Automation \u00b7 " + autoName, status);

        String note = "Automation \u00b7 " + autoName;
        if (head.optBoolean("late", false) && due > 0)
            note += " (late, was due " + new java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(due)) + ")";
        JSONArray before = existing == null ? new JSONArray() : existing.optJSONArray("messages");
        if (before == null)
            before = new JSONArray();
        String previous = existing == null ? "" : existing.optString("session", "");

        // ---- prompt (MainActivity.send)
        boolean readOnly = false;
        String body = text;
        if (body.startsWith("/plan")) {
            readOnly = true;
            body = body.substring(5).trim();
            if (body.isEmpty())
                body = "Research the project and write an implementation plan for the next step.";
        } else if (body.startsWith("/browser")) {
            body = "Use the built-in browser (browser_* tools) and websearch to work on the web as needed for this task.\n\n"
                    + body.substring(8).trim();
        }
        StringBuilder prompt = new StringBuilder();
        if (previous.isEmpty() && before.length() > 0) {
            String t = MainActivity.transcript(before);
            if (!t.isEmpty())
                prompt.append("Context from earlier in this conversation:\n").append(t).append("\n---\n\n");
        }
        prompt.append(runHeader).append(body); // engine only: the chat shows the plain prompt

        // note + prompt go into the conversation first (as runPrompt + send save them before the reply)
        JSONObject noteMsg = msg("note", note), userMsg = msg("user", text);
        String snapId = "";
        try {
            snapId = new History(project).snapshot("Before: " + firstLine(text), chat);
        } catch (Exception ignored) {
        }
        if (!snapId.isEmpty())
            userMsg.put("snap", snapId);
        List<JSONObject> added = new ArrayList<>();
        added.add(noteMsg);
        added.add(userMsg);
        writeChat(file, autoName, id, previous, 0, added, existing == null);
        added.clear();
        MainActivity.headlessWrote(name, chat); // an open window shows the prompt (and never saves over it)

        // ---- run
        File brain = Artifacts.brain(chats, chat);
        brain.mkdirs();
        Map<String, Long> artBefore = new HashMap<>();
        for (Artifacts.Item it : new Artifacts(null, brain).list()) artBefore.put(it.name, it.updated);
        Set<String> shownArtifacts = new HashSet<>();
        final String[] said = {""};
        Policy policy = new Policy(c);
        policy.override = existing == null ? "" : existing.optString("preset", "");
        String[] problem = {""};
        String[] session = {previous};
        long[] ctx = {0};
        boolean[] answered = {false}, compacted = {false};
        List<JSONObject> out = Collections.synchronizedList(new ArrayList<JSONObject>());
        List<String> refused = new ArrayList<>();
        Engine.Settings settings = null;
        try {
            Engine e = ensureEngine(c);
            settings = settings(e);
            Engine.Settings st = settings;
            if (project.pending()) // like submitText: sending again keeps the earlier agent edits
                project.accept();
            project.prepare();
            String stage = project.stage.getAbsolutePath(), stageAlias = stage.replace("/data/user/0/", "/data/data/");
            String brainPath = brain.getAbsolutePath(), brainAlias = brainPath.replace("/data/user/0/", "/data/data/");
            java.util.function.Function<String, String> redact = s -> {
                String clean = st.key.isEmpty() ? s : s.replace(st.key, "[hidden]");
                return clean.replace(stage + "/", "").replace(stageAlias + "/", "").replace(stage, ".").replace(stageAlias, ".");
            };
            java.util.function.Consumer<String> sink = line -> {
                try {
                    JSONObject event = new JSONObject(line);
                    String type = event.optString("type"), sid = event.optString("sessionID");
                    if (!sid.isEmpty())
                        session[0] = sid;
                    JSONObject part = event.optJSONObject("part");
                    if ("step_finish".equals(type)) {
                        policy.usage(event);
                        long used = MainActivity.contextOf(event);
                        if (used > 0)
                            ctx[0] = used;
                    }
                    if (type.contains("compact") || part != null && part.optString("type").contains("compact"))
                        compacted[0] = true;
                    if ("reasoning".equals(type) && part != null) {
                        String thought = redact.apply(part.optString("text")).trim();
                        JSONObject tm = part.optJSONObject("time");
                        long secs = tm == null ? 0 : Math.max(0, (tm.optLong("end") - tm.optLong("start")) / 1000);
                        if (!thought.isEmpty())
                            out.add(msg("thought", secs + "\n" + thought));
                    } else if ("text".equals(type) && part != null) {
                        String answer = redact.apply(part.optString("text")).trim();
                        if (!answer.isEmpty()) {
                            answered[0] = true;
                            out.add(msg("assistant", answer));
                        }
                    } else if ("tool_use".equals(type) && part != null) {
                        JSONObject state = part.optJSONObject("state");
                        String path = "", error = "", rawPath = "";
                        String tool = part.optString("tool");
                        if (state != null) {
                            JSONObject input = state.optJSONObject("input");
                            if (input != null) {
                                rawPath = input.optString("filePath", input.optString("path", ""));
                                path = input.optString("command", input.optString("path", input.optString("filePath",
                                        input.optString("pattern", input.optString("url", "")))));
                            }
                            error = state.optString("error");
                            if ("shell".equals(tool) || "bash".equals(tool)) {
                                String output = state.optString("output", "").trim();
                                if (output.length() > 1800)
                                    output = output.substring(0, 1800) + "\u2026";
                                if (!output.isEmpty())
                                    path += "\n" + output;
                            }
                        }
                        JSONObject smd = state == null ? null : state.optJSONObject("metadata");
                        String subSid = smd == null || smd.optJSONObject("metadata") == null ? ""
                                : smd.optJSONObject("metadata").optString("sessionID");
                        if ("subagent".equals(tool) && error.isEmpty() && !subSid.isEmpty()) {
                            // a background helper: the same card as in the app (this run waits for it to finish)
                            JSONObject in = state.optJSONObject("input");
                            JSONObject took = state.optJSONObject("time");
                            out.add(msg("subagent", new JSONObject().put("sid", subSid)
                                    .put("desc", redact.apply(in == null ? "Helper" : in.optString("description", "Helper")))
                                    .put("agent", in == null ? "" : in.optString("agent", ""))
                                    .put("dir", stage).put("status", "done")
                                    .put("t0", took == null ? 0 : took.optLong("start", 0)).toString()));
                            return;
                        }
                        String own = MainActivity.agentStatus(tool, state == null ? null : state.optJSONObject("input"));
                        if (own != null) {
                            said[0] = own;
                            PocketService.update(c, null, own);
                            return;
                        }
                        String desc = redact.apply(tool + "  " + path + (error.isEmpty() ? "" : "\n" + error));
                        JSONObject m = msg("tool", desc);
                        JSONObject took = state == null ? null : state.optJSONObject("time");
                        long t0 = took == null ? 0 : took.optLong("start", 0), t1 = took == null ? 0 : took.optLong("end", 0);
                        if (t0 > 0)
                            m.put("t0", t0).put("t1", t1);
                        out.add(m);
                        if (error.isEmpty() && state != null && tool.matches("owlbit_automation_(create|update)")) {
                            Matcher am = Pattern.compile("(?m)^(a\\d{9,})\\s").matcher(state.optString("output", ""));
                            if (am.find())
                                out.add(msg("automation", am.group(1)));
                        }
                        String brainFile = rawPath.startsWith(brainPath + "/") ? rawPath.substring(brainPath.length() + 1)
                                : rawPath.startsWith(brainAlias + "/") ? rawPath.substring(brainAlias.length() + 1) : "";
                        if (!brainFile.isEmpty()) {
                            Artifacts.Item it = new Artifacts(null, brain).find(brainFile);
                            if (it != null && shownArtifacts.add(it.name))
                                out.add(msg("artifact", it.name));
                        }
                        status = said[0].isEmpty() ? progressLine(tool, desc) : said[0];
                        PocketService.update(c, null, status);
                    } else if ("error".equals(type)) {
                        JSONObject err = event.optJSONObject("error");
                        long after = err == null ? 0 : err.optLong("retryAfterMs", 0);
                        if (after > 0)
                            Limits.remember(st.id(), System.currentTimeMillis() + after);
                        problem[0] = redact.apply(err == null ? event.optString("error", "Request failed")
                                                              : err.optString("message", err.toString()));
                    }
                } catch (JSONException ignored) {
                }
            };
            java.util.function.Predicate<JSONObject> asker = ev -> approve(ev, policy, brain, refused);
            long deadline = startedAt + CAP;
            ScheduledFuture<?> cap = TIMER.schedule(() -> {
                if (stopReason.isEmpty())
                    stopReason = "\u0001cap";
                Engine x = engine;
                if (x != null)
                    x.cancel();
            }, CAP, TimeUnit.MILLISECONDS);
            try {
                e.reset();
                if (!stopReason.isEmpty()) // Stop / time limit came in while the engine was starting
                    throw new java.io.IOException("Stopped");
                String askPrompt = prompt.toString(), askSession = previous;
                for (int attempt = 0;; attempt++) {
                    try {
                        e.ask(project, st, askPrompt, askSession, readOnly, policy, brain, asker, sink);
                    } catch (java.io.IOException io) {
                        if (e.isCancelled() || !CoMode.quota(Ui.message(io)) || attempt >= Engine.RETRY_WAITS.length)
                            throw io;
                        if (problem[0].isEmpty())
                            problem[0] = Ui.message(io);
                    }
                    if (attempt >= Engine.RETRY_WAITS.length || e.isCancelled() || !CoMode.quota(problem[0]))
                        break;
                    long at = Limits.resetAt(st.id());
                    if (at == 0 && Limits.free(st.provider, st.model))
                        at = Limits.probe(st.provider, st.model);
                    if (at - System.currentTimeMillis() > 150_000
                            || System.currentTimeMillis() + Engine.RETRY_WAITS[attempt] * 1000L > deadline - 30_000)
                        break;
                    status = "Usage limit \u00b7 retry " + (attempt + 1) + "/" + Engine.RETRY_WAITS.length;
                    PocketService.update(c, null, status);
                    for (int left = Engine.RETRY_WAITS[attempt]; left > 0 && !e.isCancelled(); left--) sleep(1000);
                    if (e.isCancelled())
                        throw new java.io.IOException("Stopped");
                    problem[0] = "";
                    if (session[0] != null && !session[0].isEmpty()) {
                        askSession = session[0];
                        askPrompt = "Your last turn stopped on the model's usage limit. Continue from where you "
                                + "stopped and finish what was asked.";
                    }
                }
                if (e.isCancelled()) // Stop / 10-minute cap / Android time limit
                    throw new java.io.IOException("Stopped");
                if (!answered[0] && problem[0].isEmpty())
                    problem[0] = "No reply. Check the provider and model settings.";
            } finally {
                cap.cancel(false);
            }
            if (readOnly)
                project.discard();
            else
                project.finish();
        } catch (Exception ex) {
            String why = stopReason;
            if ("\u0001cap".equals(why)) {
                problem[0] = "Stopped after 10 minutes (the limit for an automation run in the background).";
            } else if (!why.isEmpty())
                problem[0] = why.equals("Stopped") ? MainActivity.STOPPED : why;
            else if (problem[0].isEmpty())
                problem[0] = Ui.message(ex);
            try {
                if (readOnly)
                    project.discard();
                else if (project.stage.isDirectory())
                    project.finish(); // a stop or an error keeps the work done so far (reviewed under Changes)
            } catch (Exception ignored) {
            }
        }
        if (!halt) // the 10-minute cap ends this run only
            stopReason = "";

        // ---- result into the conversation (MainActivity.finishRun)
        String problemText = problem[0];
        boolean stopped = MainActivity.STOPPED.equals(problemText);
        boolean failed = !problemText.isEmpty() && !stopped;
        synchronized (out) {
            added.addAll(out);
        }
        if (!refused.isEmpty())
            added.add(msg("note", "Ran in the background, so nobody could approve: skipped " + String.join(", ", refused)
                    + ". Allow these in Settings \u203a Permissions, or run the automation with the app open."));
        if (compacted[0])
            added.add(msg("compact", "OpenCode compacted this session automatically to stay within the model's "
                    + "context window."));
        for (Artifacts.Item it : new Artifacts(null, brain).list()) {
            Long old = artBefore.get(it.name);
            if ((old == null || it.updated > old) && !shownArtifacts.contains(it.name))
                added.add(msg("artifact", it.name));
        }
        String nextSession = session[0] == null ? "" : session[0];
        if (stopped)
            added.add(msg("note", "Stopped. You can continue this conversation."));
        else if (failed) {
            String p = problemText.length() > 1200 ? problemText.substring(0, 1200) + "\u2026" : problemText;
            if (p.toLowerCase(Locale.ROOT).contains("session interrupted"))
                added.add(msg("note", "Turn stopped. You can continue this conversation."));
            else {
                added.add(msg("error", p));
                if (!CoMode.quota(p)) // after a usage limit the session stays, so Continue resumes it
                    nextSession = "";
            }
        } else if (settings != null)
            Limits.remember(settings.id(), 0);
        writeChat(file, autoName, id, nextSession, ctx[0], added, false);
        markUnread(c, name, chat);
        MainActivity.headlessWrote(name, chat);

        // ---- result on the automation + notification (MainActivity.automationFinished)
        String summary = "";
        if (failed || stopped)
            summary = stopped ? "Stopped" : problemText;
        else
            for (int i = added.size() - 1; i >= 0; i--) {
                JSONObject x = added.get(i);
                if ("assistant".equals(x.optString("role")) && !x.optString("text").trim().isEmpty()) {
                    summary = x.optString("text");
                    break;
                }
            }
        // watch: counts the run, stops it after maxRuns or a reply with [done]
        boolean watchStopped = AutomationRun.finished(c, id, failed || stopped ? "" : summary);
        summary = AutomationRun.stripDone(summary);
        summary = summary.replaceAll("\\s+", " ").trim();
        if (summary.length() > 120)
            summary = summary.substring(0, 119).trim() + "\u2026";
        boolean bad = failed || stopped;
        long ended = System.currentTimeMillis();
        String sum = watchStopped ? (summary.isEmpty() ? "Stopped watching" : summary + " \u00b7 stopped watching") : summary;
        AutomationStore.mutate(c, id, x -> x.put("lastStatus", bad ? "failed" : "ok").put("lastEnded", ended)
                .put("lastSummary", sum));
        String shown = !summary.isEmpty() ? summary : bad ? "The run failed. Open the conversation for details."
                                                          : "Finished. Open the conversation to see the result.";
        try {
            AutomationNotify.post(c, id, name, chat, autoName, shown, bad);
        } catch (Exception ignored) {
        }
        AutomationQueue.remove(c, id, due); // only now: the result is written
        return true;
    }

    /** Permission requests with nobody to ask: what the rules allow runs, everything that would ask is refused. */
    private static boolean approve(JSONObject ev, Policy policy, File brain, List<String> refused) {
        try {
            if ("form".equals(ev.optString("type"))) {
                JSONObject meta = ev.optJSONObject("metadata");
                String kind = meta == null ? "" : meta.optString("kind", "");
                JSONArray fields = ev.optJSONArray("fields");
                if (kind.startsWith("websearch") && fields != null
                        && policy.decide("websearch", "*", brain) == Policy.ALLOW) {
                    JSONObject auto = MainActivity.autoAnswer(fields);
                    if (auto != null) {
                        ev.put("answer", auto);
                        return true;
                    }
                }
                return false; // questions are skipped (the run continues)
            }
            String action = ev.optString("action");
            JSONArray items = ev.optJSONArray("resources");
            if (items == null || items.length() == 0)
                return false;
            StringBuilder t = new StringBuilder();
            for (int i = 0; i < items.length(); i++) t.append(items.optString(i)).append('\n');
            String details = t.toString().trim();
            if (details.isEmpty())
                return false;
            int d = policy.decide(action, details, brain);
            if (d == Policy.ALLOW)
                return true;
            if (d == Policy.ASK) {
                synchronized (refused) {
                    String what = action + " " + clip(firstLine(details), 60);
                    if (refused.size() < 6 && !refused.contains(what))
                        refused.add(what);
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ engine + settings
    /** The engine, started the way MainActivity.boot starts it (install + catalog, three tries). */
    private static Engine ensureEngine(Context c) throws Exception {
        Engine e = engine;
        if (e != null)
            return e;
        e = new Engine(c);
        engine = e;
        Toolbox.shims(c);
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (!stopReason.isEmpty())
                throw new java.io.IOException("Stopped");
            try {
                e.start();
                return e;
            } catch (Exception ex) {
                last = ex;
                sleep(1500L * (attempt + 1));
            }
        }
        engine = null;
        e.close();
        throw last;
    }
    /**
     * The model the app uses: the open window's settings (they hold this session's provider key), else the saved
     * choice; like boot() a saved model that can't run without a key falls back to the first free one.
     */
    private static Engine.Settings settings(Engine e) {
        Engine.Settings s = new Engine.Settings();
        MainActivity a = MainActivity.live;
        if (a != null) {
            s.provider = a.settings.provider;
            s.model = a.settings.model;
            s.url = a.settings.url;
            s.key = a.settings.key;
            s.effort = a.settings.effort;
            return s;
        }
        SharedPreferences p = Prefs.p;
        s.provider = p.getString("providerID", "opencode");
        s.model = p.getString("model", Engine.Settings.DEFAULT_MODEL);
        s.url = p.getString("url", "");
        s.effort = p.getString("effort/" + s.id(), "");
        if (!s.custom()) {
            Catalog.Model m = e.catalog.lookup.get(s.id());
            if (m == null || !m.chat() || m.retired() || !m.available)
                for (Catalog.Model x : e.catalog.all)
                    if (x.free()) {
                        s.provider = x.provider.id;
                        s.model = x.id;
                        s.url = "";
                        s.effort = p.getString("effort/" + s.id(), "");
                        break;
                    }
        }
        return s;
    }

    // ------------------------------------------------------------------ chat file (MainActivity.saveChat format)
    private static JSONObject msg(String role, String text) {
        try {
            return new JSONObject().put("role", role).put("text", text).put("t", System.currentTimeMillis());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
    private static JSONObject readJson(File f) {
        try {
            return new JSONObject(Project.text(f));
        } catch (Exception e) {
            return null;
        }
    }
    /**
     * Re-reads the chat file (the window may have changed it) and appends {@code add}; sets "automation", "session",
     * "ctx" (when known) and "prompted". A new chat gets the automation's name as its title.
     */
    private static void writeChat(File f, String title, String automation, String session, long ctx,
            List<JSONObject> add, boolean fresh) throws Exception {
        synchronized (CHAT_FILE) {
            JSONObject o = f.isFile() ? readJson(f) : null;
            if (o == null) {
                o = new JSONObject();
                o.put("title", title).put("pinned", false).put("preset", "").put("ctx", 0).put("messages", new JSONArray());
            } else if (fresh && o.optString("title", "").isEmpty())
                o.put("title", title);
            JSONArray messages = o.optJSONArray("messages");
            if (messages == null)
                messages = new JSONArray();
            for (JSONObject m : add) messages.put(m);
            o.put("messages", messages);
            o.put("automation", automation);
            o.put("session", session == null ? "" : session);
            if (ctx > 0)
                o.put("ctx", ctx);
            o.put("prompted", System.currentTimeMillis());
            Project.write(f, o.toString());
        }
    }
    /** Adds the chat to the stored unread set (the same "ag.unread" set the window keeps). */
    private static void markUnread(Context c, String project, String chat) {
        SharedPreferences p = AutomationReceiver.prefs(c);
        synchronized (CHAT_FILE) {
            Set<String> un = new HashSet<>(p.getStringSet("ag.unread", new HashSet<String>()));
            if (un.add(MainActivity.key(project, chat)))
                p.edit().putStringSet("ag.unread", un).commit();
        }
    }

    // ------------------------------------------------------------------ text helpers
    private static String firstLine(String s) {
        String t = s == null ? "" : s.trim();
        int nl = t.indexOf('\n');
        return nl < 0 ? t : t.substring(0, nl).trim();
    }
    private static String clip(String s, int n) {
        return s.length() > n ? s.substring(0, n - 1) + "\u2026" : s;
    }
    private static String progressLine(String tool, String desc) {
        String first = firstLine(desc);
        int sp = first.indexOf("  ");
        String what = clip(sp < 0 ? first : first.substring(sp + 2), 80);
        if (tool.equals("read"))
            return "Reading " + what;
        if (tool.equals("edit") || tool.equals("write"))
            return "Editing " + what;
        if (tool.equals("shell") || tool.equals("bash"))
            return "Running " + what;
        if (tool.startsWith("web"))
            return "Browsing " + what;
        return "Working \u00b7 " + what;
    }
}
