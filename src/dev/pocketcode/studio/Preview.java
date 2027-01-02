package dev.pocketcode.studio;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * The app's own page preview: a read-only web server inside the app process (it lives as long as the app, not as long
 * as an agent turn), so a page an agent built can be opened in the phone's browser after its turn ends. It serves
 * only files under the app's own folder, behind a random per-install token, and never secrets.
 * URL: http://127.0.0.1:PORT/t/TOKEN/&lt;path relative to the app's files folder&gt;.
 * <p>
 * Agents also control what is shared (the `owlbit_preview` tool): {@code share} gives a file or folder its own link
 * (http://127.0.0.1:PORT/s/ID/...), optionally for a number of minutes, {@code stop} ends a link (and blocks that
 * path on the folder-wide address too, until it is shared again), {@code list} shows this conversation's links.
 * Choice: the folder-wide $OWL_PREVIEW address keeps working for everything in the app's folder that isn't stopped,
 * so pages keep working without a tool call; shared links are what an agent hands out when it wants a set lifetime.
 * Links and stops last until the app process ends.
 */
final class Preview {
    private static ServerSocket server;
    private static File root;
    private static String token;

    static final class Share {
        String id, chat, rel;
        File path, base; // what was shared; the folder its link serves from (an HTML file's own folder, for its assets)
        boolean single; // a non-HTML file: only that file
        long since, until; // until 0 = until stopped or the app closes
    }
    private static final Map<String, Share> SHARES = new java.util.concurrent.ConcurrentHashMap<>();
    /** Paths stopped by an agent: the folder-wide address no longer serves them. */
    private static final Set<String> BLOCKED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The preview address of a folder (the agent's working folder), or "" when the server can't start. */
    static synchronized String base(Context c, File dir) {
        try {
            start(c);
            String rel = relative(dir);
            return rel == null ? "" : "http://127.0.0.1:" + server.getLocalPort() + "/t/" + token + (rel.isEmpty() ? "" : "/" + enc(rel));
        } catch (Exception e) {
            return "";
        }
    }

    private static void start(Context c) throws IOException {
        if (server != null && !server.isClosed())
            return;
        root = c.getFilesDir().getCanonicalFile();
        android.content.SharedPreferences sp = c.getSharedPreferences("preview", Context.MODE_PRIVATE);
        token = sp.getString("token", "");
        if (token.isEmpty()) {
            token = Long.toHexString(new java.security.SecureRandom().nextLong() & Long.MAX_VALUE);
            sp.edit().putString("token", token).apply();
        }
        int port = sp.getInt("port", 17890);
        ServerSocket s;
        try {
            s = new ServerSocket(port, 32, InetAddress.getByName("127.0.0.1"));
        } catch (IOException busy) {
            s = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
            sp.edit().putInt("port", s.getLocalPort()).apply();
        }
        server = s;
        Thread t = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket k = server.accept();
                    Thread w = new Thread(() -> serve(k), "owl-preview");
                    w.setDaemon(true);
                    w.start();
                } catch (IOException e) {
                    if (server.isClosed())
                        return;
                }
            }
        }, "owl-preview-accept");
        t.setDaemon(true);
        t.start();
    }

    private static String relative(File dir) throws IOException {
        String r = root.getPath(), d = dir.getCanonicalPath();
        if (d.equals(r))
            return "";
        return d.startsWith(r + "/") ? d.substring(r.length() + 1) : null;
    }

    private static String enc(String path) {
        StringBuilder b = new StringBuilder();
        for (String part : path.split("/")) {
            if (b.length() > 0)
                b.append('/');
            try {
                b.append(URLEncoder.encode(part, "UTF-8").replace("+", "%20"));
            } catch (UnsupportedEncodingException e) {
                b.append(part);
            }
        }
        return b.toString();
    }

    private static boolean secret(File f) {
        String n = f.getName().toLowerCase(Locale.ROOT);
        String p = f.getPath();
        return n.startsWith(".env") || n.endsWith(".pem") || n.endsWith(".key") || n.endsWith(".keystore")
                || n.endsWith(".jks") || n.equals("auth.json") || n.equals("cookies.json") || n.equals("cookies.txt")
                || p.contains("/.ssh/") || p.contains("/.git/") || p.startsWith(new File(root, "browser").getPath())
                || p.startsWith(new File(root, "usr").getPath()) || p.startsWith(new File(root, "home").getPath());
    }

    /** A project's working copy is "proposal"; once its changes are kept it moves to "files": follow it there. */
    private static File find(String rel) throws IOException {
        File f = new File(root, rel).getCanonicalFile();
        if (!f.getPath().startsWith(root.getPath() + "/"))
            return null;
        if (!f.exists() && rel.startsWith("projects/")) {
            // projects/<name>/proposal/… or a conversation's own projects/_scratch/spaces/<chat>/proposal/…
            int at = rel.indexOf("/proposal/");
            if (at > 0)
                f = new File(root, rel.substring(0, at) + "/files/" + rel.substring(at + 10)).getCanonicalFile();
        }
        if (f.isDirectory())
            f = new File(f, "index.html");
        return f.isFile() && !secret(f) ? f : null;
    }

    private static boolean under(String path, String dir) {
        return path.equals(dir) || path.startsWith(dir + "/");
    }

    private static boolean blocked(File f) {
        for (String b : BLOCKED)
            if (under(f.getPath(), b))
                return true;
        return false;
    }

    /** The file a shared link asks for, or null (stopped, expired, outside what was shared, a secret). */
    private static File shared(String rest) throws IOException {
        int slash = rest.indexOf('/');
        String id = slash < 0 ? rest : rest.substring(0, slash), sub = slash < 0 ? "" : rest.substring(slash + 1);
        Share sh = SHARES.get(id);
        if (sh == null)
            return null;
        if (sh.until > 0 && System.currentTimeMillis() > sh.until) {
            SHARES.remove(id);
            return null;
        }
        if (sh.single)
            return sub.equals(sh.path.getName()) && sh.path.isFile() ? sh.path : null;
        File f = (sub.isEmpty() ? sh.base : new File(sh.base, sub)).getCanonicalFile();
        if (!under(f.getPath(), sh.base.getPath()))
            return null;
        if (f.isDirectory())
            f = new File(f, "index.html");
        return f.isFile() && !secret(f) ? f : null;
    }

    // ------------------------------------------------------------------ the owlbit_preview tool
    static org.json.JSONObject toolDef() throws org.json.JSONException {
        org.json.JSONObject schema = new org.json.JSONObject("{\"type\":\"object\",\"properties\":{"
                + "\"action\":{\"type\":\"string\",\"enum\":[\"share\",\"stop\",\"list\"]},"
                + "\"path\":{\"type\":\"string\",\"description\":\"share/stop: file or folder, relative to your working folder or absolute inside the app's folder\"},"
                + "\"link\":{\"type\":\"string\",\"description\":\"stop: a link this tool (or $OWL_PREVIEW) gave\"},"
                + "\"minutes\":{\"type\":\"integer\",\"description\":\"share: how long the link works (default: until stopped or the app closes)\"},"
                + "\"all\":{\"type\":\"boolean\",\"description\":\"stop: every link of this conversation\"}},"
                + "\"required\":[\"action\"]}");
        return new org.json.JSONObject().put("name", "preview").put("inputSchema", schema).put("description",
                "Links the user opens in the phone's browser for pages and files you made; the app serves them itself, "
                        + "so they keep working after your turn (no server needed). share: a file or folder gets its own link "
                        + "(a folder opens its index.html; an HTML file's link also loads the images, styles and scripts next "
                        + "to it), optionally only for `minutes`. stop: ends a link (pass `link` or `path`, or all=true for "
                        + "this conversation's links); a stopped path is also no longer served at $OWL_PREVIEW. list: this "
                        + "conversation's links with since/until. Static files only: for a running server (owlbit_service) "
                        + "give its http://127.0.0.1:PORT address instead. Secrets (.env, keys, logins) are never served.");
    }

    static org.json.JSONObject call(org.json.JSONObject a, String scopeId) {
        try {
            Context c = AppTools.app;
            if (c == null)
                return WebAgent.error("The app is not ready yet");
            synchronized (Preview.class) {
                start(c);
            }
            Services.Scope s = Services.scopeOf(scopeId);
            switch (a.optString("action").trim().toLowerCase(Locale.ROOT)) {
            case "share": return share(s, a.optString("path").trim(), a.optInt("minutes", 0));
            case "stop": return stop(s, a.optString("link").trim(), a.optString("path").trim(), a.optBoolean("all", false));
            case "list": return WebAgent.text(list(s));
            default: return WebAgent.error("action must be share, stop or list");
            }
        } catch (Exception e) {
            return WebAgent.error(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static String host() {
        return "http://127.0.0.1:" + server.getLocalPort();
    }

    /** A path the agent gave: relative to its folder, absolute, or one of our own links. */
    private static File resolve(Services.Scope s, String path) throws IOException {
        if (path.startsWith("http://") || path.startsWith("https://")) {
            String p = URLDecoder.decode(new URL(path).getPath().replace("+", "%2B"), "UTF-8");
            String pre = "/t/" + token + "/";
            if (p.startsWith(pre))
                return new File(root, p.substring(pre.length())).getCanonicalFile();
            if (p.equals("/t/" + token))
                return root;
            throw new IOException("Not a link of this app's preview: " + path);
        }
        if (path.isEmpty())
            throw new IOException("`path` is required");
        File f = (path.startsWith("/") ? new File(path) : new File(s.cwd, path)).getCanonicalFile();
        if (!under(f.getPath(), root.getPath()))
            throw new IOException("Only files inside the app's folder can be shared: " + f.getPath());
        return f;
    }

    private static String rel(Services.Scope s, File f) {
        String r = s.cwd.getAbsolutePath(), p = f.getAbsolutePath();
        if (p.equals(r)) return "(working folder)";
        return p.startsWith(r + "/") ? p.substring(r.length() + 1) : p;
    }

    private static String link(Share sh) {
        String base = host() + "/s/" + sh.id + "/";
        return sh.path.isFile() ? base + enc(sh.path.getName()) : base;
    }

    private static String clock(long t) {
        return new java.text.SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(t));
    }

    private static org.json.JSONObject share(Services.Scope s, String path, int minutes) throws IOException {
        File f = resolve(s, path);
        if (!f.exists())
            return WebAgent.error("Nothing at " + f.getPath());
        if (secret(f) || (f.isDirectory() && secret(new File(f, "x"))))
            return WebAgent.error("That path is private to the app (secrets, logins, tools) and is never served.");
        boolean html = f.isFile() && f.getName().toLowerCase(Locale.ROOT).matches(".*\\.html?$");
        Share sh = null;
        for (Share x : SHARES.values()) // sharing the same path again renews its link instead of adding another
            if (x.chat.equals(s.chat) && x.path.equals(f)) sh = x;
        if (sh == null) {
            sh = new Share();
            byte[] r = new byte[9];
            new java.security.SecureRandom().nextBytes(r);
            sh.id = android.util.Base64.encodeToString(r, android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
            sh.chat = s.chat;
            sh.path = f;
            sh.base = f.isDirectory() ? f : f.getParentFile();
            sh.single = f.isFile() && !html;
        }
        sh.rel = rel(s, f);
        sh.since = System.currentTimeMillis();
        minutes = Math.max(0, Math.min(7 * 24 * 60, minutes));
        sh.until = minutes > 0 ? sh.since + minutes * 60_000L : 0;
        SHARES.put(sh.id, sh);
        for (Iterator<String> it = BLOCKED.iterator(); it.hasNext();)
            if (under(it.next(), f.getPath())) it.remove();
        if (f.isDirectory() && !new File(f, "index.html").isFile())
            return WebAgent.text(link(sh) + "\nShared " + sh.rel + (sh.until > 0 ? " until " + clock(sh.until) : "")
                    + ". The folder has no index.html, so link to a file inside it (append its path).");
        return WebAgent.text(link(sh) + "\nShared " + sh.rel + (sh.until > 0 ? " until " + clock(sh.until)
                + " (" + minutes + " min)" : " until stopped or the app closes") + ". Give the user this full link.");
    }

    private static org.json.JSONObject stop(Services.Scope s, String link, String path, boolean all) throws IOException {
        List<String> done = new ArrayList<>();
        if (all || "all".equalsIgnoreCase(path) || "all".equalsIgnoreCase(link)) {
            for (Iterator<Share> it = SHARES.values().iterator(); it.hasNext();) {
                Share x = it.next();
                if (x.chat.equals(s.chat)) { it.remove(); done.add(x.rel); }
            }
            return WebAgent.text(done.isEmpty() ? "This conversation has no shared links." : "Stopped: " + String.join(", ", done));
        }
        String target = link.isEmpty() ? path : link;
        if (target.isEmpty())
            return WebAgent.error("Pass `link` or `path` (or all=true)");
        if (target.startsWith("http")) {
            String p = new URL(target).getPath();
            if (p.startsWith("/s/")) {
                String id = p.substring(3);
                int sl = id.indexOf('/');
                if (sl >= 0) id = id.substring(0, sl);
                Share x = SHARES.remove(id);
                if (x == null)
                    return WebAgent.text("That link was already stopped or expired.");
                BLOCKED.add(x.path.getPath());
                return WebAgent.text("Stopped the link to " + x.rel + ".");
            }
        }
        File f = resolve(s, target);
        for (Iterator<Share> it = SHARES.values().iterator(); it.hasNext();) {
            Share x = it.next();
            if (x.chat.equals(s.chat) && under(x.path.getPath(), f.getPath())) { it.remove(); done.add(x.rel); }
        }
        BLOCKED.add(f.getPath());
        return WebAgent.text("Stopped " + rel(s, f) + ": it is no longer served" + (done.isEmpty() ? "" : " (links ended: "
                + String.join(", ", done) + ")") + ". Sharing it again serves it again.");
    }

    private static String list(Services.Scope s) {
        long now = System.currentTimeMillis();
        StringBuilder b = new StringBuilder();
        for (Iterator<Share> it = SHARES.values().iterator(); it.hasNext();) {
            Share x = it.next();
            if (x.until > 0 && now > x.until) { it.remove(); continue; }
            if (!x.chat.equals(s.chat)) continue;
            b.append(link(x)).append("\n  ").append(x.rel).append("  since ").append(clock(x.since))
                    .append(x.until > 0 ? "  until " + clock(x.until) + " (" + Math.max(1, (x.until - now + 59_999) / 60_000) + " min left)" : "  until stopped")
                    .append(x.path.exists() ? "" : "  (missing now)").append('\n');
        }
        String folder = base(AppTools.app, s.cwd);
        if (b.length() == 0)
            b.append("No shared links in this conversation.\n");
        if (!folder.isEmpty())
            b.append("Folder-wide address of the working folder ($OWL_PREVIEW): ").append(folder)
                    .append(BLOCKED.isEmpty() ? "" : " (stopped paths excluded)");
        return b.toString().trim();
    }

    /** One line per link a conversation ({@link Services#chatOf}) shares right now, for Co mode's team state. */
    static synchronized List<String> linksOf(String chat) {
        List<String> out = new ArrayList<>();
        if (server == null || server.isClosed() || chat == null)
            return out;
        long now = System.currentTimeMillis();
        for (Share x : SHARES.values()) {
            if (!x.chat.equals(chat) || x.until > 0 && now > x.until)
                continue;
            out.add(link(x) + "  " + x.rel + "  shared " + clock(x.since)
                    + (x.until > 0 ? ", until " + clock(x.until) : "") + (x.path.exists() ? "" : " (missing now)"));
        }
        return out;
    }

    private static String type(String n) {
        n = n.toLowerCase(Locale.ROOT);
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html; charset=utf-8";
        if (n.endsWith(".css")) return "text/css; charset=utf-8";
        if (n.endsWith(".js") || n.endsWith(".mjs")) return "text/javascript; charset=utf-8";
        if (n.endsWith(".json")) return "application/json; charset=utf-8";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".ico")) return "image/x-icon";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".woff")) return "font/woff";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".md") || n.endsWith(".txt") || n.endsWith(".log") || n.endsWith(".py") || n.endsWith(".sh"))
            return "text/plain; charset=utf-8";
        return "application/octet-stream";
    }

    private static void serve(Socket s) {
        try (Socket k = s) {
            k.setSoTimeout(15000);
            BufferedReader in = new BufferedReader(new InputStreamReader(k.getInputStream(), StandardCharsets.ISO_8859_1));
            String first = in.readLine();
            for (String l; (l = in.readLine()) != null && !l.isEmpty();) {
            }
            OutputStream out = new BufferedOutputStream(k.getOutputStream());
            String[] req = first == null ? new String[0] : first.split(" ");
            boolean head = req.length > 0 && req[0].equals("HEAD");
            File f = null;
            if (req.length >= 2 && (head || req[0].equals("GET"))) {
                String path = req[1];
                int q = path.indexOf('?');
                if (q >= 0) path = path.substring(0, q);
                int h = path.indexOf('#');
                if (h >= 0) path = path.substring(0, h);
                path = URLDecoder.decode(path.replace("+", "%2B"), "UTF-8");
                String pre = "/t/" + token + "/";
                boolean safe = !path.contains("/../") && !path.endsWith("/..");
                if (path.startsWith(pre) && safe) {
                    f = find(path.substring(pre.length()));
                    if (f != null && blocked(f))
                        f = null;
                } else if (path.startsWith("/s/") && safe)
                    f = shared(path.substring(3));
            }
            if (f == null) {
                byte[] b = "Not found".getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 404 Not Found\r\nContent-Type: text/plain\r\nContent-Length: " + b.length
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                if (!head) out.write(b);
                out.flush();
                return;
            }
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type(f.getName()) + "\r\nContent-Length: " + f.length()
                    + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            if (!head)
                try (InputStream fi = new FileInputStream(f)) {
                    byte[] buf = new byte[65536];
                    for (int n; (n = fi.read(buf)) > 0;) out.write(buf, 0, n);
                }
            out.flush();
        } catch (Exception ignored) {
        }
    }
}
