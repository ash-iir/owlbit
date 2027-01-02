package dev.pocketcode.studio;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.util.*;
import android.net.Uri;

/**
 * The agent's browser: Lightpanda (headless, built for AI agents: pages as a semantic tree / markdown, numbered
 * interactive elements, click/fill by node id) shipped as lib/&lt;abi&gt;/liblightpanda.so. OpenCode reaches it as the
 * remote MCP server "browser" (tools browser_goto, browser_tree…) through a small HTTP front in the app, which runs
 * one Lightpanda process per MCP session over stdio and adds browser_handoff plus a cookie jar kept across runs.
 *
 * Android has no /etc/resolv.conf for a static musl binary, so its traffic goes through a tiny HTTP/CONNECT proxy
 * here in the app (Java resolves names with Android's DNS); TLS roots come from Android's CA store.
 */
final class Browser {
    /** Tools offered to the model (keeps the tool list small; Lightpanda has ~40). */
    static final String TOOLS = "goto,markdown,tree,interactiveElements,findElement,click,fill,press,selectOption,"
            + "setChecked,scroll,hover,waitForSelector,waitForState,evaluate,extract,links,getUrl,detectForms,"
            + "acceptCookies,screenshot,consoleLogs,getCookies,setCookies";
    /** Used by the app itself (cookie jar, handoff), not shown to the model. */
    static final Set<String> HIDDEN = new HashSet<>(Arrays.asList("getCookies", "setCookies"));

    static File bin(Context c) {
        return new File(c.getApplicationInfo().nativeLibraryDir, "liblightpanda.so");
    }
    static boolean available(Context c) {
        return bin(c).isFile();
    }
    static boolean enabled() {
        return !"disabled".equals(Prefs.str(Prefs.JS_POLICY, "review"));
    }
    /**
     * MCP endpoint of the browser front, or null when it can't run here. Lightpanda itself runs over stdio, one
     * process per MCP session: Android's app sandbox (seccomp) kills a process that calls accept(), which its HTTP
     * server does, so all sockets that accept connections live in Java.
     */
    static synchronized String url(Context c) {
        if (!enabled() || (!WebAgent.on() && !available(c)))
            return null;
        try {
            startProxy();
            startFront(c);
            String u = "http://127.0.0.1:" + front.getLocalPort() + "/mcp/" + TOKEN;
            try { // for on-device diagnosis (app-private)
                Project.write(new File(new File(c.getFilesDir(), "browser"), "endpoint.txt"), u);
            } catch (Exception ignored) {
            }
            return u;
        } catch (Exception e) {
            return null;
        }
    }
    /** The app's own tools (automations, projects, chats) as the `owlbit_*` MCP server; on even when the browser is off. */
    static synchronized String appUrl(Context c) {
        try {
            startFront(c);
            AppTools.app = c.getApplicationContext();
            return "http://127.0.0.1:" + front.getLocalPort() + "/mcp/" + TOKEN + "/app";
        } catch (Exception e) {
            return null;
        }
    }
    /**
     * OpenCode has its own (unused here) browser_* tools named click, fill, press, scroll, back, evaluate,
     * screenshot, hover…; an MCP tool with the same name is silently dropped, so ours were missing. Offer them
     * under other names and map them back on call.
     */
    static final String[][] RENAME = {{"click", "tap"}, {"fill", "type"}, {"press", "pressKey"}, {"scroll", "scrollPage"},
            {"back", "goBack"}, {"evaluate", "runScript"}, {"screenshot", "capture"}, {"hover", "hoverOver"},
            {"select", "choose"}, {"find", "search"}, {"wait", "pause"}, {"navigate", "open"}, {"snapshot", "snap"}};
    static String shown(String real) {
        for (String[] r : RENAME) if (r[0].equals(real)) return r[1];
        return real;
    }
    static String real(String shown) {
        for (String[] r : RENAME) if (r[1].equals(shown)) return r[0];
        return shown;
    }
    static org.json.JSONArray renamed(org.json.JSONArray tools) throws org.json.JSONException {
        for (int i = 0; i < tools.length(); i++) {
            org.json.JSONObject t = tools.optJSONObject(i);
            if (t != null) t.put("name", shown(t.optString("name")));
        }
        return tools;
    }
    static void prewarm(Context c) {
        Thread t = new Thread(() -> url(c), "owl-browser-warm");
        t.setDaemon(true);
        t.start();
    }

