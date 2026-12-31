package dev.pocketcode.studio;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.*;

/**
 * One-time first-run wizard: Welcome → Permissions → Model → Permission mode → Star on GitHub. Built from the same
 * Ui widgets as the rest of the app. Shown until Prefs.ONBOARDED is set (by Start or Skip).
 */
final class Onboarding {
    static Onboarding showing;
    static boolean done() {
        return Prefs.bool(Prefs.ONBOARDED, false);
    }

    final MainActivity a;
    Dialog d;
    FrameLayout stage;
    LinearLayout dots;
    TextView next, back, skip;
    int page = 0;
    static final int PAGES = 5;
    Runnable refresher;
    /** The last page's optional "Daily brief at 8:00" switch (off by default); applied by Start. */
    boolean brief;

    Onboarding(MainActivity a) {
        this.a = a;
    }

    void show() {
        if (showing != null)
            return;
        showing = this;
        d = new Dialog(a, android.R.style.Theme_Black_NoTitleBar);
        LinearLayout root = a.col();
        root.setBackgroundColor(Ui.BG);
        LinearLayout top = a.row();
        top.setPadding(a.dp(18), 0, a.dp(8), 0);
        top.addView(new View(a), a.weight(0, 1));
        skip = a.label("Skip", a.ts(14), Ui.MUTED);
        a.pad(skip, 12, 8);
        a.press(skip, 0, 14, 0, this::finish);
        top.addView(skip);
        root.addView(top, a.lp(Ui.F, 48));
        stage = new FrameLayout(a);
        root.addView(stage, a.weight(Ui.F, 0));
        LinearLayout bar = a.row();
        bar.setPadding(a.dp(18), a.dp(8), a.dp(18), a.dp(18));
        back = a.label("Back", a.ts(14), Ui.NAV);
        a.pad(back, 14, 8);
        a.press(back, Ui.CONTROL, 18, 0, () -> go(page - 1));
        bar.addView(back, a.lp(Ui.W, 36));
        dots = a.row();
        dots.setGravity(Gravity.CENTER);
        bar.addView(dots, a.weight(0, 36));
        next = a.label("Continue", a.ts(14), 0xffffffff);
        next.setTypeface(Ui.medium());
        next.setGravity(Gravity.CENTER);
        a.pad(next, 18, 8);
        a.press(next, Ui.ACCENT, 18, 0, () -> {
            if (page == PAGES - 1)
                finish();
            else
                go(page + 1);
        });
        bar.addView(next, a.lp(Ui.W, 36));
        root.addView(bar, a.lp(Ui.F, Ui.W));
        // Edge-to-edge (forced on Android 15+): keep Skip below the status bar and Continue above the nav bar
        // (gesture or 3-button, side bar in landscape) and the keyboard.
        Ui.fitInsets(root, Ui.SIDE_ALL, true);
        d.setContentView(root);
        d.setCancelable(false);
        d.setOnKeyListener((x, code, ev) -> {
            if (code == KeyEvent.KEYCODE_BACK && ev.getAction() == KeyEvent.ACTION_UP) {
                if (page > 0)
                    go(page - 1);
                return true;
            }
            return code == KeyEvent.KEYCODE_BACK;
        });
        Window w = d.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Ui.BG));
        Ui.edgeToEdge(w);
        d.setOnDismissListener(x -> showing = null);
        d.show();
        w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        go(0);
    }
    void finish() {
        if (brief && page == PAGES - 1) {
            try {
                AutomationTemplates.createBrief(a, "08:00");
            } catch (Exception ignored) {
            }
        }
        Prefs.put(Prefs.ONBOARDED, true);
        showing = null;
        if (d != null && d.isShowing())
            d.dismiss();
        if (a.tab == MainActivity.HOME || a.tab == MainActivity.AGENT)
            a.render();
    }
    void refresh() {
        if (refresher != null)
            refresher.run();
    }

    void go(int p) {
        if (p < 0 || p >= PAGES)
            return;
        int dir = p >= page ? 1 : -1;
        page = p;
        stage.removeAllViews();
        refresher = null;
        View v;
        switch (p) {
            case 0:
                v = welcome();
                break;
            case 1:
                v = permissions();
                break;
            case 2:
                v = model();
                break;
            case 3:
                v = mode();
                break;
            default:
                v = end();
                break;
        }
        ScrollView sc = a.scroll(v);
        stage.addView(sc, new FrameLayout.LayoutParams(Ui.F, Ui.F));
        a.enter(sc, 28 * dir, 0, 260);
        back.setVisibility(p == 0 ? View.INVISIBLE : View.VISIBLE);
        skip.setVisibility(p == PAGES - 1 ? View.INVISIBLE : View.VISIBLE);
        next.setText(p == PAGES - 1 ? "Start" : "Continue");
        dots.removeAllViews();
        for (int i = 0; i < PAGES; i++) {
            View dot = new View(a);
            dot.setBackground(a.bg(i == p ? Ui.TEXT : 0xff3a3a3e, 4, 0));
            LinearLayout.LayoutParams lp = a.margin(i == p ? 18 : 6, 6, 3, 0, 3, 0);
            dots.addView(dot, lp);
        }
    }

    // ------------------------------------------------------------------ pages
    LinearLayout pageBox() {
        LinearLayout c = a.col();
        c.setPadding(a.dp(24), a.dp(18), a.dp(24), a.dp(24));
        return c;
    }
    void heading(LinearLayout c, String title, String sub) {
        TextView t = a.label(title, a.ts(22), Ui.TEXT);
        t.setTypeface(Ui.medium());
        t.setLetterSpacing(-.02f);
        c.addView(t);
        if (sub != null) {
            TextView s = a.label(sub, a.ts(14), Ui.MUTED);
            s.setLineSpacing(a.dp(2), 1);
            c.addView(s, a.margin(Ui.F, Ui.W, 0, 8, 0, 0));
        }
        a.gap(c, 20);
    }
    View feature(String icon, String title, String desc) {
        LinearLayout r = a.row();
        r.setGravity(Gravity.TOP);
        r.setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12));
        View ic = icon.equals("logo") ? a.logo(18) : a.icon(icon, Ui.NAV, 18);
        ic.setBackground(a.bg(Ui.CONTROL, 10, Ui.LINE));
        r.addView(ic, a.lp(36, 36));
        a.gap(r, 14);
        LinearLayout t = a.col();
        t.addView(a.label(title, a.ts(14), Ui.TEXT));
        TextView ds = a.label(desc, a.ts(12.5f), Ui.MUTED);
        ds.setLineSpacing(a.dp(1.5f), 1);
        t.addView(ds, a.margin(Ui.F, Ui.W, 0, 3, 0, 0));
        r.addView(t, a.weight(0, Ui.W));
        return r;
    }
    View welcome() {
        LinearLayout c = pageBox();
        a.gap(c, 28);
        View logo = a.logo(56);
        c.addView(logo, a.lp(72, 72));
        logo.setScaleX(.7f);
        logo.setScaleY(.7f);
        logo.setAlpha(0f);
        logo.animate().scaleX(1).scaleY(1).alpha(1).setDuration(520).setInterpolator(a.ease).start();
        a.gap(c, 26);
        heading(c, "Welcome to Owlbit", "A coding agent that runs right on your phone: the OpenCode engine in a "
                + "clean, mobile-first workspace.");
        LinearLayout card = a.card();
        card.addView(feature("checklist", "Plan, build, review", "The agent plans, edits your project and shows every change "
                + "for review."));
        a.divider(card);
        card.addView(feature("logo", "Co mode", "/co starts a team of co-workers that split the task and a verifier that "
                + "checks it. Watch them work live."));
        a.divider(card);
        card.addView(feature("phone", "On this phone", "Projects stay on your device. Pick any model and provider."));
        c.addView(card, a.lp(Ui.F, Ui.W));
        return c;
    }

    // ---- permissions
    static final class Perm {
        String title, desc;
        java.util.function.BooleanSupplier granted;
        Runnable grant;
        boolean optional;
    }
    java.util.List<Perm> perms() {
        java.util.List<Perm> out = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            Perm n = new Perm();
            n.title = "Notifications";
            n.desc = "Know when the agent finishes or needs your approval, and see live progress while it works.";
            n.granted = () -> a.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
            n.grant = () -> {
                if (a.shouldShowRequestPermissionRationale("android.permission.POST_NOTIFICATIONS")
                        || !a.prefs.getBoolean("ag.askedNotify", false)) {
                    a.prefs.edit().putBoolean("ag.askedNotify", true).apply();
                    a.requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, 41);
                } else
                    open(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, a.getPackageName()));
            };
            out.add(n);
        }
        Perm b = new Perm();
        b.title = "Run in the background";
        b.desc = "Lets responses and Co mode runs keep going when you leave the app (no battery optimization).";
        b.granted = () -> ((PowerManager) a.getSystemService(android.content.Context.POWER_SERVICE))
                                  .isIgnoringBatteryOptimizations(a.getPackageName());
        b.grant = () -> open(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                     .setData(Uri.parse("package:" + a.getPackageName())));
        out.add(b);
        if (Build.VERSION.SDK_INT >= 31) {
            Perm al = new Perm();
            al.title = "Alarms & reminders";
            al.desc = "Lets automations start exactly on time (a daily brief at 8:00 runs at 8:00, not up to an hour later).";
            al.granted = () -> AutomationReceiver.exactAllowed(a);
            al.grant = () -> AutomationReceiver.openExactSettings(a);
            out.add(al);
        }
        Perm f = new Perm();
        f.title = "Files on this phone";
        f.desc = "Optional. Lets the agent read and edit files in your phone's shared storage (/sdcard) when you ask it to.";
        f.optional = true;
        f.granted = Environment::isExternalStorageManager;
        f.grant = () -> {
            if (!open(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                                 .setData(Uri.parse("package:" + a.getPackageName()))))
                open(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        };
        out.add(f);
        return out;
    }
    boolean open(Intent i) {
        try {
            a.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
    View permissions() {
        LinearLayout c = pageBox();
        heading(c, "Permissions", "Grant what you want now. You can skip any of them and change them later in Android "
                + "settings.");
        LinearLayout card = a.card();
        java.util.List<Perm> list = perms();
        java.util.List<Runnable> updates = new java.util.ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            Perm p = list.get(i);
            if (i > 0)
                a.divider(card);
            FrameLayout slot = new FrameLayout(a);
            LinearLayout row = a.settingRow(p.title, p.desc, slot);
            card.addView(row);
            boolean[] was = {false};
            boolean[] first = {true};
            Runnable upd = () -> {
                boolean ok = p.granted.getAsBoolean();
                if (!first[0] && ok == was[0])
                    return;
                slot.removeAllViews();
                if (ok) {
                    LinearLayout g = a.row();
                    Tick tick = new Tick(a, !first[0]);
                    g.addView(tick, a.lp(20, 20));
                    a.gap(g, 6);
                    g.addView(a.label("Granted", a.ts(13.5f), Ui.GREEN));
                    slot.addView(g);
                    if (!first[0])
                        a.enter(g, 0, 4, 220);
                } else
                    slot.addView(a.chip("Grant", p.grant));
                was[0] = ok;
                first[0] = false;
            };
            upd.run();
            updates.add(upd);
        }
        c.addView(card, a.lp(Ui.F, Ui.W));
        TextView note = a.label("The microphone is asked for the first time you use voice input or a call.",
                a.ts(12.5f), Ui.DIM);
        note.setLineSpacing(a.dp(2), 1);
        c.addView(note, a.margin(Ui.F, Ui.W, 4, 14, 4, 0));
        refresher = () -> {
            for (Runnable r : updates) r.run();
        };
        return c;
    }
    /** Green circle with a check mark that draws itself in. */
    static final class Tick extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float t;
        Tick(android.content.Context c, boolean animate) {
            super(c);
            t = animate ? 0 : 1;
            if (animate) {
                ValueAnimator va = ValueAnimator.ofFloat(0, 1).setDuration(480);
                va.setInterpolator(new android.view.animation.PathInterpolator(.16f, 1f, .3f, 1f));
                va.addUpdateListener(x -> {
                    t = (float) x.getAnimatedValue();
                    invalidate();
                });
                va.start();
            }
        }
        @Override
        protected void onDraw(Canvas c) {
            float s = Math.min(getWidth(), getHeight()), cx = getWidth() / 2f, cy = getHeight() / 2f;
            float sc = Math.min(1f, t * 1.6f);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x3381c995);
            c.drawCircle(cx, cy, s / 2f * (0.7f + 0.3f * sc), p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(s * .11f);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setColor(Ui.GREEN);
            Path path = new Path();
            float x0 = cx - s * .22f, y0 = cy + s * .02f, x1 = cx - s * .06f, y1 = cy + s * .18f, x2 = cx + s * .24f,
                  y2 = cy - s * .16f;
            path.moveTo(x0, y0);
            path.lineTo(x1, y1);
            path.lineTo(x2, y2);
            PathMeasure pm = new PathMeasure(path, false);
            Path seg = new Path();
            float k = Math.max(0, Math.min(1, (t - .15f) / .85f));
            pm.getSegment(0, pm.getLength() * k, seg, true);
            c.drawPath(seg, p);
        }
    }

    // ---- model
    View model() {
        LinearLayout c = pageBox();
        heading(c, "Choose your model", "The default model for new conversations. Tap to pick a model and its thinking "
                + "level. Free models work without an account.");
        LinearLayout card = a.card();
        LinearLayout r = a.row();
        r.setPadding(a.dp(14), a.dp(14), a.dp(12), a.dp(14));
        View ic = a.logo(18);
        ic.setBackground(a.bg(Ui.CONTROL, 10, Ui.LINE));
        r.addView(ic, a.lp(36, 36));
        a.gap(r, 14);
        LinearLayout t = a.col();
        TextView name = a.label("", a.ts(14), Ui.TEXT);
        TextView sub = a.label("", a.ts(12.5f), Ui.MUTED);
        t.addView(name);
        t.addView(sub, a.margin(Ui.F, Ui.W, 0, 3, 0, 0));
        r.addView(t, a.weight(0, Ui.W));
        TextView change = a.chip("Change", () -> a.modelSheet());
        r.addView(change);
        card.addView(r);
        a.press(card, 0, 12, 0, () -> a.modelSheet());
        c.addView(card, a.lp(Ui.F, Ui.W));
        TextView more = a.label("Manage providers and API keys", a.ts(13.5f), Ui.LINK);
        a.pad(more, 4, 10);
        more.setOnClickListener(v -> {
            a.whenModels(a::modelSheet);
        });
        c.addView(more, a.margin(Ui.W, Ui.W, 0, 10, 0, 0));
        Runnable upd = () -> {
            boolean ready = a.engine != null && !a.engine.catalog.all.isEmpty();
            name.setText(a.modelName());
            String lv = MainActivity.effortLabel(a.currentEffort());
            sub.setText(!ready ? "Loading models…" : a.providerName() + (lv.isEmpty() ? "" : " · Thinking: " + lv));
            change.setAlpha(ready ? 1f : .5f);
        };
        upd.run();
        refresher = upd;
        // The catalog loads in the background on first launch; refresh until it is ready.
        Runnable[] poll = new Runnable[1];
        poll[0] = () -> {
            if (page != 2 || showing != this)
                return;
            upd.run();
            if (a.engine == null || a.engine.catalog.all.isEmpty())
                stage.postDelayed(poll[0], 1000);
        };
        stage.postDelayed(poll[0], 1000);
        return c;
    }

    // ---- permission mode
    View mode() {
        LinearLayout c = pageBox();
        heading(c, "How should the agent act?", null);
        String cur = Prefs.preset();
        String[][] opts = {{"review", "Review", "Asks before running commands, browsing the web or touching files outside "
                + "the project. Recommended."},
                {"yolo", "Yolo", "Runs everything without asking: commands, web and the full file system. Fastest, "
                        + "for when you trust the task."}};
        java.util.List<LinearLayout> cards = new java.util.ArrayList<>();
        java.util.List<View> radios = new java.util.ArrayList<>();
        for (String[] o : opts) {
            LinearLayout card = a.row();
            card.setGravity(Gravity.TOP);
            card.setPadding(a.dp(14), a.dp(14), a.dp(14), a.dp(14));
            View radio = new View(a);
            card.addView(radio, a.margin(18, 18, 0, 1, 0, 0));
            a.gap(card, 12);
            LinearLayout t = a.col();
            t.addView(a.label(o[1], a.ts(14), Ui.TEXT));
            TextView ds = a.label(o[2], a.ts(12.5f), Ui.MUTED);
            ds.setLineSpacing(a.dp(1.5f), 1);
            t.addView(ds, a.margin(Ui.F, Ui.W, 0, 4, 0, 0));
            card.addView(t, a.weight(0, Ui.W));
            cards.add(card);
            radios.add(radio);
            c.addView(card, a.margin(Ui.F, Ui.W, 0, 0, 0, 10));
        }
        java.util.function.IntConsumer select = i -> {
            for (int j = 0; j < cards.size(); j++) {
                boolean on = j == i;
                cards.get(j).setBackground(a.bg(on ? Ui.SEL_BG : Ui.BG, 14, on ? Ui.ACCENT : Ui.LINE));
                android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
                g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                g.setColor(on ? Ui.ACCENT : 0);
                g.setStroke(a.dp(on ? 5 : 1.5f), on ? 0xffdbe7ff : 0xff5a5b61);
                radios.get(j).setBackground(g);
            }
        };
        for (int i = 0; i < cards.size(); i++) {
            int idx = i;
            cards.get(i).setOnClickListener(v -> {
                Prefs.put(Prefs.PRESET, opts[idx][0]);
                select.accept(idx);
            });
        }
        select.accept("yolo".equals(cur) ? 1 : 0);
        if (!"yolo".equals(cur) && !"review".equals(cur))
            Prefs.put(Prefs.PRESET, "review");
        TextView note = a.label("You can change this later in Settings › Permissions, or per conversation.", a.ts(12.5f),
                Ui.DIM);
        c.addView(note, a.margin(Ui.F, Ui.W, 4, 6, 4, 0));
        // what a message typed while the agent works does
        a.gap(c, 22);
        c.addView(a.label("Messages sent while it works", a.ts(14), Ui.TEXT));
        String q = Prefs.str(Prefs.QUEUE, "steer");
        TextView qd = a.label("", a.ts(12.5f), Ui.MUTED);
        String[] qs = {"The agent reads it in the running turn. Recommended.", "Waits and is sent after the turn finishes.",
                "Stops the turn and sends it right away."};
        int qi = "now".equals(q) ? 2 : "queue".equals(q) ? 1 : 0;
        qd.setText(qs[qi]);
        c.addView(a.segmented(new String[] {"Steer", "Queue", "Stop & Send"}, qi, i -> {
            Prefs.put(Prefs.QUEUE, i == 2 ? "now" : i == 1 ? "queue" : "steer");
            qd.setText(qs[i]);
        }), a.margin(Ui.W, Ui.W, 0, 10, 0, 0));
        c.addView(qd, a.margin(Ui.F, Ui.W, 4, 8, 4, 0));
        return c;
    }

    // ---- end
    View end() {
        LinearLayout c = pageBox();
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        a.gap(c, 40);
        View logo = a.logo(64);
        c.addView(logo, a.lp(80, 80));
        logo.setRotation(-90);
        logo.setAlpha(0);
        logo.animate().rotation(0).alpha(1).setDuration(700).setInterpolator(a.ease).start();
        a.gap(c, 26);
        TextView t = a.label("You're all set", a.ts(22), Ui.TEXT);
        t.setTypeface(Ui.medium());
        t.setGravity(Gravity.CENTER);
        c.addView(t);
        TextView s = a.label("Enjoying Owlbit? Star it on GitHub, it helps a lot.", a.ts(14), Ui.MUTED);
        s.setGravity(Gravity.CENTER);
        s.setLineSpacing(a.dp(3), 1);
        c.addView(s, a.margin(Ui.F, Ui.W, 8, 10, 8, 0));
        a.gap(c, 24);
        LinearLayout star = a.row();
        star.setPadding(a.dp(16), 0, a.dp(18), 0);
        star.addView(new StarIcon(a), a.lp(18, 18));
        a.gap(star, 8);
        star.addView(a.label("Star on GitHub", a.ts(14), Ui.TEXT));
        a.press(star, Ui.CONTROL, 20, Ui.STRONG_LINE, () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(Prefs.STAR_URL))));
        LinearLayout.LayoutParams sp = a.lp(Ui.W, 40);
        sp.gravity = Gravity.CENTER_HORIZONTAL;
        c.addView(star, sp);
        // optional: a morning brief automation, made when Start is tapped
        a.gap(c, 32);
        LinearLayout card = a.card();
        card.addView(a.settingRow("Daily brief at 8:00", "A short morning summary of notifications, plans and watches. "
                + "Change or remove it in Automations.", a.toggle(brief, on -> brief = on)));
        c.addView(card, a.lp(Ui.F, Ui.W));
        return c;
    }
    static final class StarIcon extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        StarIcon(android.content.Context c) {
            super(c);
        }
        @Override
        protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, R = Math.min(cx, cy) * .95f, r = R * .45f;
            Path path = new Path();
            for (int i = 0; i < 10; i++) {
                double ang = -Math.PI / 2 + i * Math.PI / 5;
                float rad = i % 2 == 0 ? R : r;
                float x = cx + (float) Math.cos(ang) * rad, y = cy + (float) Math.sin(ang) * rad;
                if (i == 0)
                    path.moveTo(x, y);
                else
                    path.lineTo(x, y);
            }
            path.close();
            p.setColor(Ui.YELLOW);
            p.setStyle(Paint.Style.FILL);
            c.drawPath(path, p);
        }
    }
}
