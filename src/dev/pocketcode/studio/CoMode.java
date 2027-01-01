package dev.pocketcode.studio;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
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
 * Co mode (/co; /hive and /swarm are hidden aliases): the coordinator splits the task between named co-workers
 * (each its own OpenCode session) plus a @verifier, which coordinate on one shared board. The coordinator narrates
 * in the main chat (plan, progress, verification, final answer) and iterates in rounds until the verifier approves
 * or the round limit is reached. A native @monitor reports failures. The live view is {@link CoView}.
 */
final class CoMode implements CoView.Source {
    static final String MEMBER_RULES = "# Co mode member\n\n"
            + "You are one named co-worker in Co mode: a team of agents that split a task, work in parallel in the same "
            + "workspace and coordinate on ONE shared message board, led by @coordinator.\n\n"
            + "- The board is the file `{BOARD}`. Each post looks like `#N @from → @to … (HH:MM)` followed by the message.\n"
            + "- You never message anyone privately. Your FINAL reply of every turn is posted to the board as your post. "
            + "Start it with the @mentions of who acts next, then a short report: what you did, files changed, test "
            + "results, or one precise question. An @mention wakes that member and costs it a turn, so mention only "
            + "who must act on your post, never as a CC. Refer to earlier posts by number (`#4`) instead of repeating them.\n"
            + "- Finished work goes straight to the verifier: start your report with `@verifier`. It checks your part "
            + "at once while the others keep working. If it posts `ISSUES` to you, fix exactly those and report to "
            + "`@verifier` again. Mention `@coordinator` only for a blocker, a decision, or a question about the task.\n"
            + "- Only do the work your brief says you own. Never edit files another member owns; ask on the board.\n"
            + "- End every report with one status line: `RESULT: DONE`, `RESULT: BLOCKED <what you need>` or "
            + "`RESULT: FAILED <why>`.\n"
            + "- Live status: your FIRST tool call of every turn is `owlbit_status` with what you are about to do in 3-8 "
            + "words of your own, in the user's language (e.g. `Checking the Web UI logs`). Call it again whenever your "
            + "step changes (not for every command). The user sees this line instead of raw commands.\n"
            + "- When you are done, end your turn. You sleep without using tokens and are woken when a post mentions you.\n"
            + "- Mid-turn posts: to ask a peer or share a finding WITHOUT ending your turn, create a new file "
            + "`{OUTBOX}/<your-name>.<number>.md` (the write tool; its content is the post, starting with @mentions) or "
            + "run `sh {POST} <your-name> \"@peer message\"`. It is posted on the board at once; keep working. Posts that "
            + "mention you while you work arrive as new messages starting with `Board message` (from the user: "
            + "`Message from the user`, which takes priority). Never sleep or wait for a reply, and never post only to "
            + "acknowledge, agree or confirm.\n"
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
            + "- @verifier: check each co-worker's report as soon as it arrives; do not wait for the others. Re-check "
            + "independently (re-run the key commands, read the changed files, run the tests) and approve only what you "
            + "confirmed yourself. Problems go to the author: `@<author> ISSUES: …` (exactly what to fix or prove). "
            + "When a part is right: `@coordinator VERIFIED @<author>: …` with your own evidence. You report; you never "
            + "fix files yourself.\n";

    static final String PLAN_PROMPT = "You are the coordinator of Co mode. You do not do the technical work yourself: "
            + "you split the task between co-workers, judge what comes back, and keep the user informed. The user "
            + "explicitly asked for a team (/co), so a team ALWAYS runs: never answer the task yourself, however simple "
            + "it looks, and never guess.\n\n"
            + "Task from the user:\n{TASK}\n\n" + "{RULES}";

    /** The planning rules and reply format shared by the first plan and every later task on the same board. */
    static final String PLAN_RULES = "Decompose the task into {MIN} to {MAX} parallel tracks, one co-worker each, scaled to the task: count only the "
            + "pieces that can truly proceed at the same time without touching the same files. A question or small task "
            + "gets ONE track; bigger work gets one track per independent component, file group or investigation area. "
            + "A lean team is faster: never add a track that only repeats or double-checks another track, because the "
            + "@verifier already checks every report as soon as it is posted. Tracks must not collide (never two co-workers editing the same file). Co-workers have real tools on "
            + "this device (shell, read, grep, glob, edit, tests) and must gather evidence with them, not answer from "
            + "memory. For each track give: a short kebab-case name (such as `parser`, `api-tests`, `env-probe`), what "
            + "it owns, what it must not touch, what done looks like, and the evidence it must report (commands to run "
            + "and their key output, files and lines read, test results). Also say how the @verifier must check that "
            + "evidence (re-run key commands, read diffs, run tests). Look at the project (read-only) only as much as "
            + "needed to split the work.\n\n"
            + "Reply with ONLY this JSON object and nothing else:\n"
            + "{\"title\":\"2-5 word title\",\"message\":\"2-4 sentences to the user explaining your plan and who does "
            + "what\",\"workers\":[{\"name\":\"env-probe\",\"owns\":\"…\",\"avoid\":\"…\",\"done\":\"…\","
            + "\"evidence\":\"…\"}],\"verifier\":\"how to verify the evidence\"}";

    /** A new request in a conversation whose board already exists: the same team continues on the same board. */
    static final String CONTINUE_PROMPT = "You are the coordinator of Co mode \"{TITLE}\". You do not do the technical "
            + "work yourself: you split the task between co-workers, judge what comes back, and keep the user informed. "
            + "This board already worked on earlier tasks; their history and the co-workers' reports are above in this "
            + "conversation and in the board file `{BOARD}`.\n\nEarlier tasks on this board:\n{TASKS}\n"
            + "{RECAP}The user now asks for task #{NO} on the same board. The user explicitly asked for a team (/co), so a "
            + "team ALWAYS runs: never answer the task yourself, however simple it looks, and never guess.\n\n"
            + "New task from the user:\n{TASK}\n\nExisting co-workers (each keeps its own context and earlier work):\n"
            + "{MEMBERS}\nReassign an existing co-worker by its exact name when its earlier work or context helps; it gets "
            + "your new brief. Add a co-worker (a new kebab-case name) only for a piece nobody has context for. "
            + "Co-workers you do not name stay idle for this task. The @verifier and @monitor stay as they are.\n\n"
            + "{RULES}";

    static final String REVIEW_PROMPT = "You are the coordinator of Co mode \"{TITLE}\".\n\n"
            + "Task from the user:\n{TASK}\n\nNew posts on the board since your last look:\n\n{POSTS}\n"
            + "Co-workers and their state:\n{MEMBERS}\n"
            + "The verifier has NOT approved yet. Decide what happens next: re-assign failed or incomplete work, fix what "
            + "the verifier found, or add a co-worker (new kebab-case name) if a piece is missing.\n\n"
            + "Reply with ONLY this JSON object:\n"
            + "{\"message\":\"short progress update for the user: who finished what, what is blocked, what happens "
            + "next\",\"assign\":[{\"name\":\"co-worker name\",\"task\":\"exactly what to do now\"}],\"done\":false}\n"
            + "Set \"done\" to true only if the task is truly complete and nothing more can be done.";

    static final String USER_PROMPT = "You are the coordinator of Co mode \"{TITLE}\". While the team works, the user "
            + "sent you this message:\n\n{TEXT}\n\nTask from the user:\n{TASK}\n\nNew posts on the board since your "
            + "last look:\n\n{POSTS}\nCo-workers and their state:\n{MEMBERS}\n"
            + "Take the message into account now: answer the user briefly and, if it changes or adds work, tell the "
            + "co-workers concerned exactly what to do (existing names only; busy co-workers get it immediately).\n\n"
            + "Reply with ONLY this JSON object:\n"
            + "{\"message\":\"short reply to the user\",\"assign\":[{\"name\":\"co-worker name\",\"task\":\"what "
            + "to do now\"}]}";

