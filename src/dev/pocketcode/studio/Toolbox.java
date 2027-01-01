package dev.pocketcode.studio;

import android.content.Context;
import android.system.Os;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The agent's own developer workspace, native on Android (Bionic), no Linux distro, no proot,
 * no chroot. Termux's bootstrap (bash, coreutils, apt, curl, …) is installed into this app's files and rewritten
 * byte-for-byte from /data/data/com.termux to /data/data/app.owlbit (same length, so every binary stays valid).
 * Android 10+ refuses exec() of files an app downloaded; termux-exec's linker preload runs them through
 * /system/bin/linker64 instead. A dpkg wrapper rewrites every package the same way, so `pkg install`/`apt install`
 * gives the agent the whole Termux repository: python, nodejs, git, clang, rust, golang, openjdk, ffmpeg, …
 */
final class Toolbox {
    private Toolbox() {}
    static final String FROM = "com.termux";
    static volatile String state = "";      // what the setup is doing, for Settings
    static volatile int percent = -1;
    private static volatile boolean busy;
    private static final List<Runnable> listeners = new ArrayList<>();

    static String data(Context c) { return "/data/data/" + c.getPackageName(); }
    static File prefix(Context c) { return new File(data(c) + "/files/usr"); }
    /** Only a package name as long as Termux's keeps the binaries' string tables intact. */
    static boolean possible(Context c) { return c.getPackageName().length() == FROM.length() && arch() != null; }
    static boolean ready(Context c) { return new File(prefix(c), ".owl-ready").isFile(); }
    static String arch() {
        for (String abi : android.os.Build.SUPPORTED_ABIS)
            switch (abi) {
                case "arm64-v8a": return "aarch64";
                case "x86_64": return "x86_64";
                case "armeabi-v7a": return "arm";
                case "x86": return "i686";
            }
        return null;
    }
    static void listen(Runnable r) { synchronized (listeners) { listeners.add(r); } }
    static void unlisten(Runnable r) { synchronized (listeners) { listeners.remove(r); } }
    private static void say(String s, int pct) {
        state = s;
        percent = pct;
        List<Runnable> l;
        synchronized (listeners) { l = new ArrayList<>(listeners); }
        for (Runnable r : l) try { r.run(); } catch (Exception ignored) {}
    }

    /** Sets the workspace up in the background when it isn't there yet (once per app start). */
    static void ensure(Context c) {
        Context app = c.getApplicationContext();
        if (busy || ready(app) || !possible(app) || !Prefs.bool("toolbox.enabled", true)) return;
        busy = true;
        Thread t = new Thread(() -> {
            try {
                install(app);
                say("Ready", 100);
            } catch (Exception e) {
                say("Setup failed · " + e.getMessage(), -1);
            } finally {
                busy = false;
            }
        }, "owl-toolbox");
        t.setDaemon(true);
        t.start();
    }
    static boolean busy() { return busy; }

