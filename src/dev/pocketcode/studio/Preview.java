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
 */
final class Preview {
    private static ServerSocket server;
    private static File root;
    private static String token;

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
            String[] p = rel.split("/", 4);
            if (p.length == 4 && p[2].equals("proposal"))
                f = new File(root, "projects/" + p[1] + "/files/" + p[3]).getCanonicalFile();
        }
        if (f.isDirectory())
            f = new File(f, "index.html");
        return f.isFile() && !secret(f) ? f : null;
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
                if (path.startsWith(pre) && !path.contains("/../") && !path.endsWith("/.."))
                    f = find(path.substring(pre.length()));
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
