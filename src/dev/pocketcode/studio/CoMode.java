package dev.pocketcode.studio;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.*;
import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.*;

/**
 * Co mode (/co; /hive and /swarm are hidden aliases), built like a swarm of named agents on one shared board.
 *
 * The conversation's own agent becomes the coordinator: it does no technical work, it steers the team with the
 * owlbit_swarm_* tools (start, add a worker with a public brief, post, read the board, remove, switch a model).
 * Everything is event-driven: every member sleeps on the board without using tokens and wakes only when a post
 * @mentions it (@name, @group prefix, @all). Workers report to @verifier (when the coordinator added one), the
 * verifier sends ISSUES back to the author or reports to @coordinator, and the coordinator's replies are the chat's
 * messages, ending with its final answer after its done post. A native @monitor posts only when every member has
 * been quiet for a while before the work is done. The live view is {@link CoView}.
 */
final class CoMode implements CoView.Source {
    static final String MEMBER_RULES = "# Co mode member\n\n"
            + "You are one named member of a Co mode team: agents that split a task, work in parallel in the same "
            + "workspace and coordinate on ONE shared message board, led by @coordinator.\n\n"
            + "- The board is the file `{BOARD}`. Each post looks like `#N @from → @to … (HH:MM)` followed by the message.\n"
            + "- You never message anyone privately. Your FINAL reply of every turn is posted to the board as your post. "
            + "Start it with the @mentions of who acts next, then a short report: what you did, files changed, test "
            + "results, or one precise question. An @mention wakes that member and costs it a turn, so mention only "
            + "who must act on your post, never as a CC. Refer to earlier posts by number (`#4`) instead of repeating them.\n"
            + "- Finished work: if the team has a @verifier and you changed files, post `@verifier [done] …`; otherwise "
            + "`@coordinator [done] …` (or the member your brief names). If the verifier posts `ISSUES` to you, fix exactly "
            + "those and report to `@verifier` again. Mention `@coordinator` only for the final result, a blocker, a "
            + "decision, or when nobody else acts next. `@all` is for shared rules or interfaces, never for status. No "
            + "greetings, no acknowledgements; post results, not progress.\n"
            + "- Whatever you hand the user (a preview or service link, a file path, an answer) goes into your report "
            + "with the result, so the coordinator and the user find it on the board.\n"
            + "- Helpers: for a big part you own you may add helpers with `owlbit_swarm_add` (`as` = your name); they report "
            + "to you and you stay responsible for integrating their work. You can switch or remove only the helpers you "
            + "added; remove them before you post [done].\n"
            + "- Only do the work your brief says you own. Never edit files another member owns; ask on the board.\n"
            + "- End every report with one status line: `RESULT: DONE`, `RESULT: BLOCKED <what you need>` or "
            + "`RESULT: FAILED <why>`.\n"
            + "- Live status: your FIRST tool call of every turn is `owlbit_status` with what you are about to do in 3-8 "
            + "words of your own, in the user's language (e.g. `Checking the Web UI logs`). Call it again whenever your "
            + "step changes (not for every command). The user sees this line instead of raw commands.\n"
            + "- When you are done, end your turn. You sleep without using tokens and are woken when a post mentions you.\n"
            + "- Mid-turn posts: to ask a peer or share a finding WITHOUT ending your turn, call `owlbit_swarm_post` with "
            + "`as` = your name and the text starting with @mentions (or create `{OUTBOX}/<your-name>.<number>.md`, or run "
            + "`sh {POST} <your-name> \"@peer message\"`). It is posted at once; keep working. Posts that mention you while "
            + "you work arrive as new messages starting with `Board message`; a `Message from the user` is for you only "
            + "and takes priority. Never sleep or wait for a reply, and never post only to acknowledge, agree or confirm.\n"
            + "- Always pass `as` = your name to owlbit_swarm_* tools. `owlbit_swarm_board` reads posts you missed; "
            + "`owlbit_swarm_wait` (or simply ending your turn) puts you to sleep until a post names you.\n"
            + "- If you are woken and nothing on the board asks you to do or answer anything new, reply with exactly "
            + "`NOOP` and nothing else. It is not posted, and you go back to sleep.\n"
            + "- Be fast: do the minimum work that settles your part (a few targeted commands, no exhaustive scans), "
            + "then report. Keep posts under 15 lines. Do not write task.md, implementation_plan.md or walkthrough.md.\n\n"
            + "## Evidence, not guesses\n\n"
            + "- Work hands-on with your tools (shell commands, read, grep, glob, edit, tests) on THIS device and project. "
            + "Establish every fact you report by running a command or reading a file in this turn. Never answer from "
            + "memory, assumptions, or the environment/system description you were given; those are not evidence.\n"
            + "- Your report must include the evidence: each command you ran (or file and lines you read) with the key "
            + "output, trimmed. If a tool is denied or fails, say so and try another way to get the evidence.\n"
            + "- @verifier: check each report as soon as it arrives; do not wait for the others. Re-check independently "
            + "(re-run the key commands, read the diffs and changed files, run the tests, make sure no test was weakened) "
            + "and approve only what you confirmed yourself. Problems go to the author: `@<author> ISSUES: …` (exactly "
            + "what to fix or prove). When a part is right: `@coordinator VERIFIED @<author>: …` with your own evidence. "
            + "You report; you never fix files yourself.\n";

    /** The coordinator's rules: sent with its first turn on a board and again when the user writes. */
    static final String COORD_RULES = "# Co mode: you lead the team\n\n"
            + "The user typed /co, so this conversation now leads a team of named agents that share one numbered board. "
            + "Your job is to split the work, brief the members, judge what they post and keep the user informed. Do not "
            + "do the technical work yourself: no edits, no shell commands, no long investigation (a quick read-only look "
            + "to split the work is fine). A team always runs, however small the task.\n\n"
            + "Your tools (owlbit MCP): `owlbit_swarm_start` (board title), `owlbit_swarm_add` (a member and its public "
            + "brief), `owlbit_swarm_post` (a board post), `owlbit_swarm_board` (read posts; status=true for the roster), "
            + "`owlbit_swarm_status`, `owlbit_swarm_models`, `owlbit_swarm_model` (switch a waiting member, `all` or a "
            + "group to another model), `owlbit_swarm_remove` (permanent).\n\n"
            + "Setting up:\n"
            + "- Title the board first (2-5 words).\n"
            + "- Split the job into pieces that never edit the same file: one member per file, package, test suite or "
            + "question. Size the team by the genuinely independent pieces; one member is right for a small job. Names are "
            + "short and say what the member does (`parser`, `api-tests`).\n"
            + "- A brief is all a member gets, so make it complete: what it owns, what it must not touch, what finished "
            + "looks like, the evidence to post, and to post `@coordinator [done] …` (or `@verifier [done] …`) when finished.\n"
            + "- Several members doing the same kind of work: `n` copies (name-1 … name-n, all reached by @name), or "
            + "`tasks` for one copy per task. `fork` continues an existing member's conversation (useful for splitting "
            + "an investigation or replacing a removed member). When several authors edit or build at the same time, give "
            + "each `workspace` \"share\" (its own working copy; it lands its changes into the project folder before it "
            + "reports done); readers and the verifier keep the default \"inherit\".\n"
            + "- When files will change, add a verifier (name `verifier`, about one per 2-4 authors; more with `n`). It "
            + "reads the diffs, runs the checks and sends problems to the author, who fixes them; it never fixes things "
            + "itself. Pure read-only investigations can go without one.\n"
            + "- Members run on this conversation's model. Pick another model only when the user asks (ids from "
            + "owlbit_swarm_models).\n"
            + "- Then end your turn with a short reply to the user: one line per member (`@name` — what it owns). A native "
            + "@monitor watches for stalls; you never brief, assign or remove it.\n\n"
            + "Running it:\n"
            + "- You sleep without tokens and wake when a post names you (@coordinator, @all). Judge what arrived: accept "
            + "it, send it back with exactly what is missing, or pass it on to the member who acts next (by @name, citing "
            + "post numbers like #7 instead of copying them). Add or remove members as the work needs; a waiting member "
            + "costs nothing, so remove only those with nothing left to do.\n"
            + "- A `[stall]` post from @monitor means act now: read the posts it cites and get the next step moving.\n"
            + "- When the whole job is finished and checked, post one unaddressed line `[done] <summary>` with "
            + "owlbit_swarm_post (done=true), then reply to the user with the final answer: the answer itself first (1-3 "
            + "sentences), at most 5 short bullets, one line naming changed files. Evidence stays on the board. Use the "
            + "user's language and Markdown.\n"
            + "- Woken with nothing to tell the user yet: reply exactly NOOP (not shown).\n"
            + "- The user can write to you at any time; their message comes with the team's state right now. Check it "
            + "before you act, always answer them in your reply, and hand new or changed work to the right member on the "
            + "board instead of doing it yourself. Never redo what a member already did or is doing.\n"
            + "- Your replies go to the chat, never to the board; only owlbit_swarm_post posts.\n";

    static final String COORD_WAKE = "(You lead this Co mode team: judge the posts, move the work with owlbit_swarm_post "
            + "and the other owlbit_swarm_* tools. Whole job finished and checked: post `[done] <summary>` (done=true), "
            + "then give the user the final answer. Nothing for the user yet: reply exactly NOOP.)";

    static final class Entry {
        final String k, x;
        final long t;
        Entry(String k, String x) {
            this(k, x, System.currentTimeMillis());
        }
        Entry(String k, String x, long t) {
            this.k = k;
            this.x = x;
            this.t = t;
        }
    }
    static final class Member {
        final String name, role; // role: coordinator | worker | verifier | monitor
        /** status: thinking | tool | queued (Active) · waiting | paused | failed (Standing by) · killed (Retired) */
        String brief = "", status = "waiting", session = "", activity = "", error = "", model = "", modelSpec = "";
        /** What the member itself said it is doing (status tool) this turn; wins over tool names and text. */
        String said = "";
        /** This member's model (null: the conversation's model for the coordinator, the default for workers). */
        Engine.Settings cfg;
        int lastPost = 0, readUpTo = 0, turns = 0, steps = 0, briefPost = 0, groupIndex = 0, groupSize = 0;
        long tokens = 0, busyMs = 0, turnStart = 0, lastEvent = 0, failedAt = 0;
        boolean queued, started, killed, quotaPaused;
        /** Woken by every new post (swarm_wait mentions_only=false), not only posts that name it. */
        boolean wakeAny;
        /** Who added it (coordinator, or the worker whose helper it is), the member it was forked from. */
        String addedBy = "coordinator", forkOf = "";
        /** inherit (the project folder) | share | branch (its own working copy at {@link #cwd}). */
        String workspace = "inherit";
        File cwd;
        /** Why the next turn must first continue cut-off work (restart, usage limit, model switch), else "". */
        String nudge = "";
        /** Board posts delivered into this member's running turn (steering): they do not wake it again. */
        final Set<Integer> steeredPosts = new HashSet<>();
        final Map<String, Integer> steeredText = new HashMap<>();
        int steersThisTurn;
        /** Authors of the posts that woke this member's current turn: its reply does not wake them back. */
        final Set<String> wokenBy = new HashSet<>();
        /** Turns woken by peers since the coordinator or the user last woke it (no reply storms between peers). */
        int peerWakes, fixCycles;
        final List<Entry> log = new ArrayList<>();
        final AtomicReference<Process> proc = new AtomicReference<>();
        Member(String name, String role) {
            this.name = name;
            this.role = role;
        }
        boolean busy() {
            return queued || turnStart > 0;
        }
    }
    static final class Post {
        int n;
        String from, text;
        List<String> to = new ArrayList<>();
        /** Members this post was delivered to mid-turn (not persisted). */
        final Set<String> steered = new HashSet<>();
        long t;
        boolean done;
        /** Number of the request this post opens (older boards), else 0. */
        int task;
    }

    static volatile CoMode current;

    final MainActivity a;
    /** The engine this run's members use (its own, so stopping it stops only this run). */
    volatile Engine engine;
    /** This run's permission policy (its conversation's preset, whatever chat is on screen). */
    volatile Policy policy;
    final File dir, cwd;
    /** The latest request from the user on this board. */
    String task;
    final String chatKey, runProject, runChat;
    /** The conversation's model: the coordinator runs on it. */
    final Engine.Settings settings = new Engine.Settings();
    /** Default model for new workers and verifiers (the conversation's unless set in Plugins › Co mode). */
    Engine.Settings workerSettings, verifierSettings;
    String title = "Co mode", outcome = "", phase = "Working";
    final List<Member> members = new ArrayList<>();
    final List<Post> posts = new ArrayList<>();
    final ExecutorService pool;
    final Handler ui = new Handler(Looper.getMainLooper());
    final List<Runnable> listeners = new ArrayList<>();
    volatile boolean live = true, stopped;
    final long started = System.currentTimeMillis();
    long ended = 0;
    int totalTurns = 0, monitorPings = 0;
    volatile int donePost = 0;
    /** Last sign of life on the board (a post, a turn starting or ending, a tool call): the monitor's clock. */
    volatile long lastActivity = System.currentTimeMillis();
    final Object lock = new Object();
    /** User messages waiting for the coordinator's next turn (it was asleep or its turn missed them). */
    final List<String> pendingUser = new ArrayList<>();
    /** Every request this board worked on, oldest first ({n, task, startedPost, outcome}); the last is current. */
    final List<JSONObject> tasks = new ArrayList<>();
    int taskStart = 0;
    /** Session of the conversation the coordinator continues (its own agent), set by the app before the run. */
    volatile String chatSession = "";
    static final int MAX_STEERS_PER_TURN = 8, PEER_WAKES = 3, MAX_FIX_CYCLES = 3, MAX_TURNS = 80, MAX_MEMBERS = 16;
    static final long QUIET_MS = 180_000;
    volatile boolean closing;
    String savedOutcome = "";
    long lastSaveMs;
    JSONArray modelsCache;

