package dev.pocketcode.studio;

import android.app.PendingIntent;
import android.content.*;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.*;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.*;

/**
 * Built-in updater (owner, 2026-12-31 17:28 / 19:51): on every app open or return to the app it reads the latest release
 * of the public repo (only a 20 s guard against bursts); a newer version shows its changelog with Update / Later / Skip.
 * The APK downloads in up to {@link #PARTS} parallel ranges (owner: 6-8 threads), single stream when ranges fail. Update downloads the APK for this
 * phone's ABI and installs it with PackageInstaller (same signing key, data kept). After an update, the first open
 * shows "What's new" once.
 */
final class Updater {
    static final String API = "https://api.github.com/repos/ash-iir/owlbit/releases";
    private static final String LAST_CHECK = "update.lastCheck", SKIP = "update.skip", SEEN = "update.seenVersion";
    private static final String ACTION = "app.owlbit.UPDATE_STATUS";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean checking, downloading, offering;
    static final int PARTS = 8;

    static String current(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    /** -1 when a is older than b, 0 same, 1 newer ("v0.9.70" style allowed). */
    static int compare(String a, String b) {
        String[] x = a.replaceFirst("^[vV]", "").split("[.-]"), y = b.replaceFirst("^[vV]", "").split("[.-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q)
                return p < q ? -1 : 1;
        }
        return 0;
    }
    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private static JSONObject get(String url) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10_000);
        h.setReadTimeout(15_000);
        h.setRequestProperty("Accept", "application/vnd.github+json");
        h.setRequestProperty("User-Agent", "Owlbit-updater");
        int code = h.getResponseCode();
        if (code != 200)
            throw new IOException("GitHub answered " + code);
        try (InputStream in = h.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0;)
                o.write(b, 0, n);
            return new JSONObject(o.toString("UTF-8"));
        }
    }

    /** On app open: "What's new" once after an update, then the update check (throttled unless manual). */
    static void onOpen(MainActivity a) {
        String now = current(a), seen = a.prefs.getString(SEEN, "");
        if (seen.isEmpty()) {
            a.prefs.edit().putString(SEEN, now).apply(); // fresh install: nothing to announce
        } else if (compare(seen, now) < 0) {
            a.prefs.edit().putString(SEEN, now).apply();
            clearCache(a, null); // installed: the kept APK is no longer needed
            new Thread(() -> {
                try {
                    JSONObject r = get(API + "/tags/v" + now);
                    String body = r.optString("body", "");
                    if (!cleanNotes(body).isEmpty())
                        MAIN.post(() -> whatsNew(a, now, body));
                } catch (Exception ignored) {
                }
            }, "owl-whatsnew").start();
            return; // just updated: no need to check again right now
        }
        check(a, false);
    }

    static void check(MainActivity a, boolean manual) {
        long last = a.prefs.getLong(LAST_CHECK, 0);
        if (!manual && System.currentTimeMillis() - last < 20_000L) // open + resume fire together: one check
            return;
        if (checking || downloading || (offering && !manual))
            return;
        checking = true;
        new Thread(() -> {
            try {
                JSONObject r = get(API + "/latest");
                a.prefs.edit().putLong(LAST_CHECK, System.currentTimeMillis()).apply();
                String tag = r.optString("tag_name", ""), now = current(a);
                boolean newer = !tag.isEmpty() && compare(tag, now) > 0;
                if (!newer) {
                    if (manual)
                        MAIN.post(() -> a.alert("Owlbit is up to date", "You have the latest version, " + now + "."));
                    return;
                }
                if (!manual && tag.equals(a.prefs.getString(SKIP, "")))
                    return;
                String apk = asset(r);
                if (apk.isEmpty() && !manual)
                    return; // this phone's file isn't uploaded yet: offer it on a later open
                long size = assetSize(r, apk);
                MAIN.post(() -> offer(a, tag.replaceFirst("^[vV]", ""), r.optString("body", ""), apk, size));
            } catch (Exception e) {
                if (manual)
                    MAIN.post(() -> a.alert("Couldn\u2019t check for updates", String.valueOf(e.getMessage())));
            } finally {
                checking = false;
            }
        }, "owl-update").start();
    }

    /** The release asset for this phone: x86_64 on emulators/Chromebooks, arm64 otherwise. */
    /** Release notes without the GitHub compare link and download hints (they mean nothing inside the app). */
    static String cleanNotes(String body) {
        StringBuilder b = new StringBuilder();
        for (String l : (body == null ? "" : body).replace("\r", "").split("\n")) {
            String t = l.trim();
            if (t.startsWith("**Full Changelog**") || t.startsWith("Full Changelog") || t.startsWith("Download `"))
                continue;
            b.append(l).append('\n');
        }
        return b.toString().trim();
    }
    /** The downloaded APK is Owlbit {@code version} with native code for this phone; otherwise why not. */
    static String verify(Context c, File apk, String version) {
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
            if (pi == null || !c.getPackageName().equals(pi.packageName))
                return "not an Owlbit package";
            if (version != null && !version.isEmpty() && pi.versionName != null && compare(pi.versionName, version) != 0)
                return "version " + pi.versionName;
            boolean libs = false, mine = false;
            try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(apk)) {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> en = z.entries();
                while (en.hasMoreElements() && !mine) {
                    String n = en.nextElement().getName();
                    if (!n.startsWith("lib/"))
                        continue;
                    libs = true;
                    for (String abi : Build.SUPPORTED_ABIS)
                        if (n.startsWith("lib/" + abi + "/"))
                            mine = true;
                }
            }
            return !libs || mine ? null : "built for another processor";
        } catch (Exception e) {
            return "unreadable";
        }
    }
    private static long assetSize(JSONObject r, String url) {
        JSONArray as = r.optJSONArray("assets");
        for (int i = 0; as != null && i < as.length(); i++) {
            JSONObject x = as.optJSONObject(i);
            if (x != null && url.equals(x.optString("browser_download_url")))
                return x.optLong("size", -1);
        }
        return -1;
    }
    /** Downloaded APKs are kept per version (files/updates/owlbit-X.apk) until that version is installed, so a missed
     *  or cancelled install prompt never means downloading again. */
    static File cached(Context c, String version) {
        File d = new File(c.getFilesDir(), "updates");
        d.mkdirs();
        return new File(d, "owlbit-" + version + ".apk");
    }
    static boolean ready(Context c, String version, long size) {
        File f = cached(c, version);
        return size > 0 ? f.length() == size : f.length() > 0 && new File(f.getPath() + ".ok").exists();
    }
    static void clearCache(Context c, String keep) {
        File[] fs = new File(c.getFilesDir(), "updates").listFiles();
        for (int i = 0; fs != null && i < fs.length; i++)
            if (keep == null || !fs[i].getName().startsWith("owlbit-" + keep + ".apk"))
                fs[i].delete();
    }
    private static String asset(JSONObject r) {
        boolean x86 = Build.SUPPORTED_ABIS.length > 0 && Build.SUPPORTED_ABIS[0].startsWith("x86");
        JSONArray as = r.optJSONArray("assets");
        String universal = "";
        for (int i = 0; as != null && i < as.length(); i++) {
            JSONObject x = as.optJSONObject(i);
            String n = x == null ? "" : x.optString("name").toLowerCase(java.util.Locale.ROOT);
            // only finished uploads: a release is visible while CI still uploads its files
            if (!n.endsWith(".apk") || !"uploaded".equals(x.optString("state", "uploaded")))
                continue;
            if (n.contains(x86 ? "x86_64" : "arm64"))
                return x.optString("browser_download_url");
            if (!n.contains("arm64") && !n.contains("x86") && !n.contains("armeabi") && universal.isEmpty())
                universal = x.optString("browser_download_url"); // an APK for every ABI
        }
        return universal; // never another ABI's APK: "" = this phone's file isn't there yet
    }

    private static void whatsNew(MainActivity a, String version, String body) {
        Ui.Page pg = a.page("What\u2019s new", "Owlbit " + version);
        TextView t = a.label("", a.sp(14.5f), Ui.TEXT);
        t.setText(a.markdown(cleanNotes(body)));
        t.setLineSpacing(0, 1.15f);
        pg.content.addView(t, a.lp(Ui.F, Ui.W));
        a.gap(pg.content, 20);
        LinearLayout bar = a.row();
        a.spacer(bar);
        bar.addView(a.primary("Got it", pg.dialog::dismiss));
        pg.content.addView(bar, a.lp(Ui.F, Ui.W));
        pg.dialog.show();
    }

    private static void offer(MainActivity a, String version, String body, String apk, long size) {
        if (a.isFinishing() || a.isDestroyed())
            return;
        if (offering)
            return;
        offering = true;
        Ui.Page pg = a.page("Update available", "Owlbit " + version + "  \u00b7  you have " + current(a));
        pg.dialog.setOnDismissListener(d -> offering = false);
        TextView t = a.label("", a.sp(14.5f), Ui.TEXT);
        String notes = cleanNotes(body);
        t.setText(a.markdown(notes.isEmpty() ? "Bug fixes and improvements." : notes));
        t.setLineSpacing(0, 1.15f);
        pg.content.addView(t, a.lp(Ui.F, Ui.W));
        a.gap(pg.content, 18);
        TextView status = a.label("", a.sp(13.5f), Ui.MUTED);
        status.setVisibility(android.view.View.GONE);
        pg.content.addView(status, a.lp(Ui.F, Ui.W));
        a.gap(pg.content, 10);
        LinearLayout bar = a.row();
        bar.addView(a.chip("Skip this version", () -> {
            a.prefs.edit().putString(SKIP, "v" + version).apply();
            pg.dialog.dismiss();
        }));
        a.spacer(bar);
        bar.addView(a.chip("Later", pg.dialog::dismiss));
        a.gap(bar, 10);
        TextView[] go = {null};
        go[0] = a.primary(ready(a, version, size) ? "Install" : "Update", () -> {
            if (apk.isEmpty() && !ready(a, version, size)) {
                try {
                    a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/ash-iir/owlbit/releases/latest")));
                } catch (Exception ignored) {
                }
                return;
            }
            if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
                status.setVisibility(android.view.View.VISIBLE);
                status.setText("Allow \u201cInstall unknown apps\u201d for Owlbit, then tap Update again.");
                try {
                    a.startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + a.getPackageName())));
                } catch (Exception ignored) {
                }
                return;
            }
            go[0].setEnabled(false);
            go[0].setAlpha(.5f);
            status.setVisibility(android.view.View.VISIBLE);
            download(a, apk, version, size, status, () -> {
                go[0].setEnabled(true);
                go[0].setAlpha(1f);
                if (ready(a, version, size))
                    go[0].setText("Install"); // the APK is kept: Install again needs no download
            });
        });
        bar.addView(go[0]);
        pg.content.addView(bar, a.lp(Ui.F, Ui.W));
        pg.dialog.show();
    }

    /** Streams the APK into a PackageInstaller session (progress on {@code status}), then asks Android to install. */
    private static void download(MainActivity a, String url, String version, long size, TextView status, Runnable failed) {
        downloading = true;
        status.setText("Downloading\u2026");
        new Thread(() -> {
            PackageInstaller.Session s = null;
            try {
                PackageInstaller pi = a.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                p.setAppPackageName(a.getPackageName());
                if (Build.VERSION.SDK_INT >= 31)
                    p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                int id = pi.createSession(p);
                s = pi.openSession(id);
                File apkFile = cached(a, version);
                if (!ready(a, version, size)) {
                    clearCache(a, null);
                    File part = new File(apkFile.getPath() + ".part");
                    fetch(url, part, txt -> MAIN.post(() -> status.setText(txt)));
                    if (size > 0 && part.length() != size)
                        throw new IOException("Download incomplete");
                    if (!part.renameTo(apkFile))
                        throw new IOException("Couldn\u2019t save the download");
                    new File(apkFile.getPath() + ".ok").createNewFile();
                }
                if (verify(a, apkFile, version) != null) { // wrong or damaged file: download it once more
                    clearCache(a, null);
                    File part = new File(apkFile.getPath() + ".part");
                    fetch(url, part, txt -> MAIN.post(() -> status.setText(txt)));
                    if (!part.renameTo(apkFile))
                        throw new IOException("save");
                    if (verify(a, apkFile, version) != null) {
                        clearCache(a, null);
                        throw new IOException("The update for this phone isn\u2019t ready yet. Try again in a few minutes.");
                    }
                    new File(apkFile.getPath() + ".ok").createNewFile();
                }
                long total = apkFile.length();
                try (InputStream in = new FileInputStream(apkFile); OutputStream out = s.openWrite("owlbit.apk", 0, total)) {
                    byte[] b = new byte[1 << 16];
                    for (int n; (n = in.read(b)) > 0;)
                        out.write(b, 0, n);
                    s.fsync(out);
                }
                MAIN.post(() -> status.setText("Installing\u2026 Owlbit restarts when it is done."));
                Context app = a.getApplicationContext();
                BroadcastReceiver r = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context c, Intent i) {
                        int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                            if (confirm != null) {
                                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                try {
                                    c.startActivity(confirm);
                                } catch (Exception ignored) {
                                }
                            }
                            return;
                        }
                        try {
                            app.unregisterReceiver(this);
                        } catch (Exception ignored) {
                        }
                        downloading = false;
                        if (st != PackageInstaller.STATUS_SUCCESS) {
                            if (st != PackageInstaller.STATUS_FAILURE_ABORTED)
                                clearCache(app, null); // a file Android refused is never offered again as "Install"
                            MAIN.post(() -> {
                                status.setText(st == PackageInstaller.STATUS_FAILURE_ABORTED
                                        ? "Install cancelled. Tap Install to try again."
                                        : "Install didn\u2019t finish. Tap Install to try again.");
                                failed.run();
                            });
                        }
                    }
                };
                IntentFilter f = new IntentFilter(ACTION);
                if (Build.VERSION.SDK_INT >= 33)
                    app.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
                else
                    app.registerReceiver(r, f);
                Intent back = new Intent(ACTION).setPackage(a.getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent pend = PendingIntent.getBroadcast(app, 7101, back, flags);
                s.commit(pend.getIntentSender());
                s.close();
                s = null;
            } catch (Exception e) {
                downloading = false;
                if (s != null)
                    try {
                        s.abandon();
                    } catch (Exception ignored) {
                    }
                MAIN.post(() -> {
                    status.setText("Update failed: " + e.getMessage());
                    failed.run();
                });
            }
        }, "owl-download").start();
    }

    interface Progress {
        void show(String text);
    }
    private static HttpURLConnection open(String url, long from, long to) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setInstanceFollowRedirects(true);
        h.setConnectTimeout(15_000);
        h.setReadTimeout(30_000);
        h.setRequestProperty("User-Agent", "Owlbit-updater");
        if (from >= 0)
            h.setRequestProperty("Range", "bytes=" + from + "-" + to);
        return h;
    }
    /**
     * Downloads {@code url} into {@code dst}: probes with a 1-byte range (follows the GitHub redirect once and keeps
     * the final URL), then {@link #PARTS} threads fetch their own ranges, each retrying 3 times from where it stopped.
     * Falls back to one plain stream when the server gives no size or no ranges.
     */
    static void fetch(String url, File dst, Progress p) throws Exception {
        p.show("Downloading\u2026");
        HttpURLConnection probe = open(url, 0, 0);
        int code = probe.getResponseCode();
        String range = probe.getHeaderField("Content-Range"); // bytes 0-0/12345
        String fin = probe.getURL().toString();
        probe.disconnect();
        long total = -1;
        if (code == 206 && range != null && range.contains("/"))
            try {
                total = Long.parseLong(range.substring(range.lastIndexOf('/') + 1).trim());
            } catch (NumberFormatException ignored) {
            }
        if (total <= 0) {
            single(url, dst, p);
            return;
        }
        final long size = total;
        final long[] got = new long[PARTS];
        final Exception[] err = {null};
        try (RandomAccessFile f = new RandomAccessFile(dst, "rw")) {
            f.setLength(size);
        }
        long chunk = (size + PARTS - 1) / PARTS;
        Thread[] ts = new Thread[PARTS];
        for (int k = 0; k < PARTS; k++) {
            final int idx = k;
            final long start = k * chunk, end = Math.min(size, start + chunk) - 1;
            ts[k] = new Thread(() -> {
                int tries = 0;
                while (start + got[idx] <= end && err[0] == null) {
                    try (RandomAccessFile f = new RandomAccessFile(dst, "rw")) {
                        HttpURLConnection h = open(fin, start + got[idx], end);
                        if (h.getResponseCode() != 206)
                            throw new IOException("range not supported (" + h.getResponseCode() + ")");
                        f.seek(start + got[idx]);
                        try (InputStream in = h.getInputStream()) {
                            byte[] b = new byte[1 << 16];
                            for (int n; (n = in.read(b)) > 0;) {
                                f.write(b, 0, n);
                                synchronized (got) {
                                    got[idx] += n;
                                }
                            }
                        }
                    } catch (Exception e) {
                        if (++tries >= 3) {
                            synchronized (got) {
                                if (err[0] == null)
                                    err[0] = e;
                            }
                            return;
                        }
                    }
                }
            }, "owl-dl-" + k);
            if (start <= end)
                ts[k].start();
            else
                ts[k] = null;
        }
        int lastPct = -1;
        while (true) {
            boolean alive = false;
            for (Thread t : ts)
                if (t != null && t.isAlive())
                    alive = true;
            long done = 0;
            synchronized (got) {
                for (long g : got)
                    done += g;
            }
            int pct = (int) (done * 100 / size);
            if (pct != lastPct) {
                lastPct = pct;
                p.show("Downloading " + pct + "%  \u00b7  " + (done >> 20) + " of " + (size >> 20) + " MB");
            }
            if (!alive)
                break;
            Thread.sleep(250);
        }
        if (err[0] != null) {
            p.show("Downloading\u2026");
            single(url, dst, p); // ranges broke: one plain stream
            return;
        }
        if (dst.length() != size)
            throw new IOException("Download incomplete");
    }
    private static void single(String url, File dst, Progress p) throws Exception {
        HttpURLConnection h = open(url, -1, -1);
        if (h.getResponseCode() != 200)
            throw new IOException("Download failed (" + h.getResponseCode() + ")");
        long total = h.getContentLengthLong(), done = 0;
        int lastPct = -1;
        try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(dst)) {
            byte[] b = new byte[1 << 16];
            for (int n; (n = in.read(b)) > 0;) {
                out.write(b, 0, n);
                done += n;
                int pct = total > 0 ? (int) (done * 100 / total) : -1;
                if (pct != lastPct) {
                    lastPct = pct;
                    p.show(pct >= 0 ? "Downloading " + pct + "%" : "Downloading " + (done >> 20) + " MB");
                }
            }
        }
        if (total > 0 && dst.length() != total)
            throw new IOException("Download incomplete");
    }
}