    static final String FINAL_PROMPT = "Co mode \"{TITLE}\" has ended ({OUTCOME}). The full board:\n\n{BOARD}\n\n"
            + "Now answer the user's original request as the final assistant message of this conversation, based ONLY "
            + "on the evidence the team reported on the board; where evidence is missing or conflicting, say so in one "
            + "line instead of guessing:\n{TASK}\n\n"
            + "Reply in the user's language. Be SHORT, like a sharp colleague: lead with the answer itself in 1-3 "
            + "sentences, then at most 5 short bullets with only the facts that matter (or one small table if the "
            + "user asked for a comparison). If files changed, one line naming them. No sections like \"Key evidence\", "
            + "\"How it was verified\" or \"What changed\", no command dumps, no source lists, no restating the task: "
            + "the evidence stays on the board, which the user can open. Aim for under 120 words unless the task is a "
            + "document the user explicitly asked for. Use Markdown. Do not output JSON.";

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
        String brief = "", status = "idle", session = "", activity = "", error = "", model = "";
        /** What the member itself said it is doing (status tool) this turn; wins over tool names and text. */
        String said = "";
        int lastPost = 0, readUpTo = 0, turns = 0, steps = 0;
        /** Turns in the current task (the per-member limit); {@link #turns} counts the whole board. */
        int taskTurns = 0;
        /** A co-worker from an earlier task that the current task did not assign: it stays idle and is not verified. */
        boolean offTask;
        long tokens = 0, busyMs = 0, turnStart = 0;
        boolean queued, started, userPaused, stopped;
        /** Board posts delivered into this member's running turn (steering): they do not wake it again. */
        final Set<Integer> steeredPosts = new HashSet<>();
        final Map<String, Integer> steeredText = new HashMap<>();
        int steersThisTurn;
        /** Authors of the posts that woke this member's current turn: its reply does not wake them back. */
        final Set<String> wokenBy = new HashSet<>();
        /** Turns woken by peers (not the coordinator or the user) in the current round; capped against reply storms. */
        int peerWakes, peerWakeRound;
        /** The verifier approved this co-worker's latest report; fixCycles counts ISSUES sent back to it. */
        boolean verified;
        int fixCycles;
        /** Changed files in this task (edit/write/patch tools or a writing shell command); only then the verifier runs. */
        boolean edited;
        /** Restored after an app restart while this member was mid-turn: its next turn continues that work. */
        boolean nudge;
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
        /** Number of the task this post opens (a section marker on the board), else 0. */
        int task;
    }

    static CoMode current;

    final MainActivity a;
    /** The engine this run's members use (its own, so stopping it stops only this run). */
    volatile Engine engine;
    /** This run's permission policy (its conversation's preset, whatever chat is on screen). */
    volatile Policy policy;
    final File dir, cwd;
    final String task, chatKey, runProject, runChat;
    final Engine.Settings settings = new Engine.Settings();
    /** Co-worker and verifier models (Plugins › Co mode); the coordinator keeps {@link #settings} (chat model). */
    Engine.Settings workerSettings, verifierSettings;
    String workerLabel = "", verifierLabel = "";
    /** Chosen co-worker model that is no longer available (the run uses the chat model instead), else null. */
    String fellBack;
    String title = "Co mode", verifierPlan = "", outcome = "", phase = "Planning";
    final List<Member> members = new ArrayList<>();
    final List<Post> posts = new ArrayList<>();
    final ExecutorService pool;
    final Handler ui = new Handler(Looper.getMainLooper());
    final List<Runnable> listeners = new ArrayList<>();
    volatile boolean live = true, stopped;
    final long started = System.currentTimeMillis();
    long ended = 0;
    int round = 0, idleReviews = 0, totalTurns = 0, verifiedAt = -1, verdictPost = 0, lastSeen = 0;
    boolean verified;
    final Object lock = new Object();
    /** Serializes coordinator turns (loop thread and user-message replies share its OpenCode session). */
    final Object coordTurn = new Object();
    /** Board post number of the last assignment made for a user message (an older approval no longer counts). */
    volatile int userAssignedAt = 0;
    /** Every task this board worked on, oldest first ({n, task, startedPost, outcome, verified}); the last is current. */
    final List<JSONObject> tasks = new ArrayList<>();
    /** Posts before the current task's first post (0 for the board's first task). */
    int taskStart = 0;
    static final int MAX_STEERS_PER_TURN = 8, PEER_WAKES_PER_ROUND = 2, MAX_FIX_CYCLES = 3;
    volatile boolean closing;
    /** The verifier took part in this task (some co-worker changed files). */
    boolean verifierRan;
    /** Last read-only report, which counts as checked (it carries its own evidence). */
    int selfVerifiedPost;
    /** Shell commands that change files: redirection into a file, in-place edits, moves, deletes, installs, git writes. */
    static final Pattern WRITES = Pattern.compile("(?:^|[^0-9&>])>{1,2}\\s*(?!/dev/null|&)[^\\s|;&]|\\bsed\\s+-[a-z]*i|\\btee\\b|"
            + "\\b(?:mv|cp|rm|mkdir|touch|chmod|ln|patch|unzip|tar\\s+-?x)\\b|\\bgit\\s+(?:apply|commit|checkout|reset|merge|"
            + "rebase|am|stash|mv|rm|restore)\\b|\\b(?:npm|pnpm|yarn|pip3?|cargo|go)\\s+(?:i|install|add|get|build)\\b");
    /** A tool call that changes files in the workspace (posts into the board's outbox do not count). */
    boolean editsFiles(String tool, JSONObject in) {
        String t = tool == null ? "" : tool.toLowerCase(Locale.ROOT);
        String path = in == null ? "" : in.optString("filePath", in.optString("path", ""));
        if (!path.isEmpty() && path.startsWith(outbox().getAbsolutePath()))
            return false;
        if (t.equals("edit") || t.equals("write") || t.equals("patch") || t.equals("multiedit") || t.equals("apply_patch"))
            return true;
        if (t.equals("bash") || t.equals("shell")) {
            String cmd = in == null ? "" : in.optString("command", "");
            if (cmd.contains(outbox().getAbsolutePath()) || cmd.contains("post.sh"))
                return false;
            return WRITES.matcher(cmd).find();
        }
        return false;
    }
    static final int MAX_TURNS = 80, MEMBER_TURNS = 14, HARD_MAX_WORKERS = 8, MIN_WORKERS = 1;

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
        pool = Executors.newFixedThreadPool(parallelCap(a));
        Member c = new Member("coordinator", "coordinator");
        c.model = a.modelName();
        c.brief = "Splits the task, assigns co-workers, reviews results and reports to you.";
        members.add(c);
        try {
            tasks.add(new JSONObject().put("n", 1).put("task", task).put("startedPost", 1).put("outcome", "")
                              .put("verified", false));
        } catch (JSONException ignored) {
        }
    }
    /**
     * Resolves the co-worker and verifier models from their specs ("" = same as chat / same as co-workers). A model
     * that is no longer allowed or available falls back to the chat model.
     */
    void useMemberModels(String workerSpec, String verifierSpec) {
        workerSettings = CoModels.resolve(a, workerSpec);
        fellBack = null;
        if (workerSpec != null && !workerSpec.isEmpty()
                && !CoModels.specId(workerSpec).equals(workerSettings.id()))
            fellBack = CoModels.specId(workerSpec);
        verifierSettings = verifierSpec == null || verifierSpec.isEmpty() ? CoModels.copy(workerSettings)
                                                                          : CoModels.resolve(a, verifierSpec);
        workerLabel = CoModels.label(a, workerSettings);
        verifierLabel = CoModels.label(a, verifierSettings);
    }
    Engine.Settings settingsFor(Member m) {
        if (m.role.equals("worker"))
            return workerSettings;
        if (m.role.equals("verifier"))
            return verifierSettings;
        return settings;
    }
    String modelLabel(String role) {
        return role.equals("worker") ? workerLabel : role.equals("verifier") ? verifierLabel : a.modelName();
    }
    /** Internal safety cap on simultaneous OpenCode processes, from device RAM and cores (not user-facing). */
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

    // ------------------------------------------------------------------ narration into the main chat
    void say(String text) {
        if (text == null || text.trim().isEmpty() || stopped)
            return;
        a.coSay(runProject, runChat, text.trim());
    }

    // ------------------------------------------------------------------ lifecycle (runs on a worker thread)
    /** Blocks until Co mode is finished or stopped. Everything the user should read is narrated with say(). */
    void runBlocking() throws Exception {
        Project.mkdir(dir);
        startOutbox();
        writeBoard();
        Member coord = member("coordinator");
        phase = "Planning";
        changed();
        if (fellBack != null)
            say("The co-worker model " + fellBack + " isn't available any more, so co-workers use the chat model.");
        // A small task (one short line) has one track anyway: skip the coordinator's planning turn.
        JSONObject plan = small(task) ? null : planTurn(coord, PLAN_PROMPT.replace("{RULES}", PLAN_RULES));
        if (plan == null && small(task)) {
            title = shortTitle(task);
            coord.status = "waiting";
            coord.activity = "Waiting for reports";
        }
        // /co always runs a team (at least MIN_WORKERS co-workers + verifier); there is no "answer directly" path.
        plan(plan);
        startWork();
    }
    /** One short line with no code, list or attachment: a single track, so no planning turn is needed. */
    static boolean small(String task) {
        String t = task == null ? "" : task.trim();
        return !t.isEmpty() && t.length() <= 160 && t.indexOf('\n') < 0 && !t.contains("```");
    }
    /** A 2-5 word board title from the task's own words. */
    static String shortTitle(String task) {
        String[] w = task.trim().replaceAll("[\\p{Punct}&&[^'-]]+", " ").trim().split("\\s+");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < w.length && i < 5; i++)
            b.append(i == 0 ? "" : " ").append(w[i]);
        String t = b.toString();
        return t.isEmpty() ? "Co mode" : Character.toUpperCase(t.charAt(0)) + t.substring(1);
    }
    /** The coordinator's planning turn (one retry when the reply is not JSON); null when it gave no usable plan. */
    JSONObject planTurn(Member coord, String prompt) throws Exception {
        prompt = prompt.replace("{MIN}", String.valueOf(MIN_WORKERS)).replace("{MAX}", String.valueOf(HARD_MAX_WORKERS))
                         .replace("{TASK}", task);
        String reply = turn(coord, prompt, true, false);
        checkAbort(coord);
        JSONObject plan = json(reply);
        if (plan == null && !stopped) {
            reply = turn(coord, "Your last reply was not valid JSON. Reply again with ONLY the JSON object described "
                            + "before, nothing else.", true, false);
            checkAbort(coord);
            plan = json(reply);
        }
        coord.status = "waiting";
        coord.activity = "Waiting for reports";
        if (stopped)
            throw new java.io.IOException("Stopped");
        return plan;
    }
    /** Narrates the plan, posts each assigned co-worker's brief on the board and runs the verify/review loop. */
    void startWork() throws Exception {
        // Chat narration stays short; full briefs live on the board / live view.
        List<String> names = new ArrayList<>();
        for (Member m : snapshot())
            if (m.role.equals("worker") && !m.offTask)
                names.add(m.name);
        // no "Plan:" line in the chat: the Co mode card lists the team live (like Antigravity's swarm, the chat
        // gets the coordinator's report, the chatter stays on the board)
        phase = "Working";
        round = 1;
        for (Member m : snapshot())
            if (m.role.equals("worker") && !m.offTask)
                post("coordinator", "@" + m.name + " " + m.brief);
        loop();
    }
    /**
     * A new request in a conversation that already has a board: the same team continues on the same board as a new
     * task section. Members keep their OpenCode sessions and context; the coordinator plans the new task, reassigning
     * existing co-workers by name or adding new ones. Co-workers it does not assign stay idle.
     */
    void continueBlocking() throws Exception {
        Project.mkdir(dir);
        startOutbox();
        Member coord = member("coordinator");
        int no = tasks.size();
        phase = "Planning";
        if (taskMarker(no) == null) {
            Post p = new Post();
            p.from = "you";
            p.text = "New task #" + no + ": " + task.trim();
            p.t = System.currentTimeMillis();
            p.task = no;
            p.to.add("coordinator");
            synchronized (lock) {
                p.n = posts.size() + 1;
                posts.add(p);
                try {
                    tasks.get(no - 1).put("startedPost", p.n);
                } catch (JSONException ignored) {
                }
                taskStart = p.n - 1;
                lastSeen = posts.size();
            }
        }
        writeBoard();
        save();
        changed();
        if (fellBack != null)
            say("The co-worker model " + fellBack + " isn't available any more, so co-workers use the chat model.");
        StringBuilder earlier = new StringBuilder();
        for (int i = 0; i < no - 1; i++) {
            JSONObject t = tasks.get(i);
            String out = t.optString("outcome", "");
            earlier.append(t.optInt("n", i + 1)).append(". ").append(clip(t.optString("task", "").replace('\n', ' '), 300))
                    .append(out.isEmpty() ? "" : " (" + out + ")").append('\n');
        }
        StringBuilder team = new StringBuilder();
        for (Member m : snapshot())
            if (m.role.equals("worker"))
                team.append("- @").append(m.name).append(": ").append(shortBrief(m.brief))
                        .append(m.status.equals("failed") ? " (failed last time)" : "").append('\n');
        if (team.length() == 0)
            team.append("(none yet)\n");
        // A coordinator without a session (it failed before its first reply) gets the earlier board in the prompt.
        String recap = coord.session.isEmpty() ? "The board so far:\n\n" + clip(boardText(0), 12000) + "\n\n" : "";
        JSONObject plan = planTurn(coord, CONTINUE_PROMPT.replace("{RULES}", PLAN_RULES.replace("\"title\":\"2-5 word "
                + "title\"", "\"title\":\"the board title: keep it unless a better 2-5 word title now fits the whole "
                + "board\"")).replace("{TITLE}", title).replace("{BOARD}", new File(dir, "board.md").getAbsolutePath())
                .replace("{TASKS}", earlier.toString()).replace("{NO}", String.valueOf(no))
                .replace("{MEMBERS}", team.toString()).replace("{RECAP}", recap));
        plan(plan);
        startWork();
    }
    /** The section marker post that opens task {@code no}, else null. */
    Post taskMarker(int no) {
        synchronized (lock) {
            for (Post p : posts)
                if (p.task == no)
                    return p;
        }
        return null;
    }
    /**
     * Continues a run restored from state.json after the app process died (update, force stop, low memory):
     * members that were mid-turn continue on their own OpenCode sessions, then the normal verify/review loop runs.
     */
    void resumeBlocking() throws Exception {
        startOutbox();
        if (tasks.size() > 1 && phase.equals("Planning")) {
            continueBlocking(); // a later task that was still being planned: plan it again on the same board
            return;
        }
        if (countRole("worker") == 0) {
            synchronized (lock) {
                members.removeIf(m -> !m.role.equals("coordinator"));
                posts.clear();
            }
            runBlocking();
            return;
        }
        if (phase.equals("Summarizing")) {
            finish(verified ? "verified" : "unverified");
            return;
        }
        if (round < 1)
            round = 1;
        phase = "Working";
        changed();
        for (Member m : snapshot()) {
            if (m.role.equals("monitor") || m.role.equals("coordinator") || m.stopped || m.userPaused)
                continue;
            if (m.nudge || unread(m))
                schedule(m);
        }
        loop();
    }
    void loop() throws Exception {
        Member coord = member("coordinator");
        while (!stopped) {
            waitIdle();
            if (stopped)
                break;
            // No rounds (like Antigravity): the team works until the verifier is satisfied; only the board's turn
            // budget and a coordinator that has nothing left to assign end it early.
            if (totalTurns >= MAX_TURNS)
                break;
            if (allWorkersFailed()) {
                Member any = firstFailed();
                say("All co-workers failed" + (any == null ? "." : ": " + firstLine(any.error)) + " "
                        + (quota(any == null ? "" : any.error) ? "The model's usage limit is reached; switch models or "
                                + "connect a provider, then run /co again."
                                : "I'm stopping here."));
                break;
            }
            // Rolling verification: the verifier checked each report as it came in. Done when every part passed.
            List<Member> open = unverified();
            if (open.isEmpty() && userAssignedAt <= lastVerifiedPost()) {
                verified = true;
                verifiedAt = round;
                break;
            }
            // Nothing open changed files: no verifier turn. Re-dispatch only a part that reported BLOCKED/FAILED.
            boolean anyEdit = false, stuck = false;
            for (Member m : open) {
                anyEdit |= m.edited;
                Post last = lastFrom(m.name, taskStart);
                stuck |= last == null || STUCK.matcher(last.text).find() || m.status.equals("failed");
            }
            if (!anyEdit && !stuck)
                break;
            if (anyEdit) {
            verifierRan = true;
            // Verification of what is still open
            phase = "Verifying";
            changed();
            int before;
            synchronized (lock) {
                before = posts.size();
            }
            StringBuilder who = new StringBuilder();
            for (Member m : open)
                who.append(" @").append(m.name);
            post("coordinator", "@verifier Verify the parts not approved yet:" + who + ". "
                            + (verifierPlan.isEmpty() ? "Review the changed files and run the project's checks." : verifierPlan)
                            + " Re-run the key commands yourself and compare with the evidence reported; do not approve "
                            + "any claim that has no evidence."
                            + " Reply `@coordinator VERIFIED: …` if everything is done and correct, otherwise "
                            + "`@coordinator ISSUES: …` naming who must fix what.");
            final int vb = before;
            waitIdle(() -> {
                Member ver = member("verifier");
                if (ver == null || ver.busy())
                    return false;
                Post v = verdictSince(vb);
                return unverified().isEmpty() || v != null && approves(v.text) && !ISSUES.matcher(v.text).find();
            });
            if (stopped)
                break;
            Post verdict = verdictSince(before);
            boolean ok = (unverified().isEmpty() || verdict != null && approves(verdict.text)
                    && !ISSUES.matcher(verdict.text).find()) && userAssignedAt <= before;
            if (ok) {
                verified = true;
                verifiedAt = round;
                break;
            }
            // A review round only when the verifier asks for fixes (ISSUES); silence or vague replies end the task.
            if (verdict == null || !ISSUES.matcher(verdict.text).find())
                break;
            }
            // Coordinator review → reassign
            phase = "Reviewing";
            changed();
            String rv = turn(coord, REVIEW_PROMPT.replace("{TITLE}", title).replace("{TASK}", task)
                                            .replace("{POSTS}", boardSince(lastSeen)).replace("{MEMBERS}", memberSummary()),
                    true, false);
            coord.status = "waiting";
            coord.activity = "Waiting for reports";
            synchronized (lock) {
                lastSeen = posts.size();
            }
            if (stopped)
                break;
            JSONObject review = json(rv);
            String update = review == null ? "" : review.optString("message", "").trim();
            if (review != null && review.optBoolean("done", false)) {
                break;
            }
            round++;
            phase = "Working";
            int assigned = 0;
            JSONArray as = review == null ? null : review.optJSONArray("assign");
            for (int i = 0; as != null && i < as.length(); i++) {
                JSONObject x = as.optJSONObject(i);
                if (x == null)
                    continue;
                String name = kebab(x.optString("name", ""));
                String t = x.optString("task", "").trim();
                if (name.isEmpty() || t.isEmpty() || name.equals("coordinator") || name.equals("monitor"))
                    continue;
                Member m = member(name);
                if (m == null) {
                    if (countRole("worker") >= HARD_MAX_WORKERS)
                        continue;
                    addWorker(name, t);
                    m = member(name);
                }
                if (m.stopped || !m.role.equals("worker") && !m.role.equals("verifier"))
                    continue;
                if (m.status.equals("failed"))
                    m.status = "waiting";
                m.offTask = false;
                m.verified = false;
                m.fixCycles = 0;
                post("coordinator", "@" + name + " " + t);
                assigned++;
            }
            idleReviews = assigned == 0 ? idleReviews + 1 : 0;
            if (idleReviews >= 2)
                break; // the coordinator twice had nothing concrete to hand out: report what the team has
            if (assigned == 0) {
                // Nothing parsed: send the verifier's findings back to every live co-worker.
                post("coordinator", "@all Fix the issues the verifier reported above that concern "
                                + "your part, then report to @coordinator.");
            }
        }
        if (stopped)
            throw new java.io.IOException("Stopped");
        finish(verified ? "verified" : "unverified");
    }
    void finish(String result) throws Exception {
        Member coord = member("coordinator");
        if (!result.equals("answered")) {
            phase = "Summarizing";
            changed();
            String report = turn(coord, FINAL_PROMPT.replace("{TITLE}", title).replace("{OUTCOME}",
                    result.equals("verified") ? (verifierRan ? "verified by @verifier" : "read-only work, each report carries its own evidence") : "not fully verified")
                                                .replace("{BOARD}", clip(boardText(taskStart), 24000)).replace("{TASK}", task),
                    true, false);
            coord.status = "waiting";
            coord.activity = "Waiting for reports";
            if (stopped)
                throw new java.io.IOException("Stopped");
            if (report.trim().isEmpty() || json(report) != null && report.trim().startsWith("{"))
                report = fallbackReport();
            say(report);
            closing = true; // the closing post is for the record; it wakes nobody
            post("coordinator", "@all Done. Final summary sent to the user.");
        }
        outcome = result;
        phase = "Done";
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
                    engine.stop(p); // a leftover turn (late chatter) has nothing left to add
                if (!m.status.equals("failed") && !m.status.equals("stopped"))
                    m.status = "done";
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
                if (!m.status.equals("failed") && !m.status.equals("done"))
                    m.status = "stopped";
                m.queued = false;
            }
        }
        live = false;
        ended = System.currentTimeMillis();
        pool.shutdownNow();
        save();
        changed();
    }
    void checkAbort(Member coord) throws java.io.IOException {
        if (stopped)
            throw new java.io.IOException("Stopped");
        if (!coord.error.isEmpty()) {
            String why = firstLine(coord.error);
            throw new java.io.IOException("The coordinator could not start: " + why
                    + (quota(coord.error) ? "\n\nThe model's usage limit is reached. Switch models or connect a provider, "
                                    + "then run /co again." : ""));
        }
    }
    void waitIdle() throws InterruptedException {
        waitIdle(null);
    }
    /** Waits until no member is busy, or until {@code enough} says the phase is settled (null: only idle). */
    void waitIdle(java.util.function.BooleanSupplier enough) throws InterruptedException {
        long lastSave = System.currentTimeMillis();
        while (!stopped) {
            Thread.sleep(400);
            if (enough != null && enough.getAsBoolean())
                return;
            if (engine.isCancelled()) {
                stop();
                return;
            }
            boolean busy = false;
            synchronized (lock) {
                for (Member m : members)
                    if (!m.userPaused && !m.stopped)
                        busy |= m.busy();
            }
            if (System.currentTimeMillis() - lastSave > 5000) {
                save();
                lastSave = System.currentTimeMillis();
            }
            if (!busy) {
                Thread.sleep(300); // let a just-finished turn post and wake the next member
                synchronized (lock) {
                    for (Member m : members)
                        if (!m.userPaused && !m.stopped)
                            busy |= m.busy();
                }
                if (!busy)
                    return;
            }
        }
    }
    static final Pattern RESULT_DONE = Pattern.compile("(?im)^\\W*RESULT\\W*:?\\s*DONE\\b|\\[done\\]");
    static final Pattern ISSUES = Pattern.compile("\\bISSUES\\b");
    static final Pattern STUCK = Pattern.compile("(?im)^\\W*RESULT\\W*:?\\s*(BLOCKED|FAILED)\\b");
    static final Pattern VERIFIED = Pattern.compile("\\bVERIFIED\\b");
    /** A co-worker's finished-work report (RESULT: DONE or [done]), which goes to the verifier. */
    static boolean isReport(String text) {
        return RESULT_DONE.matcher(text).find();
    }
    /** "@name · Usage limit · retry 1/3 in 20s" for a member waiting to retry, else "". */
    String retryLine() {
        for (Member m : snapshot())
            if (m.activity.startsWith("Usage limit · retry"))
                return "@" + m.name + " · " + m.activity;
        return "";
    }
    /** Live co-workers (not failed or stopped) whose latest report the verifier has not approved yet. */
    List<Member> unverified() {
        List<Member> out = new ArrayList<>();
        for (Member m : snapshot())
            if (m.role.equals("worker") && !m.offTask && !m.stopped && !m.status.equals("failed") && !m.verified)
                out.add(m);
        return out;
    }
    /** An empty reply, or one that says only NOOP (nothing new to do): never posted. */
    static boolean isNoop(String reply) {
        String r = reply == null ? "" : reply.trim().replaceAll("[`*_.\\s]", "");
        return r.isEmpty() || r.equalsIgnoreCase("noop");
    }
    /** The verifier's latest post since {@code after} that gives a verdict (VERIFIED or ISSUES), else its last post. */
    Post verdictSince(int after) {
        synchronized (lock) {
            for (int i = posts.size() - 1; i >= after && i >= 0; i--) {
                Post p = posts.get(i);
                if (p.from.equals("verifier") && Pattern.compile("(?i)\\b(VERIFIED|ISSUES)\\b").matcher(p.text).find())
                    return p;
            }
        }
        return lastFrom("verifier", after);
    }
    static boolean approves(String text) {
        String u = stripMentions(text).replace("*", "").replace("`", "").trim().toUpperCase(Locale.ROOT);
        if (u.startsWith("VERIFIED"))
            return true;
        if (u.startsWith("ISSUES") || u.startsWith("NOT VERIFIED"))
            return false;
        int v = u.indexOf("VERIFIED:"), i = u.indexOf("ISSUES:");
        if (u.contains("NOT VERIFIED") || u.contains("UNVERIFIED"))
            return false;
        return v >= 0 && (i < 0 || v < i);
    }
    /**
     * A verifier post that signs off a part: the VERIFIED format, or (models often skip it) plain words of approval
     * with no ISSUES and no failure. Used for rolling, per-part approval; a round verdict still uses approves().
     */
    static boolean approvesPart(String text) {
        if (approves(text))
            return true;
        String u = text.toUpperCase(Locale.ROOT);
        if (ISSUES.matcher(text).find() || u.contains("NOT VERIFIED") || u.contains("UNVERIFIED")
                || Pattern.compile("\\b(FAIL(S|ED|URE)?|BROKEN|MISSING|INCORRECT|WRONG|CANNOT CONFIRM)\\b").matcher(u).find())
            return false;
        return Pattern.compile("\\b(VERIFIED|CONFIRMED|APPROVED?|ALL (KEY )?(CHECKS|CLAIMS|TESTS) (PASS|PASSED|CONFIRMED)|LOOKS? (GOOD|CORRECT))\\b")
                .matcher(u).find();
    }
    static boolean quota(String e) {
        String low = e == null ? "" : e.toLowerCase(Locale.ROOT);
        return low.contains("quota") || low.contains("rate limit") || low.contains("429") || low.contains("insufficient")
                || low.contains("credit") || low.contains("usage limit");
    }
    boolean allWorkersFailed() {
        int w = 0, f = 0;
        synchronized (lock) {
            for (Member m : members)
                if (m.role.equals("worker") && !m.offTask) {
                    w++;
                    if (m.status.equals("failed") || m.status.equals("paused"))
                        f++;
                }
        }
        return w > 0 && w == f;
    }
    Member firstFailed() {
        for (Member m : snapshot())
            if (!m.error.isEmpty())
                return m;
        return null;
    }
    String fallbackReport() {
        StringBuilder b = new StringBuilder("**" + title + "**: " + (verified ? "verified." : "finished without approval.")
                + "\n\n");
        for (Member m : snapshot()) {
            if (!m.role.equals("worker") || m.offTask)
                continue;
            Post p = lastFrom(m.name, taskStart);
            b.append("- **@").append(m.name).append("**: ")
                    .append(p == null ? (m.error.isEmpty() ? "no report" : "failed: " + firstLine(m.error))
                                      : clip(stripMentions(p.text), 300))
                    .append('\n');
        }
        return b.toString();
    }

    static JSONObject json(String reply) {
        if (reply == null)
            return null;
        String r = reply.replaceAll("(?s)```(?:json)?", "");
        int s = r.indexOf('{'), e = r.lastIndexOf('}');
        if (s < 0 || e <= s)
            return null;
        try {
            return new JSONObject(r.substring(s, e + 1));
        } catch (JSONException ex) {
            return null;
        }
    }
    static String kebab(String s) {
        return s.toLowerCase(Locale.ROOT).replace("@", "").replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
    }
    /**
     * Build members from the coordinator's JSON plan; fall back to one co-worker doing the whole task. A name that
     * matches an existing co-worker (a later task on the same board) reassigns it: new brief, same session and context.
     * Only the co-workers named here work on this task; the verifier and monitor are added once per board.
     */
    void plan(JSONObject o) {
        List<String> assigned = new ArrayList<>();
        if (o != null) {
            String t = o.optString("title", "").trim();
            if (!t.isEmpty())
                title = t;
            verifierPlan = o.optString("verifier", "");
            JSONArray w = o.optJSONArray("workers");
            for (int i = 0; w != null && i < w.length() && assigned.size() < HARD_MAX_WORKERS; i++) {
                JSONObject x = w.optJSONObject(i);
                if (x == null)
                    continue;
                String name = kebab(x.optString("name", "worker-" + (i + 1)));
                String ev = x.optString("evidence", "").trim();
                String brief = "Owns: " + x.optString("owns", "?") + ". Must not touch: " + x.optString("avoid", "files owned "
                                  + "by other members") + ". Done when: " + x.optString("done", "the piece works") + "."
                        + " Evidence to report: " + (ev.isEmpty() ? "the commands you ran and files you read, with their key output" : ev)
                        + ".";
                Member ex = member(name);
                if (!name.isEmpty() && ex != null && ex.role.equals("worker") && !assigned.contains(name)) {
                    reassign(ex, brief);
                    assigned.add(name);
                    continue;
                }
                if (name.isEmpty() || ex != null || name.equals("verifier") || name.equals("monitor")
                        || name.equals("coordinator") || name.equals("all") || name.equals("you"))
                    name = freeName("worker", i + 1);
                if (countRole("worker") >= HARD_MAX_WORKERS)
                    continue;
                addWorker(name, brief);
                assigned.add(name);
            }
        }
        // Generic minimum team, independent of what the task is: a hands-on track and an independent cross-check.
        if (assigned.isEmpty()) {
            String brief = "Owns: the whole task, hands-on: investigate with tool calls (run commands, read "
                    + "files) and make any changes the task needs. Must not touch: nothing outside the task. Done when: "
                    + "the task is answered or implemented and checked. Evidence to report: every command run and file "
                    + "read, with the key output.";
            Member ex = member("investigate");
            if (ex == null && countRole("worker") >= HARD_MAX_WORKERS)
                for (Member m : snapshot())
                    if (m.role.equals("worker")) {
                        ex = m;
                        break;
                    }
            if (ex != null && ex.role.equals("worker")) {
                reassign(ex, brief);
                assigned.add(ex.name);
            } else {
                String name = ex == null ? "investigate" : freeName("investigate", 2);
                addWorker(name, brief);
                assigned.add(name);
            }
        }
        if (assigned.size() < MIN_WORKERS) {
            String first = assigned.get(0);
            addWorker(member("cross-check") == null ? "cross-check" : freeName("cross-check", 2),
                    "Owns: an independent cross-check of the task: establish the same facts or results with DIFFERENT "
                    + "commands, files or sources than @" + first + " uses, and report where you agree or disagree. "
                    + "Must not touch: files @" + first + " edits (read-only on those). Done when: every key fact has "
                    + "independent evidence. Evidence to report: every command run and file read, with the key output.");
        }
        if (member("verifier") == null) {
            Member v = new Member("verifier", "verifier");
            v.brief = "Checks each co-worker's report as soon as it is posted: re-runs the key commands, reads the changed "
                    + "files, runs the checks; sends issues to the author and posts `@coordinator VERIFIED @<author>` "
                    + "for each part that is right.";
            v.model = verifierLabel;
            synchronized (lock) {
                members.add(v);
            }
        }
        if (member("monitor") == null) {
            Member mon = new Member("monitor", "monitor");
            mon.brief = "Native watcher: reports failures and stalls to the coordinator.";
            mon.model = "native";
            synchronized (lock) {
                members.add(mon);
            }
        }
        try {
            Project.write(new File(dir, "co.json"), new JSONObject().put("title", title).put("task", task).toString());
        } catch (Exception ignored) {
        }
        changed();
    }
    /** Gives an existing co-worker a new brief for this task (its session and context stay). */
    void reassign(Member m, String brief) {
        synchronized (lock) {
            m.brief = brief;
            m.offTask = false;
            m.verified = false;
            m.edited = false;
            m.fixCycles = 0;
            if (m.status.equals("failed")) {
                m.status = "waiting";
                m.error = "";
            }
        }
    }
    /** {@code base-n} (n counting up from {@code from}) that no member uses yet. */
    String freeName(String base, int from) {
        int n = Math.max(1, from);
        while (member(base + "-" + n) != null)
            n++;
        return base + "-" + n;
    }
    /** A new co-worker on this task, listed before the verifier and monitor. */
    void addWorker(String name, String brief) {
        Member m = new Member(name, "worker");
        m.brief = brief;
        m.model = modelLabel(m.role);
        synchronized (lock) {
            int at = members.size();
            for (int i = 0; i < members.size(); i++)
                if (members.get(i).role.equals("verifier") || members.get(i).role.equals("monitor")) {
                    at = i;
                    break;
                }
            members.add(at, m);
        }
    }
    static String shortBrief(String brief) {
        String s = brief.replaceFirst("^Owns: ", "");
        int i = s.indexOf(". Must not touch");
        if (i > 0)
            s = s.substring(0, i);
        return clip(s, 160);
    }

    // ------------------------------------------------------------------ board
    Post post(String from, String text) {
        return post(from, text, false);
    }
    /** mid: posted by a member during its turn (outbox); it is not narrated in the chat as a result. */
    Post post(String from, String text, boolean mid) {
        Post p = new Post();
        p.from = from;
        p.text = text.trim();
        p.t = System.currentTimeMillis();
        Matcher m = Pattern.compile("@([a-z0-9][a-z0-9-]*)").matcher(p.text.toLowerCase(Locale.ROOT));
        while (m.find())
            if (!p.to.contains(m.group(1)) && !m.group(1).equals(from))
                p.to.add(m.group(1));
        Member src = member(from);
        boolean report = src != null && src.role.equals("worker") && isReport(p.text);
        boolean issues = src != null && src.role.equals("verifier") && ISSUES.matcher(p.text).find();
        // A finished report always reaches the verifier at once (rolling verification), even if it named nobody.
        Member ver = member("verifier");
        // Read-only work (no file changed) needs no second agent: its report carries its own evidence.
        boolean readOnly = report && !src.edited;
        if (readOnly)
            p.to.remove("verifier");
        else if (report && ver != null && !ver.stopped && !p.to.contains("verifier"))
            p.to.add("verifier");
        if (report && !readOnly)
            verifierRan = true;
        if (p.to.isEmpty())
            p.to.add(from.equals("coordinator") ? "all" : "coordinator");
        List<Member> wake = new ArrayList<>();
        List<String> approved = new ArrayList<>();
        synchronized (lock) {
            p.n = posts.size() + 1;
            posts.add(p);
            Member author = member(from);
            if (author != null) {
                author.lastPost = p.n;
                author.log.add(new Entry("post", p.text));
            }
            if (readOnly)
                selfVerifiedPost = p.n;
            if (report) {
                author.verified = readOnly; // a new report with changes needs a new check
                author.offTask = false; // an idle co-worker that reports takes part in this task's verification
            }
            if (author != null && author.role.equals("verifier") && approvesPart(p.text) && !issues) {
                // VERIFIED for the authors it names, else for the reports that woke this verifier turn.
                for (Member w : members)
                    if (w.role.equals("worker") && (p.to.contains(w.name) || author.wokenBy.contains(w.name)
                            && !p.text.toLowerCase(Locale.ROOT).matches("(?s).*@[a-z0-9-]+.*@[a-z0-9-]+.*")))
                        if (!w.verified) {
                            w.verified = true;
                            approved.add(w.name);
                        }
            }
            boolean peer = author != null && !author.role.equals("coordinator");
            for (Member x : members) {
                if (x.name.equals(from) || x.role.equals("monitor") || x.role.equals("coordinator"))
                    continue;
                if (!mentions(p, x) || x.stopped || from.equals("monitor"))
                    continue;
                // The verification pipeline: a report wakes the verifier, the verifier's ISSUES wake the author.
                if (report && x.role.equals("verifier")) {
                    wake.add(x);
                    continue;
                }
                if (issues && x.role.equals("worker")) {
                    x.verified = false;
                    if (++x.fixCycles <= MAX_FIX_CYCLES)
                        wake.add(x);
                    continue;
                }
                if (peer) {
                    // No ping-pong: a reply never wakes the member whose post started that turn, and peers can wake a
                    // member only a few times per round. The post stays on the board; it is read on the next turn.
                    if (author.wokenBy.contains(x.name))
                        continue;
                    if (x.peerWakeRound != round) {
                        x.peerWakeRound = round;
                        x.peerWakes = 0;
                    }
                    if (x.peerWakes >= PEER_WAKES_PER_ROUND)
                        continue;
                    x.peerWakes++;
                }
                wake.add(x);
            }
        }
        writeBoard();
        changed();
        deliverLive(p);
        // Short progress lines in the chat; the full report is on the board / live view.
        Member author = member(from);
        // progress and approvals stay on the board and in the Co mode card; the chat only hears a stall
        if (!mid && author != null && live && (p.to.contains("coordinator") || report)) {
            if (author.role.equals("monitor"))
                say("⚠ " + clip(firstLine(stripMentions(p.text)).replaceFirst("^Co-worker ", ""), 120));
        }
        if (System.currentTimeMillis() - lastSaveMs > 1500)
            save();
        if (!stopped)
            for (Member x : wake) schedule(x);
        return p;
    }
    /**
     * Delivers a post at once to every mentioned member that is mid-turn, as a new user message in its running
     * OpenCode session (steering), instead of waiting for its turn to end. Never back to the author, never from the
     * monitor, and at most MAX_STEERS_PER_TURN per turn (no reply storms). Sleeping members are woken as before.
     */
    void deliverLive(Post p) {
        if (stopped || p.from.equals("monitor"))
            return;
        List<Member> targets = new ArrayList<>();
        synchronized (lock) {
            for (Member x : members)
                if (!x.name.equals(p.from) && !x.role.equals("monitor") && !x.userPaused && !x.stopped
                        && x.turnStart > 0 && x.proc.get() != null && mentions(p, x)
                        && x.steersThisTurn < MAX_STEERS_PER_TURN)
                    targets.add(x);
        }
        for (Member x : targets) {
            String msg = p.from.equals("you")
                    ? "Message from the user (board post #" + p.n + "):\n" + stripMentions(p.text)
                            + (x.role.equals("coordinator") ? "\n\nTake it into account now; keep the reply format you "
                                            + "were asked for." : "\n\nTake it into account in your current work.")
                    : "Board message #" + p.n + " from @" + p.from + ":\n" + p.text
                            + (x.role.equals("coordinator") ? "\n\n(Take it into account; keep the reply format you were "
                                            + "asked for.)" : "\n\n(Take it into account and continue your work. Answer on "
                                            + "the board only if it asks you something.)");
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
     * A message the user typed in the chat while this run works: posted on the board for @coordinator and delivered
     * now — into the coordinator's running turn, or (coordinator idle) through a short coordinator turn that answers
     * the user and redirects co-workers. Never stops the run. False when the run cannot take it (it is ending).
     */
    boolean userMessage(String text) {
        Member coord = member("coordinator");
        if (!live || stopped || coord == null || text.trim().isEmpty())
            return false;
        boolean busy;
        synchronized (lock) {
            busy = coord.turnStart > 0 && coord.proc.get() != null;
        }
        // While the coordinator writes the final summary (or the run ends) a message would be swallowed by that turn:
        // refuse it, so the app queues it and sends it as the next turn once the run is over.
        if (!phase.equals("Working") && !phase.equals("Verifying") && !phase.equals("Reviewing"))
            return false;
        Post p = post("you", "@coordinator " + text.trim());
        if (p.steered.contains("coordinator"))
            return true;
        try {
            pool.execute(() -> coordinatorReply(p));
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }
    /** Coordinator turn for a user message that arrived while it was idle (or that its running turn missed). */
    void coordinatorReply(Post p) {
        Member coord = member("coordinator");
        if (coord == null || stopped || !live)
            return;
        String rv = turn(coord, USER_PROMPT.replace("{TITLE}", title).replace("{TEXT}", stripMentions(p.text))
                                        .replace("{TASK}", task).replace("{POSTS}", boardSince(lastSeen))
                                        .replace("{MEMBERS}", memberSummary()),
                true, false);
        synchronized (lock) {
            if (coord.status.equals("thinking") || coord.status.equals("tool")) {
                coord.status = "waiting";
                coord.activity = "Waiting for reports";
            }
        }
        if (stopped)
            return;
        JSONObject o = json(rv);
        String reply = o == null ? (rv.trim().startsWith("{") ? "" : rv.trim()) : o.optString("message", "").trim();
        if (!reply.isEmpty())
            say(clip(reply, 1200));
        JSONArray as = o == null ? null : o.optJSONArray("assign");
        for (int i = 0; as != null && i < as.length(); i++) {
            JSONObject x = as.optJSONObject(i);
            if (x == null)
                continue;
            String name = kebab(x.optString("name", ""));
            String t = x.optString("task", "").trim();
            Member m = member(name);
            if (m == null || t.isEmpty() || m.stopped || m.role.equals("coordinator") || m.role.equals("monitor"))
                continue;
            if (m.status.equals("failed"))
                m.status = "waiting";
            m.offTask = false;
            m.verified = false;
            m.fixCycles = 0;
            userAssignedAt = post("coordinator", "@" + name + " " + t).n;
        }
        changed();
    }
    long lastSaveMs;
    final java.util.Map<String, String> saidProgress = new java.util.HashMap<>();
    /** "✓ name done · 2 still working" from a co-worker's RESULT line. */
    String progressLine(String from, String text) {
        String status = "done", why = "";
        Matcher r = Pattern.compile("(?im)^\\W*RESULT\\W*:?\\s*(DONE|BLOCKED|FAILED)\\b[:\\s-]*(.*)$").matcher(text);
        while (r.find()) {
            status = r.group(1).toLowerCase(Locale.ROOT);
            why = r.group(2).trim();
        }
        int still = 0;
        for (Member m : snapshot())
            if (m.role.equals("worker") && !m.name.equals(from) && m.busy())
                still++;
        String tail = still == 0 ? "" : " · " + still + " still working";
        if (status.equals("blocked"))
            return "⏸ " + from + " blocked" + (why.isEmpty() ? "" : ": " + clip(why, 90)) + tail;
        if (status.equals("failed"))
            return "✗ " + from + " failed" + (why.isEmpty() ? "" : ": " + clip(why, 90)) + tail;
        return "✓ " + from + " done" + tail;
    }
    boolean mentions(Post p, Member x) {
        for (String t : p.to) {
            if (t.equals(x.name))
                return true;
            if (t.equals("all") && !x.role.equals("verifier"))
                return true;
            int dash = x.name.lastIndexOf('-');
            if (dash > 0 && x.name.substring(0, dash).equals(t) && x.name.substring(dash + 1).matches("\\d+"))
                return true; // @fix wakes fix-1 … fix-4
        }
        return false;
    }
    boolean unread(Member x) {
        synchronized (lock) {
            for (Post p : posts)
                if (p.n > x.readUpTo && p.n > taskStart && !p.from.equals(x.name) && mentions(p, x)
                        && !x.steeredPosts.contains(p.n)) // an earlier task's posts wake nobody
                    return true;
        }
        return false;
    }
    /** Number of the verifier's latest VERIFIED post (0 when none). */
    int lastVerifiedPost() {
        synchronized (lock) {
            for (int i = posts.size() - 1; i >= 0; i--)
                if (posts.get(i).from.equals("verifier") && approvesPart(posts.get(i).text))
                    return Math.max(selfVerifiedPost, posts.get(i).n);
        }
        return selfVerifiedPost;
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
        StringBuilder s = new StringBuilder("#").append(p.n).append(" @").append(p.from).append(" →");
        for (String t : p.to) s.append(" @").append(t);
        return s.append(" (").append(new java.text.SimpleDateFormat("HH:mm", Locale.US).format(new Date(p.t))).append(")")
                .toString();
    }
    String boardText(int from) {
        StringBuilder b = new StringBuilder("# Co mode board: ").append(title).append("\n\n");
        synchronized (lock) {
            if (tasks.size() > 1) {
                b.append("Tasks:\n");
                for (JSONObject t : tasks)
                    b.append(t.optInt("n")).append(". ").append(clip(t.optString("task").trim().replace('\n', ' '), 400))
                            .append(" (from #").append(t.optInt("startedPost")).append(")\n");
                b.append("\nCurrent task (#").append(tasks.size()).append("): ");
            } else
                b.append("Task: ");
            b.append(task).append("\n\n");
            b.append("Members:\n");
            for (Member m : members)
                b.append("- @").append(m.name).append(" (").append(m.role).append(")")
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
    String memberSummary() {
        StringBuilder b = new StringBuilder();
        for (Member m : snapshot())
            if (m.role.equals("worker"))
                b.append("- @").append(m.name).append(": ").append(m.offTask ? "idle, not on this task" : m.status)
                        .append(m.error.isEmpty() ? "" : " (" + firstLine(m.error) + ")").append('\n');
        return b.toString();
    }
    void writeBoard() {
        try {
            Project.write(new File(dir, "board.md"), boardText(0));
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ member turns
    void schedule(Member m) {
        synchronized (lock) {
            if (m.queued || m.turnStart > 0 || stopped || closing || m.userPaused || m.stopped)
                return;
            if (m.taskTurns >= MEMBER_TURNS || totalTurns >= MAX_TURNS) {
                m.activity = "Turn limit reached";
                return;
            }
            m.queued = true;
            m.status = "queued";
        }
        changed();
        try {
            pool.execute(() -> {
                synchronized (lock) {
                    m.queued = false;
                    if (stopped || m.userPaused || m.stopped) {
                        if (m.status.equals("queued"))
                            m.status = "waiting";
                        return;
                    }
                    totalTurns++;
                }
                String prompt;
                int upTo;
                synchronized (lock) {
                    upTo = posts.size();
                    m.wokenBy.clear();
                    for (Post q : posts)
                        if (q.n > m.readUpTo && !q.from.equals(m.name) && mentions(q, m))
                            m.wokenBy.add(q.from);
                }
                if (!m.started) {
                    m.started = true;
                    prompt = "You are @" + m.name + " (" + (m.role.equals("worker") ? "co-worker" : m.role)
                            + ") in Co mode \"" + title + "\".\n\nOverall task: " + task + "\n\nYour brief: " + m.brief
                            + "\n\nThe board so far:\n\n" + boardText(taskStart)
                            + "\nDo your part now. Your final reply is posted to the board: start it with @mentions.";
                } else if (m.nudge) {
                    m.nudge = false;
                    prompt = "The app was restarted while you were working, so your last turn was cut off. Continue "
                            + "your current task from where you stopped (check what you already did first), then post "
                            + "your report as @" + m.name + ".\n\nNew posts on the board since your last turn:\n\n"
                            + boardSince(m.readUpTo);
                } else
                    prompt = "New posts on the board since your last turn:\n\n" + boardSince(m.readUpTo)
                            + "\nContinue as @" + m.name + ". Your final reply is posted to the board: start it with @mentions.";
                m.readUpTo = upTo;
                String reply = turn(m, prompt, false, true);
                pollOutbox(m.name);
                synchronized (lock) {
                    if (!m.status.equals("failed") && !m.status.equals("paused") && !m.status.equals("stopped"))
                        m.status = "waiting";
                    if (m.status.equals("waiting"))
                        m.activity = "Waiting on the board";
                }
                if (m.role.equals("worker") && !m.error.isEmpty() && !stopped)
                    post("monitor", "@coordinator Co-worker @" + m.name + " failed: " + firstLine(m.error));
                if (!isNoop(reply) && !stopped && !m.stopped)
                    post(m.name, reply.trim());
                else
                    changed();
                if (!stopped && !m.userPaused && !m.stopped && m.error.isEmpty() && unread(m))
                    schedule(m);
            });
        } catch (RejectedExecutionException ignored) {
            m.queued = false;
        }
    }

    /** One OpenCode turn for a member on its own session. Returns the reply text. */
    String turn(Member m, String prompt, boolean readOnly, boolean withPolicy) {
        if (m.role.equals("coordinator") && !Thread.holdsLock(coordTurn))
            synchronized (coordTurn) {
                return turn(m, prompt, readOnly, withPolicy);
            }
        StringBuilder text = new StringBuilder();
        List<String> missed = new ArrayList<>();
        synchronized (lock) {
            m.steersThisTurn = 0;
            m.turns++;
            m.taskTurns++;
            m.error = "";
            m.turnStart = System.currentTimeMillis();
            m.status = "thinking";
            m.said = "";
            m.activity = "Thinking";
            m.log.add(new Entry("prompt", clip(prompt, 6000)));
        }
        changed();
        String runPrompt = prompt;
        for (int attempt = 0;; attempt++) {
        try {
            missed = engine.run(cwd, settingsFor(m), runPrompt, m.session, readOnly, withPolicy ? policy : null, dir,
                    ev -> a.coPermission(m.name, ev, dir), line -> {
                        try {
                            JSONObject e = new JSONObject(line);
                            String id = e.optString("sessionID");
                            if (!id.isEmpty())
                                m.session = id;
                            JSONObject part = e.optJSONObject("part");
                            String type = e.optString("type");
                            if ("text".equals(type) && part != null) {
                                String t = part.optString("text").trim();
                                if (!t.isEmpty()) {
                                    text.append(text.length() > 0 ? "\n\n" : "").append(t);
                                    synchronized (lock) {
                                        m.log.add(new Entry("text", clip(a.redact(t), 8000)));
                                        m.status = "thinking";
                                        if (m.said.isEmpty())
                                        m.activity = t.startsWith("{") || t.startsWith("```")
                                                ? (m.role.equals("coordinator") ? "Planning the team" : "Working")
                                                : firstLine(stripMentions(t));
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
                                if (m.role.equals("coordinator")) {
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
                                                in.optString("url", "")))));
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
                                boolean wrote = m.role.equals("worker") && editsFiles(tool, in);
                                synchronized (lock) {
                                    m.status = "tool";
                                    if (wrote)
                                        m.edited = true;
                                    if (m.said.isEmpty())
                                    m.activity = tool.startsWith("browser_") ? MainActivity.browserVerb(tool, false)
                                            : a.progressLine(tool, tool + "  " + firstLine(what)).replaceFirst(" $", "");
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
            if (m.error.isEmpty() && !m.userPaused && !m.stopped)
                m.error = Ui.message(e);
        } finally {
            m.proc.set(null);
        }
            // Usage limit / rate limit: wait and try again (30 s, 1 min, 2 min); the member stays busy meanwhile.
            if (attempt >= Engine.RETRY_WAITS.length || !quota(m.error) || stopped || m.stopped || m.userPaused)
                break;
            int wait = Engine.RETRY_WAITS[attempt];
            synchronized (lock) {
                m.log.add(new Entry("error", m.error));
                m.status = "queued";
            }
            boolean cut = false;
            for (int left = wait; left > 0 && !stopped && !m.stopped && !m.userPaused; left--) {
                synchronized (lock) {
                    m.activity = "Usage limit · retry " + (attempt + 1) + "/" + Engine.RETRY_WAITS.length + " in " + left
                            + "s";
                }
                changed();
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    cut = true;
                    break;
                }
            }
            if (cut || stopped || m.stopped || m.userPaused)
                break;
            synchronized (lock) {
                m.error = "";
                m.status = "thinking";
                m.activity = "Retrying";
            }
            text.setLength(0);
            if (!m.session.isEmpty())
                runPrompt = "Your last turn stopped on the model's usage limit. Continue from where you stopped and "
                        + "finish what was asked.";
            changed();
        }
        // Posts steered into this turn that never reached its session: back to unread, so they wake it as before
        // (a user message the coordinator missed gets its own reply turn).
        List<Post> userMissed = new ArrayList<>();
        synchronized (lock) {
            for (String msg : missed) {
                Integer n = m.steeredText.remove(msg);
                if (n == null)
                    continue;
                m.steeredPosts.remove(n);
                if (m.role.equals("coordinator") && n >= 1 && n <= posts.size() && posts.get(n - 1).from.equals("you"))
                    userMissed.add(posts.get(n - 1));
            }
            m.steeredText.clear();
        }
        for (Post p : userMissed)
            try {
                pool.execute(() -> coordinatorReply(p));
            } catch (RejectedExecutionException ignored) {
            }
        synchronized (lock) {
            if (m.turnStart > 0)
                m.busyMs += System.currentTimeMillis() - m.turnStart;
            m.turnStart = 0;
            m.said = "";
            if (m.userPaused) {
                m.status = "paused";
                m.activity = "Paused by you";
                m.error = "";
            } else if (m.stopped) {
                m.status = "stopped";
                m.activity = "Stopped by you";
                m.error = "";
            } else if (!m.error.isEmpty() && !stopped) {
                boolean q = quota(m.error);
                m.status = "failed";
                m.activity = (q ? "Usage limit: " : "Failed: ") + firstLine(m.error);
                m.log.add(new Entry("error", m.error));
            }
        }
        changed();
        return a.redact(text.toString());
    }

    // ------------------------------------------------------------------ CoView.Source (called from the WebView thread)
    @Override
    public String state(int since) {
        try {
            JSONObject o = new JSONObject();
            synchronized (lock) {
                o.put("title", title).put("task", task).put("live", live).put("outcome", outcome).put("phase", phase)
                        .put("started", started).put("ended", ended)
                        .put("now", System.currentTimeMillis()).put("verified", verified).put("postCount", posts.size())
                        .put("verifierPlan", verifierPlan).put("verifierRan", verifierRan).put("lastSeen", lastSeen).put("totalTurns", totalTurns)
                        .put("workerModel", CoModels.specOf(workerSettings))
                        .put("verifierModel", CoModels.specOf(verifierSettings));
                JSONArray ms = new JSONArray();
                for (Member m : members) ms.put(memberJson(m));
                o.put("members", ms);
                JSONArray ts = new JSONArray();
                for (int i = 0; i < tasks.size(); i++) {
                    JSONObject t = new JSONObject(tasks.get(i).toString());
                    if (i == tasks.size() - 1)
                        t.put("task", task).put("outcome", outcome).put("verified", verified);
                    ts.put(t);
                }
                o.put("tasks", ts).put("taskNo", tasks.size());
                JSONArray ps = new JSONArray();
                for (Post p : posts)
                    if (p.n > since)
                        ps.put(postJson(p));
                o.put("posts", ps);
            }
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }
    JSONObject memberJson(Member m) throws JSONException {
        JSONObject j = new JSONObject();
        long run = m.turnStart > 0 ? m.turnStart : 0;
        j.put("name", m.name).put("role", m.role).put("status", m.status).put("activity", m.activity)
                .put("model", m.model).put("turns", m.turns).put("steps", m.steps).put("tokens", m.tokens)
                .put("busyMs", m.busyMs).put("runningSince", run).put("brief", m.brief).put("paused", m.userPaused)
                .put("stopped", m.stopped).put("error", firstLine(m.error)).put("logCount", m.log.size())
                .put("session", m.session).put("readUpTo", m.readUpTo).put("started", m.started)
                .put("lastPost", m.lastPost).put("taskTurns", m.taskTurns).put("offTask", m.offTask)
                .put("edited", m.edited);
        JSONArray tail = new JSONArray();
        for (int i = Math.max(0, m.log.size() - 3); i < m.log.size(); i++) {
            Entry e = m.log.get(i);
            if (e.k.equals("prompt"))
                continue;
            tail.put(new JSONObject().put("k", e.k).put("x", clip(e.x, 240)));
        }
        j.put("tail", tail);
        return j;
    }
    static JSONObject postJson(Post p) throws JSONException {
        JSONObject j = new JSONObject().put("n", p.n).put("from", p.from).put("to", new JSONArray(p.to)).put("text", p.text)
                .put("t", p.t);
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
    @Override
    public void send(String text) {
        if (!live || text == null || text.trim().isEmpty())
            return;
        String t = text.trim();
        if (!t.contains("@"))
            t = "@all " + t;
        post("you", t);
    }
    @Override
    public void control(String name, String action) {
        if (action.equals("stopAll")) {
            ui.post(() -> a.stopCo());
            return;
        }
        Member m = member(name);
        if (m == null || m.role.equals("monitor") || m.role.equals("coordinator") && !action.equals("resume"))
            return;
        switch (action) {
            case "pause": {
                synchronized (lock) {
                    m.userPaused = true;
                    m.queued = false;
                    if (m.turnStart == 0) {
                        m.status = "paused";
                        m.activity = "Paused by you";
                    }
                }
                Process p = m.proc.get();
                if (p != null)
                    engine.stop(p);
                post("you", "@coordinator I paused @" + m.name + ".");
                break;
            }
            case "resume":
                synchronized (lock) {
                    m.userPaused = false;
                    if (m.status.equals("paused")) {
                        m.status = "waiting";
                        m.activity = "Waiting on the board";
                    }
                }
                if (unread(m))
                    schedule(m);
                changed();
                break;
            case "stop": {
                synchronized (lock) {
                    m.stopped = true;
                    m.queued = false;
                    if (m.turnStart == 0) {
                        m.status = "stopped";
                        m.activity = "Stopped by you";
                    }
                }
                Process p = m.proc.get();
                if (p != null)
                    engine.stop(p);
                post("you", "@coordinator I stopped @" + m.name + ".");
                break;
            }
            default:
                break;
        }
    }
    @Override
    public boolean isLive() {
        return live;
    }

    /** Persist everything the live view needs, so a finished run opens the same view from disk. */
    /**
     * Rebuilds a run from its state.json (roster, briefs, OpenCode session ids, board, round) so it can continue after
     * the app process died. Members that were mid-turn get a "continue" nudge. Returns null if there is nothing usable.
     */
    static CoMode restore(MainActivity a, File dir, File cwd, String chatKey, String runProject, String runChat) {
        return restore(a, dir, cwd, chatKey, runProject, runChat, null);
    }
    /**
     * Continues a conversation's board with a new task from the user (see {@link #continueBlocking}): everything on
     * the board stays (members with their sessions, briefs, logs and stats, posts and their numbering); the per-task
     * state starts over. Returns null if the board cannot be read.
     */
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
    /** Opens the next task on this board: the earlier one keeps its outcome; per-task counters and flags reset. */
    void nextTask() throws JSONException {
        synchronized (lock) {
            JSONObject last = tasks.get(tasks.size() - 1);
            if (last.optString("outcome", "").isEmpty())
                last.put("outcome", savedOutcome.isEmpty() ? "interrupted" : savedOutcome);
            tasks.add(new JSONObject().put("n", tasks.size() + 1).put("task", task).put("startedPost", posts.size() + 1)
                              .put("outcome", "").put("verified", false));
            taskStart = posts.size();
            lastSeen = posts.size();
            round = 0;
            idleReviews = 0;
            verified = false;
            verifiedAt = -1;
            verdictPost = 0;
            outcome = "";
            ended = 0;
            live = true;
            phase = "Planning";
            totalTurns = 0;
            userAssignedAt = 0;
            verifierRan = false;
            selfVerifiedPost = 0;
            for (Member m : members) {
                m.taskTurns = 0;
                m.verified = false;
                m.edited = false;
                m.fixCycles = 0;
                m.peerWakes = 0;
                m.peerWakeRound = 0;
                m.nudge = false;
                m.stopped = false;
                m.userPaused = false;
                m.error = "";
                m.status = "waiting";
                m.activity = "";
                m.offTask = m.role.equals("worker");
            }
        }
    }
    /** The outcome state.json was saved with ("interrupted" while it was live), for {@link #continueOn}. */
    String savedOutcome = "";
    /** Rebuilds a run from state.json; {@code newTask} (not null) is the next task on that board. */
    static CoMode restore(MainActivity a, File dir, File cwd, String chatKey, String runProject, String runChat,
                          String newTask) {
        try {
            JSONObject o = new JSONObject(Project.read(new File(dir, "state.json")));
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
            } else // a board saved before it could hold several tasks: its one task
                co.tasks.get(0).put("task", saved).put("outcome", co.savedOutcome)
                        .put("verified", o.optBoolean("verified", false));
            co.taskStart = Math.max(0, co.tasks.get(co.tasks.size() - 1).optInt("startedPost", 1) - 1);
            co.title = o.optString("title", co.title);
            co.verifierPlan = o.optString("verifierPlan", "");
            co.phase = o.optString("phase", "Working");
            co.round = o.optInt("round", 1);
            co.lastSeen = o.optInt("lastSeen", 0);
            co.verified = o.optBoolean("verified", false);
            co.verifierRan = o.optBoolean("verifierRan", true);
            co.totalTurns = o.optInt("totalTurns", 0);
            // Runs saved before member models existed ran everything on the chat model.
            co.useMemberModels(o.optString("workerModel", ""), o.optString("verifierModel", ""));
            co.fellBack = null;
            JSONObject logs = o.optJSONObject("logs");
            JSONArray ms = o.optJSONArray("members");
            co.members.clear();
            for (int i = 0; ms != null && i < ms.length(); i++) {
                JSONObject j = ms.optJSONObject(i);
                if (j == null)
                    continue;
                Member m = new Member(j.optString("name"), j.optString("role"));
                m.brief = j.optString("brief", "");
                m.model = m.role.equals("worker") || m.role.equals("verifier") ? co.modelLabel(m.role)
                        : j.optString("model", a.modelName());
                m.session = j.optString("session", "");
                m.turns = j.optInt("turns", 0);
                m.steps = j.optInt("steps", 0);
                m.tokens = j.optLong("tokens", 0);
                m.busyMs = j.optLong("busyMs", 0);
                m.readUpTo = j.optInt("readUpTo", 0);
                m.taskTurns = j.optInt("taskTurns", m.turns);
                m.offTask = j.optBoolean("offTask", false);
                m.edited = j.optBoolean("edited", true); // unknown (older state): keep the verifier in the loop
                m.lastPost = j.optInt("lastPost", 0);
                m.started = j.optBoolean("started", m.turns > 0);
                m.stopped = j.optBoolean("stopped", false);
                m.userPaused = j.optBoolean("paused", false);
                String st = j.optString("status", "waiting");
                m.nudge = active(st) && m.started && !m.role.equals("coordinator") && !m.role.equals("monitor");
                m.status = st.equals("failed") || m.stopped ? st : "waiting";
                m.activity = m.nudge ? "Resuming after restart" : "";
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
    /**
     * Turns outbox files into board posts from their author (file name `<member>.<anything>.md`). Files younger
     * than 700 ms may still be written and wait for the next poll, except the finished member's own (flush).
     */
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
                    body = Project.read(f).trim();
                } catch (Exception e) {
                    body = "";
                }
                f.delete();
                Member m = member(author);
                if (body.isEmpty() || m == null || stopped || m.stopped || m.role.equals("monitor")
                        || m.role.equals("coordinator"))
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
    int countRole(String role) {
        int n = 0;
        for (Member m : snapshot())
            if (m.role.equals(role))
                n++;
        return n;
    }
    int working() {
        int n = 0;
        for (Member m : snapshot())
            if (!m.role.equals("monitor") && m.busy())
                n++;
        return n;
    }
    static String firstLine(String s) {
        if (s == null)
            return "";
        s = s.trim();
        int i = s.indexOf('\n');
        s = i < 0 ? s : s.substring(0, i);
        return s.length() > 140 ? s.substring(0, 139) + "…" : s;
    }
    static String clip(String s, int n) {
        if (s == null)
            return "";
        return s.length() > n ? s.substring(0, n - 1).trim() + "…" : s;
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
    Post lastPost() {
        synchronized (lock) {
            return posts.isEmpty() ? null : posts.get(posts.size() - 1);
        }
    }
    String elapsed() {
        return MainActivity.duration((ended > 0 ? ended : System.currentTimeMillis()) - started);
    }
    String summary() {
        int w = working(), done = 0, failed = 0;
        for (Member m : snapshot()) {
            if (m.role.equals("monitor") || m.role.equals("coordinator"))
                continue;
            if (m.status.equals("failed"))
                failed++;
            else if (m.status.equals("done"))
                done++;
        }
        if (!live)
            return (tasks.size() > 1 ? "Task " + tasks.size() + " · " : "") + (outcome.equals("verified") ? "Verified" : outcome.equals("answered") ? "Answered"
                    : outcome.equals("stopped") ? "Stopped" : "Finished") + " · " + elapsed();
        StringBuilder b = new StringBuilder(tasks.size() > 1 ? "Task " + tasks.size() + " · " + phase : phase);
        if (w > 0)
            b.append(" · ").append(w).append(" working");
        if (failed > 0)
            b.append(" · ").append(failed).append(" failed");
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
            case "done":
                return Ui.GREEN;
            case "stopped":
                return Ui.DIM;
            default:
                return Ui.MUTED;
        }
    }
    static boolean active(String s) {
        return s.equals("thinking") || s.equals("tool") || s.equals("queued");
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

    /** Chip row of members with pulsing dots. */
    void fillChips(LinearLayout row) {
        row.removeAllViews();
        for (Member m : snapshot()) {
            if (m.role.equals("monitor"))
                continue;
            LinearLayout chip = a.row();
            chip.setBackground(a.bg(0xff16161a, 12, Ui.LINE));
            chip.setPadding(a.dp(7), 0, a.dp(9), 0);
            chip.addView(new Dot(a, statusColor(m.status), active(m.status)), a.lp(12, 12));
            a.gap(chip, 5);
            chip.addView(a.label(m.role.equals("coordinator") ? "coordinator" : m.name, a.ts(12), Ui.NAV));
            row.addView(chip, a.margin(Ui.W, 24, 0, 0, 6, 0));
        }
    }

    /** Live card shown in the chat stream where Co mode started. */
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
        // the team, one row each (like a coordinator's reply listing its workers): who, state, what it does now
        LinearLayout rows = a.col();
        card.addView(rows, a.margin(Ui.F, Ui.W, 28, 8, 0, 0));
        TextView open = a.label("Open Co mode  \u203a", a.ts(13.5f), Ui.LINK);
        card.addView(open, a.margin(Ui.W, Ui.W, 28, 8, 0, 0));
        int[] sig = {-1};
        Runnable refresh = () -> {
            tt.setText(title.isEmpty() || title.equalsIgnoreCase("Co mode") ? "Co mode" : title);
            liveDot.set(live ? Ui.GREEN : verified || outcome.equals("answered") ? Ui.GREEN : Ui.DIM, live);
            lt.setText(live ? "Live" : outcome.isEmpty() ? "Ended" : CoView.cap(outcome));
            String sm = summary();
            sub.setText(live && phase.equals("Planning") ? "Planning the team\u2026" : sm);
            StringBuilder sg = new StringBuilder();
            for (Member m : snapshot()) sg.append(m.name).append(m.status).append(m.activity);
            if (sg.toString().hashCode() == sig[0])
                return;
            sig[0] = sg.toString().hashCode();
            rows.removeAllViews();
            int n = 0, more = 0;
            for (Member m : snapshot()) {
                if (m.role.equals("monitor"))
                    continue;
                if (n >= 6) {
                    more++;
                    continue;
                }
                n++;
                LinearLayout r = a.row();
                r.addView(new Dot(a, statusColor(m.status), active(m.status)), a.lp(12, 12));
                a.gap(r, 8);
                TextView who = a.label(m.role.equals("coordinator") ? "coordinator" : "@" + m.name, a.ts(13), Ui.TEXT);
                who.setTypeface(Ui.medium());
                r.addView(who);
                a.gap(r, 8);
                String doing = m.activity.isEmpty() ? CoView.cap(m.status) : firstLine(stripMentions(m.activity));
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

    /** Live status row above the composer while Co mode runs (same pill as working subagents). */
    View statusRow() {
        LinearLayout box = a.row();
        box.setBackground(a.bg(0xff101014, 14, Ui.LINE));
        box.setPadding(a.dp(12), 0, a.dp(12), 0);
        box.setMinimumHeight(a.dp(38));
        box.setGravity(android.view.Gravity.CENTER_VERTICAL);
        Dot d = new Dot(a, Ui.BLUE, true);
        box.addView(d, a.lp(14, 14));
        a.gap(box, 8);
        TextView t = a.label("Co mode", a.ts(13.5f), Ui.TEXT);
        box.addView(t);
        a.gap(box, 6);
        TextView sub = a.label("", a.ts(12.5f), Ui.MUTED);
        a.oneLine(sub);
        box.addView(sub, a.weight(0, Ui.W));
        a.gap(box, 8);
        box.addView(a.label("Open", a.ts(13), Ui.LINK));
        Runnable refresh = () -> {
            Member busy = null;
            for (Member m : snapshot())
                if (m.turnStart > 0 && !m.role.equals("monitor"))
                    busy = m;
            String line = phase.equals("Planning") ? "Planning the team\u2026" : summary();
            if (busy != null && !phase.equals("Planning") && !busy.activity.isEmpty())
                line += " \u00b7 @" + busy.name + " " + firstLine(stripMentions(busy.activity));
            sub.setText(line);
        };
        refresh.run();
        box.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) {
                listeners.add(refresh);
            }
            public void onViewDetachedFromWindow(View v) {
                listeners.remove(refresh);
            }
        });
        a.press(box, 0, 14, 0, () -> CoView.open(a, this));
        return box;
    }
}