    CoMode(MainActivity a, File dir, File cwd, String task, String chatKey, String runProject, String runChat) {
        this.a = a;
        this.engine = a.engine;
        this.policy = a.policy;
        this.dir = dir;
        this.cwd = cwd;
        this.task = task;
        this.chatKey = chatKey;
        this.runProject = runProject;
        this.runChat = runChat;
        settings.provider = a.settings.provider;
        settings.model = a.settings.model;
        settings.url = a.settings.url;
        settings.key = a.settings.key;
        settings.effort = a.settings.effort;
        useMemberModels(Prefs.str(Prefs.CO_MODEL, ""), Prefs.str(Prefs.CO_VERIFIER_MODEL, ""));
        pool = Executors.newFixedThreadPool(parallelCap(a) + 1); // + the coordinator
        Member c = new Member("coordinator", "coordinator");
        c.model = a.modelName();
        c.brief = "Splits the task, briefs the workers, judges what comes back and reports to you.";
        members.add(c);
        Member mon = new Member("monitor", "monitor");
        mon.brief = "Stays asleep while the team makes progress; posts only when every member has gone quiet.";
        mon.model = "native";
        members.add(mon);
        try {
            tasks.add(new JSONObject().put("n", 1).put("task", task).put("startedPost", 1).put("outcome", ""));
        } catch (JSONException ignored) {
        }
    }
    /** Default worker and verifier models from Plugins › Co mode ("" = the conversation's model). */
    void useMemberModels(String workerSpec, String verifierSpec) {
        workerSettings = CoModels.resolve(a, workerSpec);
        verifierSettings = verifierSpec == null || verifierSpec.isEmpty() ? CoModels.copy(workerSettings)
                                                                          : CoModels.resolve(a, verifierSpec);
    }
    Engine.Settings settingsFor(Member m) {
        if (m.cfg != null)
            return m.cfg;
        if (m.role.equals("worker"))
            return workerSettings;
        if (m.role.equals("verifier"))
            return verifierSettings;
        return settings;
    }
    /** A model the user can pick, by id (provider/model) or name; null when there is none such. */
    Engine.Settings resolveModel(String want) {
        if (want == null || want.trim().isEmpty() || a.engine == null)
            return null;
        String w = want.trim();
        Catalog.Model hit = null;
        try {
            hit = a.engine.catalog.lookup.get(CoModels.specId(w));
            if (hit == null)
                for (Catalog.Model x : a.engine.catalog.all)
                    if (x.full.equalsIgnoreCase(w) || x.name.equalsIgnoreCase(w) || x.id.equalsIgnoreCase(w)) {
                        hit = x;
                        break;
                    }
        } catch (Exception ignored) {
        }
        if (hit == null || !a.allowed(hit.full))
            return null;
        String lvl = w.contains("#") ? w.substring(w.indexOf('#')) : "";
        return CoModels.resolve(a, hit.full + lvl);
    }
    /** Internal safety cap on simultaneous OpenCode turns, from device RAM and cores (not user-facing). */
    static int parallelCap(Context c) {
        int cap = 2;
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            long gb = mi.totalMem / (1024L * 1024 * 1024);
            cap = (int) Math.max(1, Math.min(6, gb / 2));
            cap = Math.min(cap, Math.max(2, Runtime.getRuntime().availableProcessors() - 2));
            if (am.isLowRamDevice())
                cap = 1;
        } catch (Exception ignored) {
        }
        return Math.max(1, cap);
    }
    /** The conversation's own folder (instructions, uploads): the coordinator is that conversation's agent. */
    File chatBrain() {
        return Artifacts.brain(dir.getParentFile(), runChat);
    }

    // ------------------------------------------------------------------ the main chat
    /** The coordinator's reply that first lists a new team ends with the live view card, like a link under it. */
    volatile boolean cardAfterNext;
    void say(String text) {
        if (text == null || text.trim().isEmpty() || stopped)
            return;
        if (cardAfterNext && countWorkers() > 0) {
            cardAfterNext = false;
            a.coSayWithCard(runProject, runChat, text.trim(), dir.getName());
            return;
        }
        a.coSay(runProject, runChat, text.trim());
    }
    void touch() {
        lastActivity = System.currentTimeMillis();
    }

    // ------------------------------------------------------------------ lifecycle (runs on a worker thread)
    /** A new board: the coordinator's first turn sets up the team; then the board runs until done or quiet. */
    void runBlocking() throws Exception {
        Project.mkdir(dir);
        startOutbox();
        writeBoard();
        Member coord = member("coordinator");
        if (coord.session.isEmpty() && chatSession != null)
            coord.session = chatSession;
        phase = "Working";
        cardAfterNext = true;
        changed();
        schedule(coord);
        loop();
    }
    /** A new message in a conversation whose board has ended: the coordinator takes it as the user's message. */
    void continueBlocking() throws Exception {
        Project.mkdir(dir);
        startOutbox();
        writeBoard();
        save();
        changed();
        Member coord = member("coordinator");
        if (coord.session.isEmpty() && chatSession != null)
            coord.session = chatSession;
        synchronized (lock) {
            pendingUser.add(task);
        }
        schedule(coord);
        loop();
    }
    /**
     * Continues a run restored from state.json after the app process died. Members that were mid-turn are stopped
     * (not loaded): a post naming one revives it on its own session. The coordinator is told who was stopped, so it
     * can call on them; a team that was never set up gets the original request again (same session).
     */
    void resumeBlocking() throws Exception {
        startOutbox();
        Member coord = member("coordinator");
        if (coord.session.isEmpty() && chatSession != null)
            coord.session = chatSession;
        phase = "Working";
        changed();
        if (!coord.started || countWorkers() == 0) {
            coord.started = false;
            schedule(coord);
        } else {
            List<String> stoppedNames = new ArrayList<>();
            for (Member m : snapshot())
                if (m.status.equals("stopped") && !m.role.equals("coordinator"))
                    stoppedNames.add("@" + m.name);
            String note = "The app was restarted" + (coord.nudge.isEmpty() ? "" : " while you were working, so your "
                    + "last turn was cut off") + ". " + (stoppedNames.isEmpty() ? "No member was mid-turn."
                    : "These members were stopped mid-turn: " + String.join(", ", stoppedNames) + ". A post that names "
                            + "one revives it where it stopped; post to the ones whose work is still needed.");
            coord.nudge = note;
            schedule(coord);
        }
        loop();
    }
    /**
     * Watches the board until the coordinator's [done] post, the turn budget or a stop. The native @monitor ticks
     * every 3 minutes: it stays silent while anyone works; when every member waits and the work isn't done it posts
     * one [stall] note to whoever can move it, re-alerts only when something changed or after 3 more ticks, gives up
     * after 3 unanswered alerts, and goes dormant (the run ends; the team sleeps) after that or after 5 quiet ticks.
     */
    void loop() throws Exception {
        long lastSave = System.currentTimeMillis();
        touch();
        nextTick = System.currentTimeMillis() + QUIET_MS;
        while (!stopped) {
            Thread.sleep(500);
            if (engine.isCancelled()) {
                stop();
                break;
            }
            long now = System.currentTimeMillis();
            if (now - lastSave > 5000) {
                save();
                lastSave = now;
            }
            Member coord = member("coordinator");
            boolean busy = anyBusy();
            boolean waitingUser;
            synchronized (lock) {
                waitingUser = !pendingUser.isEmpty();
            }
            if (!busy && waitingUser && totalTurns < MAX_TURNS && !coord.killed) {
                schedule(coord); // a user message whose turn was not started yet
                continue;
            }
            if (!busy) {
                Thread.sleep(300); // let a just-finished turn post and wake the next member
                busy = anyBusy();
            }
            if (!busy) {
                if (donePost > 0) {
                    finish("done");
                    return;
                }
                if (totalTurns >= MAX_TURNS) {
                    say("The team used its turn budget, so I'm stopping here. The board has everything it found.");
                    finish("budget");
                    return;
                }
                if (coord.started && countWorkers() == 0) {
                    if (coord.status.equals("failed"))
                        say("The coordinator could not start: " + firstLine(coord.error));
                    finish("answered");
                    return;
                }
                if (coord.quotaPaused) {
                    finish("paused"); // nothing moves until the user writes again or switches the model
                    return;
                }
            }
            if (now >= nextTick) {
                nextTick = now + QUIET_MS;
                if (monitorTick(busy))
                    return;
            }
        }
        if (stopped)
            throw new java.io.IOException("Stopped");
    }
    long nextTick;
    int quietTicks, ticksSinceAlert, lastTickHead = -1, lastAlertPost;
    String lastAlertKey = "";
    /** One monitor tick; true when the monitor went dormant and the run ended. */
    boolean monitorTick(boolean busy) {
        int head;
        synchronized (lock) {
            head = posts.size();
        }
        boolean moved = head != lastTickHead;
        lastTickHead = head;
        if (busy) {
            quietTicks = 0;
            ticksSinceAlert++;
            return false;
        }
        if (moved) {
            quietTicks = 0;
            for (Post p : postsSince(lastAlertPost))
                if (!p.from.equals("monitor"))
                    monitorPings = 0; // someone answered: a new stall counts from zero
        } else
            quietTicks++;
        if (monitorPings >= 3 || quietTicks >= 5 && monitorPings == 0) {
            finish("idle");
            return true;
        }
        String[] d = diagnose();
        if (d[0].equals(lastAlertKey) && !moved && ticksSinceAlert < 3) {
            ticksSinceAlert++;
            return false;
        }
        Post p = post("monitor", d[1]);
        monitorPings++;
        ticksSinceAlert = 0;
        lastAlertKey = d[0];
        lastAlertPost = p.n;
        return false;
    }
    List<Post> postsSince(int n) {
        synchronized (lock) {
            return new ArrayList<>(posts.subList(Math.min(posts.size(), Math.max(0, n)), posts.size()));
        }
    }
    /** {key, post text}: who can move a stalled team, citing post numbers and since when everyone waits. */
    String[] diagnose() {
        String since = new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new Date(lastActivity));
        Member coord = member("coordinator");
        // a post that reached nobody (it named only members that are gone or never existed)
        for (Post p : postsSince(Math.max(0, lastAlertPost))) {
            if (p.from.equals("monitor") || p.to.isEmpty())
                continue;
            if (!mentionWarnings(p).isEmpty() && mentionWarnings(p).contains("nobody") && allUnknown(p))
                return new String[] {"orphan" + p.n, "@coordinator [stall] #" + p.n + " (from @" + p.from + ") was addressed "
                        + "to nobody on the team; everyone has been waiting since " + since + "."};
        }
        // a member that was called on but never answered
        for (Member x : snapshot()) {
            if (x.killed || x.role.equals("monitor") || x.role.equals("coordinator") || x.busy())
                continue;
            int n = firstUnread(x);
            if (n == 0)
                continue;
            String key = "unanswered:" + x.name + ":" + n;
            if (!key.equals(lastAlertKey))
                return new String[] {key, "@" + x.name + " [stall] #" + n + " is for you."};
            return new String[] {key + ":coord", "@coordinator [stall] @" + x.name + " hasn't answered #" + n
                    + (x.quotaPaused ? " (its model hit the usage limit; switch its model)" : x.status.equals("failed")
                            ? " (its last turn failed: " + firstLine(x.error) + ")" : "") + "; everyone has been waiting since "
                    + since + "."};
        }
        int cu = firstUnread(coord);
        if (cu > 0)
            return new String[] {"coord:" + cu, "@coordinator [stall] #" + cu + " and later posts are waiting for you; "
                    + "everyone has been waiting since " + since + "."};
        StringBuilder b = new StringBuilder("@coordinator [stall] Everyone has been waiting since " + since
                + " and the work isn't marked [done]. Latest posts:");
        for (Member x : snapshot())
            if (!x.killed && !x.role.equals("monitor") && !x.role.equals("coordinator"))
                b.append(" @").append(x.name).append(x.lastPost > 0 ? " #" + x.lastPost : " (none)").append(',');
        String t = b.toString().replaceAll(",$", ".");
        return new String[] {"idle:" + lastTickHead, t};
    }
    boolean allUnknown(Post p) {
        for (String t : p.to) {
            if (t.equals("all"))
                return false;
            for (Member m : snapshot())
                if (!m.killed && (m.name.equals(t) || groupOf(m.name).equals(t)))
                    return false;
        }
        return true;
    }
    /** The first post that calls on this member and that it has not read, else 0. */
    int firstUnread(Member x) {
        if (x == null)
            return 0;
        synchronized (lock) {
            for (Post p : posts)
                if (p.n > x.readUpTo && !p.from.equals(x.name) && !p.from.equals("monitor") && mentions(p, x)
                        && !x.steeredPosts.contains(p.n) && !(p.done && p.from.equals("coordinator")))
                    return p.n;
        }
        return 0;
    }
    boolean anyBusy() {
        synchronized (lock) {
            for (Member m : members)
                if (!m.killed && m.busy())
                    return true;
        }
        return false;
    }
    void finish(String result) {
        outcome = result;
        phase = "Done";
        try {
            tasks.get(tasks.size() - 1).put("outcome", result);
        } catch (JSONException ignored) {
        }
        end();
    }
    void end() {
        stopOutbox();
        live = false;
        ended = System.currentTimeMillis();
        synchronized (lock) {
            for (Member m : members) {
                Process p = m.proc.get();
                if (p != null)
                    engine.stop(p);
                if (m.status.equals("thinking") || m.status.equals("tool") || m.status.equals("queued"))
                    m.status = "waiting";
                m.queued = false;
            }
        }
        pool.shutdownNow();
        save();
        changed();
    }
    void stop() {
        if (!live && stopped)
            return;
        stopped = true;
        stopOutbox();
        outcome = "stopped";
        phase = "Stopped";
        synchronized (lock) {
            for (Member m : members) {
                Process p = m.proc.get();
                if (p != null)
                    engine.stop(p);
                if (!m.killed && !m.status.equals("failed"))
                    m.status = "waiting";
                m.queued = false;
            }
        }
        live = false;
        ended = System.currentTimeMillis();
        pool.shutdownNow();
        save();
        changed();
    }

    static final Pattern RESULT_DONE = Pattern.compile("(?im)^\\W*RESULT\\W*:?\\s*DONE\\b|\\[done\\]");
    static final Pattern ISSUES = Pattern.compile("\\bISSUES\\b");
    /** A worker's finished-work report (RESULT: DONE or [done]). */
    static boolean isReport(String text) {
        return RESULT_DONE.matcher(text).find();
    }
    /** "@name · Usage limit …" for a member paused on its usage limit, else "". */
    String retryLine() {
        for (Member m : snapshot())
            if (m.quotaPaused && !m.killed)
                return "@" + m.name + " · usage limit";
        return "";
    }
    /** An empty reply, or one that says only NOOP (nothing new to do): never posted or shown. */
    static boolean isNoop(String reply) {
        String r = reply == null ? "" : reply.trim().replaceAll("[`*_.\\s]", "");
        return r.isEmpty() || r.equalsIgnoreCase("noop");
    }
    static boolean quota(String e) {
        String low = e == null ? "" : e.toLowerCase(Locale.ROOT);
        return low.contains("quota") || low.contains("rate limit") || low.contains("429") || low.contains("insufficient")
                || low.contains("credit") || low.contains("usage limit");
    }
    static String kebab(String s) {
        return s.toLowerCase(Locale.ROOT).replace("@", "").replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
    }
    static boolean reserved(String n) {
        return n.isEmpty() || n.equals("coordinator") || n.equals("monitor") || n.equals("all") || n.equals("you");
    }
    int countWorkers() {
        int n = 0;
        for (Member m : snapshot())
            if ((m.role.equals("worker") || m.role.equals("verifier")) && !m.killed)
                n++;
        return n;
    }

    // ------------------------------------------------------------------ the team's tools (owlbit_swarm_*)
    /** The MCP tools of Co mode, served by {@link AppTools}. */
    static JSONArray tools() {
        JSONArray a = new JSONArray();
        String as = "\"as\":{\"type\":\"string\",\"description\":\"your member name; the coordinator leaves it out\"}";
        try {
            a.put(tool("swarm_start", "Co mode only (the user typed /co and you lead the team): set the board's short "
                            + "title (2-5 words). Coordinator only.",
                    "\"title\":{\"type\":\"string\"}", "title"));
            a.put(tool("swarm_status", "Co mode: every member with its state (working, waiting, stopped, killed), model, "
                            + "workspace, who added it, latest post and unread count.", as));
            a.put(tool("swarm_models", "Co mode: the models a member can be added on or switched to (ids and names).",
                    as + ",\"query\":{\"type\":\"string\",\"description\":\"filter by words\"},"
                            + "\"all\":{\"type\":\"boolean\",\"description\":\"every model, not only the first ones\"}"));
            a.put(tool("swarm_add", "Co mode: add a member with a clean context (or forked from a member's history). Its "
                            + "brief is posted publicly on the board from you and wakes it at once. The coordinator adds "
                            + "workers and the verifier (name `verifier`); a worker may add helpers for its own part, which "
                            + "report back to it.",
                    as + ",\"name\":{\"type\":\"string\",\"description\":\"lowercase, starts with a letter or digit, up "
                            + "to 24 of a-z 0-9 - _; base name for a group\"},"
                            + "\"brief\":{\"type\":\"string\",\"description\":\"everything it gets: what it owns, what it "
                            + "must not touch, what done looks like, the evidence to post, whom to report to\"},"
                            + "\"owns\":{\"type\":\"string\"},\"avoid\":{\"type\":\"string\"},\"done\":{\"type\":\"string\"},"
                            + "\"model\":{\"type\":\"string\",\"description\":\"optional model id or name from swarm_models; "
                            + "only when the user asked; default is your own model\"},"
                            + "\"n\":{\"type\":\"integer\",\"description\":\"optional: that many copies name-1 … name-n, "
                            + "all woken by @name\"},"
                            + "\"tasks\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"description\":\"optional: "
                            + "one copy per task (name-1 … name-k), each with the shared brief plus its own task\"},"
                            + "\"fork\":{\"type\":\"string\",\"description\":\"optional: a member name (or coordinator) whose "
                            + "conversation the new member continues from\"},"
                            + "\"workspace\":{\"type\":\"string\",\"enum\":[\"inherit\",\"share\",\"branch\"],\"description\":"
                            + "\"inherit (default): works in the project folder; share: its own working copy of it, for "
                            + "authors editing or building at the same time as others; branch: a fully separate copy\"}",
                    "name"));
            a.put(tool("swarm_model", "Co mode: move a waiting member (or `all`, or a group name) to another model from "
                            + "swarm_models. It keeps its conversation and resumes any unfinished work on the new model. "
                            + "The coordinator switches anyone; a worker only itself and the helpers it added.",
                    as + ",\"name\":{\"type\":\"string\"},\"model\":{\"type\":\"string\"}", "name", "model"));
            a.put(tool("swarm_remove", "Co mode: remove a member for good (its turn stops, its own working copy is "
                            + "deleted, it can't be revived; add a new one instead). Have it land its changes first. The "
                            + "coordinator removes anyone; a worker only the helpers it added. Helpers are not removed "
                            + "with the member that added them.",
                    as + ",\"name\":{\"type\":\"string\"}", "name"));
            a.put(tool("swarm_post", "Co mode: post on the team's board. @name, @group or @all mentions wake those "
                            + "members (a mention is a doorbell, never a CC). Finished work: `@<who> [done] …`. The "
                            + "coordinator's final post when the whole job is finished: `[done] <summary>`.",
                    as + ",\"text\":{\"type\":\"string\"},\"done\":{\"type\":\"boolean\",\"description\":\"coordinator: "
                            + "this is the final [done] post\"}",
                    "text"));
            a.put(tool("swarm_board", "Co mode: read the board. Without arguments: the posts you have not read (up to "
                            + "`limit`, default 20). `status` true returns the roster instead.",
                    as + ",\"since\":{\"type\":\"integer\",\"description\":\"posts after this number\"},"
                            + "\"limit\":{\"type\":\"integer\"},\"seqs\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"},"
                            + "\"description\":\"exactly these post numbers\"},\"status\":{\"type\":\"boolean\"}"));
            a.put(tool("swarm_wait", "Co mode: sleep on the board until a post wakes you (no tokens while asleep). "
                            + "Ending your turn does the same; call this last, after any post. `mentions_only` false "
                            + "wakes you on every new post, not only on posts that mention you, @your group or @all.",
                    as + ",\"mentions_only\":{\"type\":\"boolean\"}"));
        } catch (JSONException ignored) {
        }
        return a;
    }
    private static JSONObject tool(String name, String desc, String props, String... req) throws JSONException {
        JSONObject schema = new JSONObject("{\"type\":\"object\",\"properties\":{" + props + "}}");
        if (req.length > 0)
            schema.put("required", new JSONArray(Arrays.asList(req)));
        return new JSONObject().put("name", name).put("description", desc).put("inputSchema", schema);
    }
    static boolean isTool(String name) {
        return name.startsWith("swarm_") || name.startsWith("owlbit_swarm_");
    }
    static JSONObject call(String name, JSONObject in) {
        String n = name.replaceFirst("^owlbit_", "");
        CoMode co = current;
        if (co == null || !co.live || co.stopped)
            return WebAgent.error("No Co mode team is running in this conversation. The user starts one with /co.");
        try {
            return co.tool(n, in == null ? new JSONObject() : in);
        } catch (Exception e) {
            return WebAgent.error(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }
    static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,23}");
    JSONObject tool(String n, JSONObject in) {
        String as = in.optString("as", "coordinator").trim().toLowerCase(Locale.ROOT).replace("@", "");
        if (as.isEmpty())
            as = "coordinator";
        Member caller = member(as);
        if (caller == null || caller.killed || caller.role.equals("monitor"))
            return WebAgent.error("@" + as + " is not a member of this team.");
        boolean coordinator = caller.role.equals("coordinator");
        if (coordinator && caller.turnStart == 0)
            return WebAgent.error("No Co mode team is running in this conversation. The user starts one with /co.");
        switch (n) {
            case "swarm_post": {
                String text = in.optString("text", "").trim();
                if (text.isEmpty())
                    return WebAgent.error("text is empty");
                boolean done = coordinator && (in.optBoolean("done", false) || DONE_TAG.matcher(stripMentions(text)).find()
                        && stripMentions(text).equals(text));
                if (done)
                    closing = true; // the final post is for the record; it wakes nobody
                Post p = post(as, clip(text, 6000), true);
                if (done) {
                    p.done = true;
                    donePost = p.n;
                    save();
                    return WebAgent.text("Posted #" + p.n + ". Now give the user the final answer in your reply.");
                }
                String warn = mentionWarnings(p);
                return WebAgent.text("Posted #" + p.n + (p.to.isEmpty() ? "" : " \u2192 @" + String.join(" @", p.to)) + "."
                        + warn);
            }
            case "swarm_board": {
                if (in.optBoolean("status", false))
                    return WebAgent.text(roster(true));
                StringBuilder b = new StringBuilder();
                JSONArray seqs = in.optJSONArray("seqs");
                int last = 0;
                synchronized (lock) {
                    if (seqs != null) {
                        for (int i = 0; i < seqs.length(); i++) {
                            int s = seqs.optInt(i);
                            if (s >= 1 && s <= posts.size())
                                b.append(header(posts.get(s - 1))).append('\n').append(posts.get(s - 1).text).append("\n\n");
                        }
                    } else {
                        int since = in.has("since") ? Math.max(0, in.optInt("since")) : caller.readUpTo;
                        int limit = Math.max(1, Math.min(100, in.optInt("limit", 20)));
                        int count = 0;
                        for (Post p : posts) {
                            if (p.n <= since)
                                continue;
                            String one = header(p) + "\n" + p.text + "\n\n";
                            if (count >= limit || b.length() + one.length() > 10_000) {
                                b.append("(more after #").append(last).append(": read again with since=").append(last)
                                        .append(")\n");
                                break;
                            }
                            b.append(one);
                            last = p.n;
                            count++;
                        }
                        if (last > caller.readUpTo)
                            caller.readUpTo = last; // never past what was shown
                        if (b.length() == 0)
                            b.append(posts.isEmpty() ? "Nothing has been posted yet.\n" : "No new posts (latest is #"
                                    + posts.size() + ").\n");
                    }
                }
                return WebAgent.text(b.toString());
            }
            case "swarm_status":
                return WebAgent.text("Board \u201c" + title + "\u201d \u00b7 " + posts.size() + " posts\n" + roster(true));
            case "swarm_models":
                return WebAgent.text(modelList(in.optString("query", ""), in.optBoolean("all", false)));
            case "swarm_wait": {
                synchronized (lock) {
                    caller.wakeAny = in.has("mentions_only") && !in.optBoolean("mentions_only", true);
                }
                return WebAgent.text("End your turn now: you sleep on the board and wake on "
                        + (caller.wakeAny ? "any new post." : "a post that names you, @your group or @all."));
            }
            case "swarm_add":
                return add(caller, in);
            case "swarm_start": {
                if (!coordinator)
                    return WebAgent.error("Only @coordinator sets the title.");
                String t = in.optString("title", "").trim().replaceAll("\\s+", " ");
                if (!t.isEmpty())
                    title = clip(t, 60);
                writeBoard();
                save();
                changed();
                return WebAgent.text("Board \u201c" + title + "\u201d is ready.");
            }
            case "swarm_remove": {
                Member m = member(in.optString("name", "").trim().toLowerCase(Locale.ROOT).replace("@", ""));
                if (m == null || m.role.equals("coordinator") || m.role.equals("monitor"))
                    return WebAgent.error("No member @" + in.optString("name") + " to remove.");
                if (!coordinator && !as.equals(m.addedBy))
                    return WebAgent.error("You can remove only the helpers you added.");
                if (m.killed)
                    return WebAgent.text("@" + m.name + " was already removed.");
                kill(m);
                return WebAgent.text("Removed @" + m.name + ". It can't be revived." + (helpersOf(m.name).isEmpty() ? ""
                        : " Its helpers are still on the team: @" + String.join(" @", helpersOf(m.name)) + "."));
            }
            case "swarm_model": {
                String target = in.optString("name", "").trim().toLowerCase(Locale.ROOT).replace("@", "");
                Engine.Settings s = resolveModel(in.optString("model", ""));
                if (s == null)
                    return WebAgent.error("No model \u201c" + in.optString("model") + "\u201d can be picked. Use swarm_models.");
                List<Member> hit = new ArrayList<>();
                for (Member m : snapshot()) {
                    if (m.killed || m.role.equals("monitor") || m.role.equals("coordinator"))
                        continue;
                    boolean match = target.equals("all") || m.name.equals(target) || groupOf(m.name).equals(target);
                    if (match && (coordinator || m.name.equals(as) || as.equals(m.addedBy)))
                        hit.add(m);
                }
                if (hit.isEmpty())
                    return WebAgent.error(target.equals("coordinator") ? "The coordinator runs on the conversation's model; "
                            + "the user changes it in the app." : "No member you may switch matches @" + target + ".");
                List<String> done = new ArrayList<>(), busy = new ArrayList<>();
                for (Member m : hit) {
                    if (m.busy() && !m.name.equals(as)) {
                        busy.add("@" + m.name);
                        continue;
                    }
                    switchModel(m, s);
                    done.add("@" + m.name);
                }
                return WebAgent.text((done.isEmpty() ? "" : String.join(", ", done) + " now on " + CoModels.label(a, s)
                        + "; each keeps its conversation.") + (busy.isEmpty() ? "" : " Still working (switch once it "
                        + "waits): " + String.join(", ", busy) + "."));
            }
            default:
                return WebAgent.error("Unknown tool " + n);
        }
    }
    static final Pattern DONE_TAG = Pattern.compile("^\\s*\\[done\\]", Pattern.CASE_INSENSITIVE);
    /** Mentions of names that are not live members, so the poster learns its post woke nobody there. */
    String mentionWarnings(Post p) {
        List<String> bad = new ArrayList<>();
        for (String t : p.to) {
            if (t.equals("all"))
                continue;
            boolean live = false;
            for (Member m : snapshot())
                if (!m.killed && (m.name.equals(t) || groupOf(m.name).equals(t)))
                    live = true;
            if (!live)
                bad.add("@" + t);
        }
        return bad.isEmpty() ? "" : " Warning: " + String.join(", ", bad) + (bad.size() == 1 ? " is" : " are")
                + " not a live member; nobody was woken there.";
    }
    /** "fix" for fix-1 … fix-n, else "". */
    static String groupOf(String name) {
        int d = name.lastIndexOf('-');
        return d > 0 && name.substring(d + 1).matches("\\d+") ? name.substring(0, d) : "";
    }
    List<String> helpersOf(String name) {
        List<String> out = new ArrayList<>();
        for (Member m : snapshot())
            if (name.equals(m.addedBy) && !m.killed)
                out.add(m.name);
        return out;
    }
    String modelList(String q, boolean all) {
        StringBuilder b = new StringBuilder("Default: ").append(CoModels.label(a, workerSettings)).append(" (")
                .append(workerSettings.id()).append(")\n");
        int n = 0;
        String low = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        try {
            for (Catalog.Model x : a.engine.catalog.all) {
                if (!a.allowed(x.full) || (!low.isEmpty() && !(x.full + " " + x.name).toLowerCase(Locale.ROOT).contains(low)))
                    continue;
                if (!all && n >= 40) {
                    b.append("\u2026 more: pass all=true or a query\n");
                    break;
                }
                b.append(x.full).append("  ").append(x.name).append("  ").append(x.badge()).append('\n');
                n++;
            }
        } catch (Exception ignored) {
        }
        return n == 0 ? b + "(no match)" : b.toString().trim();
    }
    /** Models for the Members tab's model menu: [{id, name}], the same list the app's model picker allows. */
    JSONArray modelChoices() {
        JSONArray out = new JSONArray();
        try {
            for (Catalog.Model x : a.engine.catalog.all) {
                if (!a.allowed(x.full))
                    continue;
                out.put(new JSONObject().put("id", x.full).put("name", x.name));
                if (out.length() >= 200)
                    break;
            }
        } catch (Exception ignored) {
        }
        return out;
    }
    JSONObject add(Member caller, JSONObject in) {
        boolean coordinator = caller.role.equals("coordinator");
        String name = in.optString("name", "").trim().toLowerCase(Locale.ROOT).replace("@", "");
        if (!NAME.matcher(name).matches() || reserved(name) || name.startsWith("coordinator-"))
            return WebAgent.error("Name: lowercase, starting with a letter or digit, up to 24 of a-z 0-9 - _; all, you, "
                    + "monitor and coordinator are taken.");
        JSONArray tasksIn = in.optJSONArray("tasks");
        int count = tasksIn != null && tasksIn.length() > 0 ? tasksIn.length() : Math.max(0, in.optInt("n", in.optInt("count", 0)));
        if (count > 12)
            return WebAgent.error("At most 12 copies at once.");
        String brief = in.optString("brief", "").trim();
        if (brief.isEmpty()) {
            String owns = in.optString("owns", "").trim(), avoid = in.optString("avoid", "").trim(),
                   done = in.optString("done", "").trim();
            if (owns.isEmpty())
                return WebAgent.error("Give a `brief`: what it owns, what it must not touch, what done looks like.");
            brief = "You own: " + owns + "." + (avoid.isEmpty() ? "" : " Do not touch: " + avoid + ".")
                    + (done.isEmpty() ? "" : " Done when: " + done + ".");
        }
        if (!coordinator)
            brief += " Report back to @" + caller.name + ".";
        Engine.Settings s = null;
        String want = in.optString("model", "").trim();
        if (!want.isEmpty()) {
            s = resolveModel(want);
            if (s == null)
                return WebAgent.error("No model \u201c" + want + "\u201d can be picked. Use swarm_models, or leave model out.");
        } else if (!coordinator)
            s = CoModels.copy(settingsFor(caller)); // unset: the adder's own model
        String ws = in.optString("workspace", "inherit").trim().toLowerCase(Locale.ROOT);
        if (!ws.equals("share") && !ws.equals("branch"))
            ws = "inherit";
        String forkFrom = in.optString("fork", "").trim().toLowerCase(Locale.ROOT).replace("@", "");
        Member src = forkFrom.isEmpty() ? null : member(forkFrom);
        if (!forkFrom.isEmpty() && (src == null || src.session.isEmpty()))
            return WebAgent.error("@" + forkFrom + " has no conversation to fork from.");
        List<String> names = new ArrayList<>();
        if (count > 1 || tasksIn != null && tasksIn.length() > 0)
            for (int i = 1; i <= Math.max(1, count); i++) names.add(name + "-" + i);
        else
            names.add(name);
        boolean verifier = name.equals("verifier") || name.startsWith("verifier-") || name.startsWith("verifier_");
        for (String nm : names) {
            Member ex = member(nm);
            if (ex != null && ex.killed)
                return WebAgent.error("@" + nm + " was removed and can't be revived; pick a new name (e.g. " + nm + "-2).");
            if (ex != null && (ex.role.equals("monitor") || ex.role.equals("coordinator")))
                return WebAgent.error("Pick another name.");
            if (ex != null && !coordinator && !caller.name.equals(ex.addedBy))
                return WebAgent.error("@" + nm + " already exists; pick another name.");
        }
        if (snapshot().size() + names.size() > MAX_MEMBERS)
            return WebAgent.error("The team is at its size limit; remove a member that has nothing left to do first.");
        File base = caller.cwd != null ? caller.cwd : cwd;
        List<String> added = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            String nm = names.get(i);
            Member m = member(nm);
            boolean fresh = m == null;
            if (fresh) {
                m = new Member(nm, verifier ? "verifier" : "worker");
                m.addedBy = caller.name;
            }
            synchronized (lock) {
                m.brief = brief + (tasksIn != null && i < tasksIn.length() ? " Your task: " + tasksIn.optString(i) + "." : "");
                m.groupIndex = names.size() > 1 ? i + 1 : 0;
                m.groupSize = names.size() > 1 ? names.size() : 0;
                m.fixCycles = 0;
                m.peerWakes = 0;
                if (s != null) {
                    m.cfg = CoModels.copy(s);
                    m.modelSpec = CoModels.specOf(s);
                }
                m.model = CoModels.label(a, settingsFor(m));
                if (m.status.equals("failed") || m.status.equals("stopped")) {
                    m.status = "waiting";
                    m.error = "";
                }
            }
            if (fresh) {
                if (!ws.equals("inherit")) {
                    try {
                        m.cwd = workingCopy(base, nm);
                        m.workspace = ws;
                    } catch (Exception e) {
                        return WebAgent.error("Couldn't make a working copy for @" + nm + ": " + Ui.message(e));
                    }
                } else if (caller.cwd != null) { // a helper works where its worker works
                    m.cwd = caller.cwd;
                    m.workspace = caller.workspace;
                }
                if (src != null) {
                    String forked = Engine.forkSession(src.cwd != null ? src.cwd : cwd, src.session);
                    if (forked != null) {
                        m.session = forked;
                        m.forkOf = src.name;
                        m.started = false;
                    } else // no copy of the conversation: it starts from what the other member posted
                        m.brief += " Start from @" + src.name + "'s work so far (its posts on the board).";
                }
                synchronized (lock) {
                    members.add(m);
                }
            }
            added.add("@" + nm);
        }
        // the brief is public (everyone sees who owns what); it wakes only the new member(s), never @all
        List<Member> only = new ArrayList<>();
        for (String nm : names) only.add(member(nm));
        Post p = post(caller.name, "@" + name + " " + brief + (tasksIn != null && tasksIn.length() > 0
                ? "\n" + taskLines(name, tasksIn) : ""), true, only);
        synchronized (lock) {
            for (Member m : only) {
                m.briefPost = p.n;
                m.readUpTo = Math.max(m.readUpTo, p.n - 1); // its cursor starts at the board head
            }
        }
        save();
        Member first = member(names.get(0));
        return WebAgent.text("Added " + String.join(", ", added) + " (" + first.model
                + (first.workspace.equals("inherit") ? "" : ", own " + first.workspace + " working copy at "
                        + first.cwd.getAbsolutePath()) + (first.forkOf.isEmpty() ? "" : ", continuing @" + first.forkOf
                        + "'s conversation") + "). Brief posted as #" + p.n + "; " + (names.size() == 1 ? "it is" : "they are")
                + " working now. When you have added everyone, end your turn with the list of members for the user.");
    }
    static String taskLines(String name, JSONArray t) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < t.length(); i++) b.append("- @").append(name).append('-').append(i + 1).append(": ").append(t.optString(i)).append('\n');
        return b.toString().trim();
    }
    /**
     * A member's own copy of the project folder (staged, unstaged and untracked files alike), for share/branch
     * workspaces. At most 100,000 entries and 4 GiB; symlinks are not followed.
     */
    File workingCopy(File from, String name) throws java.io.IOException {
        File to = new File(new File(dir, "ws"), name);
        if (to.exists())
            Project.erase(to);
        Project.mkdir(to);
        long[] budget = {100_000, 4L << 30};
        copyTree(from.toPath(), to.toPath(), budget);
        return to;
    }
    static void copyTree(java.nio.file.Path src, java.nio.file.Path dst, long[] budget) throws java.io.IOException {
        try (java.nio.file.DirectoryStream<java.nio.file.Path> ds = java.nio.file.Files.newDirectoryStream(src)) {
            for (java.nio.file.Path p : ds) {
                if (java.nio.file.Files.isSymbolicLink(p))
                    continue;
                if (--budget[0] < 0)
                    throw new java.io.IOException("the folder has more than 100,000 entries");
                java.nio.file.Path t = dst.resolve(p.getFileName().toString());
                if (java.nio.file.Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    java.nio.file.Files.createDirectories(t);
                    copyTree(p, t, budget);
                } else {
                    budget[1] -= java.nio.file.Files.size(p);
                    if (budget[1] < 0)
                        throw new java.io.IOException("the folder is larger than 4 GiB");
                    java.nio.file.Files.copy(p, t, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }
    void kill(Member m) {
        synchronized (lock) {
            m.killed = true;
            m.queued = false;
            m.status = "killed";
            m.activity = "Removed";
        }
        Process p = m.proc.get();
        if (p != null)
            engine.stop(p);
        if (m.cwd != null && !m.workspace.equals("inherit") && m.cwd.getPath().startsWith(new File(dir, "ws").getPath())) {
            boolean used = false; // a helper may still work in it
            for (Member x : snapshot())
                if (x != m && !x.killed && m.cwd.equals(x.cwd))
                    used = true;
            if (!used)
                try {
                    Project.erase(m.cwd);
                } catch (Exception ignored) {
                }
        }
        save();
        changed();
    }
    void switchModel(Member m, Engine.Settings s) {
        boolean wake;
        synchronized (lock) {
            m.cfg = CoModels.copy(s);
            m.modelSpec = CoModels.specOf(s);
            m.model = CoModels.label(a, s);
            wake = m.quotaPaused || m.status.equals("failed") || m.status.equals("stopped");
            m.nudge = "Your model was switched to " + m.model + ". Continue any unfinished work from where you stopped "
                    + "(check what you already did first).";
            if (wake) {
                m.quotaPaused = false;
                m.status = "waiting";
                m.error = "";
                m.activity = "";
            }
        }
        save();
        changed();
        if (wake) // revived straight onto the new model
            schedule(m);
    }
    String roster(boolean full) {
        StringBuilder b = new StringBuilder("Members:\n");
        int head;
        synchronized (lock) {
            head = posts.size();
        }
        for (Member m : snapshot()) {
            if (m.role.equals("monitor") && !full)
                continue;
            b.append("- @").append(m.name).append(" (").append(m.role).append(m.addedBy.isEmpty() || m.addedBy.equals("coordinator")
                    ? "" : ", helper of @" + m.addedBy).append("): ").append(stateWord(m))
                    .append(m.model.isEmpty() ? "" : ", " + m.model)
                    .append(m.role.equals("monitor") ? "" : ", workspace " + m.workspace)
                    .append(m.lastPost > 0 ? ", latest post #" + m.lastPost : ", no posts yet")
                    .append(!m.role.equals("monitor") && head > m.readUpTo ? ", " + (head - m.readUpTo) + " unread" : "")
                    .append(m.error.isEmpty() ? "" : " (" + firstLine(m.error) + ")").append('\n');
        }
        return b.toString();
    }
    static String stateWord(Member m) {
        if (m.killed)
            return "killed";
        if (m.busy())
            return "working";
        if (m.status.equals("stopped"))
            return "stopped (a post naming it revives it)";
        if (m.quotaPaused)
            return "waiting, paused on its model's usage limit";
        if (m.status.equals("failed"))
            return "waiting, last turn failed";
        return "waiting";
    }

    // ------------------------------------------------------------------ board
    Post post(String from, String text) {
        return post(from, text, false);
    }
    Post post(String from, String text, boolean mid) {
        return post(from, text, mid, null);
    }
    /**
     * A board post; its @mentions wake sleeping members and steer into running turns. {@code only} (not null): wake
     * just these members (a new member's public brief).
     */
    Post post(String from, String text, boolean mid, List<Member> only) {
        Post p = new Post();
        p.from = from;
        p.text = text.trim();
        p.t = System.currentTimeMillis();
        Matcher mt = Pattern.compile("@([a-z0-9][a-z0-9-]*)").matcher(p.text.toLowerCase(Locale.ROOT));
        while (mt.find())
            if (!p.to.contains(mt.group(1)) && !mt.group(1).equals(from))
                p.to.add(mt.group(1));
        Member src = member(from);
        boolean peer = src != null && (src.role.equals("worker") || src.role.equals("verifier"));
        boolean report = src != null && src.role.equals("worker") && isReport(p.text);
        boolean issues = src != null && src.role.equals("verifier") && ISSUES.matcher(p.text).find();
        if (report && hasVerifier() && !mentionsRole(p, "verifier") && !p.to.contains("coordinator"))
            p.to.add("verifier");
        if (p.to.isEmpty())
            p.to.add(from.equals("coordinator") ? "all" : "coordinator");
        List<Member> wake = new ArrayList<>();
        boolean quiet = closing && from.equals("coordinator");
        synchronized (lock) {
            p.n = posts.size() + 1;
            posts.add(p);
            if (src != null) {
                src.lastPost = p.n;
                src.log.add(new Entry("post", p.text));
            }
            for (Member x : members) {
                if (quiet || x.name.equals(from) || x.role.equals("monitor") || x.killed || !mentions(p, x))
                    continue;
                if (only != null) {
                    if (only.contains(x))
                        wake.add(x);
                    continue;
                }
                if (peer && !x.role.equals("coordinator")) {
                    // the report pipeline always goes through: a report to the verifier, a helper's report to the
                    // member that added it, the verifier's ISSUES back to the author
                    boolean pipeline = report && x.role.equals("verifier") || x.name.equals(src.addedBy);
                    if (issues && x.role.equals("worker")) {
                        if (++x.fixCycles > MAX_FIX_CYCLES)
                            continue;
                        pipeline = true;
                    }
                    if (!pipeline) {
                        // no reply storms: peers wake a member only a few times until the coordinator or the user
                        // wakes it again (the post stays on the board and is read on its next turn; the monitor
                        // points at it if everyone goes quiet)
                        if (x.peerWakes >= PEER_WAKES)
                            continue;
                        x.peerWakes++;
                    }
                } else if (!peer)
                    x.peerWakes = 0;
                wake.add(x);
            }
        }
        if (!from.equals("monitor"))
            monitorPings = 0;
        touch();
        writeBoard();
        changed();
        deliverLive(p);
        if (System.currentTimeMillis() - lastSaveMs > 1500)
            save();
        if (!stopped)
            for (Member x : wake) schedule(x);
        return p;
    }
    boolean hasVerifier() {
        for (Member m : snapshot())
            if (m.role.equals("verifier") && !m.killed)
                return true;
        return false;
    }
    boolean mentionsRole(Post p, String role) {
        for (Member m : snapshot())
            if (m.role.equals(role) && mentions(p, m))
                return true;
        return false;
    }
    /**
     * Delivers a post at once to every mentioned member that is mid-turn, as a new message in its running OpenCode
     * session (steering). Never back to the author, at most MAX_STEERS_PER_TURN per turn.
     */
    void deliverLive(Post p) {
        if (stopped || (closing && p.from.equals("coordinator")))
            return;
        List<Member> targets = new ArrayList<>();
        synchronized (lock) {
            for (Member x : members)
                if (!x.name.equals(p.from) && !x.role.equals("monitor") && !x.killed && x.turnStart > 0
                        && x.proc.get() != null && mentions(p, x) && x.steersThisTurn < MAX_STEERS_PER_TURN)
                    targets.add(x);
        }
        for (Member x : targets) {
            String msg = "Board message #" + p.n + " from @" + p.from + ":\n" + p.text
                    + (x.role.equals("coordinator") ? "\n\n" + COORD_WAKE
                                                    : "\n\n(Take it into account and continue your work. Answer on the "
                                                            + "board only if it asks you something.)");
            synchronized (lock) {
                x.steersThisTurn++;
                x.steeredPosts.add(p.n);
                x.steeredText.put(msg, p.n);
            }
            if (Engine.steer(x.proc.get(), msg)) {
                p.steered.add(x.name);
                synchronized (lock) {
                    x.log.add(new Entry("prompt", clip(msg, 6000)));
                }
            } else
                synchronized (lock) {
                    x.steeredPosts.remove(p.n);
                    x.steeredText.remove(msg);
                }
        }
        if (!targets.isEmpty())
            changed();
    }
    /**
     * A message the user typed in the chat while the team works: it goes straight to the coordinator (this
     * conversation's agent), into its running turn or through a new turn if it sleeps. It is not a board post. The
     * coordinator answers it in the chat. False when the run is over (the app then sends it as the next message).
     */
    boolean userMessage(String text) {
        Member coord = member("coordinator");
        if (!live || stopped || coord == null || text == null || text.trim().isEmpty())
            return false;
        touch();
        monitorPings = 0;
        closing = false; // a new word from the user reopens the work, even after a [done] post
        donePost = 0;
        String t = text.trim();
        Process p;
        synchronized (lock) {
            p = coord.turnStart > 0 ? coord.proc.get() : null;
        }
        if (p != null) {
            String msg = userPrompt(t);
            synchronized (lock) {
                coord.steeredText.put(msg, -1);
                coord.log.add(new Entry("user", t));
            }
            if (Engine.steer(p, msg)) {
                changed();
                return true;
            }
            synchronized (lock) {
                coord.steeredText.remove(msg);
            }
        }
        synchronized (lock) {
            pendingUser.add(t);
            if (p == null)
                coord.log.add(new Entry("user", t));
            if (coord.quotaPaused) {
                coord.quotaPaused = false;
                coord.status = "waiting";
                coord.error = "";
            }
        }
        schedule(coord);
        changed();
        return true;
    }
    /**
     * What the coordinator gets with every message the user writes during a run (in its running turn or its next one):
     * the message(s), the team's state right now ({@link #digest()}) and how to treat a user message while members
     * work. Without the state the coordinator answered from memory and redid work a member had already done or was
     * doing; without the last rule it took a short "ok" as a request to start over.
     */
    String userPrompt(List<String> msgs) {
        StringBuilder b = new StringBuilder(msgs.size() == 1 ? "Message from the user" : "Messages from the user");
        b.append(" (in this conversation, not on the board):\n");
        for (String t : msgs) b.append(msgs.size() == 1 ? "" : "- ").append(t).append('\n');
        b.append('\n').append(digest()).append('\n').append(USER_RULES);
        return b.toString();
    }
    String userPrompt(String t) {
        return userPrompt(Collections.singletonList(t));
    }
    static final String USER_RULES = "How to handle it:\n"
            + "- Read the team state above first (owlbit_swarm_board for full posts). Answer the user in your reply (it is "
            + "shown in the chat; never NOOP for this).\n"
            + "- If a member already did what the message is about, or is doing it right now, do not do it again and do "
            + "not start it again: tell the user what that member did or is doing (its post number, link or result) and "
            + "let it finish.\n"
            + "- You coordinate; members do the work. Never do a member's work yourself (no commands, edits, builds, "
            + "opening or sharing previews). New or changed work goes to the member who owns it with owlbit_swarm_post, "
            + "or to a member you add.\n"
            + "- A short acknowledgement or approval with no new request means the user accepts the current result: do "
            + "not repeat or restart anything. Tell members still working on the accepted part that it is settled, close "
            + "the request when nothing is left (post `[done] <summary>` with done=true) and reply in one short line.\n"
            + "- Only a message that asks for something new or different becomes new work for the team.\n";

    /**
     * The team's state right now, for the coordinator: the current request, each member's live step or state, what it
     * was last asked and its latest report, and the links this conversation shares (owlbit_preview).
     */
    String digest() {
        StringBuilder b = new StringBuilder("Team state now (");
        b.append(new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new Date())).append("):\n");
        long now = System.currentTimeMillis();
        synchronized (lock) {
            int curStart = tasks.isEmpty() ? 0 : Math.max(0, tasks.get(tasks.size() - 1).optInt("startedPost", 1) - 1);
            b.append("- Current request").append(tasks.size() > 1 ? " (request " + tasks.size() + ")" : "").append(": ")
                    .append(clip(oneLineText(task.contains(NEW_REQUEST)
                            ? task.substring(task.lastIndexOf(NEW_REQUEST) + NEW_REQUEST.length()) : task), 300))
                    .append(posts.size() > curStart ? " · posts #" + (curStart + 1) + "–#" + posts.size() : " · no posts yet")
                    .append('\n');
            for (Member m : members) {
                if (m.role.equals("monitor") || m.killed)
                    continue;
                boolean coord = m.role.equals("coordinator");
                b.append("- ").append(coord ? "you (@coordinator)" : "@" + m.name).append(": ");
                if (m.turnStart > 0)
                    b.append("WORKING NOW").append(m.activity.isEmpty() || m.activity.equals("Thinking") ? ""
                            : " — " + clip(oneLineText(stripMentions(m.activity)), 120))
                            .append(" (").append(MainActivity.duration(now - m.turnStart)).append(")");
                else if (m.queued)
                    b.append("about to start a turn");
                else
                    b.append(stateWord(m));
                if (!coord) {
                    Post asked = null, report = null;
                    for (int i = posts.size() - 1; i >= 0 && (asked == null || report == null); i--) {
                        Post p = posts.get(i);
                        if (report == null && p.from.equals(m.name))
                            report = p;
                        if (asked == null && !p.from.equals(m.name) && addressed(p, m))
                            asked = p;
                    }
                    if (asked != null && (report == null || asked.n > report.n))
                        b.append("; asked in #").append(asked.n).append(" by @").append(asked.from).append(": ")
                                .append(clip(oneLineText(stripMentions(asked.text)), 140)).append(" — no report since");
                    if (report != null)
                        b.append("; latest report #").append(report.n).append(report.n <= curStart ? " (earlier request)" : "")
                                .append(": ").append(clip(oneLineText(stripMentions(report.text)), 300));
                } else if (m.lastPost > 0)
                    b.append("; your latest post #").append(m.lastPost);
                b.append('\n');
            }
            if (donePost > 0)
                b.append("- The request was closed in #").append(donePost).append(".\n");
        }
        List<String> links = Preview.linksOf(Services.chatOf(dir, cwd));
        if (!links.isEmpty()) {
            b.append("- Links shared in this conversation:\n");
            for (String l : links) b.append("  ").append(l).append('\n');
        }
        return b.toString();
    }
    /** The heading MainActivity.startCo puts before the request when it adds earlier conversation as context. */
    static final String NEW_REQUEST = "New request from the user:\n";
    /** The post names this member itself (or its group), not only @all. */
    static boolean addressed(Post p, Member x) {
        for (String t : p.to) {
            if (t.equals(x.name))
                return true;
            int dash = x.name.lastIndexOf('-');
            if (dash > 0 && x.name.substring(0, dash).equals(t) && x.name.substring(dash + 1).matches("\\d+"))
                return true;
        }
        return false;
    }
    static String oneLineText(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s*\n+\\s*", " / ");
    }
    /** A message from the user to one member only (its conversation in the live view), never posted on the board. */
    void direct(String name, String text) {
        Member m = member(name);
        if (m == null || text == null || text.trim().isEmpty() || !live || stopped || m.killed || m.role.equals("monitor"))
            return;
        if (m.role.equals("coordinator")) {
            if (userMessage(text))
                a.coRecord(runProject, runChat, "user", text.trim());
            return;
        }
        String t = text.trim();
        String msg = "Message from the user, to you only (not on the board):\n" + t + "\n\nAnswer in your reply (the "
                + "user reads it in your conversation; it is not posted). Post on the board with owlbit_swarm_post only "
                + "if the team must know.";
        touch();
        Process p;
        synchronized (lock) {
            m.log.add(new Entry("user", t));
            p = m.turnStart > 0 ? m.proc.get() : null;
        }
        if (p != null && Engine.steer(p, msg)) {
            changed();
            return;
        }
        synchronized (lock) {
            if (m.busy()) { // queued: it reads the message when its turn starts
                m.nudge = (m.nudge.isEmpty() ? "" : m.nudge + "\n\n") + msg;
                return;
            }
            m.queued = true;
            m.status = "queued";
            m.quotaPaused = false;
            m.error = "";
        }
        changed();
        try {
            pool.execute(() -> {
                synchronized (lock) {
                    m.queued = false;
                    if (stopped || m.killed)
                        return;
                }
                String reply = turn(m, msg);
                synchronized (lock) {
                    if (m.status.equals("thinking") || m.status.equals("tool"))
                        m.status = "waiting";
                    if (m.status.equals("waiting"))
                        m.activity = "";
                }
                changed();
                if (!stopped && !m.killed && m.error.isEmpty() && unread(m))
                    schedule(m);
            });
        } catch (RejectedExecutionException e) {
            m.queued = false;
        }
    }
    boolean mentions(Post p, Member x) {
        if (x.wakeAny && !p.from.equals(x.name) && !x.role.equals("monitor"))
            return true;
        for (String t : p.to) {
            if (t.equals(x.name))
                return true;
            if (t.equals("all") && !x.role.equals("monitor"))
                return true;
            int dash = x.name.lastIndexOf('-');
            if (dash > 0 && x.name.substring(0, dash).equals(t) && x.name.substring(dash + 1).matches("\\d+"))
                return true; // @fix wakes fix-1 … fix-4
        }
        return false;
    }
    boolean unread(Member x) {
        synchronized (lock) {
            if (x.role.equals("coordinator") && !pendingUser.isEmpty())
                return true;
            for (Post p : posts)
                if (p.n > x.readUpTo && !p.from.equals(x.name) && mentions(p, x) && !x.steeredPosts.contains(p.n)
                        && !(p.done && p.from.equals("coordinator")))
                    return true;
        }
        return false;
    }
    Post lastFrom(String name, int after) {
        synchronized (lock) {
            for (int i = posts.size() - 1; i >= after && i >= 0; i--)
                if (posts.get(i).from.equals(name))
                    return posts.get(i);
        }
        return null;
    }
    String header(Post p) {
        StringBuilder s = new StringBuilder("#").append(p.n).append(" @").append(p.from).append(" \u2192");
        for (String t : p.to) s.append(" @").append(t);
        return s.append(" (").append(new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new Date(p.t))).append(")")
                .toString();
    }
    String boardText(int from) {
        StringBuilder b = new StringBuilder("# Co mode board: ").append(title).append("\n\n");
        synchronized (lock) {
            b.append("Latest request from the user: ").append(task).append("\n\n");
            b.append("Members:\n");
            for (Member m : members)
                b.append("- @").append(m.name).append(" (").append(m.role).append(m.killed ? ", removed" : "").append(")")
                        .append(m.brief.isEmpty() ? "" : ": " + m.brief).append('\n');
            b.append('\n');
            for (Post p : posts)
                if (p.n > from)
                    b.append(header(p)).append('\n').append(p.text).append("\n\n");
        }
        return b.toString();
    }
    String boardSince(int n) {
        StringBuilder b = new StringBuilder();
        synchronized (lock) {
            for (Post p : posts)
                if (p.n > n)
                    b.append(header(p)).append('\n').append(p.text).append("\n\n");
        }
        return b.length() == 0 ? "(no new posts)\n" : b.toString();
    }
    void writeBoard() {
        try {
            Project.write(new File(dir, "board.md"), boardText(0));
            Project.write(new File(dir, "co.json"), new JSONObject().put("title", title).put("task", task).toString());
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ member turns
    /** Wakes a member: one turn with what it has not read (and, for the coordinator, the user's messages). */
    void schedule(Member m) {
        synchronized (lock) {
            if (m.queued || m.turnStart > 0 || stopped || m.killed || m.role.equals("monitor"))
                return;
            if (totalTurns >= MAX_TURNS) {
                m.activity = "Turn budget reached";
                return;
            }
            m.queued = true;
            m.status = "queued";
            m.quotaPaused = false;
        }
        touch();
        changed();
        try {
            pool.execute(() -> {
                synchronized (lock) {
                    m.queued = false;
                    if (stopped || m.killed) {
                        if (m.status.equals("queued"))
                            m.status = "waiting";
                        return;
                    }
                    totalTurns++;
                }
                String prompt = prompt(m);
                String reply = turn(m, prompt);
                pollOutbox(m.name);
                synchronized (lock) {
                    if (m.status.equals("thinking") || m.status.equals("tool") || m.status.equals("queued"))
                        m.status = "waiting";
                    if (m.status.equals("waiting"))
                        m.activity = "";
                }
                touch();
                boolean said = !isNoop(reply) && !stopped && !m.killed;
                if (m.role.equals("coordinator")) {
                    if (said)
                        say(reply.trim());
                } else if (said)
                    post(m.name, reply.trim());
                changed();
                if (!stopped && !m.killed && !m.quotaPaused && m.error.isEmpty() && unread(m))
                    schedule(m);
            });
        } catch (RejectedExecutionException ignored) {
            m.queued = false;
        }
    }
    /** The prompt of a member's next turn (called on its pool thread just before the turn). */
    String prompt(Member m) {
        StringBuilder b = new StringBuilder();
        int upTo;
        List<String> user = new ArrayList<>();
        synchronized (lock) {
            upTo = posts.size();
            m.wokenBy.clear();
            for (Post q : posts)
                if (q.n > m.readUpTo && !q.from.equals(m.name) && mentions(q, m))
                    m.wokenBy.add(q.from);
            if (m.role.equals("coordinator")) {
                user.addAll(pendingUser);
                pendingUser.clear();
            }
        }
        String fresh = boardSince(m.readUpTo);
        if (m.role.equals("coordinator")) {
            if (!m.started) {
                b.append(COORD_RULES).append("\nTask from the user:\n").append(task).append("\n\nSet up the team now: ")
                        .append("owlbit_swarm_start, then owlbit_swarm_add for each worker (and the verifier when files ")
                        .append("will change), then reply to the user listing the workers.");
                List<String> more = new ArrayList<>();
                for (String u : user)
                    if (!u.equals(task))
                        more.add(u);
                if (!more.isEmpty())
                    b.append("\n\n").append(userPrompt(more));
            } else {
                if (!m.nudge.isEmpty())
                    b.append(m.nudge).append("\n\n");
                if (m.readUpTo < upTo)
                    b.append("New posts on the board since your last look:\n\n").append(fresh).append('\n');
                if (user.isEmpty())
                    b.append(roster(false)).append('\n').append(COORD_WAKE);
                else // the user's words last, with the team's state and how to treat them (the rules come first)
                    b.append(COORD_RULES).append('\n').append(userPrompt(user));
            }
        } else if (!m.started) {
            b.append("You are @").append(m.name).append(" (").append(m.role.equals("verifier") ? "verifier" : "worker")
                    .append(") in Co mode \u201c").append(title).append("\u201d.\n\nOverall task from the user: ").append(task)
                    .append("\n\nYour brief").append(m.briefPost > 0 ? " (public, post #" + m.briefPost + ")" : "")
                    .append(": ").append(m.brief);
            if (m.groupSize > 1)
                b.append("\n\nYou are copy ").append(m.groupIndex).append(" of ").append(m.groupSize).append(" in the @")
                        .append(groupOf(m.name)).append(" group (a post to @").append(groupOf(m.name)).append(" reaches all of ")
                        .append("you). When a list of items is shared between the copies and you got no task of your own, take ")
                        .append("the items whose 0-based position modulo ").append(m.groupSize).append(" is ")
                        .append(m.groupIndex - 1).append(".");
            if (!m.addedBy.equals("coordinator"))
                b.append("\n\n@").append(m.addedBy).append(" added you as its helper: report to @").append(m.addedBy)
                        .append(", which stays responsible for the result.");
            if (m.cwd != null && !m.workspace.equals("inherit"))
                b.append("\n\nYou work in your own working copy of the project: ").append(m.cwd.getAbsolutePath())
                        .append(" (the shared project folder is ").append(cwd.getAbsolutePath()).append("). Before you report ")
                        .append("[done], land your changes: copy exactly the files you changed into the shared folder (never ")
                        .append("overwrite other members' files), and say which files you landed. Push to a remote only when ")
                        .append("the user asked for it.");
            if (!m.forkOf.isEmpty())
                b.append("\n\nYou continue from @").append(m.forkOf).append("'s conversation above; from now on you are @")
                        .append(m.name).append(" with the brief here.");
            b.append("\n\nThe board so far:\n\n").append(clip(boardText(taskStart), 14000))
                    .append("\nDo your part now. Your final reply is posted to the board: start it with @mentions.");
            if (!m.nudge.isEmpty())
                b.append("\n\n").append(m.nudge);
        } else {
            if (!m.nudge.isEmpty())
                b.append(m.nudge).append("\n\n");
            b.append("New posts on the board since your last turn:\n\n").append(fresh)
                    .append("\nContinue as @").append(m.name).append(". Your final reply is posted to the board: start it ")
                    .append("with @mentions (or reply NOOP if nothing asks you for anything).");
        }
        m.nudge = "";
        m.started = true;
        m.readUpTo = upTo;
        return b.toString();
    }

    /** One OpenCode turn for a member on its own session. Returns the reply text. */
    String turn(Member m, String prompt) {
        boolean coord = m.role.equals("coordinator");
        StringBuilder text = new StringBuilder();
        List<String> missed = new ArrayList<>();
        synchronized (lock) {
            m.steersThisTurn = 0;
            m.turns++;
            m.error = "";
            m.turnStart = System.currentTimeMillis();
            m.status = "thinking";
            m.said = "";
            m.activity = "Thinking";
            m.log.add(new Entry("prompt", clip(prompt, 6000)));
        }
        changed();
        File brain = coord ? chatBrain() : dir;
        try {
            missed = engine.run(m.cwd != null ? m.cwd : cwd, settingsFor(m), prompt, m.session, false, policy, brain,
                    ev -> a.coPermission(m.name, ev, brain), line -> {
                        try {
                            JSONObject e = new JSONObject(line);
                            String id = e.optString("sessionID");
                            if (!id.isEmpty())
                                m.session = id;
                            JSONObject part = e.optJSONObject("part");
                            String type = e.optString("type");
                            touch();
                            m.lastEvent = System.currentTimeMillis();
                            if ("text".equals(type) && part != null) {
                                String t = part.optString("text").trim();
                                if (!t.isEmpty()) {
                                    text.append(text.length() > 0 ? "\n\n" : "").append(t);
                                    synchronized (lock) {
                                        m.log.add(new Entry("text", clip(a.redact(t), 8000)));
                                        m.status = "thinking";
                                        if (m.said.isEmpty())
                                            m.activity = coord ? "Writing to you" : "Writing a report";
                                    }
                                }
                            } else if ("reasoning".equals(type) && part != null) {
                                String t = part.optString("text").trim();
                                if (!t.isEmpty())
                                    synchronized (lock) {
                                        m.log.add(new Entry("think", clip(t, 2000)));
                                    }
                            } else if ("step_start".equals(type)) {
                                synchronized (lock) {
                                    m.status = "thinking";
                                }
                            } else if ("step_finish".equals(type)) {
                                a.policy.usage(e);
                                if (coord) {
                                    long used = MainActivity.contextOf(e);
                                    if (used > 0)
                                        a.coContext(runProject, runChat, used);
                                }
                                JSONObject tk = part == null ? e.optJSONObject("tokens") : part.optJSONObject("tokens");
                                synchronized (lock) {
                                    m.steps++;
                                    if (tk != null)
                                        m.tokens += tk.optLong("input", 0) + tk.optLong("output", 0)
                                                + tk.optLong("reasoning", 0);
                                }
                            } else if ("tool_use".equals(type) && part != null) {
                                JSONObject st = part.optJSONObject("state");
                                JSONObject in = st == null ? null : st.optJSONObject("input");
                                String what = in == null ? "" : in.optString("command",
                                        in.optString("filePath", in.optString("path", in.optString("pattern",
                                                in.optString("url", in.optString("name", in.optString("text", "")))))));
                                what = a.redact(what);
                                String tool = part.optString("tool");
                                String own = MainActivity.agentStatus(tool, in);
                                if (own != null) {
                                    synchronized (lock) {
                                        m.said = own;
                                        m.activity = own;
                                        m.log.add(new Entry("text", "_" + own + "_"));
                                    }
                                    changed();
                                    return;
                                }
                                String out = st == null ? "" : st.optString("output", "").trim();
                                String err = st == null ? "" : st.optString("error", "").trim();
                                synchronized (lock) {
                                    m.status = "tool";
                                    if (m.said.isEmpty())
                                        m.activity = coordActivity(tool, in, tool.startsWith("browser_")
                                                ? MainActivity.browserVerb(tool, false)
                                                : a.progressLine(tool, tool + "  " + firstLine(what)).replaceFirst(" $", ""));
                                    m.log.add(new Entry("tool", tool + "\t" + clip(what, 600) + "\t"
                                                    + clip(a.redact(err.isEmpty() ? out : "Error: " + err), 900)));
                                }
                            } else if ("error".equals(type)) {
                                JSONObject err = e.optJSONObject("error");
                                m.error = err == null ? e.optString("error") : err.optString("message", err.toString());
                            }
                            changed();
                        } catch (JSONException ignored) {
                        }
                    },
                    m.proc, 900);
        } catch (Exception e) {
            if (m.error.isEmpty() && !m.killed && !stopped)
                m.error = Ui.message(e);
        } finally {
            m.proc.set(null);
        }
        // Posts and user messages steered into this turn that never reached its session go back to unread
        synchronized (lock) {
            for (String msg : missed) {
                Integer n = m.steeredText.remove(msg);
                if (n == null)
                    continue;
                if (n < 0) { // a user message the coordinator's turn missed: its next turn answers it
                    int i = msg.indexOf('\n'), j = msg.indexOf("\n\nAnswer the user");
                    if (i > 0 && j > i)
                        pendingUser.add(msg.substring(i + 1, j));
                } else
                    m.steeredPosts.remove(n);
            }
            m.steeredText.clear();
            if (m.turnStart > 0)
                m.busyMs += System.currentTimeMillis() - m.turnStart;
            m.turnStart = 0;
            m.said = "";
        }
        boolean q = false;
        synchronized (lock) {
            if (m.killed) {
                m.status = "killed";
                m.activity = "Removed";
                m.error = "";
            } else if (!m.error.isEmpty() && !stopped) {
                q = quota(m.error);
                // a usage limit pauses the member (no retry loop): it resumes on a new post that mentions it, a model
                // switch, or a message from the user
                m.status = q ? "paused" : "failed";
                m.failedAt = System.currentTimeMillis();
                m.quotaPaused = q;
                m.activity = (q ? "Usage limit: " : "Failed: ") + firstLine(m.error);
                if (q)
                    m.nudge = "Your last turn stopped on the model's usage limit. Continue from where you stopped "
                            + "(check what you already did first).";
                m.log.add(new Entry("error", m.error));
            }
        }
        if (q && coord)
            say("Usage limit: " + firstLine(m.error) + "\n\nI'm paused until you write again or switch the model.");
        touch();
        changed();
        return a.redact(text.toString());
    }
    /** The coordinator's own actions read as what it does ("Adding @parser"), never as raw tool names. */
    static String coordActivity(String tool, JSONObject in, String fallback) {
        String t = tool == null ? "" : tool.replaceFirst("^owlbit_", "");
        String name = in == null ? "" : kebab(in.optString("name", ""));
        switch (t) {
            case "swarm_start":
                return "Naming the board";
            case "swarm_add":
                return "Adding @" + name;
            case "swarm_post":
                return "Posting on the board";
            case "swarm_board":
                return "Reading the board";
            case "swarm_remove":
                return "Removing @" + name;
            case "swarm_model":
                return "Switching @" + name + "'s model";
            default:
                return fallback;
        }
    }

    // ------------------------------------------------------------------ CoView.Source (called from the WebView thread)
    @Override
    public String state(int since) {
        try {
            JSONObject o = new JSONObject();
            synchronized (lock) {
                o.put("title", title).put("task", task).put("live", live).put("outcome", outcome).put("phase", phase)
                        .put("started", started).put("ended", ended).put("now", System.currentTimeMillis())
                        .put("postCount", posts.size()).put("totalTurns", totalTurns).put("donePost", donePost)
                        .put("lastActivity", lastActivity).put("monitorPings", monitorPings)
                        .put("workerModel", CoModels.specOf(workerSettings))
                        .put("verifierModel", CoModels.specOf(verifierSettings));
                JSONArray ms = new JSONArray();
                for (Member m : members) ms.put(memberJson(m));
                o.put("members", ms);
                JSONArray ts = new JSONArray();
                for (JSONObject t : tasks) ts.put(new JSONObject(t.toString()));
                o.put("tasks", ts).put("taskNo", tasks.size());
                JSONArray ps = new JSONArray();
                for (Post p : posts)
                    if (p.n > since)
                        ps.put(postJson(p));
                o.put("posts", ps);
                JSONArray pu = new JSONArray();
                for (String u : pendingUser) pu.put(u);
                o.put("pendingUser", pu);
                if (since == 0 || modelsCache == null)
                    modelsCache = modelChoices();
                o.put("models", modelsCache);
            }
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }
    JSONObject memberJson(Member m) throws JSONException {
        JSONObject j = new JSONObject();
        j.put("name", m.name).put("role", m.role).put("status", m.status).put("activity", m.activity)
                .put("state", m.killed ? "killed" : m.busy() ? "active" : "waiting")
                .put("model", m.model).put("modelSpec", m.modelSpec).put("turns", m.turns).put("steps", m.steps)
                .put("tokens", m.tokens).put("busyMs", m.busyMs).put("runningSince", m.turnStart).put("brief", m.brief)
                .put("killed", m.killed).put("quotaPaused", m.quotaPaused).put("error", firstLine(m.error))
                .put("logCount", m.log.size()).put("session", m.session).put("readUpTo", m.readUpTo)
                .put("started", m.started).put("lastPost", m.lastPost).put("briefPost", m.briefPost)
                .put("nudge", m.nudge).put("fixCycles", m.fixCycles).put("addedBy", m.addedBy).put("forkOf", m.forkOf)
                .put("workspace", m.workspace).put("cwd", m.cwd == null ? "" : m.cwd.getAbsolutePath())
                .put("groupIndex", m.groupIndex).put("groupSize", m.groupSize).put("wakeAny", m.wakeAny)
                .put("lastEvent", m.lastEvent).put("failedAt", m.failedAt)
                .put("unread", Math.max(0, posts.size() - m.readUpTo))
                .put("posts", countPosts(m.name));
        Post last = null;
        for (int i = posts.size() - 1; i >= 0; i--)
            if (posts.get(i).from.equals(m.name)) {
                last = posts.get(i);
                break;
            }
        j.put("lastText", last == null ? "" : clip(stripMentions(last.text).replace('\n', ' '), 160));
        return j;
    }
    int countPosts(String name) {
        int n = 0;
        for (Post p : posts)
            if (p.from.equals(name))
                n++;
        return n;
    }
    static JSONObject postJson(Post p) throws JSONException {
        JSONObject j = new JSONObject().put("n", p.n).put("from", p.from).put("to", new JSONArray(p.to)).put("text", p.text)
                .put("t", p.t);
        if (p.done)
            j.put("done", true);
        return p.task > 0 ? j.put("task", p.task) : j;
    }
    @Override
    public String log(String name, int since) {
        try {
            JSONArray out = new JSONArray();
            int count;
            synchronized (lock) {
                Member m = member(name);
                if (m == null)
                    return "{\"entries\":[],\"count\":0}";
                count = m.log.size();
                for (int i = Math.max(0, since); i < m.log.size(); i++) {
                    Entry e = m.log.get(i);
                    out.put(new JSONObject().put("i", i).put("k", e.k).put("x", e.x).put("t", e.t));
                }
            }
            return new JSONObject().put("entries", out).put("count", count).toString();
        } catch (JSONException e) {
            return "{\"entries\":[],\"count\":0}";
        }
    }
    /** The live view's message box: to the coordinator, the same as typing in the chat. */
    @Override
    public void send(String text) {
        direct("coordinator", text);
    }
    @Override
    public void control(String name, String action) {
        if (action.equals("stopAll")) {
            ui.post(() -> a.stopCo());
            return;
        }
        if (action.startsWith("say:")) {
            direct(name, action.substring(4));
            return;
        }
        Member m = member(name);
        if (m == null || m.role.equals("monitor") || m.role.equals("coordinator") || !live)
            return;
        if (action.equals("remove") || action.equals("stop"))
            kill(m);
        else if (action.startsWith("model:") && !m.busy()) { // the Members tab's model menu
            Engine.Settings st = resolveModel(action.substring(6));
            if (st != null)
                switchModel(m, st);
        }
    }
    @Override
    public boolean isLive() {
        return live;
    }

    // ------------------------------------------------------------------ persistence
    static CoMode restore(MainActivity a, File dir, File cwd, String chatKey, String runProject, String runChat) {
        return restore(a, dir, cwd, chatKey, runProject, runChat, null);
    }
    /** The conversation's board with a new message from the user: members keep their sessions and context. */
    static CoMode continueOn(MainActivity a, File dir, File cwd, String task, String chatKey, String runProject,
                             String runChat) {
        CoMode co = restore(a, dir, cwd, chatKey, runProject, runChat, task);
        if (co == null)
            return null;
        try {
            co.nextTask();
        } catch (JSONException e) {
            return null;
        }
        return co;
    }
    void nextTask() throws JSONException {
        synchronized (lock) {
            JSONObject last = tasks.get(tasks.size() - 1);
            if (last.optString("outcome", "").isEmpty())
                last.put("outcome", savedOutcome.isEmpty() ? "interrupted" : savedOutcome);
            tasks.add(new JSONObject().put("n", tasks.size() + 1).put("task", task).put("startedPost", posts.size() + 1)
                              .put("outcome", ""));
            outcome = "";
            ended = 0;
            live = true;
            phase = "Working";
            totalTurns = 0;
            donePost = 0;
            closing = false;
            monitorPings = 0;
            for (Member m : members) {
                m.nudge = "";
                m.peerWakes = 0;
                m.fixCycles = 0;
                if (!m.killed) {
                    m.error = "";
                    m.status = "waiting";
                    m.activity = "";
                }
            }
        }
    }
    /** Rebuilds a run from state.json; {@code newTask} (not null) is the user's next message on that board. */
    static CoMode restore(MainActivity a, File dir, File cwd, String chatKey, String runProject, String runChat,
                          String newTask) {
        try {
            JSONObject o = new JSONObject(Project.text(new File(dir, "state.json")));
            String saved = o.optString("task", "");
            String task = newTask != null ? newTask : saved;
            if (task.isEmpty() || saved.isEmpty())
                return null;
            CoMode co = new CoMode(a, dir, cwd, task, chatKey, runProject, runChat);
            co.savedOutcome = o.optString("outcome", "");
            JSONArray ts = o.optJSONArray("tasks");
            if (ts != null && ts.length() > 0) {
                co.tasks.clear();
                for (int i = 0; i < ts.length(); i++) {
                    JSONObject t = ts.optJSONObject(i);
                    if (t != null)
                        co.tasks.add(t);
                }
            }
            co.taskStart = Math.max(0, co.tasks.get(co.tasks.size() - 1).optInt("startedPost", 1) - 1);
            co.title = o.optString("title", co.title);
            co.totalTurns = o.optInt("totalTurns", 0);
            co.donePost = newTask != null ? 0 : o.optInt("donePost", 0);
            co.useMemberModels(o.optString("workerModel", ""), o.optString("verifierModel", ""));
            JSONObject logs = o.optJSONObject("logs");
            JSONArray ms = o.optJSONArray("members");
            co.members.clear();
            for (int i = 0; ms != null && i < ms.length(); i++) {
                JSONObject j = ms.optJSONObject(i);
                if (j == null)
                    continue;
                Member m = new Member(j.optString("name"), j.optString("role"));
                m.brief = j.optString("brief", "");
                m.session = j.optString("session", "");
                m.turns = j.optInt("turns", 0);
                m.steps = j.optInt("steps", 0);
                m.tokens = j.optLong("tokens", 0);
                m.busyMs = j.optLong("busyMs", 0);
                m.readUpTo = j.optInt("readUpTo", 0);
                m.lastPost = j.optInt("lastPost", 0);
                m.briefPost = j.optInt("briefPost", 0);
                m.started = j.optBoolean("started", m.turns > 0);
                m.killed = j.optBoolean("killed", false) || j.optBoolean("stopped", false);
                m.modelSpec = j.optString("modelSpec", "");
                if (!m.modelSpec.isEmpty()) {
                    Engine.Settings s = co.resolveModel(m.modelSpec);
                    if (s != null)
                        m.cfg = s;
                }
                if (m.role.equals("coordinator"))
                    m.model = a.modelName();
                else if (m.role.equals("monitor"))
                    m.model = "native";
                else
                    m.model = CoModels.label(a, co.settingsFor(m));
                String st = j.optString("status", "waiting");
                boolean wasActive = active(st) && m.started && !m.role.equals("monitor");
                m.quotaPaused = j.optBoolean("quotaPaused", false);
                m.nudge = j.optString("nudge", "");
                if (wasActive || st.equals("stopped"))
                    m.nudge = "The app was restarted while you were working, so your last turn was cut off. Continue "
                            + "from where you stopped (check what you already did first).";
                m.status = m.killed ? "killed" : wasActive || st.equals("stopped") ? "stopped" : st.equals("failed")
                        ? "failed" : m.quotaPaused ? "paused" : "waiting";
                m.activity = m.killed ? "Removed" : m.status.equals("stopped") ? "Stopped by a restart" : "";
                m.addedBy = j.optString("addedBy", "coordinator");
                m.forkOf = j.optString("forkOf", "");
                m.workspace = j.optString("workspace", "inherit");
                String wcwd = j.optString("cwd", "");
                if (!wcwd.isEmpty() && new File(wcwd).isDirectory())
                    m.cwd = new File(wcwd);
                m.groupIndex = j.optInt("groupIndex", 0);
                m.groupSize = j.optInt("groupSize", 0);
                m.wakeAny = j.optBoolean("wakeAny", false);
                JSONArray lg = logs == null ? null : logs.optJSONArray(m.name);
                for (int k = 0; lg != null && k < lg.length(); k++) {
                    JSONObject e = lg.optJSONObject(k);
                    if (e != null)
                        m.log.add(new Entry(e.optString("k"), e.optString("x"), e.optLong("t", System.currentTimeMillis())));
                }
                co.members.add(m);
            }
            if (co.member("coordinator") == null)
                return null;
            if (co.member("monitor") == null) {
                Member mon = new Member("monitor", "monitor");
                mon.brief = "Stays asleep while the team makes progress; posts only when every member has gone quiet.";
                mon.model = "native";
                co.members.add(mon);
            }
            JSONArray pu = o.optJSONArray("pendingUser");
            for (int i = 0; newTask == null && pu != null && i < pu.length(); i++) co.pendingUser.add(pu.optString(i));
            JSONArray ps = o.optJSONArray("posts");
            for (int i = 0; ps != null && i < ps.length(); i++) {
                JSONObject j = ps.optJSONObject(i);
                if (j == null)
                    continue;
                Post p = new Post();
                p.n = j.optInt("n", i + 1);
                p.from = j.optString("from");
                p.text = j.optString("text");
                p.t = j.optLong("t", 0);
                p.task = j.optInt("task", 0);
                p.done = j.optBoolean("done", false);
                JSONArray to = j.optJSONArray("to");
                for (int k = 0; to != null && k < to.length(); k++) p.to.add(to.optString(k));
                co.posts.add(p);
            }
            return co;
        } catch (Exception e) {
            return null;
        }
    }
    void save() {
        lastSaveMs = System.currentTimeMillis();
        try {
            JSONObject o = new JSONObject(state(0));
            JSONObject logs = new JSONObject();
            synchronized (lock) {
                for (Member m : members) {
                    JSONArray arr = new JSONArray();
                    for (int i = Math.max(0, m.log.size() - 250); i < m.log.size(); i++) {
                        Entry e = m.log.get(i);
                        arr.put(new JSONObject().put("i", i).put("k", e.k).put("x", clip(e.x, 5000)).put("t", e.t));
                    }
                    logs.put(m.name, arr);
                }
            }
            o.put("logs", logs);
            o.remove("models");
            if (live)
                o.put("live", false).put("outcome", "interrupted");
            Project.write(new File(dir, "state.json"), o.toString());
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ mid-turn posts (outbox)
    ScheduledExecutorService outboxTimer;
    final Object outboxLock = new Object();
    File outbox() {
        return new File(dir, "outbox");
    }
    /** Members post mid-turn by dropping files into outbox/ (write tool or post.sh); polled every second. */
    synchronized void startOutbox() {
        if (outboxTimer != null)
            return;
        try {
            Project.mkdir(outbox());
            Project.write(new File(dir, "post.sh"), "#!/system/bin/sh\n"
                            + "# Co mode: post on the board mid-turn. Usage: sh post.sh <your-name> \"@peer message\"\n"
                            + "n=\"$1\"; shift\n"
                            + "case \"$n\" in ''|*[!a-z0-9-]*) echo 'usage: sh post.sh <your-name> \"@peer message\"' >&2; "
                            + "exit 2;; esac\n"
                            + "d=\"$(dirname \"$0\")/outbox\"; mkdir -p \"$d\"\n"
                            + "f=\"$d/$n.$(date +%s)$$\"\n"
                            + "printf '%s\\n' \"$*\" > \"$f.tmp\" && mv \"$f.tmp\" \"$f.md\" && echo posted\n");
        } catch (Exception ignored) {
        }
        outboxTimer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "co-outbox");
            t.setDaemon(true);
            return t;
        });
        outboxTimer.scheduleWithFixedDelay(() -> {
            try {
                pollOutbox(null);
            } catch (Throwable ignored) {
            }
        }, 1, 1, TimeUnit.SECONDS);
    }
    /** True when a shell request only runs this run's post.sh (each parsed command, no substitutions). */
    static boolean postCommand(String action, JSONArray commands, File dir) {
        if (!("shell".equals(action) || "bash".equals(action)) || commands == null || commands.length() == 0)
            return false;
        String script = new File(dir, "post.sh").getAbsolutePath();
        String alias = script.replace("/data/user/0/", "/data/data/");
        for (int i = 0; i < commands.length(); i++) {
            String c = commands.optString(i).trim();
            if (!(c.startsWith("sh " + script + " ") || c.startsWith("sh " + alias + " ")) || c.contains("$(")
                    || c.contains("`") || c.contains("\n") || c.contains(">") || c.contains("<") || c.contains("|")
                    || c.contains(";") || c.contains("&"))
                return false;
        }
        return true;
    }
    synchronized void stopOutbox() {
        if (outboxTimer != null)
            outboxTimer.shutdownNow();
    }
    /** Turns outbox files into board posts from their author (file name `<member>.<anything>.md`). */
    void pollOutbox(String flush) {
        synchronized (outboxLock) {
            File[] files = outbox().listFiles();
            if (files == null || files.length == 0)
                return;
            Arrays.sort(files, (x, y) -> x.lastModified() != y.lastModified()
                            ? Long.compare(x.lastModified(), y.lastModified()) : x.getName().compareTo(y.getName()));
            long now = System.currentTimeMillis();
            for (File f : files) {
                String name = f.getName();
                int dot = name.indexOf('.');
                if (dot <= 0 || !(name.endsWith(".md") || name.endsWith(".txt")) || !f.isFile())
                    continue;
                String author = name.substring(0, dot).toLowerCase(Locale.ROOT);
                if (now - f.lastModified() < 700 && !author.equals(flush))
                    continue;
                String body;
                try {
                    body = Project.text(f).trim();
                } catch (Exception e) {
                    body = "";
                }
                f.delete();
                Member m = member(author);
                if (body.isEmpty() || m == null || stopped || m.killed || m.role.equals("monitor"))
                    continue;
                post(author, clip(body, 4000), true);
            }
        }
    }

    // ------------------------------------------------------------------ helpers
    Member member(String name) {
        synchronized (lock) {
            for (Member m : members)
                if (m.name.equals(name))
                    return m;
        }
        return null;
    }
    List<Member> snapshot() {
        synchronized (lock) {
            return new ArrayList<>(members);
        }
    }
    int working() {
        int n = 0;
        for (Member m : snapshot())
            if (!m.role.equals("monitor") && !m.killed && m.busy())
                n++;
        return n;
    }
    static String firstLine(String s) {
        if (s == null)
            return "";
        s = s.trim();
        int i = s.indexOf('\n');
        s = i < 0 ? s : s.substring(0, i);
        return s.length() > 140 ? s.substring(0, 139) + "\u2026" : s;
    }
    static String clip(String s, int n) {
        if (s == null)
            return "";
        return s.length() > n ? s.substring(0, n - 1).trim() + "\u2026" : s;
    }
    static String stripMentions(String s) {
        return s.replaceAll("^(\\s*@[a-zA-Z0-9-]+[,:]?\\s*)+", "").trim();
    }
    private boolean pendingUi;
    void changed() {
        synchronized (this) {
            if (pendingUi)
                return;
            pendingUi = true;
        }
        ui.postDelayed(() -> {
            synchronized (this) {
                pendingUi = false;
            }
            for (Runnable r : new ArrayList<>(listeners)) r.run();
        }, 150);
    }
    String elapsed() {
        return MainActivity.duration((ended > 0 ? ended : System.currentTimeMillis()) - started);
    }
    static String outcomeLabel(String o) {
        switch (o == null ? "" : o) {
            case "done":
            case "verified":
                return "Done";
            case "answered":
                return "Answered";
            case "stopped":
                return "Stopped";
            case "budget":
                return "Turn budget used";
            case "paused":
                return "Paused on usage limit";
            case "idle":
                return "Quiet";
            case "interrupted":
                return "Interrupted";
            default:
                return "Finished";
        }
    }
    String summary() {
        int w = working(), posted;
        synchronized (lock) {
            posted = posts.size();
        }
        if (!live)
            return outcomeLabel(outcome) + " \u00b7 " + posted + (posted == 1 ? " post" : " posts") + " \u00b7 " + elapsed();
        Member coord = member("coordinator");
        if (coord != null && !coord.started)
            return "Setting up the team\u2026";
        StringBuilder b = new StringBuilder(w == 0 ? "Waiting on the board" : w + " working");
        b.append(" \u00b7 ").append(posted).append(posted == 1 ? " post" : " posts");
        return b.toString();
    }

    // ================================================================== native chat views
    static int statusColor(String s) {
        switch (s) {
            case "thinking":
            case "queued":
                return Ui.BLUE;
            case "tool":
                return 0xffc58af9;
            case "failed":
                return Ui.RED;
            case "paused":
                return Ui.YELLOW;
            case "killed":
                return Ui.DIM;
            default:
                return Ui.MUTED;
        }
    }
    static boolean active(String s) {
        return s.equals("thinking") || s.equals("tool") || s.equals("queued");
    }
    static String stateLabel(Member m) {
        if (m.killed)
            return "Removed";
        if (m.busy())
            return "Working";
        if (m.quotaPaused)
            return "Usage limit";
        if (m.status.equals("failed"))
            return "Failed";
        return "Waiting";
    }

    /** A small status dot that softly pulses while its member works. */
    static final class Dot extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        int color;
        boolean pulse;
        Dot(Context c, int color, boolean pulse) {
            super(c);
            this.color = color;
            this.pulse = pulse;
        }
        void set(int color, boolean pulse) {
            this.color = color;
            this.pulse = pulse;
            invalidate();
        }
        @Override
        protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, r = Math.min(cx, cy) * .55f;
            if (pulse) {
                double ph = (System.currentTimeMillis() % 1400) / 1400.0;
                p.setColor(color);
                p.setAlpha((int) (110 * (1 - ph)));
                c.drawCircle(cx, cy, r * (1 + (float) ph * .85f), p);
                postInvalidateOnAnimation();
            }
            p.setColor(color);
            p.setAlpha(255);
            c.drawCircle(cx, cy, r, p);
        }
    }

    /** Live card in the chat where the team started: title, state, one row per member, and the live view link. */
    View card() {
        LinearLayout card = a.col();
        card.setBackground(a.bg(0xff0e0e11, 14, Ui.LINE));
        card.setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12));
        LinearLayout h = a.row();
        h.addView(a.logo(16), a.lp(20, 22));
        a.gap(h, 8);
        TextView tt = a.label("", a.ts(14.5f), Ui.TEXT);
        tt.setTypeface(Ui.medium());
        a.oneLine(tt);
        h.addView(tt, a.weight(0, Ui.W));
        Dot liveDot = new Dot(a, Ui.GREEN, true);
        h.addView(liveDot, a.lp(12, 12));
        a.gap(h, 4);
        TextView lt = a.label("", a.ts(12.5f), Ui.MUTED);
        h.addView(lt);
        card.addView(h, a.lp(Ui.F, 24));
        TextView sub = a.label("", a.ts(12.5f), Ui.MUTED);
        a.oneLine(sub);
        card.addView(sub, a.margin(Ui.F, Ui.W, 28, 2, 0, 0));
        LinearLayout rows = a.col();
        card.addView(rows, a.margin(Ui.F, Ui.W, 28, 8, 0, 0));
        TextView open = a.label("Open Co mode  \u203a", a.ts(13.5f), Ui.LINK);
        card.addView(open, a.margin(Ui.W, Ui.W, 28, 8, 0, 0));
        int[] sig = {-1};
        Runnable refresh = () -> {
            tt.setText(title.isEmpty() ? "Co mode" : title);
            liveDot.set(live ? Ui.GREEN : Ui.DIM, live);
            lt.setText(live ? "Live" : outcomeLabel(outcome));
            sub.setText(summary());
            StringBuilder sg = new StringBuilder();
            for (Member m : snapshot()) sg.append(m.name).append(m.status).append(m.activity).append(m.killed);
            if (sg.toString().hashCode() == sig[0])
                return;
            sig[0] = sg.toString().hashCode();
            rows.removeAllViews();
            int n = 0, more = 0;
            for (Member m : snapshot()) {
                if (m.role.equals("monitor") || m.killed)
                    continue;
                if (n >= 6) {
                    more++;
                    continue;
                }
                n++;
                LinearLayout r = a.row();
                r.addView(new Dot(a, statusColor(m.status), m.busy()), a.lp(12, 12));
                a.gap(r, 8);
                TextView who = a.label(m.role.equals("coordinator") ? "coordinator" : "@" + m.name, a.ts(13), Ui.TEXT);
                who.setTypeface(Ui.medium());
                r.addView(who);
                a.gap(r, 8);
                String doing = m.busy() && !m.activity.isEmpty() ? firstLine(stripMentions(m.activity))
                        : m.quotaPaused || m.status.equals("failed") ? firstLine(m.activity) : stateLabel(m);
                TextView w = a.label(doing, a.ts(12.5f), m.status.equals("failed") ? Ui.RED : Ui.MUTED);
                a.oneLine(w);
                r.addView(w, a.weight(0, Ui.W));
                rows.addView(r, a.lp(Ui.F, 24));
            }
            if (more > 0)
                rows.addView(a.label("+" + more + " more", a.ts(12.5f), Ui.DIM), a.lp(Ui.F, 22));
        };
        refresh.run();
        card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) {
                listeners.add(refresh);
                refresh.run();
            }
            public void onViewDetachedFromWindow(View v) {
                listeners.remove(refresh);
            }
        });
        a.press(card, 0, 14, 0, () -> CoView.open(a, this));
        return card;
    }
}
