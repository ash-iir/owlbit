package dev.pocketcode.studio;

import android.content.Context;
import org.json.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.io.*;
import java.nio.file.*;
import java.util.zip.*;

final class Engine {
    final Context app;
    final File bin, home, tmp;
    private File core, modelFile;
    volatile Catalog catalog = new Catalog();
    private volatile Process running;
    private volatile boolean cancelled;
    private java.util.function.Predicate<JSONObject> approvals;
    /** User messages written into live CLI processes (patched run chunk, {"type":"prompt"} on stdin). */
    private static final Map<Process, Steering> steering = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong steerIds = new java.util.concurrent.atomic.AtomicLong();
    /** Per process: prompts written but not yet acknowledged, and those the CLI refused. */
    static final class Steering {
        final Map<String, String> pending = new LinkedHashMap<>();
        final List<String> failed = new ArrayList<>();
        boolean closed;
    }
    /** Seconds to wait before each retry after a usage-limit or rate-limit error. */
    static final int[] RETRY_WAITS = {30, 60, 120};
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

    Engine(Context context) {
        app = context.getApplicationContext();
        bin = new File(app.getApplicationInfo().nativeLibraryDir);
        home = new File(app.getFilesDir(), "home");
        tmp = new File(app.getCacheDir(), "tmp");
    }
    void install() throws Exception {
        synchronized (Engine.class) {
            installOnce();
        }
    }
    private void installOnce() throws Exception {
        Project.mkdir(home);
        Project.mkdir(tmp);
        String revision;
        try (BufferedReader in =
                        new BufferedReader(new InputStreamReader(app.getAssets().open("revision.txt")))) {
            revision = in.readLine();
        }
        revision += "-p" + EnginePatch.VERSION; // the unpacked engine carries this app's JS patches
        core = new File(app.getFilesDir(), "engine-" + revision);
        if (new File(core, ".complete").isFile() && new File(core, "models.json").isFile()
                && new File(core, "index.js").isFile())
            return;
        File extract = new File(app.getFilesDir(), "installing");
        Project.erase(extract);
        Project.mkdir(extract);
        try (ZipInputStream zip =
                        new ZipInputStream(new BufferedInputStream(app.getAssets().open("engine.zip")))) {
            Map<String, Integer> applied = new HashMap<>();
            for (ZipEntry e; (e = zip.getNextEntry()) != null;) {
                File out = Project.child(extract, e.getName());
                if (EnginePatch.touches(e.getName())) {
                    ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    byte[] chunk = new byte[65536];
                    for (int n; (n = zip.read(chunk)) > 0;) buf.write(chunk, 0, n);
                    Files.write(out.toPath(), EnginePatch.apply(e.getName(), buf.toByteArray(), applied));
                } else
                    Files.copy(zip, out.toPath());
                if (!out.setReadOnly())
                    throw new IOException("Unable to protect engine files");
            }
        }
        Project.write(new File(extract, ".complete"), revision);
        Project.erase(core);
        Project.move(extract, core);
        for (File d : Project.children(app.getFilesDir()))
            if (d.getName().startsWith("engine-") && !d.equals(core))
                Project.erase(d);
    }
    String bun() {
        return new File(bin, "libbun.so").getPath();
    }
    ProcessBuilder base(File cwd) {
        ProcessBuilder pb = new ProcessBuilder().directory(cwd).redirectErrorStream(true);
        Map<String, String> e = pb.environment();
        e.clear();
        e.put("HOME", home.getPath());
        e.put("PATH", "/system/bin");
        e.put("TMPDIR", tmp.getPath());
        e.put("SHELL", "/system/bin/sh");
        e.put("ANDROID_ROOT", "/system");
        e.put("ANDROID_DATA", "/data");
        e.put("LD_LIBRARY_PATH", bin.getPath());
        e.put("LANG", "en_US.UTF-8");
        e.put("NO_COLOR", "1");
        Toolbox.env(app, e); // the agent's developer tools (bash, apt, python, node, git…), when installed
        String preview = cwd == null ? "" : Preview.base(app, cwd); // pages the agent builds, served by the app itself
        if (!preview.isEmpty())
            e.put("OWL_PREVIEW", preview);
        return pb;
    }
    /**
     * The environment of the agent's shells (developer tools, the user's variables, $OWL_PREVIEW) for a process the
     * app itself runs, e.g. a long-running service ({@link Services}), which is not under any engine.
     */
    static ProcessBuilder shell(Context c, File cwd) {
        Engine e = new Engine(c);
        try {
            ProcessBuilder pb = e.base(cwd);
            Map<String, String> env = pb.environment();
            env.put("BUN", e.bun());
            env.put("RG", new File(e.bin, "librg.so").getPath());
            for (Map.Entry<String, String> x : new Policy(c).env().entrySet()) env.put(x.getKey(), x.getValue());
            return pb;
        } finally {
            e.timer.shutdownNow();
        }
    }
    ProcessBuilder cli(File cwd, String... args) {
        ProcessBuilder pb = base(cwd);
        ArrayList<String> cmd = new ArrayList<>(Arrays.asList(bun(), "--smol", "--no-install",
                "--no-env-file", "--no-warnings", "--config=" + new File(core, "bunfig.toml"),
                "--user-agent=opencode/latest/2.6.6/cli", new File(core, "index.js").getPath()));
        Collections.addAll(cmd, args);
        pb.command(cmd);
        Map<String, String> e = pb.environment();
        for (String flag : new String[] {
                     "AUTOUPDATE", "PROJECT_CONFIG", "FILEWATCHER", "FFF", "MODELS_FETCH", "CLAUDE_CODE"})
            e.put("OPENCODE_DISABLE_" + flag, "1");
        e.put("OPENCODE_RIPGREP_PATH", new File(bin, "librg.so").getPath());
        e.put("OPENCODE_LOG_LEVEL", "none");
        if (modelFile != null)
            e.put("OPENCODE_MODELS_PATH", modelFile.getAbsolutePath());
        return pb;
    }
    void reset() {
        cancelled = false;
    }
    /**
     * For the next run only: "1" = run the model again on the session as it is (the request that stopped, no new
     * message); "since:<ms>" = the same, but only when the session's last message from the user is that recent
     * (a turn cut off by an app restart), else the prompt is sent as usual.
     */
    volatile String resume;
    /**
     * An engine for one independent run (a conversation's turn): same installed OpenCode and model catalog, but its
     * own process handle, stop flag, approvals and steering, so runs of different conversations never touch each
     * other. Close it when the run ends.
     */
    Engine fork() {
        Engine e = new Engine(app);
        e.core = core;
        e.modelFile = modelFile;
        e.catalog = catalog;
        return e;
    }
    /** Makes sure the engine files are in place (a fork made before the first start). */
    void ready() throws Exception {
        if (core == null)
            install();
    }
    void cancel() {
        cancelled = true;
        Process p = running;
        if (p != null)
            stop(p);
    }
    /**
     * Inactivity watchdog: stops the process only after {@code seconds} with no output at all, so long tasks that keep
     * working (tool calls, streamed text) are never cut off by a fixed total time. Callers stamp {@link #last}.
     */
    /** Quiet time after a turn's final step before a process that stays up is taken as finished. */
    static final long SETTLE_MS = 45_000L;
    static final class Watch {
        volatile long last = System.currentTimeMillis();
        volatile boolean fired;
        final int seconds;
        ScheduledFuture<?> task;
        Watch(int seconds) {
            this.seconds = seconds;
        }
        void cancel(boolean ignored) {
            if (task != null)
                task.cancel(false);
        }
        String reason() {
            return "No reply for " + Math.max(1, seconds / 60) + " min, so the run was stopped. Check the connection "
                    + "and try again.";
        }
    }
    /** Waits on the user (a question, an approval) that must not count as "no reply". */
    static final java.util.concurrent.atomic.AtomicInteger HOLDS = new java.util.concurrent.atomic.AtomicInteger();
    /** Tool calls running right now (from the live feed): a long silent command is work, not a dead run. */
    final java.util.Set<String> busy = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private void track(String line) {
        if (line.contains("\"tool_running\"") || line.contains("\"tool_done\""))
            try {
                JSONObject e = new JSONObject(line);
                String id = e.getJSONObject("part").optString("id");
                if ("tool_done".equals(e.optString("type"))) busy.remove(id);
                else if (!id.isEmpty()) busy.add(id);
            } catch (JSONException ignored) {
            }
    }
    Watch watch(Process p, int seconds) {
        Watch w = new Watch(seconds);
        w.task = timer.scheduleWithFixedDelay(() -> {
            if (HOLDS.get() > 0 || !busy.isEmpty())
                w.last = System.currentTimeMillis();
            if (!w.fired && System.currentTimeMillis() - w.last > seconds * 1000L) {
                w.fired = true;
                stop(p);
            }
        }, 2, 2, TimeUnit.SECONDS);
        return w;
    }
    void stop(Process p) {
        Object[] remote = REMOTE.remove(p);
        if (remote != null) { // a client of a warm server: the session keeps going there unless it is told to stop
            Warm w = (Warm) remote[0];
            File dir = (File) remote[1];
            String sid = ((String[]) remote[2])[0];
            new Thread(() -> abort(w, dir, sid), "owl-abort").start();
        }
        // Kill the whole tree: a tool's child (a shell waiting on su, a server) can hold the output pipe open, and
        // then the run never sees end-of-stream and stays on "Stopping…".
        int pid = pidOf(p);
        java.util.List<Integer> kids = pid > 0 ? descendants(pid) : new java.util.ArrayList<Integer>();
        p.destroy();
        for (int k : kids)
            try { android.os.Process.sendSignal(k, 9); } catch (Throwable ignored) {}
        Runnable hard = () -> {
            if (p.isAlive())
                p.destroyForcibly();
            for (int k : kids)
                try { android.os.Process.sendSignal(k, 9); } catch (Throwable ignored) {}
            try { p.getInputStream().close(); } catch (Throwable ignored) {}
            try { p.getErrorStream().close(); } catch (Throwable ignored) {}
        };
        try {
            timer.schedule(hard, 2, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ignored) {
            hard.run();
        }
    }
    static int pidOf(Process p) {
        for (Class<?> c = p.getClass(); c != null; c = c.getSuperclass())
            try {
                java.lang.reflect.Field f = c.getDeclaredField("pid");
                f.setAccessible(true);
                return f.getInt(p);
            } catch (Throwable ignored) {
            }
        return -1;
    }
    /** Every process under {@code root}, children before their parents' siblings (read from /proc). */
    static java.util.List<Integer> descendants(int root) {
        java.util.Map<Integer, java.util.List<Integer>> kids = new java.util.HashMap<>();
        File[] all = new File("/proc").listFiles();
        if (all != null)
            for (File d : all) {
                String n = d.getName();
                if (n.isEmpty() || !Character.isDigit(n.charAt(0)))
                    continue;
                try {
                    String st = new String(java.nio.file.Files.readAllBytes(new File(d, "stat").toPath()), "UTF-8");
                    String[] f = st.substring(st.lastIndexOf(')') + 2).split(" ");
                    int ppid = Integer.parseInt(f[1]);
                    kids.computeIfAbsent(ppid, x -> new java.util.ArrayList<>()).add(Integer.parseInt(n));
                } catch (Throwable ignored) {
                }
            }
        java.util.List<Integer> out = new java.util.ArrayList<>();
        java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty())
            for (int c : kids.getOrDefault(q.poll(), java.util.Collections.<Integer>emptyList())) {
                out.add(c);
                q.add(c);
            }
        return out;
    }
    void close() {
        cancel();
        timer.shutdown();
    }
    /**
     * Steers the running chat turn: the text reaches the live OpenCode session as the user's next message (delivered
     * before the agent's next model call) without stopping the run. False when no steerable run is live; the caller
     * then queues the message. Messages the CLI could not deliver come back from {@link #takeUnsteered}.
     */
    boolean steer(String text) {
        Process p = running;
        return p != null && !cancelled && steer(p, text);
    }
    /** Writes one steering prompt into a live interactive CLI process (chat turn or Co mode member). */
    static boolean steer(Process p, String text) {
        if (p == null || text == null || text.trim().isEmpty())
            return false;
        Steering st = steering.get(p);
        if (st == null)
            return false;
        String id = "s" + steerIds.incrementAndGet();
        try {
            synchronized (p) {
                synchronized (st) {
                    if (st.closed || !p.isAlive())
                        return false;
                    st.pending.put(id, text);
                }
                p.getOutputStream().write((new JSONObject().put("type", "prompt").put("id", id).put("text", text)
                                                  .toString() + "\n").getBytes("UTF-8"));
                p.getOutputStream().flush();
            }
            return true;
        } catch (Exception e) {
            synchronized (st) {
                st.pending.remove(id);
            }
            return false;
        }
    }
    /** Writes one reply line to the CLI (serialized with steering writes from other threads). */
    static void reply(Process p, JSONObject line) throws IOException {
        synchronized (p) {
            p.getOutputStream().write((line.toString() + "\n").getBytes("UTF-8"));
            p.getOutputStream().flush();
        }
    }
    /** Handles a {"type":"steer"} acknowledgement; returns true when the line was one. */
    private static boolean steerAck(Process p, JSONObject event) {
        if (!"steer".equals(event.optString("type")))
            return false;
        Steering st = steering.get(p);
        if (st != null)
            synchronized (st) {
                String text = st.pending.remove(event.optString("id"));
                if (text != null && !"accepted".equals(event.optString("status")))
                    st.failed.add(text);
            }
        return true;
    }
    /** Closes steering for a finished process and returns the messages that never reached its session. */
    private static List<String> steerClose(Process p) {
        Steering st = steering.remove(p);
        List<String> left = new ArrayList<>();
        if (st != null)
            synchronized (st) {
                st.closed = true;
                left.addAll(st.failed);
                left.addAll(st.pending.values());
            }
        return left;
    }
    private static void steerOpen(Process p) {
        steering.put(p, new Steering());
    }
    /** Returns the steering messages that never reached the session (empty when none). */
    List<String> execute(ProcessBuilder pb, int seconds, Consumer<String> sink) throws Exception {
        if (cancelled)
            throw new IOException("Stopped");
        Process p = pb.start();
        boolean interactive = "1".equals(pb.environment().get("POCKET_INTERACTIVE"));
        if (interactive)
            steerOpen(p);
        running = p;
        Watch watchdog;
        try {
            watchdog = watch(p, seconds);
        } catch (RejectedExecutionException e) {
            p.destroyForcibly();
            throw new IOException("Stopped");
        }
        StringBuilder last = new StringBuilder();
        List<String> unsteered = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"))) {
            if (!interactive)
                p.getOutputStream().close();
            if (cancelled)
                stop(p);
            for (String line; (line = in.readLine()) != null;) {
                watchdog.last = System.currentTimeMillis();
                if (last.length() < 1400)
                    last.append(line, 0, Math.min(1400, line.length())).append('\n');
                if (interactive && line.startsWith("{")) {
                    JSONObject event = null;
                    try {
                        event = new JSONObject(line);
                    } catch (JSONException ignored) {
                    }
                    if (event != null && steerAck(p, event)) {
                        continue;
                    }
                    if (event != null && "permission".equals(event.optString("type"))) {
                        boolean once = approvals != null && !cancelled && approvals.test(event);
                        reply(p, new JSONObject().put("requestID", event.getString("requestID")).put("once", once));
                        continue;
                    }
                    if (event != null && "form".equals(event.optString("type"))) {
                        boolean ok = approvals != null && !cancelled && approvals.test(event);
                        formReply(p, event, ok);
                        continue;
                    }
                }
                sink.accept(line);
            }
            int status = p.waitFor();
            if (cancelled)
                throw new IOException("Stopped");
            if (watchdog.fired)
                throw new IOException(watchdog.reason());
            if (status != 0)
                throw new IOException(exitMessage(status, last.toString()));
        } catch (IOException e) {
            if (cancelled)
                throw new IOException("Stopped");
            if (watchdog.fired)
                throw new IOException(watchdog.reason());
            throw e;
        } finally {
            watchdog.cancel(false);
            if (p.isAlive())
                stop(p);
            running = null;
            if (interactive) {
                unsteered.addAll(steerClose(p));
                lastUnsteered = unsteered;
            }
        }
        return unsteered;
    }
    /** "Exit 1 <raw event lines>" becomes the error's own message when the output carries an error event. */
    static String exitMessage(int status, String out) {
        String[] lines = out.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String l = lines[i].trim();
            int at = l.indexOf("{\"type\":\"error\"");
            if (at < 0)
                continue;
            try {
                JSONObject ev = new JSONObject(l.substring(at));
                Object e = ev.opt("error");
                String msg = e instanceof JSONObject ? ((JSONObject) e).optString("message", "") : String.valueOf(e);
                if (!msg.isEmpty())
                    return msg;
            } catch (Exception ignored) {
            }
        }
        return "Exit " + status + "  " + out.trim();
    }
    private volatile List<String> lastUnsteered = new ArrayList<>();
    /** Steering messages of the last run that never reached its session, also when the run failed. */
    List<String> takeUnsteered() {
        List<String> l = lastUnsteered;
        lastUnsteered = new ArrayList<>();
        return l;
    }
    List<String> start() throws Exception {
        install();
        File cached = new File(app.getFilesDir(), "models.json");
        if (cached.isFile()) {
            try {
                return loadCatalog(cached);
            } catch (Exception ignored) {
                cached.delete();
            }
        }
        return loadCatalog(new File(core, "models.json"));
    }

    private List<String> loadCatalog(File file) throws Exception {
        Catalog next = new Catalog();
        next.read(file);
        List<String> models = new ArrayList<>();
        ProcessBuilder pb = cli(home, "models", "--standalone");
        pb.environment().put("OPENCODE_MODELS_PATH", file.getPath());
        execute(pb, 40, line -> {
            if (line.matches("[a-zA-Z0-9._-]+/[^ ]+"))
                models.add(line.trim());
        });
        if (models.isEmpty())
            throw new IOException("OpenCode model list is empty");
        next.finish(models);
        catalog = next;
        modelFile = file;
        Privacy.init(app);
        try (Writer w = new OutputStreamWriter(new FileOutputStream(new File(app.getFilesDir(), "models.list")), "UTF-8")) {
            for (String m : models) w.write(m + "\n");
        } catch (Exception ignored) {
        }
        try {
            next.writeCompact(new File(app.getFilesDir(), "models.min.json"));
        } catch (Exception ignored) {
        }
        return models;
    }

    /**
     * Fills the picker instantly from the last known catalog and model list (no CLI start), so the model sheet never
     * waits for the engine; start() then replaces it with the fresh list.
     */
    synchronized void quickCatalog() {
        if (!catalog.all.isEmpty())
            return;
        try {
            File list = new File(app.getFilesDir(), "models.list");
            File json = new File(app.getFilesDir(), "models.min.json");
            if (!json.isFile())
                json = new File(app.getFilesDir(), "models.json");
            if (!json.isFile()) {
                File[] l = app.getFilesDir().listFiles();
                if (l != null)
                    for (File d : l)
                        if (d.getName().startsWith("engine-") && new File(d, "models.json").isFile())
                            json = new File(d, "models.json");
            }
            if (!list.isFile() || !json.isFile())
                return;
            List<String> models = new ArrayList<>();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(list), "UTF-8"))) {
                for (String line; (line = r.readLine()) != null;)
                    if (!line.trim().isEmpty())
                        models.add(line.trim());
            }
            if (models.isEmpty())
                return;
            Catalog next = new Catalog();
            next.read(json);
            next.finish(models);
            if (catalog.all.isEmpty())
                catalog = next;
            Privacy.init(app);
        } catch (Exception ignored) {
        }
    }

    void refresh() throws Exception {
        File cached = new File(app.getFilesDir(), "models.json");
        File tmp = new File(app.getFilesDir(), "models.part");
        Catalog before = catalog;
        File previous = modelFile;
        try {
            Catalog.download(tmp);
            loadCatalog(tmp);
            Project.move(tmp, cached);
            modelFile = cached;
        } catch (Exception e) {
            modelFile = previous;
            catalog = before;
            throw e;
        } finally {
            tmp.delete();
        }
    }

    List<String> discover(String provider, String secret) throws Exception {
        ProcessBuilder pb = cli(home, "models", "--standalone");
        String variable = catalog.provider(provider).key;
        if (variable.isEmpty())
            throw new IOException("Provider needs a separate integration");
        pb.environment().put(variable, secret);
        if (provider.equals("subq"))
            pb.environment().put("OPENCODE_CONFIG_CONTENT",
                    "{\"providers\":{\"subq\":{\"models\":{\"subq-savant-latest\":{\"name\":\"SubQ Savant "
                            + "Latest\"}}}}}");
        List<String> ids = new ArrayList<>();
        try {
            execute(pb, 40, line -> {
                if (line.startsWith(provider + "/"))
                    ids.add(line.trim());
            });
        } catch (Exception e) {
            throw new IOException("Could not load models for this provider.");
        }
        if (ids.isEmpty())
            throw new IOException("OpenCode did not enable any chat models for this provider.");
        return ids;
    }

    /** provider/model, plus "#effort" (OpenCode variant) when the model supports that thinking level. */
    String modelArg(Settings settings) {
        String id = settings.id();
        Catalog.Model m = catalog == null ? null : catalog.lookup.get(id);
        if (!settings.effort.isEmpty() && m != null && m.efforts.contains(settings.effort))
            return id + "#" + settings.effort;
        return id;
    }
    static class Settings {
        static final String DEFAULT_MODEL = "deepseek-v4.1-flash-free";
        String provider = "opencode", model = DEFAULT_MODEL, url = "", key = "", effort = "";
        String id() {
            return provider + "/" + model;
        }
        boolean custom() {
            return provider.equals("studio");
        }
    }
    /**
     * OpenAI-compatible base URL: people paste the full endpoint (".../v1/chat/completions"), but the SDK adds
     * "/chat/completions" itself, which then 404s.
     */
    static String baseUrl(String url) {
        String u = url == null ? "" : url.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        for (String tail : new String[] {"/chat/completions", "/completions", "/responses", "/messages", "/models"})
            if (u.toLowerCase(Locale.ROOT).endsWith(tail)) { u = u.substring(0, u.length() - tail.length()); break; }
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }
    private JSONObject rule(String action, String effect) throws JSONException {
        return new JSONObject().put("action", action).put("resource", "*").put("effect", effect);
    }
    void ask(Project project, Settings settings, String prompt, String session, boolean plan, Policy policy,
            File brain, java.util.function.Predicate<JSONObject> approve, Consumer<String> sink) throws Exception {
        ProcessBuilder pb = build(project.stage, settings, prompt, session, plan, policy, brain);
        approvals = approve;
        try {
            Warm w = Prefs.bool("engine.warm", true) ? warm(pb) : null;
            String again = resume; // set after the warm server is picked: it is for this client run only
            resume = null;
            if (again != null && !again.isEmpty() && session != null && !session.isEmpty())
                pb.environment().put("POCKET_RESUME", again);
            if (w == null) {
                execute(pb, 600, sink);
                return;
            }
            // like OpenCode's own app: talk to a server that is already up instead of booting one per message
            List<String> cmd = new ArrayList<>(pb.command());
            int at = cmd.indexOf("--standalone");
            cmd.set(at, "--server");
            cmd.add(at + 1, "http://127.0.0.1:" + w.port);
            ProcessBuilder via = new ProcessBuilder(cmd).directory(pb.directory()).redirectErrorStream(true);
            via.environment().clear();
            via.environment().putAll(pb.environment());
            via.environment().put("OPENCODE_SERVER_PASSWORD", w.pass);
            boolean[] heard = {false};
            boolean[] progress = {false};
            List<String> held = new ArrayList<>();
            boolean[] retried = {false};
            String[] sid = {session};
            boolean[] done = {false};
            busy.clear();
            synchronized (WARM) {
                w.users++;
            }
            java.net.HttpURLConnection[] feed = watch(w, pb.directory(), sid, done, line -> {
                track(line);
                sink.accept(line);
            });
            try {
                IOException failed = null;
                try {
                    execute(via, 600, line -> {
                        if (line.startsWith("{")) {
                            heard[0] = true;
                            int i = line.indexOf("\"sessionID\":\"ses_");
                            if (i >= 0) sid[0] = line.substring(i + 13, line.indexOf('"', i + 13));
                            if (line.contains("\"type\":\"text\"") || line.contains("\"type\":\"tool")
                                    || line.contains("\"type\":\"reasoning\"") || line.contains("\"type\":\"step"))
                                progress[0] = true;
                        }
                        // the warm server itself failed (HTTP 5xx to the CLI): hold it back, retried below
                        if (!progress[0] && line.contains("UnexpectedStatus")) {
                            held.add(line);
                            return;
                        }
                        sink.accept(line);
                    });
                } catch (IOException e) {
                    failed = e;
                }
                if (!held.isEmpty() && !progress[0] && !cancelled) {
                    // a broken warm server (old engine after an update, bad state): replace it and run standalone
                    android.util.Log.w("Owlbit", "warm server failed (" + held.get(0) + "); server said: " + w.tail());
                    drop(w);
                    retried[0] = true;
                    execute(pb, 600, sink);
                    return;
                }
                for (String l : held)
                    sink.accept(l);
                if (failed != null)
                    throw failed;
            } catch (IOException e) {
                if (cancelled) { abort(w, pb.directory(), sid[0]); throw e; }
                if (retried[0] || (heard[0] && w.proc.isAlive())) throw e;
                // the warm server was gone or broken before anything happened: do this one the old way
                drop(w);
                execute(pb, 600, sink);
            } finally {
                synchronized (done) {
                    done[0] = true;
                    if (feed[0] != null) feed[0].disconnect();
                }
                synchronized (WARM) {
                    w.users--;
                    w.used = System.currentTimeMillis();
                }
                busy.clear();
            }
        } finally {
            approvals = null;
        }
    }

    /**
     * Live progress: `run` prints a tool only once it has finished, so a long install looked like nothing was
     * happening. The server's event stream shows each tool while it runs (with a command's output so far); it is
     * passed on as {"type":"tool_running","part":{…}}.
     */
    private static java.net.HttpURLConnection[] watch(Warm w, File dir, String[] sid, boolean[] done,
            Consumer<String> sink) {
        java.net.HttpURLConnection[] hold = {null};
        Thread t = new Thread(() -> {
            try {
                java.net.HttpURLConnection c = http(w, "GET", "/api/event?types=session.tool.input.started"
                        + "&types=session.tool.called&types=session.tool.progress&types=session.tool.success"
                        + "&types=session.tool.failed&types=experimental.job.updated", dir);
                c.setReadTimeout(0);
                c.setRequestProperty("Accept", "text/event-stream");
                synchronized (done) {
                    if (done[0]) return;
                    hold[0] = c;
                }
                Map<String, JSONObject> calls = new HashMap<>();
                java.util.Set<String> children = new java.util.HashSet<>();
                try (BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                    for (String line; (line = in.readLine()) != null && !done[0];) {
                        if (!line.startsWith("data:")
                                || !(line.contains("session.tool.") || line.contains("experimental.job.updated")))
                            continue;
                        try {
                            JSONObject e = new JSONObject(line.substring(5).trim());
                            String type = e.optString("type");
                            JSONObject d = e.optJSONObject("data");
                            if (d == null) continue;
                            if (type.equals("experimental.job.updated")) {
                                // a background subagent of this run started, finished, failed or was stopped
                                JSONObject info = d.optJSONObject("info");
                                if (info == null || !"subagent".equals(info.optString("kind"))) continue;
                                if (sid[0] == null || !sid[0].equals(info.optString("sessionID"))) continue;
                                String child = info.optString("childSessionID", info.optString("id"));
                                if (!child.isEmpty()) children.add(child);
                                sink.accept(new JSONObject().put("type", "subagent_job").put("info", info).toString());
                                continue;
                            }
                            String s = d.optString("sessionID");
                            if (!s.isEmpty() && children.contains(s)) {
                                // what a subagent is doing right now (its tool calls), for its live row
                                if (type.equals("session.tool.called") && d.optJSONObject("input") != null)
                                    sink.accept(new JSONObject().put("type", "subagent_step").put("sessionID", s)
                                            .put("tool", d.optString("name", "tool"))
                                            .put("input", d.optJSONObject("input")).toString());
                                continue;
                            }
                            // several conversations can share this server: only this run's session (known from
                            // its first event, before any tool runs)
                            if (sid[0] == null || sid[0].isEmpty() || (!s.isEmpty() && !sid[0].equals(s))) continue;
                            String id = d.optString("id");
                            if (id.isEmpty()) continue;
                            if (type.equals("session.tool.success") || type.equals("session.tool.failed")) {
                                calls.remove(id);
                                sink.accept(new JSONObject().put("type", "tool_done")
                                        .put("part", new JSONObject().put("id", id)).toString());
                                continue;
                            }
                            JSONObject part = calls.get(id);
                            if (part == null) {
                                part = new JSONObject().put("id", id).put("tool", "tool").put("state", new JSONObject()
                                        .put("status", "running").put("input", new JSONObject())
                                        .put("metadata", new JSONObject())
                                        .put("time", new JSONObject().put("start", e.optLong("created", System.currentTimeMillis()))));
                                calls.put(id, part);
                            }
                            JSONObject st = part.getJSONObject("state");
                            if (type.equals("session.tool.input.started"))
                                part.put("tool", d.optString("name", "tool"));
                            else if (type.equals("session.tool.called") && d.optJSONObject("input") != null)
                                st.put("input", d.optJSONObject("input"));
                            else if (type.equals("session.tool.progress") && d.optJSONObject("metadata") != null)
                                st.put("metadata", d.optJSONObject("metadata"));
                            if (type.equals("session.tool.input.started")) continue; // shown once its input is known
                            sink.accept(new JSONObject().put("type", "tool_running").put("part", part).toString());
                        } catch (JSONException ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }, "owl-live");
        t.setDaemon(true);
        t.start();
        return hold;
    }

    // ------------------------------------------------------------------ warm servers
    /** An `opencode serve` kept running for one exact configuration (env), shared by every run that matches it. */
    static final class Warm {
        Process proc;
        int port;
        String pass, key;
        volatile long used;
        /** Runs talking to this server right now (several conversations can share it): never stopped under them. */
        int users;
        final CountDownLatch up = new CountDownLatch(1);
        final ArrayDeque<String> out = new ArrayDeque<>();
        String tail() {
            synchronized (out) {
                return String.join(" | ", out);
            }
        }
    }
    private static final Map<String, Warm> WARM = new LinkedHashMap<>();
    private static final ScheduledExecutorService REAPER = Executors.newSingleThreadScheduledExecutor();
    static { REAPER.scheduleWithFixedDelay(Engine::reap, 2, 2, TimeUnit.MINUTES); }
    private static String keyOf(ProcessBuilder pb) {
        TreeMap<String, String> env = new TreeMap<>(pb.environment());
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : env.entrySet()) b.append(e.getKey()).append('=').append(e.getValue()).append('\0');
        List<String> c = pb.command();
        int at = c.indexOf("run");
        for (int i = 0; i < Math.max(0, at); i++) b.append(c.get(i)).append('\0'); // bun + flags + index.js
        return Integer.toHexString(b.toString().hashCode()) + ":" + b.length();
    }
    /** The warm server for this run's configuration, started (and waited for) when there is none. */
    private Warm warm(ProcessBuilder pb) {
        String key = keyOf(pb);
        Warm w;
        boolean start = false;
        synchronized (WARM) {
            w = WARM.get(key);
            if (w != null && w.proc != null && !w.proc.isAlive()) { WARM.remove(key); w = null; }
            if (w == null) {
                w = new Warm();
                w.key = key;
                WARM.put(key, w);
                start = true;
                // phones are small: keep at most two configurations warm (more only while runs still use them)
                for (Iterator<Warm> it = WARM.values().iterator(); WARM.size() > 2 && it.hasNext();) {
                    Warm old = it.next();
                    if (old == w || old.users > 0)
                        continue;
                    it.remove();
                    kill(old);
                }
            }
            w.used = System.currentTimeMillis();
        }
        if (start) boot(w, pb);
        try {
            if (!w.up.await(20, TimeUnit.SECONDS) || w.port == 0 || !w.proc.isAlive()) { drop(w); return null; }
        } catch (InterruptedException e) {
            return null;
        }
        return w;
    }
    private void boot(Warm w, ProcessBuilder like) {
        try {
            java.net.ServerSocket ss = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
            int port = ss.getLocalPort();
            ss.close();
            List<String> cmd = new ArrayList<>(like.command().subList(0, like.command().indexOf("run")));
            Collections.addAll(cmd, "serve", "--port", String.valueOf(port), "--hostname", "127.0.0.1");
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(like.directory()).redirectErrorStream(true);
            pb.environment().clear();
            pb.environment().putAll(like.environment());
            byte[] r = new byte[18];
            new java.security.SecureRandom().nextBytes(r);
            w.pass = android.util.Base64.encodeToString(r, android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE);
            pb.environment().put("OPENCODE_SERVER_PASSWORD", w.pass);
            w.proc = pb.start();
            w.proc.getOutputStream().close();
            Process proc = w.proc;
            String dir = like.directory().getAbsolutePath();
            Thread t = new Thread(() -> { // drain its output (a full pipe would stall it) and spot "listening"
                try (BufferedReader in = new BufferedReader(new InputStreamReader(proc.getInputStream(), "UTF-8"))) {
                    for (String line; (line = in.readLine()) != null;) {
                        synchronized (w.out) { // last lines, for diagnosing a failing server
                            w.out.add(line.length() > 300 ? line.substring(0, 300) : line);
                            while (w.out.size() > 20) w.out.poll();
                        }
                        if (w.port == 0 && line.contains("listening on")) {
                            w.port = port;
                            touch(w, dir); // load the project now, not on the first message
                            w.up.countDown();
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    w.up.countDown();
                }
            }, "owl-warm");
            t.setDaemon(true);
            t.start();
        } catch (Exception e) {
            w.up.countDown();
        }
    }
    private static java.net.HttpURLConnection http(Warm w, String method, String path, File dir) throws IOException {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:" + w.port + path
                + (path.contains("?") ? "&" : "?") + "directory=" + java.net.URLEncoder.encode(dir.getAbsolutePath(), "UTF-8"))
                .openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(3000);
        c.setReadTimeout(15000);
        c.setRequestProperty("Authorization", "Basic " + android.util.Base64.encodeToString(
                ("opencode:" + w.pass).getBytes("UTF-8"), android.util.Base64.NO_WRAP));
        c.setRequestProperty("x-opencode-directory", dir.getAbsolutePath());
        return c;
    }
    private static void touch(Warm w, String dir) {
        try {
            java.net.HttpURLConnection c = http(w, "GET", "/config", new File(dir));
            c.getResponseCode();
            c.disconnect();
        } catch (Exception ignored) {
        }
    }
    /** Any running server (they share one database), for reading a subagent's conversation. */
    private static Warm anyWarm() {
        synchronized (WARM) {
            Warm best = null;
            for (Warm w : WARM.values())
                if (w.proc != null && w.proc.isAlive() && w.port != 0 && (best == null || w.users > best.users))
                    best = w;
            return best;
        }
    }
    /**
     * A subagent's conversation (OpenCode v2 messages, newest first), or null when no server is up to ask. Used
     * by the subagent view in the chat.
     */
    static JSONArray sessionMessages(File dir, String session) {
        Warm w = anyWarm();
        if (w == null || session == null || session.isEmpty()) return null;
        try {
            java.net.HttpURLConnection c = http(w, "GET", "/api/session/" + session + "/message?limit=200", dir);
            try {
                if (c.getResponseCode() != 200) return null;
                StringBuilder b = new StringBuilder();
                try (BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                    for (String l; (l = in.readLine()) != null;) b.append(l).append('\n');
                }
                return new JSONObject(b.toString()).optJSONArray("data");
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            return null;
        }
    }
    /**
     * A copy of a session's conversation (a new session id that carries its history), or null when no server is up
     * or the server can't fork. Used for Co mode workers forked from another member.
     */
    static String forkSession(File dir, String session) {
        Warm w = anyWarm();
        if (w == null || session == null || session.isEmpty()) return null;
        for (String path : new String[] {"/session/" + session + "/fork", "/api/session/" + session + "/fork"})
            try {
                java.net.HttpURLConnection c = http(w, "POST", path, dir);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.getOutputStream().write("{}".getBytes("UTF-8"));
                c.getOutputStream().close();
                try {
                    if (c.getResponseCode() / 100 != 2) continue;
                    StringBuilder b = new StringBuilder();
                    try (BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                        for (String l; (l = in.readLine()) != null;) b.append(l);
                    }
                    JSONObject o = new JSONObject(b.toString());
                    JSONObject d = o.optJSONObject("data");
                    String id = (d != null ? d : o).optString("id", "");
                    if (id.startsWith("ses")) return id;
                } finally {
                    c.disconnect();
                }
            } catch (Exception ignored) {
            }
        return null;
    }
    /** Stops one subagent (its child session) on whichever server runs it. */
    static void stopSession(File dir, String session) {
        Warm w = anyWarm();
        if (w != null) abort(w, dir, session);
    }
    /** Stopping a run on a shared server: the session keeps going there unless it is told to stop. */
    private static void abort(Warm w, File dir, String session) {
        if (session == null || session.isEmpty()) return;
        try {
            java.net.HttpURLConnection c = http(w, "POST", "/session/" + session + "/abort", dir);
            c.setDoOutput(true);
            c.getOutputStream().close();
            c.getResponseCode();
            c.disconnect();
        } catch (Exception ignored) {
        }
    }
    /**
     * Starts the server for this configuration ahead of the next message (opening a chat, typing), so the first
     * reply doesn't pay for booting OpenCode. Cheap when it is already running.
     */
    void prewarm(Project project, Settings settings, boolean plan, Policy policy, File brain) {
        if (!Prefs.bool("engine.warm", true)) return;
        IO.submit(() -> {
            try { warm(build(project.stage, settings, "-", "", plan, policy, brain)); } catch (Exception ignored) {}
        });
    }
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static void drop(Warm w) {
        synchronized (WARM) { if (WARM.get(w.key) == w) WARM.remove(w.key); }
        kill(w);
    }
    private static void kill(Warm w) {
        Process p = w.proc;
        if (p == null) return;
        int pid = pidOf(p);
        for (int k : pid > 0 ? descendants(pid) : new ArrayList<Integer>())
            try { android.os.Process.sendSignal(k, 9); } catch (Throwable ignored) {}
        p.destroyForcibly();
    }
    /** Idle servers go after 15 minutes. */
    private static void reap() {
        long now = System.currentTimeMillis();
        List<Warm> idle = new ArrayList<>();
        synchronized (WARM) {
            for (Iterator<Warm> it = WARM.values().iterator(); it.hasNext();) {
                Warm w = it.next();
                if ((w.users <= 0 && now - w.used > 15 * 60_000L) || (w.proc != null && !w.proc.isAlive())) { it.remove(); idle.add(w); }
            }
        }
        for (Warm w : idle) kill(w);
    }
    /**
     * Answers an OpenCode form (question tool, web search provider choice…) bridged by the patched CLI. The approval
     * callback puts the user's answer into event["answer"] and returns true; otherwise the form is skipped (cancelled
     * without failing the run).
     */
    static void formReply(Process p, JSONObject event, boolean ok) throws IOException, JSONException {
        JSONObject reply = new JSONObject().put("formID", event.optString("formID"));
        JSONObject answer = ok ? event.optJSONObject("answer") : null;
        if (answer != null)
            reply.put("answer", answer);
        else
            reply.put("cancel", true);
        reply(p, reply);
    }
    /** One independent OpenCode run (used by Swarm workers): its own process, approvals and cancel handle. */
    boolean isCancelled() {
        return cancelled;
    }
    /**
     * Returns the steering messages ({@link #steer(Process, String)}) that never reached this run's session; the
     * caller delivers them another way. On an exception they are lost with the run, like the turn itself.
     */
    List<String> run(File cwd, Settings settings, String prompt, String session, boolean plan, Policy policy, File brain,
            java.util.function.Predicate<JSONObject> approve, Consumer<String> sink,
            java.util.concurrent.atomic.AtomicReference<Process> handle, int seconds) throws Exception {
        ProcessBuilder pb = build(cwd, settings, prompt, session == null ? "" : session, plan, policy, brain);
        pb.environment().put("POCKET_INTERACTIVE", "1");
        // Co mode members talk to a warm `opencode serve` too (one per configuration, shared by every member with
        // that model), instead of booting OpenCode and reconnecting every MCP server on each turn
        Warm w = Prefs.bool("engine.warm", true) ? warm(pb) : null;
        String again = resume; // set after the warm server is picked: it is for this client run only
        resume = null;
        if (again != null && !again.isEmpty() && session != null && !session.isEmpty())
            pb.environment().put("POCKET_RESUME", again);
        if (w == null)
            return runOn(pb, null, session, approve, sink, handle, seconds);
        synchronized (WARM) {
            w.users++;
        }
        boolean[] heard = {false};
        try {
            return runOn(via(pb, w), w, session, approve, line -> {
                if (line.startsWith("{") && line.contains("\"sessionID\":\"ses_")) heard[0] = true;
                sink.accept(line);
            }, handle, seconds);
        } catch (IOException e) {
            // the warm server was gone or broken before anything happened: this turn the old way
            if (heard[0] || handle.get() == null || w.proc.isAlive() && !String.valueOf(e.getMessage()).contains("UnexpectedStatus"))
                throw e;
            drop(w);
            return runOn(pb, null, session, approve, sink, handle, seconds);
        } finally {
            synchronized (WARM) {
                w.users--;
                w.used = System.currentTimeMillis();
            }
        }
    }
    /** The same run as a client of a warm server. */
    private static ProcessBuilder via(ProcessBuilder pb, Warm w) {
        List<String> cmd = new ArrayList<>(pb.command());
        int at = cmd.indexOf("--standalone");
        cmd.set(at, "--server");
        cmd.add(at + 1, "http://127.0.0.1:" + w.port);
        ProcessBuilder via = new ProcessBuilder(cmd).directory(pb.directory()).redirectErrorStream(true);
        via.environment().clear();
        via.environment().putAll(pb.environment());
        via.environment().put("OPENCODE_SERVER_PASSWORD", w.pass);
        return via;
    }
    /** Runs on a warm server: process → {server, directory, session}, so stopping the process stops the session. */
    private static final Map<Process, Object[]> REMOTE = new java.util.concurrent.ConcurrentHashMap<>();
    private List<String> runOn(ProcessBuilder pb, Warm w, String session,
            java.util.function.Predicate<JSONObject> approve, Consumer<String> sink,
            java.util.concurrent.atomic.AtomicReference<Process> handle, int seconds) throws Exception {
        Process p = pb.start();
        steerOpen(p);
        handle.set(p);
        String[] sid = {session == null ? "" : session};
        if (w != null)
            REMOTE.put(p, new Object[] {w, pb.directory(), sid});
        Consumer<String> outer = sink;
        sink = line -> {
            if (w != null && line.startsWith("{")) {
                int i = line.indexOf("\"sessionID\":\"ses_");
                if (i >= 0) sid[0] = line.substring(i + 13, line.indexOf('"', i + 13));
            }
            outer.accept(line);
        };
        try {
            return runLoop(p, approve, sink, handle, seconds);
        } finally {
            REMOTE.remove(p);
        }
    }
    private List<String> runLoop(Process p, java.util.function.Predicate<JSONObject> approve, Consumer<String> sink,
            java.util.concurrent.atomic.AtomicReference<Process> handle, int seconds) throws Exception {
        Watch watchdog = watch(p, seconds);
        StringBuilder last = new StringBuilder();
        List<String> unsteered = new ArrayList<>();
        // The turn's answer is in (final step with reason "stop", no tool or helper still running) but the process
        // stays up, e.g. held by a command the agent left running in the background (a preview server): after a
        // quiet grace the turn counts as finished instead of waiting out the no-reply timer and reporting a failure.
        long[] finalAt = {0};
        boolean[] ended = {false};
        java.util.Set<String> jobs = java.util.concurrent.ConcurrentHashMap.newKeySet();
        ScheduledFuture<?> settle = timer.scheduleWithFixedDelay(() -> {
            long at = finalAt[0];
            if (ended[0] || at == 0 || !p.isAlive() || HOLDS.get() > 0 || !busy.isEmpty() || !jobs.isEmpty())
                return;
            if (System.currentTimeMillis() - at > SETTLE_MS) {
                ended[0] = true;
                p.destroy(); // the engine only; a background command it started is left as the agent meant it
                timer.schedule(() -> { if (p.isAlive()) stop(p); }, 10, TimeUnit.SECONDS);
            }
        }, 5, 5, TimeUnit.SECONDS);
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"))) {
            for (String line; (line = in.readLine()) != null;) {
                watchdog.last = System.currentTimeMillis();
                finalAt[0] = 0;
                if (line.startsWith("{") && (line.contains("\"step_finish\"") || line.contains("\"subagent_job\"")))
                    try {
                        JSONObject e = new JSONObject(line);
                        if ("subagent_job".equals(e.optString("type"))) {
                            JSONObject info = e.optJSONObject("info");
                            String id = info == null ? "" : info.optString("childSessionID", info.optString("id"));
                            String st = info == null ? "" : info.optString("status").toLowerCase(Locale.ROOT);
                            if (!id.isEmpty()) {
                                if (st.matches(".*(complete|done|finish|fail|error|stop|cancel|abort).*")) jobs.remove(id);
                                else jobs.add(id);
                            }
                        } else {
                            JSONObject part = e.optJSONObject("part");
                            if ("stop".equals(part == null ? e.optString("reason") : part.optString("reason")))
                                finalAt[0] = System.currentTimeMillis();
                        }
                    } catch (JSONException ignored) {
                    }
                if (last.length() < 1400)
                    last.append(line, 0, Math.min(1400, line.length())).append('\n');
                if (line.startsWith("{")) {
                    JSONObject event = null;
                    try {
                        event = new JSONObject(line);
                    } catch (JSONException ignored) {
                    }
                    if (event != null && steerAck(p, event)) {
                        continue;
                    }
                    if (event != null && "permission".equals(event.optString("type"))) {
                        boolean once = approve != null && approve.test(event);
                        reply(p, new JSONObject().put("requestID", event.getString("requestID")).put("once", once));
                        continue;
                    }
                    if (event != null && "form".equals(event.optString("type"))) {
                        formReply(p, event, approve != null && approve.test(event));
                        continue;
                    }
                }
                sink.accept(line);
            }
            int status = p.waitFor();
            if (ended[0])
                return unsteered;
            if (watchdog.fired)
                throw new IOException(watchdog.reason());
            if (status != 0 && handle.get() != null)
                throw new IOException(exitMessage(status, last.toString()));
        } catch (IOException e) {
            if (ended[0])
                return unsteered;
            if (watchdog.fired)
                throw new IOException(watchdog.reason());
            throw e;
        } finally {
            settle.cancel(false);
            watchdog.cancel(false);
            if (p.isAlive())
                stop(p);
            unsteered.addAll(steerClose(p));
        }
        return unsteered;
    }
    private ProcessBuilder build(File cwd, Settings settings, String prompt, String session, boolean plan,
            Policy policy, File brain) throws Exception {
        // Plan mode runs the build agent with read-only rules (edit/shell denied below) instead of OpenCode's
        // "plan" agent: verified on the phone that the plan agent ignores the artifacts folder and only writes to
        // ~/.opencode/plan, while build + these rules writes implementation_plan.md/task.md into the brain dir and
        // leaves project files untouched.
        List<String> args = new ArrayList<>(Arrays.asList("run", "--standalone", "--thinking", "--format", "json",
                "--agent", plan && policy == null ? "plan" : "build", "--model", modelArg(settings)));
        if (!session.isEmpty()) {
            args.add("--session");
            args.add(session);
        }
        args.add("--");
        args.add(prompt);
        ProcessBuilder pb = cli(cwd, args.toArray(new String[0]));
        JSONArray rules = new JSONArray()
                                  .put(rule("*", "deny"))
                                  .put(rule("read", "allow"))
                                  .put(rule("glob", "allow"))
                                  .put(rule("grep", "allow"))
                                  .put(rule("question", "allow")) // tappable choices instead of A/B/C text
                                  .put(rule("edit", plan ? "deny" : "allow"))
                                  .put(rule("external_directory", "ask"))
                                  .put(rule("webfetch", "ask"))
                                  .put(rule("websearch", "ask"))
                                  .put(rule("shell", plan ? "deny" : "ask"));
        if (Prefs.bool(Prefs.SUBAGENTS, true)) {
            // Agy-style helpers: OpenCode's own background subagents (child sessions in this same process, run in
            // parallel, inheriting these rules) and `wait` for their results
            rules.put(rule("subagent", "allow"));
            rules.put(rule("wait", "allow"));
        }
        for (String pattern : new String[] {"*.env", "*.env.*", "*.pem", "*.key"})
            rules.put(rule("read", "deny").put("resource", pattern));
        if (policy != null) {
            JSONArray extra = policy.rules(plan, brain);
            for (int i = 0; i < extra.length(); i++) rules.put(extra.get(i));
        }
        JSONObject config = new JSONObject().put("model", settings.id()).put("permissions", rules);
        if (policy != null) {
            File instructions = policy.instructions(brain, plan);
            if (instructions != null)
                config.put("instructions", new JSONArray().put(instructions.getAbsolutePath()));
            JSONObject mcp = policy.mcp();
            JSONObject own = mcp == null ? null : mcp.optJSONObject("owlbit");
            if (own != null) // which conversation and folder the app's own tools act for (services, shared links)
                own.put("url", own.optString("url") + "/" + Services.scope(app, brain, cwd));
            if (mcp != null)
                config.put("mcp", mcp);
            for (Map.Entry<String, String> e : policy.env().entrySet())
                pb.environment().put(e.getKey(), e.getValue());
        }
        String key = settings.key;
        if (settings.custom()) {
            JSONObject studio = new JSONObject()
                                        .put("name", "Studio")
                                        .put("env", new JSONArray().put("STUDIO_KEY"))
                                        .put("package", "@opencode/ai/providers/openai-compatible")
                                        .put("settings", new JSONObject().put("baseURL", baseUrl(settings.url)))
                                        .put("models",
                                                new JSONObject().put(settings.model,
                                                        new JSONObject()
                                                                .put("name", settings.model)
                                                                .put("tool_call", true)));
            config.put("providers", new JSONObject().put("studio", studio));
            if (key.isEmpty())
                key = "local";
        }
        if (settings.id().equals("subq/subq-savant-latest")) {
            JSONObject subq = new JSONObject().put("models",
                    new JSONObject().put(settings.model,
                            new JSONObject().put("name", "SubQ Savant Latest").put("tool_call", true)));
            config.put("providers", new JSONObject().put("subq", subq));
        }
        if (!key.isEmpty()) {
            String variable = settings.custom() ? "STUDIO_KEY" : catalog.provider(settings.provider).key;
            if (variable.isEmpty())
                throw new IOException("This provider requires a separate integration.");
            pb.environment().put(variable, key);
        }
        pb.environment().put("OPENCODE_CONFIG_CONTENT", config.toString());
        pb.environment().put("POCKET_INTERACTIVE", "1");
        pb.environment().put("OPENCODE_PTY_BIN", new File(bin, "libocpty.so").getPath());
        pb.environment().put("OPENCODE_PTY_SOCKET_DIR", tmp.getPath());
        pb.environment().put("BUN", bun());
        pb.environment().put("RG", new File(bin, "librg.so").getPath());
        return pb;
    }
    void command(Project project, String cmd, String script, Consumer<String> sink) throws Exception {
        ProcessBuilder pb = base(project.files);
        pb.environment().put("HOME", project.files.getPath());
        pb.environment().put("BUN", bun());
        pb.environment().put("RG", new File(bin, "librg.so").getPath());
        if (script == null)
            pb.command(
                    "/system/bin/sh", "-c", "bun() { \"$BUN\" \"$@\"; }\nrg() { \"$RG\" \"$@\"; }\n" + cmd);
        else
            pb.command(bun(), "--smol", "--no-install", "--no-env-file",
                    "--config=" + new File(core, "bunfig.toml"),
                    Project.child(project.files, script).getPath());
        execute(pb, 60, sink);
    }
}
