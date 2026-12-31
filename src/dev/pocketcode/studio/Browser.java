package dev.pocketcode.studio;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.util.*;
import android.net.Uri;

/**
 * The agent's browser: Lightpanda (headless, built for AI agents: pages as a semantic tree / markdown, numbered
 * interactive elements, click/fill by node id) shipped as lib/&lt;abi&gt;/liblightpanda.so and run natively as an MCP
 * server on 127.0.0.1. OpenCode reaches it as the remote MCP server "browser" (tools browser_goto, browser_tree…).
 *
 * Android has no /etc/resolv.conf for a static musl binary, so all of its traffic goes through a tiny HTTP/CONNECT
 * proxy here in the app (Java resolves names with Android's DNS); TLS roots come from Android's CA store.
 */
final class Browser {
    /** Tools offered to the model (keeps the tool list small; Lightpanda has ~40). */
    static final String TOOLS = "goto,markdown,tree,interactiveElements,findElement,click,fill,press,selectOption,"
            + "setChecked,scroll,hover,waitForSelector,waitForState,evaluate,extract,links,getUrl,detectForms,"
            + "acceptCookies,screenshot,consoleLogs";
    private static Process proc;
    private static int port;
    private static ServerSocket proxy;

    static File bin(Context c) {
        return new File(c.getApplicationInfo().nativeLibraryDir, "liblightpanda.so");
    }
    static boolean available(Context c) {
        return bin(c).isFile();
    }
    static boolean enabled() {
        return !"disabled".equals(Prefs.str(Prefs.JS_POLICY, "review"));
    }
    private static boolean alive() {
        if (proc == null)
            return false;
        try {
            proc.exitValue();
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }
    /** MCP endpoint of the running browser (started on first use), or null when it can't run on this phone. */
    static synchronized String url(Context c) {
        if (!available(c) || !enabled())
            return null;
        try {
            if (!alive() || !listening(port)) {
                if (proc != null)
                    proc.destroy();
                startProxy();
                port = freePort();
                File home = new File(c.getFilesDir(), "browser");
                Project.mkdir(home);
                List<String> cmd = new ArrayList<>(Arrays.asList(bin(c).getPath(), "mcp", "--host", "127.0.0.1",
                        "--port", String.valueOf(port), "--tools", TOOLS,
                        "--http-proxy", "http://127.0.0.1:" + proxy.getLocalPort()));
                for (String ca : new String[] {"/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts"})
                    if (new File(ca).isDirectory()) {
                        cmd.add("--ca-path");
                        cmd.add(ca);
                        break;
                    }
                ProcessBuilder pb = new ProcessBuilder(cmd).directory(home).redirectErrorStream(true)
                                            .redirectOutput(new File(home, "browser.log"));
                Map<String, String> e = pb.environment();
                e.put("HOME", home.getPath());
                e.put("TMPDIR", c.getCacheDir().getPath());
                e.put("LIGHTPANDA_DISABLE_TELEMETRY", "true");
                e.put("LIGHTPANDA_DISABLE_CORE_DUMP", "1");
                proc = pb.start();
                for (int i = 0; i < 60 && alive() && !listening(port); i++)
                    Thread.sleep(50);
                if (!listening(port))
                    return null;
            }
            startFront(c);
            return "http://127.0.0.1:" + front.getLocalPort() + "/mcp/" + TOKEN;
        } catch (Exception e) {
            return null;
        }
    }
    static synchronized void stop() {
        if (proc != null)
            proc.destroy();
        proc = null;
    }
    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return s.getLocalPort();
        }
    }
    private static boolean listening(int p) {
        if (p <= 0)
            return false;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", p), 200);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ proxy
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
        jar = new File(new File(c.getFilesDir(), "browser"), "cookies.json");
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
                } else if ("POST".equals(p[0]))
                    r = post(new String(body, "UTF-8"), h.get("mcp-session-id"));
                else if ("DELETE".equals(p[0]))
                    r = forward("DELETE", null, h.get("mcp-session-id"));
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

    private static Reply forward(String method, String body, String session) {
        Reply r = new Reply();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/mcp").openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(5000);
            c.setReadTimeout(10 * 60_000);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json, text/event-stream");
            if (session != null)
                c.setRequestProperty("Mcp-Session-Id", session);
            if (body != null) {
                c.setDoOutput(true);
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body.getBytes("UTF-8"));
                }
            }
            r.code = c.getResponseCode();
            if (c.getContentType() != null)
                r.type = c.getContentType();
            r.session = c.getHeaderField("Mcp-Session-Id");
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) >= 0;) b.write(buf, 0, n);
                r.body = b.toString("UTF-8");
            }
        } catch (Exception e) {
            r.code = 502;
            r.body = "";
        } finally {
            if (c != null)
                c.disconnect();
        }
        return r;
    }
    /** One tools/call on Lightpanda in this session; returns the result's text, or "" on failure. */
    private static String call(String session, String tool, org.json.JSONObject args) {
        try {
            org.json.JSONObject req = new org.json.JSONObject().put("jsonrpc", "2.0").put("id", "owl-" + System.nanoTime())
                    .put("method", "tools/call").put("params", new org.json.JSONObject().put("name", tool).put("arguments", args));
            Reply r = forward("POST", req.toString(), session);
            org.json.JSONObject res = new org.json.JSONObject(r.body).optJSONObject("result");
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
            if (a.length() > 0)
                Project.write(jar, a.toString());
        } catch (Exception ignored) {
        }
    }
    private static void restoreJar(String session) {
        try {
            if (jar == null || !jar.isFile())
                return;
            org.json.JSONArray a = new org.json.JSONArray(Project.read(jar));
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
            + "\"description\":\"Page to open. Default: the current page.\"}},\"required\":[\"reason\"]}}";

    private static Reply post(String body, String session) {
        org.json.JSONObject msg = null;
        try {
            Object j = new org.json.JSONTokener(body).nextValue();
            if (j instanceof org.json.JSONObject)
                msg = (org.json.JSONObject) j;
        } catch (Exception ignored) {
        }
        String method = msg == null ? "" : msg.optString("method");
        if ("tools/call".equals(method) && "handoff".equals(msg.optJSONObject("params").optString("name")))
            return handoff(msg, session);
        Reply r = forward("POST", body, session);
        String sid = r.session != null ? r.session : session;
        try {
            if ("initialize".equals(method) && sid != null)
                restoreJar(sid);
            else if ("tools/list".equals(method) && r.body.startsWith("{")) {
                org.json.JSONObject o = new org.json.JSONObject(r.body);
                org.json.JSONObject res = o.optJSONObject("result");
                if (res != null && res.optJSONArray("tools") != null) {
                    res.getJSONArray("tools").put(new org.json.JSONObject(HANDOFF));
                    r.body = o.toString();
                }
            } else if ("tools/call".equals(method) && sid != null) {
                final String fs = sid;
                Thread t = new Thread(() -> saveJar(fs), "owl-bjar");
                t.setDaemon(true);
                t.start();
            }
        } catch (Exception ignored) {
        }
        return r;
    }

    /** Asked by the handoff tool: shows the page to the user; completes with the final URL, or null when cancelled. */
    interface Shower {
        java.util.concurrent.CompletableFuture<String> show(String url, String reason);
    }
    static volatile Shower shower;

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
            Shower sh = shower;
            if (url.isEmpty()) {
                text = "No page to show: pass `url`.";
                error = true;
            } else if (sh == null) {
                text = "The app isn't open, so the page can't be shown. Ask the user to open Owlbit and try again.";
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
                        if (d.isEmpty())
                            continue;
                        StringBuilder v = new StringBuilder(k.optString("name")).append('=').append(k.optString("value"))
                                .append("; Domain=").append(k.optString("domain")).append("; Path=").append(k.optString("path", "/"));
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
                    hosts.add(Uri.parse(url).getHost());
                    hosts.add(Uri.parse(done).getHost());
                    for (String host : hosts) {
                        if (host == null)
                            continue;
                        String raw = cm.getCookie("https://" + host + "/");
                        if (raw == null)
                            continue;
                        String domain = "." + host.replaceFirst("^www\\.", "");
                        for (String part : raw.split(";")) {
                            int eq = part.indexOf('=');
                            if (eq <= 0)
                                continue;
                            back.put(new org.json.JSONObject().put("name", part.substring(0, eq).trim())
                                    .put("value", part.substring(eq + 1).trim()).put("domain", domain).put("path", "/")
                                    .put("secure", true));
                        }
                    }
                    if (back.length() > 0)
                        call(session, "setCookies", new org.json.JSONObject().put("cookies", back));
                    call(session, "goto", new org.json.JSONObject().put("url", done));
                    saveJar(session);
                    text = "The user tapped Done. " + back.length() + " cookies were copied into this browser and it is "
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

    static final String INSTRUCTIONS = "\n# Browser\n\n"
            + "You have a fast built-in headless browser as the `browser_*` tools. Use it for anything on a website that "
            + "needs JavaScript or interaction (search boxes, forms, sign-ups, logins, dashboards, multi-step pages); "
            + "plain reading of a known URL can still use webfetch. It works on text: `browser_markdown` / "
            + "`browser_tree` (pass `url` to open and read in one call), `browser_interactiveElements` lists clickable "
            + "and fillable elements with node ids, then `browser_click` / `browser_fill` / `browser_press` / "
            + "`browser_selectOption` act on them. After an action, read again only what you need. Cookies and logins "
            + "are kept between runs.\n"
            + "When a human is needed on a page (logging in to a site such as Google, a captcha, 2FA, a payment or "
            + "approval), call `browser_handoff` with the page `url` and a short `reason` in the user's language. The "
            + "page opens for the user inside this app and the tool returns only when they tap Done, with their login "
            + "copied into your browser. Then check the result yourself and continue right away. Don't open such pages "
            + "with xdg-open, don't ask the user to type \"done\", and never ask for passwords in chat.\n";
}
