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
 * Built-in updater (owner, 2026-12-31 17:28): on every app open (at most every 30 min) it reads the latest release of
 * the public repo; a newer version shows its changelog with Update / Later / Skip. Update downloads the APK for this
 * phone's ABI and installs it with PackageInstaller (same signing key, data kept). After an update, the first open
 * shows "What's new" once.
 */
final class Updater {
    static final String API = "https://api.github.com/repos/ash-iir/owlbit/releases";
    private static final String LAST_CHECK = "update.lastCheck", SKIP = "update.skip", SEEN = "update.seenVersion";
    private static final String ACTION = "app.owlbit.UPDATE_STATUS";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean checking, downloading;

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
            new Thread(() -> {
                try {
                    JSONObject r = get(API + "/tags/v" + now);
                    String body = r.optString("body", "");
                    if (!body.trim().isEmpty())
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
        if (!manual && System.currentTimeMillis() - last < 30 * 60_000L)
            return;
        if (checking || downloading)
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
                MAIN.post(() -> offer(a, tag.replaceFirst("^[vV]", ""), r.optString("body", ""), apk));
            } catch (Exception e) {
                if (manual)
                    MAIN.post(() -> a.alert("Couldn\u2019t check for updates", String.valueOf(e.getMessage())));
            } finally {
                checking = false;
            }
        }, "owl-update").start();
    }

    /** The release asset for this phone: x86_64 on emulators/Chromebooks, arm64 otherwise. */
    private static String asset(JSONObject r) {
        boolean x86 = Build.SUPPORTED_ABIS.length > 0 && Build.SUPPORTED_ABIS[0].startsWith("x86");
        JSONArray as = r.optJSONArray("assets");
        String fallback = "";
        for (int i = 0; as != null && i < as.length(); i++) {
            JSONObject x = as.optJSONObject(i);
            String n = x == null ? "" : x.optString("name").toLowerCase(java.util.Locale.ROOT);
            if (!n.endsWith(".apk"))
                continue;
            if (n.contains(x86 ? "x86_64" : "arm64"))
                return x.optString("browser_download_url");
            if (fallback.isEmpty())
                fallback = x.optString("browser_download_url");
        }
        return fallback;
    }

    private static void whatsNew(MainActivity a, String version, String body) {
        Ui.Page pg = a.page("What\u2019s new", "Owlbit " + version);
        TextView t = a.label("", a.sp(14.5f), Ui.TEXT);
        t.setText(a.markdown(body));
        t.setLineSpacing(0, 1.15f);
        pg.content.addView(t, a.lp(Ui.F, Ui.W));
        a.gap(pg.content, 20);
        LinearLayout bar = a.row();
        a.spacer(bar);
        bar.addView(a.primary("Got it", pg.dialog::dismiss));
        pg.content.addView(bar, a.lp(Ui.F, Ui.W));
        pg.dialog.show();
    }

    private static void offer(MainActivity a, String version, String body, String apk) {
        if (a.isFinishing() || a.isDestroyed())
            return;
        Ui.Page pg = a.page("Update available", "Owlbit " + version + "  \u00b7  you have " + current(a));
        TextView t = a.label("", a.sp(14.5f), Ui.TEXT);
        t.setText(a.markdown(body.trim().isEmpty() ? "Bug fixes and improvements." : body));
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
        go[0] = a.primary("Update", () -> {
            if (apk.isEmpty()) {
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
            download(a, apk, status, () -> {
                go[0].setEnabled(true);
                go[0].setAlpha(1f);
            });
        });
        bar.addView(go[0]);
        pg.content.addView(bar, a.lp(Ui.F, Ui.W));
        pg.dialog.show();
    }

    /** Streams the APK into a PackageInstaller session (progress on {@code status}), then asks Android to install. */
    private static void download(MainActivity a, String url, TextView status, Runnable failed) {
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
                HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
                h.setInstanceFollowRedirects(true);
                h.setConnectTimeout(15_000);
                h.setReadTimeout(30_000);
                h.setRequestProperty("User-Agent", "Owlbit-updater");
                if (h.getResponseCode() != 200)
                    throw new IOException("Download failed (" + h.getResponseCode() + ")");
                long total = h.getContentLengthLong(), done = 0;
                int lastPct = -1;
                try (InputStream in = h.getInputStream(); OutputStream out = s.openWrite("owlbit.apk", 0, total)) {
                    byte[] b = new byte[1 << 16];
                    for (int n; (n = in.read(b)) > 0;) {
                        out.write(b, 0, n);
                        done += n;
                        int pct = total > 0 ? (int) (done * 100 / total) : -1;
                        if (pct != lastPct) {
                            lastPct = pct;
                            long mb = done >> 20;
                            String txt = pct >= 0 ? "Downloading " + pct + "%" : "Downloading " + mb + " MB";
                            MAIN.post(() -> status.setText(txt));
                        }
                    }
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
                            String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                            MAIN.post(() -> {
                                status.setText("Install didn\u2019t finish" + (msg == null ? "." : ": " + msg));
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
}