    // ------------------------------------------------------------------ setup
    private static void install(Context c) throws Exception {
        String a = arch();
        sweep(c);
        say("Finding the tools…", 0);
        String url = null;
        JSONArray rel = new JSONArray(get("https://api.github.com/repos/termux/termux-packages/releases?per_page=15"));
        for (int i = 0; i < rel.length() && url == null; i++) {
            JSONArray assets = rel.getJSONObject(i).optJSONArray("assets");
            for (int k = 0; assets != null && k < assets.length(); k++) {
                JSONObject x = assets.getJSONObject(k);
                if (("bootstrap-" + a + ".zip").equals(x.optString("name"))) { url = x.optString("browser_download_url"); break; }
            }
        }
        if (url == null) throw new IOException("no bootstrap for " + a);
        File zip = new File(c.getCacheDir(), "bootstrap.zip");
        download(url, zip);
        File usr = prefix(c), stage = new File(usr.getPath() + ".stage");
        rm(stage);
        stage.mkdirs();
        say("Installing the tools…", 0);
        byte[] from = ("/data/data/" + FROM).getBytes(StandardCharsets.UTF_8), to = data(c).getBytes(StandardCharsets.UTF_8);
        byte[] fromId = FROM.getBytes(StandardCharsets.UTF_8), toId = c.getPackageName().getBytes(StandardCharsets.UTF_8);
        String links = null;
        int n = 0;
        try (ZipInputStream z = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))) {
            byte[] buf = new byte[1 << 16];
            for (ZipEntry e; (e = z.getNextEntry()) != null;) {
                String name = e.getName();
                if (name.contains("..")) continue;
                File f = new File(stage, name);
                if (e.isDirectory()) { f.mkdirs(); continue; }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                for (int r; (r = z.read(buf)) > 0;) out.write(buf, 0, r);
                byte[] d = out.toByteArray();
                if (name.equals("SYMLINKS.txt")) { links = new String(d, StandardCharsets.UTF_8); continue; }
                d = replace(replace(d, from, to), fromId, toId);
                f.getParentFile().mkdirs();
                try (FileOutputStream o = new FileOutputStream(f)) { o.write(d); }
                boolean exe = (d.length > 4 && d[0] == 0x7f && d[1] == 'E' && d[2] == 'L' && d[3] == 'F')
                        || (d.length > 2 && d[0] == '#' && d[1] == '!') || name.startsWith("bin/") || name.startsWith("libexec/")
                        || name.startsWith("lib/apt/");
                Os.chmod(f.getPath(), exe ? 0700 : 0600);
                if (++n % 200 == 0) say("Installing the tools…", -1);
            }
        }
        if (links != null)
            for (String line : links.split("\n")) {
                int at = line.indexOf('←');
                if (at < 0) continue;
                String target = line.substring(0, at).replace(FROM, c.getPackageName());
                File link = new File(stage, line.substring(at + 1).trim());
                link.getParentFile().mkdirs();
                link.delete();
                Os.symlink(target, link.getPath());
            }
        // every package after this one is rewritten the same way
        File dpkg = new File(stage, "bin/dpkg");
        if (!dpkg.renameTo(new File(stage, "bin/dpkg.real"))) throw new IOException("dpkg missing");
        try (FileOutputStream o = new FileOutputStream(dpkg)) {
            o.write(DPKG.replace("@DATA@", data(c)).replace("@ID@", c.getPackageName()).getBytes(StandardCharsets.UTF_8));
        }
        Os.chmod(dpkg.getPath(), 0700);
        new File(stage, "tmp").mkdirs();
        new File(stage, "var/tmp").mkdirs();
        rm(usr);
        if (usr.exists() || isLink(usr)) {
            // something in the old copy can't be deleted (e.g. files left with another owner/label): park it aside
            File old = new File(usr.getPath() + ".old-" + System.currentTimeMillis());
            if (!usr.renameTo(old)) throw new IOException("couldn't replace the old tools");
        }
        if (!stage.renameTo(usr)) throw new IOException("couldn't finish the setup");
        zip.delete();
        new FileOutputStream(new File(usr, ".owl-ready")).close();
        shims(c);
        watchOpens(c);
    }
    static byte[] replace(byte[] d, byte[] a, byte[] b) {
        int i = indexOf(d, a, 0);
        if (i < 0) return d;
        while (i >= 0) {
            System.arraycopy(b, 0, d, i, b.length);
            i = indexOf(d, a, i + a.length);
        }
        return d;
    }
    private static int indexOf(byte[] d, byte[] a, int from) {
        outer:
        for (int i = from; i <= d.length - a.length; i++) {
            if (d[i] != a[0]) continue;
            for (int k = 1; k < a.length; k++) if (d[i + k] != a[k]) continue outer;
            return i;
        }
        return -1;
    }
    private static String get(String u) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(u).openConnection();
        h.setConnectTimeout(15000);
        h.setReadTimeout(30000);
        h.setRequestProperty("User-Agent", "Owlbit");
        try (InputStream in = h.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int r; (r = in.read(b)) > 0;) o.write(b, 0, r);
            return o.toString("UTF-8");
        }
    }
    private static void download(String u, File to) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(u).openConnection();
        h.setConnectTimeout(15000);
        h.setReadTimeout(60000);
        h.setInstanceFollowRedirects(true);
        h.setRequestProperty("User-Agent", "Owlbit");
        long total = h.getContentLengthLong(), got = 0;
        try (InputStream in = h.getInputStream(); OutputStream o = new FileOutputStream(to)) {
            byte[] b = new byte[1 << 16];
            int last = -1;
            for (int r; (r = in.read(b)) > 0;) {
                o.write(b, 0, r);
                got += r;
                int p = total > 0 ? (int) (got * 100 / total) : -1;
                if (p != last) { last = p; say("Downloading the tools… " + (got >> 20) + " MB", p); }
            }
        }
    }
    static void rm(File f) {
        if (f == null || !f.exists() && !isLink(f)) return;
        if (f.isDirectory() && !isLink(f)) {
            File[] l = f.listFiles();
            if (l != null) for (File x : l) rm(x);
        }
        f.delete();
    }
    private static boolean isLink(File f) {
        try { return java.nio.file.Files.isSymbolicLink(f.toPath()); } catch (Exception e) { return false; }
    }
    /** Deletes old copies parked aside by an earlier setup (best effort). */
    static void sweep(Context c) {
        File dir = prefix(c).getParentFile();
        File[] l = dir == null ? null : dir.listFiles();
        if (l != null) for (File f : l) if (f.getName().startsWith("usr.old-")) rm(f);
    }
    /** Removes the workspace (Settings › Developer tools › Remove). */
    static void remove(Context c) {
        File usr = prefix(c);
        rm(usr);
        if (usr.exists()) usr.renameTo(new File(usr.getPath() + ".old-" + System.currentTimeMillis()));
        say("", -1);
    }

    // ------------------------------------------------------------------ the agent's environment
    /** Puts the tools on the agent's PATH (and every command it runs) when they are installed. */
    static void env(Context c, Map<String, String> e) {
        if (!ready(c)) return;
        String p = prefix(c).getPath(), d = data(c);
        e.put("PATH", p + "/bin:/system/bin:/system/xbin");
        e.put("PREFIX", p);
        e.put("LD_PRELOAD", p + "/lib/libtermux-exec-linker-ld-preload.so");
        e.put("TERMUX__PREFIX", p);
        e.put("TERMUX__ROOTFS", d + "/files");
        e.put("TERMUX_APP__DATA_DIR", d);
        e.put("TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE", "force");
        e.put("TERMUX_VERSION", "0.118.3");
        e.put("DEBIAN_FRONTEND", "noninteractive");
        e.put("TMPDIR", p + "/tmp");
        e.put("LANG", "en_US.UTF-8");
        e.put("TERM", "xterm-256color");
        e.put("BROWSER", p + "/bin/xdg-open");
        shims(c);
    }

    // ------------------------------------------------------------------ opening links on the phone
    /** Every way a tool "opens the browser" ends in this script: it hands the link to the app, which opens it. */
    static final String[] OPENERS = {"xdg-open", "open", "termux-open", "termux-open-url", "sensible-browser",
            "x-www-browser", "www-browser", "gnome-open", "kde-open"};
    static final String OPEN_SH = "#!/system/bin/sh\n"
            + "# Owlbit: opens a link (or file) on the phone, e.g. an OAuth sign-in page. Callbacks to http://localhost\n"
            + "# reach the tool that is listening, because the browser runs on this same phone.\n"
            + "for a in \"$@\"; do case \"$a\" in -*) ;; *) u=\"$a\";; esac; done\n"
            + "[ -z \"$u\" ] && { echo \"usage: xdg-open <url>\" >&2; exit 1; }\n"
            + "d=@DIR@; mkdir -p \"$d\"; f=\"$d/$(date +%s)-$$\"\n"
            + "printf '%s' \"$u\" > \"$f.tmp\" && mv \"$f.tmp\" \"$f.url\"\n"
            + "echo \"Opened in the phone's browser: $u\"\n";
    static File openDir(Context c) { return new File(prefix(c), "var/run/owl-open"); }
    private static volatile boolean shimsChecked;
    static void shims(Context c) {
        if (!ready(c)) return;
        String sh = OPEN_SH.replace("@DIR@", openDir(c).getPath());
        for (String n : OPENERS) {
            File f = new File(prefix(c), "bin/" + n);
            try {
                if (shimsChecked && f.isFile() && !isLink(f) && f.length() == sh.length()) continue;
                f.delete();
                try (FileOutputStream o = new FileOutputStream(f)) { o.write(sh.getBytes(StandardCharsets.UTF_8)); }
                Os.chmod(f.getPath(), 0700);
            } catch (Exception ignored) {
            }
        }
        shimsChecked = true;
    }
    private static android.os.FileObserver opener;
    /** Opens each link the agent's tools hand over (see {@link #OPEN_SH}) in the phone's browser. */
    static synchronized void watchOpens(Context c) {
        Context app = c.getApplicationContext();
        File dir = openDir(app);
        if (opener != null || !ready(app)) return;
        dir.mkdirs();
        opener = new android.os.FileObserver(dir.getPath(), android.os.FileObserver.MOVED_TO | android.os.FileObserver.CLOSE_WRITE) {
            @Override
            public void onEvent(int event, String path) {
                if (path == null || !path.endsWith(".url")) return;
                openLink(app, new File(dir, path));
            }
        };
        opener.startWatching();
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete(); // links from an earlier app run are stale
    }
    private static void notifyLink(Context app, android.content.Intent view, android.net.Uri uri) {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel("links") == null)
                nm.createNotificationChannel(new android.app.NotificationChannel("links", "Links to open",
                        android.app.NotificationManager.IMPORTANCE_HIGH));
            int id = uri.toString().hashCode();
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(app, id, view,
                    android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            String host = uri.getHost() == null ? uri.toString() : uri.getHost();
            nm.notify("link", id, new android.app.Notification.Builder(app, "links")
                    .setSmallIcon(PocketService.smallIcon(app)).setColor(0xff2f71e3)
                    .setContentTitle("Open " + host).setContentText("The agent wants to open this page")
                    .setContentIntent(pi).setAutoCancel(true).build());
        } catch (Exception ignored) {
        }
    }
    private static void openLink(Context app, File f) {
        try {
            byte[] b = new byte[(int) Math.min(f.length(), 16384)];
            try (FileInputStream in = new FileInputStream(f)) { int n = in.read(b); b = Arrays.copyOf(b, Math.max(n, 0)); }
            f.delete();
            String u = new String(b, StandardCharsets.UTF_8).trim();
            if (u.isEmpty()) return;
            android.net.Uri uri = u.matches("(?i)[a-z][a-z0-9+.-]*:.*") ? android.net.Uri.parse(u)
                    : android.net.Uri.fromFile(new File(u));
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                boolean opened = false;
                if (MainActivity.visible)
                    try { app.startActivity(i); opened = true; } catch (Exception ignored) {}
                // Android doesn't let an app in the background open the browser: offer the link as a notification
                if (!opened) notifyLink(app, i, uri);
            });
        } catch (Exception ignored) {
        }
    }
    static String instructions(Context c) {
        if (!ready(c))
            return "\n# Your computer\n\nYou run on the user's Android phone. Developer tools (bash, apt, python, node, git…) "
                    + "are still being set up in the background" + (state.isEmpty() ? "" : " (" + state + ")")
                    + "; until then only Android's own /system/bin commands and curl are available. Anything you start in your "
                    + "shell stops when your turn ends: use `owlbit_service` for what must keep running and `owlbit_preview` "
                    + "to give the user a link to a page or file you made ($OWL_PREVIEW + its path also works).\n";
        return "\n# Your computer\n\nYou run natively on the user's Android phone (Bionic userspace, no Linux distro, no proot). "
                + "It is a real development machine: bash, coreutils, curl, tar, apt and dpkg are installed, and you can "
                + "install anything from the Termux package repository (thousands of packages) yourself with "
                + "`pkg install -y <name>` (or `apt install -y`), for example python, nodejs (node, npm, npx), git, clang, "
                + "make, cmake, rust, golang, openjdk-21, ffmpeg, imagemagick, openssh, sqlite. pip, npm and cargo work "
                + "after their package is installed. Install what a task needs instead of saying it can't be done; "
                + "use `pkg search <word>` to find a package. There is no root and no sudo (never use them); everything "
                + "lives in " + prefix(c).getPath() + " (PREFIX). Global npm/pip installs work without sudo.\n"
                + "When a command-line tool's own login opens a sign-in (OAuth) page, run `xdg-open <url>` (tools that "
                + "open a browser do this by themselves): it opens in the phone's browser. For logging in to a website "
                + "itself, use the built-in browser's `browser_handoff` instead (see Browser). Redirects to http://localhost:<port>/... reach "
                + "your local callback server because the browser runs on the same phone, so prefer a tool's normal "
                + "browser/callback login and keep its process running in the background until it finishes.\n"
                + "npm 12 skips dependencies' install scripts by default: when `npm install -g` / `npx` lists skipped "
                + "packages, run it again with `--allow-scripts=<those packages>` (or `npm config set allow-scripts=<pkgs> "
                + "--location=user`). Native addons need `pkg install -y python make clang binutils` first. There is no "
                + "system keychain (keytar/libsecret) on Android: when a tool can't store its login there, use its "
                + "file/plain-text or token option (e.g. an env var or config file) instead.\n"
                + "Anything you start in your own shell, even in the background, is stopped when your turn ends. You "
                + "decide what keeps running and for how long:\n"
                + "- Something that must keep running after your turn (a dev server, a watcher, a tunnel, a bot): start it "
                + "with `owlbit_service` (action start, with the command, optionally cwd, name and `minutes` to stop by "
                + "itself). It runs in this same environment, belongs to this conversation and keeps going until you stop "
                + "it, its time is up or the app closes. Check it with list (status, ports) and logs; a server's link is "
                + "http://127.0.0.1:<port>/.\n"
                + "- A page or file you made: never start a server just to show it. The app already serves your working "
                + "folder at $OWL_PREVIEW followed by the path relative to it (e.g. `echo \"$OWL_PREVIEW/preview/index.html\"`), "
                + "and `owlbit_preview` (action share) gives a file or folder its own link, optionally for `minutes`. Both "
                + "keep working after your turn, with relative links, images and styles loading from the same folder. "
                + "Give the user the full link.\n"
                + "- Stop what is no longer needed (`owlbit_service` stop, `owlbit_preview` stop), and before telling the "
                + "user something is running or shared, confirm it with that tool's list: never claim it from memory.\n";
    }

    /** dpkg wrapper: rewrites each Termux .deb (and apt's --recursive folder of them) for this app's prefix. */
    static final String DPKG = "#!@DATA@/files/usr/bin/bash\n"
            + "# Owlbit: Termux packages are built for /data/data/com.termux. Each .deb is rewritten for this app\n"
            + "# (same length, so binaries stay valid) before the real dpkg installs it.\n"
            + "P=@DATA@/files/usr\n"
            + "reloc() {\n"
            + "  local t; t=$(mktemp -d \"$P/tmp/owl-deb.XXXXXX\")\n"
            + "  dpkg-deb -R \"$1\" \"$t/r\" || return 1\n"
            + "  if [ -d \"$t/r/data/data/com.termux\" ]; then\n"
            + "    mkdir -p \"$t/r/data/data/@ID@\"\n"
            + "    cp -a \"$t/r/data/data/com.termux/.\" \"$t/r/data/data/@ID@/\" && rm -rf \"$t/r/data/data/com.termux\"\n"
            + "  fi\n"
            + "  find \"$t/r\" -type f -print0 | xargs -0 -r grep -lZ 'com\\.termux' 2>/dev/null | while IFS= read -r -d '' f; do\n"
            + "    m=$(stat -c %a \"$f\"); sed -i 's#com\\.termux#@ID@#g' \"$f\"; chmod \"$m\" \"$f\"\n"
            + "  done\n"
            + "  find \"$t/r\" -type l | while IFS= read -r l; do x=$(readlink \"$l\"); case \"$x\" in *com.termux*) ln -sfn \"${x//com.termux/@ID@}\" \"$l\";; esac; done\n"
            + "  for m in preinst postinst prerm postrm config; do [ -f \"$t/r/DEBIAN/$m\" ] && chmod 0755 \"$t/r/DEBIAN/$m\"; done\n"
            + "  dpkg-deb -Znone -b \"$t/r\" \"$t/x.deb\" >/dev/null || return 1\n"
            + "  echo \"$t/x.deb\"\n"
            + "}\n"
            + "args=()\n"
            + "for a in \"$@\"; do\n"
            + "  if [[ \"$a\" == *.deb && -f \"$a\" ]]; then\n"
            + "    o=$(reloc \"$a\") || exit 1; args+=(\"$o\")\n"
            + "  elif [ -d \"$a\" ] && [[ \"$a\" == *apt-dpkg-install* || \"$a\" == \"$P/tmp/\"* ]]; then\n"
            + "    for f in \"$a\"/*.deb; do [ -e \"$f\" ] || continue; o=$(reloc \"$f\") || exit 1; rm -f \"$f\"; mv \"$o\" \"$f\"; done\n"
            + "    args+=(\"$a\")\n"
            + "  else\n"
            + "    args+=(\"$a\")\n"
            + "  fi\n"
            + "done\n"
            + "\"$P/bin/dpkg.real\" \"${args[@]}\"; r=$?\n"
            + "rm -rf \"$P\"/tmp/owl-deb.* 2>/dev/null\n"
            + "exit $r\n";
}
