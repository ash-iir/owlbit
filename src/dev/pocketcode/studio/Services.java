package dev.pocketcode.studio;

import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/**
 * Long-running processes an agent starts on purpose (a dev server, a watcher, a tunnel) as the `owlbit_service` tool.
 * Everything an agent runs in its own shell stops with its turn (the engine's process tree is killed); these are
 * started by the app process itself, so they are not under the engine and keep running after the turn, until the
 * agent stops them, their auto-stop time passes or the app process ends. They get the same environment as the
 * agent's shells, write their output to a capped log file, and belong to one conversation ("scope"): later turns of
 * that conversation and its Co members see and control them.
 * <p>
 * The scope of a tool call comes from the owlbit MCP address the run was given ({@link #scope}): the conversation
 * (its brain folder, with a Co run's folder counted as its conversation) plus the run's working folder, which
 * relative paths are resolved against.
 */
final class Services {
    private Services() {}

    static final int MAX_RUNNING = 8, MAX_KEPT = 20;
    static final long MAX_LOG = 1L << 20, KEEP_LOG = 256 * 1024;

    // ------------------------------------------------------------------ scopes
    static final class Scope {
        final String id, chat;
        final File cwd;
        Scope(String id, String chat, File cwd) {
            this.id = id;
            this.chat = chat;
            this.cwd = cwd;
        }
    }
    private static final Map<String, Scope> SCOPES = new ConcurrentHashMap<>();
    private static volatile boolean loaded;

    /** The conversation a brain folder belongs to: "x.brain", and a Co/swarm run "x-123.co" of that same chat, give x. */
    static String chatOf(File brain, File cwd) {
        if (brain == null)
            return "cwd:" + (cwd == null ? "" : cwd.getAbsolutePath());
        String n = brain.getName();
        if (n.endsWith(".brain"))
            n = n.substring(0, n.length() - 6);
        else if (n.endsWith(".co") || n.endsWith(".swarm")) {
            n = n.substring(0, n.lastIndexOf('.'));
            n = n.replaceFirst("-\\d+$", "");
        }
        return new File(brain.getParentFile(), n).getAbsolutePath();
    }

    /**
     * The scope id for a run (stable for the same conversation and folder, so a warm engine server keeps its exact
     * configuration), remembered so calls that carry it find the conversation and folder again.
     */
    static String scope(Context c, File brain, File cwd) {
        load(c);
        String chat = chatOf(brain, cwd);
        File dir = cwd == null ? c.getFilesDir() : cwd;
        String id = hash(chat + "\n" + dir.getAbsolutePath());
        if (!SCOPES.containsKey(id)) {
            SCOPES.put(id, new Scope(id, chat, dir));
            saveScopes(c);
        }
        return id;
    }

    static Scope scopeOf(String id) {
        Context c = AppTools.app;
        if (c != null)
            load(c);
        Scope s = id == null ? null : SCOPES.get(id);
        if (s != null)
            return s;
        File files = c == null ? new File("/") : c.getFilesDir();
        return new Scope("app", "app", files);
    }

    private static String hash(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 8; i++) b.append(String.format(Locale.ROOT, "%02x", d[i]));
            return b.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private static File dir(Context c) {
        File d = new File(c.getCacheDir(), "services");
        d.mkdirs();
        return d;
    }

    private static synchronized void load(Context c) {
        if (loaded)
            return;
        loaded = true;
        try {
            JSONObject o = new JSONObject(read(new File(dir(c), "scopes.json")));
            for (Iterator<String> it = o.keys(); it.hasNext();) {
                String id = it.next();
                JSONObject s = o.optJSONObject(id);
                if (s != null)
                    SCOPES.put(id, new Scope(id, s.optString("chat"), new File(s.optString("cwd"))));
            }
        } catch (Exception ignored) {
        }
        reapStale(c);
    }

    private static synchronized void saveScopes(Context c) {
        try {
            JSONObject o = new JSONObject();
            for (Scope s : SCOPES.values())
                o.put(s.id, new JSONObject().put("chat", s.chat).put("cwd", s.cwd.getAbsolutePath()));
            Project.write(new File(dir(c), "scopes.json"), o.toString());
        } catch (Exception ignored) {
        }
    }