    /** One Lightpanda process (one browsing session: page, cookies) talking JSON-RPC lines over stdio. */
    static final class Session {
        final String id;
        Process p;
        Writer in;
        final Map<String, java.util.concurrent.CompletableFuture<String>> waiting = new java.util.concurrent.ConcurrentHashMap<>();
        Session(String id) {
            this.id = id;
        }
        boolean alive() {
            if (p == null)
                return false;
            try {
                p.exitValue();
                return false;
            } catch (IllegalThreadStateException running) {
                return true;
            }
        }
        synchronized void start() throws IOException {
            if (alive())
                return;
            File home = new File(app.getFilesDir(), "browser");
            Project.mkdir(home);
            List<String> cmd = new ArrayList<>(Arrays.asList(bin(app).getPath(), "mcp", "--tools", TOOLS,
                    "--http-proxy", "http://127.0.0.1:" + proxy.getLocalPort()));
            for (String ca : new String[] {"/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts"})
                if (new File(ca).isDirectory()) {
                    cmd.add("--ca-path");
                    cmd.add(ca);
                    break;
                }
            File log = new File(home, "browser.log");
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(home)
                                        .redirectError(ProcessBuilder.Redirect.appendTo(log));
            Map<String, String> e = pb.environment();
            e.put("HOME", home.getPath());
            e.put("TMPDIR", app.getCacheDir().getPath());
            e.put("LIGHTPANDA_DISABLE_TELEMETRY", "true");
            e.put("LIGHTPANDA_DISABLE_CORE_DUMP", "1");
            final Process proc = pb.start();
            p = proc;
            in = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), "UTF-8"));
            Thread r = new Thread(() -> {
                try (BufferedReader out = new BufferedReader(new InputStreamReader(proc.getInputStream(), "UTF-8"))) {
                    for (String line; (line = out.readLine()) != null;) {
                        if (!line.startsWith("{"))
                            continue;
                        try {
                            org.json.JSONObject m = new org.json.JSONObject(line);
                            if (m.has("id") && (m.has("result") || m.has("error"))) {
                                java.util.concurrent.CompletableFuture<String> f = waiting.remove(String.valueOf(m.opt("id")));
                                if (f != null)
                                    f.complete(line);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                } catch (IOException ignored) {
                }
                for (java.util.concurrent.CompletableFuture<String> f : waiting.values())
                    f.complete(null);
                waiting.clear();
                try (FileWriter fw = new FileWriter(log, true)) {
                    int code = proc.waitFor();
                    fw.write("owlbit: browser session " + id + " ended, code " + code + " at " + new Date() + "\n");
                } catch (Exception ignored) {
                }
            }, "owl-browser-out");
            r.setDaemon(true);
            r.start();
        }
        /** Sends one JSON-RPC message; returns the response line (null for a notification or when it died). */
        String send(org.json.JSONObject msg, long timeoutMs) throws Exception {
            start();
            java.util.concurrent.CompletableFuture<String> f = null;
            if (msg.has("id")) {
                f = new java.util.concurrent.CompletableFuture<>();
                waiting.put(String.valueOf(msg.opt("id")), f);
            }
            synchronized (this) {
                in.write(msg.toString());
                in.write("\n");
                in.flush();
            }
            if (f == null)
                return null;
            try {
                return f.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                waiting.remove(String.valueOf(msg.opt("id")));
                return null;
            }
        }
        void close() {
            if (p != null)
                p.destroy();
        }
    }
    private static final Map<String, Session> sessions = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger sessionIds = new java.util.concurrent.atomic.AtomicInteger();

    static synchronized void stop() {
        for (Session s : sessions.values())
            s.close();
        sessions.clear();
    }

    // ------------------------------------------------------------------ proxy
    private static ServerSocket proxy;
    private static void startProxy() throws IOException {
        if (proxy != null && !proxy.isClosed())
            return;
        proxy = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (!proxy.isClosed()) {
                try {
                    Socket c = proxy.accept();
                    Thread w = new Thread(() -> serve(c), "owl-bproxy");
                    w.setDaemon(true);
                    w.start();
                } catch (IOException e) {
                    if (proxy.isClosed())
                        return;
                }
            }
        }, "owl-bproxy-accept");
        t.setDaemon(true);
        t.start();
    }
    private static void serve(Socket c) {
        Socket s = null;
        try {
            c.setSoTimeout(0);
            InputStream in = new BufferedInputStream(c.getInputStream());
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int b, a0 = 0, a1 = 0, a2 = 0, a3 = 0;
            while ((b = in.read()) >= 0) {
                head.write(b);
                a0 = a1;
                a1 = a2;
                a2 = a3;
                a3 = b;
                if (a0 == '\r' && a1 == '\n' && a2 == '\r' && a3 == '\n')
                    break;
                if (head.size() > 65536)
                    return;
            }
            String h = head.toString("ISO-8859-1");
            String first = h.substring(0, Math.max(0, h.indexOf("\r\n")));
            String[] parts = first.split(" ");
            if (parts.length < 3)
                return;
            OutputStream out = c.getOutputStream();
            if ("CONNECT".equalsIgnoreCase(parts[0])) {
                int colon = parts[1].lastIndexOf(':');
                String host = parts[1].substring(0, colon);
                int p = Integer.parseInt(parts[1].substring(colon + 1));
                s = new Socket();
                s.connect(new InetSocketAddress(host, p), 15000);
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes("ISO-8859-1"));
                out.flush();
            } else {
                URI u = new URI(parts[1]);
                int p = u.getPort() > 0 ? u.getPort() : 80;
                s = new Socket();
                s.connect(new InetSocketAddress(u.getHost(), p), 15000);
                String path = (u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath())
                        + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
                String rest = h.substring(first.length());
                s.getOutputStream().write((parts[0] + " " + path + " " + parts[2] + rest).getBytes("ISO-8859-1"));
            }
            final Socket up = s;
            Thread back = new Thread(() -> pipe(up, c), "owl-bproxy-down");
            back.setDaemon(true);
            back.start();
            pipe(in, up);
        } catch (Exception ignored) {
        } finally {
            close(c);
            close(s);
        }
    }
    private static void pipe(Socket from, Socket to) {
        try {
            pipe(from.getInputStream(), to);
        } catch (IOException ignored) {
        } finally {
            close(to);
            close(from);
        }
    }
    private static void pipe(InputStream in, Socket to) {
        byte[] buf = new byte[32768];
        try {
            OutputStream o = to.getOutputStream();
            for (int n; (n = in.read(buf)) >= 0;) {
                o.write(buf, 0, n);
                o.flush();
            }
            to.shutdownOutput();
        } catch (IOException ignored) {
        }
    }
    private static void close(Socket s) {
        try {
            if (s != null)
                s.close();
        } catch (IOException ignored) {
        }
    }


    // ------------------------------------------------------------------ MCP front
    /**
     * OpenCode talks to this front, which forwards JSON-RPC to Lightpanda and adds two things: the `handoff` tool
     * (the page opens in a visible browser in the app for the user, cookies go both ways), and a cookie jar kept
     * across runs (each run is a new MCP session: its cookies are restored on initialize, saved after each call).
     */
    static final String TOKEN = Long.toHexString(new java.security.SecureRandom().nextLong() & Long.MAX_VALUE);
    private static ServerSocket front;
    private static File jar;
    private static Context app;

    private static void startFront(Context c) throws IOException {
        app = c.getApplicationContext();
        Project.mkdir(new File(c.getFilesDir(), "browser"));
        jar = new File(new File(c.getFilesDir(), "browser"), "cookies.json");
        try {
            if (jar.isFile() && !cookiesTxt().isFile())
                writeTxt(new org.json.JSONArray(Project.text(jar)));
        } catch (Exception ignored) {
        }
        if (front != null && !front.isClosed())
            return;
        front = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (!front.isClosed()) {
                try {
                    Socket s = front.accept();
                    Thread w = new Thread(() -> handle(s), "owl-bfront");
                    w.setDaemon(true);
                    w.start();
                } catch (IOException e) {
                    if (front.isClosed())
                        return;
                }
            }
        }, "owl-bfront-accept");
        t.setDaemon(true);
        t.start();
    }

    static final class Reply {
        int code = 200;
        String type = "application/json", session, body = "";
    }

    private static void handle(Socket s) {
        try {
            s.setSoTimeout(0);
            InputStream in = new BufferedInputStream(s.getInputStream());
            while (true) { // keep-alive: one request after another on this connection
                String line = readLine(in);
                if (line == null || line.isEmpty())
                    return;
                String[] p = line.split(" ");
                Map<String, String> h = new HashMap<>();
                for (String l; (l = readLine(in)) != null && !l.isEmpty();) {
                    int i = l.indexOf(':');
                    if (i > 0)
                        h.put(l.substring(0, i).trim().toLowerCase(Locale.ROOT), l.substring(i + 1).trim());
                }
                int len = 0;
                try {
                    len = Integer.parseInt(h.getOrDefault("content-length", "0"));
                } catch (NumberFormatException ignored) {
                }
                byte[] body = new byte[len];
                for (int off = 0; off < len;) {
                    int n = in.read(body, off, len - off);
                    if (n < 0)
                        return;
                    off += n;
                }
                Reply r;
                if (p.length < 2 || !p[1].startsWith("/mcp/" + TOKEN)) {
                    r = new Reply();
                    r.code = 404;
                } else if ("POST".equals(p[0]) && p[1].startsWith("/mcp/" + TOKEN + "/app"))
                    r = appPost(new String(body, "UTF-8"), h.get("mcp-session-id"), p[1].substring(("/mcp/" + TOKEN + "/app").length()));
                else if ("POST".equals(p[0]))
                    r = post(new String(body, "UTF-8"), h.get("mcp-session-id"));
                else if ("DELETE".equals(p[0])) {
                    Session gone = sessions.remove(String.valueOf(h.get("mcp-session-id")));
                    if (gone != null)
                        gone.close();
                    r = new Reply();
                }
                else {
                    r = new Reply();
                    r.code = 405;
                }
                byte[] out = r.body.getBytes("UTF-8");
                StringBuilder head = new StringBuilder("HTTP/1.1 ").append(r.code).append(r.code == 200 ? " OK" : r.code == 202 ? " Accepted" : " Error")
                        .append("\r\nContent-Type: ").append(r.type).append("\r\nContent-Length: ").append(out.length);
                if (r.session != null)
                    head.append("\r\nMcp-Session-Id: ").append(r.session);
                head.append("\r\n\r\n");
                OutputStream o = s.getOutputStream();
                o.write(head.toString().getBytes("UTF-8"));
                o.write(out);
                o.flush();
            }
        } catch (Exception ignored) {
        } finally {
            close(s);
        }
    }
    private static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) >= 0;) {
            if (c == '\n')
                return b.toString().replace("\r", "");
            b.append((char) c);
            if (b.length() > 16384)
                return null;
        }
        return b.length() == 0 ? null : b.toString();
    }

    private static Session session(String id) {
        return id == null ? null : sessions.get(id);
    }
    /** One tools/call in this session; returns the result's text, or "" on failure. */
    private static String call(String sid, String tool, org.json.JSONObject args) {
        try {
            Session s = session(sid);
            if (s == null)
                return "";
            org.json.JSONObject req = new org.json.JSONObject().put("jsonrpc", "2.0").put("id", "owl-" + System.nanoTime())
                    .put("method", "tools/call").put("params", new org.json.JSONObject().put("name", tool).put("arguments", args));
            String line = s.send(req, 120_000);
            if (line == null)
                return "";
            org.json.JSONObject res = new org.json.JSONObject(line).optJSONObject("result");
            if (res == null)
                return "";
            org.json.JSONArray content = res.optJSONArray("content");
            StringBuilder t = new StringBuilder();
            for (int i = 0; content != null && i < content.length(); i++)
                t.append(content.optJSONObject(i).optString("text", ""));
            org.json.JSONObject sc = res.optJSONObject("structuredContent");
            if (t.length() == 0 && sc != null)
                t.append(sc.toString());
            return t.toString();
        } catch (Exception e) {
            return "";
        }
    }
    private static synchronized void saveJar(String session) {
        try {
            String all = call(session, "getCookies", new org.json.JSONObject().put("all", true));
            org.json.JSONArray a = new org.json.JSONArray(all.trim());
            if (a.length() > 0) {
                Project.write(jar, a.toString());
                writeTxt(a);
            }
        } catch (Exception ignored) {
        }
    }
    /** The same cookies for curl/wget (Netscape format), so simple requests need no browser. */
    private static void writeTxt(org.json.JSONArray a) {
        try {
            StringBuilder t = new StringBuilder("# Netscape HTTP Cookie File\n");
            for (int i = 0; i < a.length(); i++) {
                org.json.JSONObject k = a.getJSONObject(i);
                String d = k.optString("domain");
                if (d.isEmpty())
                    continue;
                long exp = (long) k.optDouble("expires", 0);
                t.append(k.optBoolean("httpOnly") ? "#HttpOnly_" : "").append(d).append('\t')
                        .append(d.startsWith(".") ? "TRUE" : "FALSE").append('\t').append(k.optString("path", "/"))
                        .append('\t').append(k.optBoolean("secure") ? "TRUE" : "FALSE").append('\t')
                        .append(exp > 0 ? exp : 0).append('\t').append(k.optString("name")).append('\t')
                        .append(k.optString("value")).append('\n');
            }
            Project.write(cookiesTxt(), t.toString());
        } catch (Exception ignored) {
        }
    }
    private static void restoreJar(String session) {
        try {
            if (jar == null || !jar.isFile())
                return;
            org.json.JSONArray a = new org.json.JSONArray(Project.text(jar));
            if (a.length() > 0)
                call(session, "setCookies", new org.json.JSONObject().put("cookies", a));
        } catch (Exception ignored) {
        }
    }

    static final String HANDOFF = "{\"name\":\"handoff\",\"title\":\"Let the user act on a page\",\"description\":"
            + "\"Opens a page in a visible browser for the user and waits until they tap Done (up to 30 minutes). Use it "
            + "when a human is needed: logging in, a captcha, 2FA, a payment or approval, or choosing something only "
            + "they can choose. Their cookies are copied back into this browser and it is left on the page where they "
            + "finished, so continue right away with the same login. Logins also stay for later runs.\","
            + "\"inputSchema\":{\"type\":\"object\",\"properties\":{\"reason\":{\"type\":\"string\",\"description\":"
            + "\"What the user should do there, one short sentence in the user's language.\"},\"url\":{\"type\":\"string\","
            + "\"description\":\"Page to open. Default: the current page.\"},\"force\":{\"type\":\"boolean\",\"description\":"
            + "\"Open even though a saved login for this site exists (only when the user asked to see the page, or the "
            + "saved login failed).\"}},\"required\":[\"reason\"]}}";

    private static Reply post(String body, String sid) {
        Reply r = new Reply();
        org.json.JSONObject msg;
        try {
            Object j = new org.json.JSONTokener(body).nextValue();
            if (!(j instanceof org.json.JSONObject)) {
                r.code = 400;
                return r;
            }
            msg = (org.json.JSONObject) j;
        } catch (Exception e) {
            r.code = 400;
            return r;
        }
        String method = msg.optString("method");
        if ("tools/call".equals(method) && msg.optJSONObject("params") != null)
            try {
                org.json.JSONObject pp = msg.getJSONObject("params");
                pp.put("name", real(pp.optString("name")));
            } catch (org.json.JSONException ignored) {
            }
        if (WebAgent.on())
            return webPost(msg, method, sid);
        Session s = session(sid);
        boolean fresh = false;
        if (s == null || "initialize".equals(method)) {
            if (s == null) {
                s = new Session("o" + sessionIds.incrementAndGet() + "-" + Long.toHexString(System.nanoTime()));
                sessions.put(s.id, s);
                fresh = true;
            }
        }
        r.session = s.id;
        try {
            if ("tools/call".equals(method) && msg.optJSONObject("params") != null
                    && "handoff".equals(msg.optJSONObject("params").optString("name")))
                return handoff(msg, s.id);
            if (!s.alive() && !"initialize".equals(method)) {
                // the process ended (app restart, crash): start again and replay the handshake
                s.send(new org.json.JSONObject("{\"jsonrpc\":\"2.0\",\"id\":\"owl-init\",\"method\":\"initialize\",\"params\":"
                        + "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"owlbit\",\"version\":\"1\"}}}"), 30_000);
                s.send(new org.json.JSONObject("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"), 0);
                fresh = true;
            }
            String line = s.send(msg, 10 * 60_000);
            if (!msg.has("id")) {
                r.code = 202;
                return r;
            }
            if (line == null) {
                r.body = new org.json.JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id")).put("error",
                        new org.json.JSONObject().put("code", -32603).put("message", "The browser stopped. Try again.")).toString();
                return r;
            }
            r.body = line;
            if ("initialize".equals(method) || fresh)
                restoreJar(s.id);
            if ("tools/list".equals(method)) {
                org.json.JSONObject o = new org.json.JSONObject(line);
                org.json.JSONObject res = o.optJSONObject("result");
                if (res != null && res.optJSONArray("tools") != null) {
                    org.json.JSONArray all = res.getJSONArray("tools"), shown = new org.json.JSONArray();
                    for (int i = 0; i < all.length(); i++)
                        if (!HIDDEN.contains(all.optJSONObject(i).optString("name")))
                            shown.put(all.get(i));
                    res.put("tools", renamed(shown));
                    res.getJSONArray("tools").put(new org.json.JSONObject(HANDOFF));
                    r.body = o.toString();
                }
            } else if ("tools/call".equals(method)) {
                final String fs = s.id;
                Thread t = new Thread(() -> saveJar(fs), "owl-bjar");
                t.setDaemon(true);
                t.start();
            }
        } catch (Exception e) {
            r.code = 500;
        }
        return r;
    }

    /** The site a host belongs to (accounts.google.com → google.com; keeps co.uk-style endings whole). */
    static String site(String host) {
        String[] p = host.split("\\.");
        if (p.length <= 2)
            return host;
        String last2 = p[p.length - 2] + "." + p[p.length - 1];
        boolean cc = p[p.length - 1].length() == 2 && (p[p.length - 2].length() <= 3);
        return cc && p.length >= 3 ? p[p.length - 3] + "." + last2 : last2;
    }
    /** Asked by the handoff tool: shows the page to the user; completes with the final URL, or null when cancelled. */
    interface Shower {
        java.util.concurrent.CompletableFuture<String> show(String url, String reason);
    }
    static volatile Shower shower;
    static volatile Object showerOwner;
    private static void notifyOpen(String reason) {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel("agent") == null)
                nm.createNotificationChannel(new android.app.NotificationChannel("agent", "Agent",
                        android.app.NotificationManager.IMPORTANCE_HIGH));
            android.content.Intent open = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(app, 7, open,
                    android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            nm.notify(3, new android.app.Notification.Builder(app, "agent").setSmallIcon(PocketService.smallIcon(app))
                                 .setContentTitle("Your turn in the browser")
                                 .setContentText(reason == null || reason.isEmpty() ? "Open Owlbit to continue" : NotifyText.line(reason))
                                 .setContentIntent(pi).setAutoCancel(true).build());
        } catch (Exception ignored) {
        }
    }

    /** MCP over the Chrome (WebView) engine: everything answered here, no Lightpanda process. */
    private static Reply webPost(org.json.JSONObject msg, String method, String sid) {
        Reply r = new Reply();
        r.session = sid != null ? sid : "w" + sessionIds.incrementAndGet() + "-" + Long.toHexString(System.nanoTime());
        try {
            if (!msg.has("id")) {
                r.code = 202;
                return r;
            }
            org.json.JSONObject res;
            org.json.JSONObject p = msg.optJSONObject("params");
            if ("initialize".equals(method))
                res = new org.json.JSONObject().put("protocolVersion", p != null ? p.optString("protocolVersion", "2025-06-18") : "2025-06-18")
                        .put("capabilities", new org.json.JSONObject().put("tools", new org.json.JSONObject()))
                        .put("serverInfo", new org.json.JSONObject().put("name", "owlbit-browser").put("version", "1"));
            else if ("tools/list".equals(method)) {
                org.json.JSONArray t = renamed(WebAgent.tools());
                t.put(new org.json.JSONObject(HANDOFF));
                res = new org.json.JSONObject().put("tools", t);
            } else if ("tools/call".equals(method) && p != null) {
                String name = p.optString("name");
                org.json.JSONObject args = p.optJSONObject("arguments");
                if (args == null)
                    args = new org.json.JSONObject();
                res = "handoff".equals(name) ? webHandoff(args) : WebAgent.get(app).call(name, args);
            } else if ("ping".equals(method))
                res = new org.json.JSONObject();
            else {
                r.body = new org.json.JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id")).put("error",
                        new org.json.JSONObject().put("code", -32601).put("message", "Method not found")).toString();
                return r;
            }
            r.body = new org.json.JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id")).put("result", res).toString();
        } catch (Exception e) {
            r.code = 500;
        }
        return r;
    }
    /** {@code tail} is what follows ".../app" in the address: "/&lt;scope&gt;" names the run's conversation (Services.scope). */
    private static Reply appPost(String body, String sid, String tail) {
        Reply r = new Reply();
        r.session = sid != null ? sid : "a" + sessionIds.incrementAndGet() + "-" + Long.toHexString(System.nanoTime());
        try {
            org.json.JSONObject msg = new org.json.JSONObject(body);
            String method = msg.optString("method");
            if (!msg.has("id")) {
                r.code = 202;
                return r;
            }
            if (AppTools.app == null) AppTools.app = app;
            org.json.JSONObject res, p = msg.optJSONObject("params");
            if ("initialize".equals(method))
                res = new org.json.JSONObject().put("protocolVersion", p != null ? p.optString("protocolVersion", "2025-06-18") : "2025-06-18")
                        .put("capabilities", new org.json.JSONObject().put("tools", new org.json.JSONObject()))
                        .put("serverInfo", new org.json.JSONObject().put("name", "owlbit-app").put("version", "1"));
            else if ("tools/list".equals(method))
                res = new org.json.JSONObject().put("tools", AppTools.tools());
            else if ("tools/call".equals(method) && p != null) {
                org.json.JSONObject args = p.optJSONObject("arguments");
                String scope = tail.startsWith("/") ? tail.substring(1) : "";
                int q = scope.indexOf('?');
                if (q >= 0) scope = scope.substring(0, q);
                AppTools.SCOPE.set(scope.replaceAll("[^0-9a-f]", ""));
                try {
                    res = AppTools.call(p.optString("name"), args == null ? new org.json.JSONObject() : args);
                } finally {
                    AppTools.SCOPE.remove();
                }
            } else if ("ping".equals(method))
                res = new org.json.JSONObject();
            else {
                r.body = new org.json.JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id")).put("error",
                        new org.json.JSONObject().put("code", -32601).put("message", "Method not found")).toString();
                return r;
            }
            r.body = new org.json.JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id")).put("result", res).toString();
        } catch (Exception e) {
            r.code = 500;
        }
        return r;
    }
    /** Shows a page to the user (same cookie store as the agent's browser), then continues on the page they left. */
    private static org.json.JSONObject webHandoff(org.json.JSONObject args) throws Exception {
        WebAgent ag = WebAgent.get(app);
        String reason = args.optString("reason", "").trim(), url = args.optString("url", "").trim();
        if (url.isEmpty())
            url = ag.url();
        if (url == null || url.isEmpty() || "null".equals(url))
            return WebAgent.error("No page to show: pass `url`.");
        if (!args.optBoolean("force") && WebAgent.hasLogin(url))
            return WebAgent.text("Not opened: this browser already has a login for " + Uri.parse(url).getHost()
                    + ". Open the page yourself with browser_goto/browser_markdown and continue. Call handoff again with "
                    + "force:true only if the user asked to see the page, or the page really asks for a human (sign-in "
                    + "form, captcha, 2FA, approval).");
        Shower sh = shower;
        if (sh == null) {
            notifyOpen(reason);
            for (int i = 0; i < 30 * 60 && (sh = shower) == null; i++)
                Thread.sleep(1000);
            if (sh == null)
                return WebAgent.error("The user didn't open the app within 30 minutes. Tell them the page is waiting.");
        }
        android.webkit.CookieManager.getInstance().flush();
        Engine.HOLDS.incrementAndGet();
        String done;
        try {
            done = sh.show(url, reason).get(30, java.util.concurrent.TimeUnit.MINUTES);
        } catch (java.util.concurrent.TimeoutException te) {
            done = null;
        } finally {
            Engine.HOLDS.decrementAndGet();
        }
        if (done == null)
            return WebAgent.text("The user closed the page without finishing (or 30 minutes passed). Ask them what to do.");
        android.webkit.CookieManager.getInstance().flush();
        ag.go(done);
        return WebAgent.text("The user tapped Done. Their login is in this browser (shared cookies) and it is now on "
                + ag.url() + ". Read the page and continue.");
    }
    private static Reply result(org.json.JSONObject msg, String text, boolean error) {
        Reply r = new Reply();
        try {
            org.json.JSONObject res = new org.json.JSONObject().put("content", new org.json.JSONArray().put(
                    new org.json.JSONObject().put("type", "text").put("text", text))).put("isError", error);
            r.body = new org.json.JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id")).put("result", res).toString();
        } catch (Exception ignored) {
        }
        return r;
    }
    static File cookiesTxt() {
        return new File(new File(app.getFilesDir(), "browser"), "cookies.txt");
    }
    /** True when the saved jar holds more than a couple of cookies for this site (a login, not just a visit). */
    private static boolean hasSession(String site) {
        try {
            if (jar == null || !jar.isFile())
                return false;
            org.json.JSONArray a = new org.json.JSONArray(Project.text(jar));
            int n = 0;
            for (int i = 0; i < a.length(); i++) {
                String d = a.getJSONObject(i).optString("domain").replaceFirst("^\\.", "");
                String nm = a.getJSONObject(i).optString("name");
                if ((d.equals(site) || d.endsWith("." + site))
                        && (nm.contains("SID") || nm.toLowerCase(Locale.ROOT).contains("session") || nm.toLowerCase(Locale.ROOT).contains("auth")))
                    n++;
            }
            return n > 0;
        } catch (Exception e) {
            return false;
        }
    }
    private static Reply handoff(org.json.JSONObject msg, String session) {
        Reply r = new Reply();
        r.session = session;
        String text;
        boolean error = false;
        try {
            org.json.JSONObject args = msg.getJSONObject("params").optJSONObject("arguments");
            if (args == null)
                args = new org.json.JSONObject();
            String reason = args.optString("reason", "").trim(), url = args.optString("url", "").trim();
            if (url.isEmpty()) {
                String cur = call(session, "getUrl", new org.json.JSONObject());
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("https?://[^\\s\"'<>]+").matcher(cur);
                if (m.find())
                    url = m.group();
            }
            boolean force = args.optBoolean("force");
            String h0 = url.isEmpty() ? null : Uri.parse(url).getHost();
            if (!force && h0 != null && hasSession(site(h0)))
                return result(msg, "Not opened: you already have a saved login for " + site(h0) + " in your browser "
                        + "(cookies also in " + cookiesTxt().getPath() + " for curl -b). Use it first: browser_* tools, or "
                        + "plain HTTP requests with those cookies. Call handoff again with "
                        + "force:true only if the user asked to see the page or the saved login really doesn't work.", false);
            Shower sh = shower;
            if (sh == null && !url.isEmpty()) { // app closed: ask the user to open it, then go on by itself
                notifyOpen(reason);
                for (int i = 0; i < 30 * 60 && (sh = shower) == null; i++)
                    Thread.sleep(1000);
            }
            if (url.isEmpty()) {
                text = "No page to show: pass `url`.";
                error = true;
            } else if (sh == null) {
                text = "The user didn't open the app within 30 minutes. Tell them the page is waiting.";
                error = true;
            } else {
                // the user's browser starts with this browser's cookies
                android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                try {
                    org.json.JSONArray all = new org.json.JSONArray(call(session, "getCookies",
                            new org.json.JSONObject().put("all", true)).trim());
                    for (int i = 0; i < all.length(); i++) {
                        org.json.JSONObject k = all.getJSONObject(i);
                        String d = k.optString("domain").replaceFirst("^\\.", "");
                        String name = k.optString("name");
                        if (d.isEmpty() || name.isEmpty())
                            continue;
                        // the user's own browser wins: never add a second cookie of a name it already has there
                        // (two SID cookies on different domains make Google show its "cookie problem" page)
                        String have = cm.getCookie("https://" + d + "/");
                        if (have != null && (";" + have.replace(" ", "")).contains(";" + name + "="))
                            continue;
                        StringBuilder v = new StringBuilder(name).append('=').append(k.optString("value"));
                        if (!name.startsWith("__Host-") && k.optString("domain").startsWith("."))
                            v.append("; Domain=").append(k.optString("domain"));
                        v.append("; Path=").append(k.optString("path", "/"));
                        if (k.optBoolean("secure"))
                            v.append("; Secure");
                        if (k.optBoolean("httpOnly"))
                            v.append("; HttpOnly");
                        cm.setCookie("https://" + d + "/", v.toString());
                    }
                } catch (Exception ignored) {
                }
                Engine.HOLDS.incrementAndGet();
                String done;
                try {
                    done = sh.show(url, reason).get(30, java.util.concurrent.TimeUnit.MINUTES);
                } catch (java.util.concurrent.TimeoutException te) {
                    done = null;
                } finally {
                    Engine.HOLDS.decrementAndGet();
                }
                if (done == null) {
                    text = "The user closed the page without finishing (or 30 minutes passed). Ask them what to do.";
                } else {
                    cm.flush();
                    org.json.JSONArray back = new org.json.JSONArray();
                    Set<String> hosts = new LinkedHashSet<>();
                    for (String u : new String[] {url, done}) {
                        String host = Uri.parse(u).getHost();
                        if (host == null)
                            continue;
                        hosts.add(host);
                        hosts.add(site(host));
                        hosts.add("www." + site(host));
                    }
                    Set<String> seen = new HashSet<>();
                    for (String host : hosts) {
                        String raw = cm.getCookie("https://" + host + "/");
                        if (raw == null)
                            continue;
                        for (String part : raw.split(";")) {
                            int eq = part.indexOf('=');
                            if (eq <= 0)
                                continue;
                            String name = part.substring(0, eq).trim(), value = part.substring(eq + 1).trim();
                            // __Host- cookies may not name a domain; the rest are given to the whole site, which
                            // is where sign-in cookies (Google's SID…) live
                            boolean hostOnly = name.startsWith("__Host-");
                            String domain = hostOnly ? host : "." + site(host);
                            if (!seen.add(name + "|" + domain))
                                continue;
                            back.put(new org.json.JSONObject().put("name", name).put("value", value)
                                    .put("domain", domain).put("path", "/").put("secure", true));
                        }
                    }
                    int copied = 0;
                    if (back.length() > 0) {
                        String res = call(session, "setCookies", new org.json.JSONObject().put("cookies", back));
                        if (!res.toLowerCase(Locale.ROOT).contains("error") && !res.isEmpty())
                            copied = back.length();
                        else // one bad cookie can fail the batch: add them one by one
                            for (int i = 0; i < back.length(); i++) {
                                String one = call(session, "setCookies", new org.json.JSONObject().put("cookies",
                                        new org.json.JSONArray().put(back.getJSONObject(i))));
                                if (!one.isEmpty() && !one.toLowerCase(Locale.ROOT).contains("error"))
                                    copied++;
                            }
                    }
                    call(session, "goto", new org.json.JSONObject().put("url", done));
                    saveJar(session);
                    text = "The user tapped Done. " + copied + " cookies were copied into this browser and it is "
                            + "now on " + done + ". Continue the task (read the page again first).";
                }
            }
        } catch (Exception e) {
            text = "Handoff failed: " + e;
            error = true;
        }
        try {
            org.json.JSONObject res = new org.json.JSONObject().put("content", new org.json.JSONArray().put(
                    new org.json.JSONObject().put("type", "text").put("text", text))).put("isError", error);
            r.body = new org.json.JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id")).put("result", res).toString();
        } catch (Exception ignored) {
        }
        return r;
    }

    static String instructions(Context c) {
        return INSTRUCTIONS.replace("{COOKIES}", new File(new File(c.getFilesDir(), "browser"), "cookies.txt").getPath());
    }
    static final String INSTRUCTIONS = "\n# Browser\n\n"
            + "When a page hands off to a phone app (an identity or payment app, a sign-in app), Owlbit opens that "
            + "app for the user by itself. Tell them in one short line to confirm there, then keep checking the page "
            + "every few seconds in the same turn until it moves on (up to 10 minutes), and continue the task.\n"
            + "You have a fast built-in headless browser as the `browser_*` tools. Use it for anything on a website that "
            + "needs JavaScript or interaction (search boxes, forms, sign-ups, dashboards, multi-step pages); plain "
            + "reading of a known URL can still use webfetch. It works on text: `browser_markdown` / `browser_tree` "
            + "(pass `url` to open and read in one call), `browser_interactiveElements` lists clickable and fillable "
            + "elements with node ids, then `browser_tap` (click) / `browser_type` (fill) / `browser_pressKey` / "
            + "`browser_selectOption` act on them; `browser_scrollPage`, `browser_goBack`, `browser_runScript` (JavaScript) "
            + "and `browser_capture` (screenshot) exist too. After an action, read again only what you need.\n"
            + "Logins the user made are kept between runs, in the browser and as a Netscape cookie file at "
            + "{COOKIES} for `curl -b`. Prefer the "
            + "lightest way that works: an API or plain HTTP request with those cookies, then browser_* tools. Some "
            + "sites (Google) bind a login to the browser it was made in; if requests are refused, use browser_* "
            + "tools. Don't show pages to "
            + "the user when a saved login already works.\n"
            + "Only when a human is really needed (no saved login yet or it expired, a captcha, 2FA, a payment or an "
            + "approval, or the user asked to see the page) call `browser_handoff` with the page `url` and a short "
            + "`reason` in the user's language. The page opens inside this app and the tool returns when they tap "
            + "Done, with their login copied into your browser; check the result and continue. Don't open such pages "
            + "with xdg-open, don't ask the user to type \"done\", and never ask for passwords in chat.\n"
            + "\n# The app\n\nThe `owlbit_*` tools reach this app itself: `owlbit_automation_create` schedules a prompt "
            + "(daily/weekly/hourly at a time); each run comes back into THIS conversation (a new one named after the automation "
            + "if this one was deleted), so later results land where the user asked. Never promise recurring or later work "
            + "without it.\n\nBe proactive, for any kind of task (not only email): when something would clearly benefit from "
            + "coming back to it later (a daily digest, watching a price or a build, a reminder, a weekly check, following up "
            + "on something that isn't ready yet), offer it once with the question tool (what it does and when) and create it "
            + "if the user agrees. Write each automation prompt self-contained. Don't "
            + "offer for one-off tasks or offer again after a no. After creating, confirm in one short line: the chat shows it "
            + "as a card they can tap to edit. `owlbit_automation_list/update/delete` "
            + "manage them. For 'tell me when X changes' (a price, stock, a release, a page) offer a watch automation: "
            + "schedule `watch` with `every` (15m..12h), `url` when one page shows it (the app then checks it itself and "
            + "runs you only on a change) and optionally `maxRuns`; it ends itself when a run's reply contains [done]. "
            + "When the user asks for summaries or morning updates, offer once to set up a daily brief: "
            + "`owlbit_automation_create` with template `brief` (daily, 08:00 unless they say, prompt '' for the built-in one). "
            + "`owlbit_projects_list`, `owlbit_project_create`, `owlbit_chats_list`, `owlbit_chat_read` (other "
            + "conversations, only when the user asks) and `owlbit_chat_move` (e.g. turn this chat into a project) work on "
            + "the user's projects and chats. To move this conversation into a project yourself: `owlbit_project_create` (if "
            + "needed), then `owlbit_chat_move` with your own id (your brain folder name). `owlbit_chat_rename` names a chat, "
            + "`owlbit_chat_delete` deletes one (only after the user confirms). `owlbit_models_list` / `owlbit_model_set` switch "
            + "the model and `owlbit_settings_get` / `owlbit_settings_set` change app settings, only when the user asks.\n"
            + "\nThe `owlbit_phone_*` tools act on this phone; use them for real-life tasks instead of describing steps: "
            + "`owlbit_phone_alarm` / `owlbit_phone_timer` set the clock app, `owlbit_phone_calendar_add` opens a filled-in event "
            + "(use it for dated reminders), `owlbit_phone_notify` posts a notification (optional buttons reply into this chat), "
            + "`owlbit_phone_open` opens apps (`owlbit_phone_apps` lists them), links, maps or settings, or drafts an SMS, email, "
            + "call or share that the user sends themselves (never say it was sent). `owlbit_phone_status`, `owlbit_phone_speak` "
            + "and `owlbit_phone_clipboard_get/set` read the phone's state, speak aloud and use the clipboard.\n"
            + "`owlbit_service` runs what must outlive your turn (dev servers, watchers, tunnels) and `owlbit_preview` "
            + "shares a file or folder as a link; see Your computer.\n"
            + "\nAn automation can also run when a phone notification arrives: give automation_create/update a `trigger` "
            + "{type:'notification', app, contains, cooldownMin} (schedule may stay manual); the run's prompt then ends with the "
            + "notification. `owlbit_notifications_recent` reads recent notifications and `owlbit_notifications_access` checks "
            + "(or asks for) access. Notifications are private: use them only for the user's request, and never repeat one-time "
            + "codes or passwords from them.\n"
            + "\nAutomation runs (an automation's scheduled prompt arriving in its conversation): your final message becomes "
            + "a phone notification. Speak only when something is new, a decision or a deadline within 24 h needs the user, "
            + "or a watched thing changed; otherwise answer exactly NO_REPLY and nothing else. Compare with what earlier "
            + "runs in this conversation reported and never repeat it. Start with [urgent] only for time-critical items "
            + "(or [low] for minor news). Lead with the point in one or two short sentences. Ask before sending, buying or "
            + "deleting anything.\n";
}
