package dev.pocketcode.studio;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.util.*;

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
            return "http://127.0.0.1:" + port + "/mcp";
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

    static final String INSTRUCTIONS = "\n# Browser\n\n"
            + "You have a fast built-in headless browser as the `browser_*` tools. Use it for websites that need "
            + "JavaScript or interaction (search boxes, forms, sign-up flows, dashboards, multi-step pages); plain "
            + "reading of a known URL can still use webfetch. It works on text: `browser_markdown` / `browser_tree` "
            + "(pass `url` to open and read in one call), `browser_interactiveElements` lists clickable/fillable "
            + "elements with node ids, then `browser_click` / `browser_fill` / `browser_press` / `browser_selectOption` "
            + "act on them. After an action, read again only what you need. Cookies stay for the rest of this run. "
            + "It cannot show pages to the user; when a human must log in or solve a captcha, open the page for "
            + "them with `xdg-open <url>` and continue once they are done.\n";
}