    private static String read(File f) throws IOException {
        return new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ services
    static final class Svc {
        String name, scope, chat, command;
        File cwd, log;
        int minutes;
        Process proc;
        int pid;
        long startTicks, started, until, ended;
        int exit = Integer.MIN_VALUE;
        boolean stopped;
        ScheduledFuture<?> autoStop;
        boolean running() {
            return proc != null && proc.isAlive();
        }
    }
    private static final List<Svc> ALL = new ArrayList<>();
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "owl-services");
        t.setDaemon(true);
        return t;
    });

    private static JSONObject tool(String name, String desc, String props, String... req) throws JSONException {
        JSONObject schema = new JSONObject("{\"type\":\"object\",\"properties\":{" + props + "}}");
        if (req.length > 0) schema.put("required", new JSONArray(Arrays.asList(req)));
        return new JSONObject().put("name", name).put("description", desc).put("inputSchema", schema);
    }

    static JSONObject toolDef() throws JSONException {
        return tool("service",
                "Long-running processes that must keep running after your turn ends (a dev server, a file watcher, a "
                        + "tunnel). Anything you start in your own shell, even in the background, is stopped when your turn "
                        + "ends; a service started here is not. It runs in the same environment as your shell and belongs to "
                        + "this conversation: later turns (and Co members) can list, read and stop it. It stops when you stop "
                        + "it, when its `minutes` pass, or when the app closes. Actions: start (command, optional cwd, name, "
                        + "minutes), list (status, pid, uptime, listening ports, auto-stop time), logs (name, lines), stop "
                        + "(name, or all=true), restart (name). Run the server in the foreground inside the command (no "
                        + "trailing &, no nohup/daemon mode), bound to 127.0.0.1 or 0.0.0.0. At most " + MAX_RUNNING
                        + " run at once on the phone. Check `list` (and `logs`) before telling the user something is running, "
                        + "and stop services you no longer need.",
                "\"action\":{\"type\":\"string\",\"enum\":[\"start\",\"list\",\"logs\",\"stop\",\"restart\"]},"
                        + "\"command\":{\"type\":\"string\",\"description\":\"start: shell command, e.g. 'npm run dev -- --host 127.0.0.1'\"},"
                        + "\"cwd\":{\"type\":\"string\",\"description\":\"start: folder to run in, relative to your working folder (default) or absolute\"},"
                        + "\"name\":{\"type\":\"string\",\"description\":\"start: short name (letters, digits, . _ -); default from the command. logs/stop/restart: which service\"},"
                        + "\"minutes\":{\"type\":\"integer\",\"description\":\"start/restart: stop by itself after this many minutes (default: keeps running until stopped or the app closes)\"},"
                        + "\"lines\":{\"type\":\"integer\",\"description\":\"logs: last N lines (default 60, max 400)\"},"
                        + "\"all\":{\"type\":\"boolean\",\"description\":\"stop: every service of this conversation\"}",
                "action");
    }

    static JSONObject call(JSONObject a, String scopeId) {
        try {
            Context c = AppTools.app;
            if (c == null)
                return WebAgent.error("The app is not ready yet");
            Scope s = scopeOf(scopeId);
            switch (a.optString("action").trim().toLowerCase(Locale.ROOT)) {
            case "start": return start(c, s, a.optString("command").trim(), a.optString("cwd").trim(),
                    a.optString("name").trim(), a.optInt("minutes", 0));
            case "list": return WebAgent.text(list(s));
            case "logs": return logs(s, a.optString("name").trim(), a.optInt("lines", 60));
            case "stop": return stopCall(s, a.optString("name").trim(), a.optBoolean("all", false));
            case "restart": return restart(c, s, a.optString("name").trim(), a.has("minutes") ? a.optInt("minutes", 0) : -1);
            default: return WebAgent.error("action must be start, list, logs, stop or restart");
            }
        } catch (Exception e) {
            return WebAgent.error(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static List<Svc> of(Scope s) {
        List<Svc> out = new ArrayList<>();
        synchronized (ALL) {
            for (Svc v : ALL)
                if (v.chat.equals(s.chat))
                    out.add(v);
        }
        return out;
    }

    private static Svc find(Scope s, String name) throws IOException {
        List<Svc> mine = of(s);
        if (name.isEmpty()) {
            if (mine.size() == 1)
                return mine.get(0);
            throw new IOException(mine.isEmpty() ? "No services in this conversation." : "Which one? Pass `name`: " + names(mine));
        }
        for (Svc v : mine)
            if (v.name.equalsIgnoreCase(name))
                return v;
        throw new IOException("No service named '" + name + "' in this conversation." + (mine.isEmpty() ? "" : " Services: " + names(mine)));
    }

    private static String names(List<Svc> l) {
        StringBuilder b = new StringBuilder();
        for (Svc v : l) b.append(b.length() == 0 ? "" : ", ").append(v.name);
        return b.toString();
    }

    private static File resolveDir(Scope s, String cwd) throws IOException {
        File d = cwd.isEmpty() ? s.cwd : cwd.startsWith("/") ? new File(cwd) : new File(s.cwd, cwd);
        d = d.getCanonicalFile();
        if (!d.isDirectory())
            throw new IOException("No such folder: " + d.getPath());
        return d;
    }

    private static String defaultName(String command) {
        String first = command.trim().split("\\s+")[0];
        first = first.substring(first.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]", "");
        if (first.matches("npm|npx|pnpm|yarn|bun|python3?|node|sh|bash|uv|uvx") ) {
            String[] w = command.trim().split("\\s+");
            for (int i = 1; i < w.length; i++)
                if (!w[i].startsWith("-") && !w[i].equals("run") && !w[i].equals("exec")) {
                    String n = w[i].substring(w[i].lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]", "");
                    if (!n.isEmpty()) { first = n; break; }
                }
        }
        return first.isEmpty() ? "service" : first.length() > 40 ? first.substring(0, 40) : first;
    }

    private static int runningCount() {
        int n = 0;
        synchronized (ALL) {
            for (Svc v : ALL) if (v.running()) n++;
        }
        return n;
    }

    private static JSONObject start(Context c, Scope s, String command, String cwd, String name, int minutes) throws Exception {
        if (command.isEmpty())
            return WebAgent.error("`command` is required");
        File dir = resolveDir(s, cwd);
        if (name.isEmpty()) {
            String base = defaultName(command);
            name = base;
            for (int i = 2; ; i++) {
                boolean taken = false;
                for (Svc v : of(s)) if (v.name.equalsIgnoreCase(name) && v.running()) taken = true;
                if (!taken) break;
                name = base + "-" + i;
            }
        } else if (!name.matches("[A-Za-z0-9._-]{1,40}"))
            return WebAgent.error("`name`: 1-40 letters, digits, . _ or -");
        synchronized (ALL) {
            for (Iterator<Svc> it = ALL.iterator(); it.hasNext();) {
                Svc v = it.next();
                if (!v.chat.equals(s.chat) || !v.name.equalsIgnoreCase(name)) continue;
                if (v.running())
                    return WebAgent.error("'" + name + "' is already running (pid " + v.pid + "). Use restart, stop it, or pick another name.");
                it.remove();
            }
            if (runningCount() >= MAX_RUNNING)
                return WebAgent.error("Already " + MAX_RUNNING + " services running on the phone; stop one first.\n" + list(s));
        }
        Svc v = new Svc();
        v.name = name;
        v.scope = s.id;
        v.chat = s.chat;
        v.command = command;
        v.cwd = dir;
        v.minutes = Math.max(0, Math.min(7 * 24 * 60, minutes));
        File logs = new File(dir(c), s.id);
        logs.mkdirs();
        v.log = new File(logs, name + ".log");
        launch(c, v);
        synchronized (ALL) {
            ALL.add(v);
            trim();
        }
        saveRunning(c);
        // give it a moment: an immediate failure (missing tool, port in use) is reported now, not on the next list
        List<Integer> ports = Collections.emptyList();
        for (int i = 0; i < 12 && v.running(); i++) {
            Thread.sleep(500);
            ports = ports(v);
            if (!ports.isEmpty()) break;
        }
        StringBuilder b = new StringBuilder();
        if (v.running()) {
            b.append("Started '").append(v.name).append("' (pid ").append(v.pid).append(") in ").append(rel(s, dir)).append('.');
            if (!ports.isEmpty()) b.append(" Listening on ").append(portText(ports)).append('.');
            else b.append(" No listening port seen yet; check list/logs.");
            b.append(v.until > 0 ? " Stops by itself at " + clock(v.until) + "." : " Keeps running until stopped or the app closes.");
        } else
            b.append("'").append(v.name).append("' exited right away (code ").append(v.proc.exitValue()).append(").");
        String tail = tail(v.log, 15);
        if (!tail.isEmpty()) b.append("\nOutput so far:\n").append(tail);
        return WebAgent.text(b.toString());
    }

    private static void launch(Context c, Svc v) throws IOException {
        ProcessBuilder pb = Engine.shell(c, v.cwd);
        pb.environment().put("OWL_SERVICE", v.name);
        pb.command("/system/bin/sh", "-c", v.command);
        pb.redirectErrorStream(true);
        try (Writer w = new OutputStreamWriter(new FileOutputStream(v.log, false), StandardCharsets.UTF_8)) {
            w.write("$ " + v.command + "   (" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date()) + ")\n");
        }
        Process p = pb.start();
        v.proc = p;
        v.pid = Engine.pidOf(p);
        v.startTicks = startTicks(v.pid);
        v.started = System.currentTimeMillis();
        v.ended = 0;
        v.exit = Integer.MIN_VALUE;
        v.stopped = false;
        v.until = v.minutes > 0 ? v.started + v.minutes * 60_000L : 0;
        if (v.autoStop != null) v.autoStop.cancel(false);
        v.autoStop = v.minutes > 0 ? TIMER.schedule(() -> kill(v), v.minutes, TimeUnit.MINUTES) : null;
        Thread reader = new Thread(() -> pump(p, v.log), "owl-svc-log");
        reader.setDaemon(true);
        reader.start();
        Thread waiter = new Thread(() -> {
            try {
                int code = p.waitFor();
                if (v.proc == p) {
                    v.exit = code;
                    v.ended = System.currentTimeMillis();
                    if (v.autoStop != null) v.autoStop.cancel(false);
                    saveRunning(c);
                }
            } catch (InterruptedException ignored) {
            }
        }, "owl-svc-wait");
        waiter.setDaemon(true);
        waiter.start();
    }

    /** Copies the output into the log; past MAX_LOG the log keeps only its last KEEP_LOG bytes. */
    private static void pump(Process p, File log) {
        byte[] buf = new byte[16384];
        try (InputStream in = p.getInputStream()) {
            FileOutputStream out = new FileOutputStream(log, true);
            try {
                for (int n; (n = in.read(buf)) > 0;) {
                    out.write(buf, 0, n);
                    if (log.length() > MAX_LOG) {
                        out.close();
                        byte[] keep = lastBytes(log, KEEP_LOG);
                        try (FileOutputStream o = new FileOutputStream(log, false)) {
                            o.write("[older output dropped]\n".getBytes(StandardCharsets.UTF_8));
                            o.write(keep);
                        }
                        out = new FileOutputStream(log, true);
                    }
                }
            } finally {
                out.close();
            }
        } catch (IOException ignored) {
        }
    }

    private static byte[] lastBytes(File f, long max) throws IOException {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length(), from = Math.max(0, len - max);
            byte[] b = new byte[(int) (len - from)];
            r.seek(from);
            r.readFully(b);
            return b;
        }
    }

    static String tail(File f, int lines) {
        try {
            if (f == null || !f.isFile()) return "";
            String s = new String(lastBytes(f, 128 * 1024), StandardCharsets.UTF_8);
            String[] l = s.split("\r?\n");
            int from = Math.max(0, l.length - lines);
            StringBuilder b = new StringBuilder();
            for (int i = from; i < l.length; i++) {
                String x = l[i];
                int cr = x.lastIndexOf('\r'); // progress bars redraw with \r: keep the last state
                if (cr >= 0) x = x.substring(cr + 1);
                b.append(x.length() > 2000 ? x.substring(0, 2000) + "…" : x).append('\n');
            }
            return b.toString().trim();
        } catch (IOException e) {
            return "";
        }
    }

    /** Stops a service and everything it started: TERM now, KILL whatever is left a few seconds later. */
    private static void kill(Svc v) {
        Process p = v.proc;
        if (p == null) return;
        v.stopped = true;
        if (v.autoStop != null) v.autoStop.cancel(false);
        List<Integer> tree = new ArrayList<>();
        if (v.pid > 0) {
            tree.addAll(Engine.descendants(v.pid));
            tree.add(v.pid);
        }
        for (int k : tree)
            try { android.os.Process.sendSignal(k, 15); } catch (Throwable ignored) {}
        p.destroy();
        TIMER.schedule(() -> {
            List<Integer> left = new ArrayList<>(tree);
            if (v.pid > 0) left.addAll(Engine.descendants(v.pid));
            for (int k : left)
                try { android.os.Process.sendSignal(k, 9); } catch (Throwable ignored) {}
            if (p.isAlive()) p.destroyForcibly();
        }, 3, TimeUnit.SECONDS);
    }

    private static boolean waitGone(Svc v, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (v.running() && System.currentTimeMillis() < end) Thread.sleep(100);
        return !v.running();
    }

    private static JSONObject stopCall(Scope s, String name, boolean all) throws Exception {
        List<Svc> targets = new ArrayList<>();
        if (all || name.equalsIgnoreCase("all")) {
            for (Svc v : of(s)) if (v.running()) targets.add(v);
            if (targets.isEmpty()) return WebAgent.text("No running services in this conversation.");
        } else
            targets.add(find(s, name));
        StringBuilder b = new StringBuilder();
        for (Svc v : targets) {
            if (!v.running()) {
                b.append("'").append(v.name).append("' was not running.\n");
                continue;
            }
            kill(v);
            boolean gone = waitGone(v, 4000);
            b.append(gone ? "Stopped '" : "Stopping '").append(v.name).append("'.\n");
        }
        saveRunning(AppTools.app);
        return WebAgent.text(b.toString().trim());
    }

    private static JSONObject restart(Context c, Scope s, String name, int minutes) throws Exception {
        Svc v = find(s, name);
        if (v.running()) {
            kill(v);
            if (!waitGone(v, 5000))
                return WebAgent.error("'" + v.name + "' did not stop in time; try again in a few seconds.");
        }
        synchronized (ALL) { ALL.remove(v); }
        return start(c, scopeFor(v, s), v.command, v.cwd.getPath(), v.name, minutes >= 0 ? minutes : v.minutes);
    }

    private static Scope scopeFor(Svc v, Scope fallback) {
        Scope s = SCOPES.get(v.scope);
        return s != null ? s : fallback;
    }

    private static void trim() {
        // keep the running ones and the latest few that ended
        int ended = 0;
        for (int i = ALL.size() - 1; i >= 0; i--) {
            Svc v = ALL.get(i);
            if (v.running()) continue;
            if (++ended > MAX_KEPT) ALL.remove(i);
        }
    }

    private static String list(Scope s) {
        List<Svc> mine = of(s);
        if (mine.isEmpty())
            return "No services in this conversation (" + runningCount() + " of " + MAX_RUNNING + " running on the phone).";
        StringBuilder b = new StringBuilder();
        long now = System.currentTimeMillis();
        for (Svc v : mine) {
            b.append(v.name).append("  ");
            if (v.running()) {
                b.append("running  pid ").append(v.pid).append("  up ").append(span(now - v.started));
                List<Integer> ports = ports(v);
                b.append("  ports: ").append(ports.isEmpty() ? "none seen" : portText(ports));
                b.append(v.until > 0 ? "  auto-stop " + clock(v.until) + " (in " + span(v.until - now) + ")" : "  no auto-stop");
            } else {
                String code = v.exit == Integer.MIN_VALUE ? "?" : String.valueOf(v.exit);
                b.append(v.stopped ? "stopped" : "exited (code " + code + ")");
                if (v.ended > 0) b.append(" ").append(span(now - v.ended)).append(" ago after ").append(span(v.ended - v.started));
            }
            b.append("\n  $ ").append(v.command.length() > 200 ? v.command.substring(0, 200) + "…" : v.command)
                    .append("   in ").append(rel(s, v.cwd)).append('\n');
        }
        b.append(runningCount()).append(" of ").append(MAX_RUNNING).append(" running on the phone.");
        return b.toString();
    }

    private static JSONObject logs(Scope s, String name, int lines) throws Exception {
        Svc v = find(s, name);
        String t = tail(v.log, Math.max(1, Math.min(400, lines)));
        String head = v.name + " (" + (v.running() ? "running" : v.stopped ? "stopped" : "exited") + "):\n";
        return WebAgent.text(head + (t.isEmpty() ? "(no output yet)" : t));
    }

    private static String rel(Scope s, File d) {
        String r = s.cwd.getAbsolutePath(), p = d.getAbsolutePath();
        if (p.equals(r)) return "the working folder";
        return p.startsWith(r + "/") ? p.substring(r.length() + 1) : p;
    }

    private static String clock(long t) {
        return new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(t));
    }

    private static String span(long ms) {
        long m = Math.max(0, ms) / 60_000;
        if (m < 1) return Math.max(0, ms) / 1000 + "s";
        if (m < 60) return m + "m";
        return m / 60 + "h" + (m % 60 > 0 ? " " + m % 60 + "m" : "");
    }

    private static String portText(List<Integer> ports) {
        StringBuilder b = new StringBuilder();
        for (int p : ports) b.append(b.length() == 0 ? "" : ", ").append("http://127.0.0.1:").append(p);
        return b.toString();
    }

    // ------------------------------------------------------------------ ports
    /**
     * Ports the service listens on: from /proc/net when Android lets the app read it (matched to the service's own
     * sockets), otherwise the ports its output mentions that accept a connection right now.
     */
    static List<Integer> ports(Svc v) {
        TreeSet<Integer> out = new TreeSet<>();
        if (!v.running()) return new ArrayList<>(out);
        List<Integer> pids = new ArrayList<>(Engine.descendants(v.pid));
        pids.add(v.pid);
        Set<String> inodes = new HashSet<>();
        for (int pid : pids) {
            File[] fds = new File("/proc/" + pid + "/fd").listFiles();
            if (fds == null) continue;
            for (File fd : fds)
                try {
                    String t = java.nio.file.Files.readSymbolicLink(fd.toPath()).toString();
                    if (t.startsWith("socket:[")) inodes.add(t.substring(8, t.length() - 1));
                } catch (Exception ignored) {
                }
        }
        boolean readable = false;
        for (String table : new String[] {"/proc/net/tcp", "/proc/net/tcp6"})
            try (BufferedReader r = new BufferedReader(new FileReader(table))) {
                readable = true;
                r.readLine();
                for (String l; (l = r.readLine()) != null;) {
                    String[] f = l.trim().split("\\s+");
                    if (f.length > 9 && "0A".equals(f[3]) && inodes.contains(f[9]))
                        out.add(Integer.parseInt(f[1].substring(f[1].lastIndexOf(':') + 1), 16));
                }
            } catch (Exception ignored) {
            }
        if (!readable || out.isEmpty()) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?:localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0|\\[::1?\\]|::|\\bport)[:= ]+(\\d{2,5})\\b", java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(tail(v.log, 200));
            TreeSet<Integer> said = new TreeSet<>();
            while (m.find() && said.size() < 10)
                try {
                    int p = Integer.parseInt(m.group(1));
                    if (p > 0 && p < 65536) said.add(p);
                } catch (NumberFormatException ignored) {
                }
            for (int p : said)
                try (java.net.Socket k = new java.net.Socket()) {
                    k.connect(new java.net.InetSocketAddress("127.0.0.1", p), 300);
                    out.add(p);
                } catch (IOException ignored) {
                }
        }
        return new ArrayList<>(out);
    }

    // ------------------------------------------------------------------ leftovers of an earlier app process
    private static long startTicks(int pid) {
        try {
            String st = read(new File("/proc/" + pid + "/stat"));
            String[] f = st.substring(st.lastIndexOf(')') + 2).split(" ");
            return Long.parseLong(f[19]);
        } catch (Exception e) {
            return -1;
        }
    }

    private static void saveRunning(Context c) {
        if (c == null) return;
        try {
            JSONArray a = new JSONArray();
            synchronized (ALL) {
                for (Svc v : ALL)
                    if (v.running() && v.pid > 0)
                        a.put(new JSONObject().put("pid", v.pid).put("ticks", v.startTicks));
            }
            Project.write(new File(dir(c), "running.json"),
                    new JSONObject().put("app", android.os.Process.myPid()).put("pids", a).toString());
        } catch (Exception ignored) {
        }
    }

    /**
     * Services normally end with the app process; if one outlived an earlier process (same pid and start time as
     * recorded), it is stopped now so it doesn't hold its port with nobody able to see or stop it.
     */
    private static void reapStale(Context c) {
        try {
            JSONObject o = new JSONObject(read(new File(dir(c), "running.json")));
            if (o.optInt("app") == android.os.Process.myPid()) return;
            JSONArray a = o.optJSONArray("pids");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject x = a.optJSONObject(i);
                int pid = x == null ? 0 : x.optInt("pid");
                if (pid <= 0 || startTicks(pid) != x.optLong("ticks", -2)) continue;
                for (int k : Engine.descendants(pid))
                    try { android.os.Process.sendSignal(k, 9); } catch (Throwable ignored) {}
                try { android.os.Process.sendSignal(pid, 9); } catch (Throwable ignored) {}
            }
            new File(dir(c), "running.json").delete();
        } catch (Exception ignored) {
        }
    }
}
