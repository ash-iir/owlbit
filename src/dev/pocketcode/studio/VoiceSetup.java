package dev.pocketcode.studio;

import android.app.Dialog;
import android.content.pm.PackageManager;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * First voice use (call or mic): Welcome → Microphone → Languages (+ detect) → Reply voice → Download, then the call or
 * dictation starts. Same look as the first-run wizard. Shown until Prefs "voice.setup" is set.
 */
final class VoiceSetup {
    static VoiceSetup showing;
    static boolean done() { return Prefs.bool("voice.setup", false); }

    final MainActivity a;
    final boolean dictate;
    Dialog d;
    FrameLayout stage;
    LinearLayout dots;
    TextView next, back, skip;
    int page = 0;
    static final int PAGES = 5;
    Runnable refresher;
    final Set<String> packs = new LinkedHashSet<>();
    boolean auto, neural = true;
    String voice = Prefs.str("voice.style", "F1");
    final VoicePacks vp;

    VoiceSetup(MainActivity a, boolean dictate) {
        this.a = a;
        this.dictate = dictate;
        vp = a.voicePacks();
        packs.addAll(vp.installedIds());
        if (packs.isEmpty()) {
            String l = Locale.getDefault().getLanguage();
            for (VoicePacks.Pack p : VoicePacks.PACKS)
                for (String c : VoicePacks.langsOf(p.id))
                    if (c.equals(l) && packs.isEmpty()) packs.add(p.id);
            if (!"en".equals(l)) packs.add("en-es-it-pt");
        }
        auto = Prefs.bool("voice.auto", packs.size() > 1);
    }

    void show() {
        if (showing != null) return;
        showing = this;
        d = new Dialog(a, android.R.style.Theme_Black_NoTitleBar);
        LinearLayout root = a.col();
        root.setBackgroundColor(Ui.BG);
        LinearLayout top = a.row();
        top.setPadding(a.dp(18), 0, a.dp(8), 0);
        top.addView(new View(a), a.weight(0, 1));
        skip = a.label("Close", a.ts(14), Ui.MUTED);
        a.pad(skip, 12, 8);
        a.press(skip, 0, 14, 0, this::close);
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
        a.press(next, Ui.ACCENT, 18, 0, this::onNext);
        bar.addView(next, a.lp(Ui.W, 36));
        root.addView(bar, a.lp(Ui.F, Ui.W));
        Ui.fitInsets(root, Ui.SIDE_ALL, true);
        d.setContentView(root);
        d.setCancelable(false);
        d.setOnKeyListener((x, code, ev) -> {
            if (code == KeyEvent.KEYCODE_BACK && ev.getAction() == KeyEvent.ACTION_UP) {
                if (page > 0) go(page - 1); else close();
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
    void close() {
        stopPreview();
        showing = null;
        if (d != null && d.isShowing()) d.dismiss();
    }
    void refresh() { if (refresher != null) refresher.run(); }

    boolean micOk() {
        return a.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }
    boolean ready() {
        for (String id : packs) if (!vp.installed(id)) return false;
        return !packs.isEmpty() && (!auto || vp.lid().isFile());
    }

    void onNext() {
        if (page == 1 && !micOk()) { a.tip("Allow the microphone to talk to Owlbit"); return; }
        if (page == 2 && packs.isEmpty()) { a.tip("Choose at least one language"); return; }
        if (page == 2) startPackDownloads(); // keep downloading while the voice is chosen
        if (page == PAGES - 1) {
            if (!ready()) { a.tip("Still downloading…"); return; }
            Prefs.put("voice.setup", true);
            close();
            VoiceCall.start(a, dictate);
            return;
        }
        go(page + 1);
    }

    void changed() { a.runOnUiThread(this::refresh); }
    void startPackDownloads() {
        Prefs.put("voice.auto", auto && packs.size() > 1);
        vp.download(new ArrayList<>(packs), this::changed);
        if (auto && packs.size() > 1 && !vp.lid().isFile())
            new Thread(() -> { try { vp.ensureBase(); } catch (Exception ignored) {} changed(); }, "voice-lid").start();
    }
    SuperTts.Speaker preview;
    void stopPreview() { if (preview != null) { preview.stop(); preview = null; } }
    void poll() {
        stage.postDelayed(new Runnable() {
            final int forPage = page;
            @Override public void run() {
                if (showing != VoiceSetup.this || page != forPage) return;
                refresh();
                stage.postDelayed(this, 500);
            }
        }, 500);
    }

    void go(int p) {
        if (p < 0 || p >= PAGES) return;
        stopPreview();
        int dir = p >= page ? 1 : -1;
        page = p;
        stage.removeAllViews();
        refresher = null;
        View v = p == 0 ? welcome() : p == 1 ? mic() : p == 2 ? languages() : p == 3 ? replyVoice() : download();
        ScrollView sc = a.scroll(v);
        stage.addView(sc, new FrameLayout.LayoutParams(Ui.F, Ui.F));
        a.enter(sc, 28 * dir, 0, 260);
        back.setVisibility(p == 0 ? View.INVISIBLE : View.VISIBLE);
        next.setText(p == PAGES - 1 ? (dictate ? "Start talking" : "Start call") : "Continue");
        dots.removeAllViews();
        for (int i = 0; i < PAGES; i++) {
            View dot = new View(a);
            dot.setBackground(a.bg(i == p ? Ui.TEXT : 0xff3a3a3e, 4, 0));
            dots.addView(dot, a.margin(i == p ? 18 : 6, 6, 3, 0, 3, 0));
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
        c.addView(a.experimentalTitle(t)); // voice isn't stable yet (owner 21:08)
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
        a.gap(c, 24);
        View logo = a.logo(56);
        c.addView(logo, a.lp(72, 72));
        logo.setScaleX(.7f);
        logo.setScaleY(.7f);
        logo.setAlpha(0f);
        logo.animate().scaleX(1).scaleY(1).alpha(1).setDuration(520).setInterpolator(a.ease).start();
        a.gap(c, 24);
        heading(c, dictate ? "Talk instead of typing" : "Talk with Owlbit",
                "A minute of setup, once. Everything you say is understood right on your phone.");
        LinearLayout card = a.card();
        card.addView(feature("mic", "Hears you on the phone", "Your speech turns into text offline. Only the "
                + "words go to your model, never the audio."));
        a.divider(card);
        card.addView(feature("call", "Calls in the message box", "Tap the phone icon and just talk. When you pause, "
                + "your words are sent; talk over the reply to interrupt it."));
        a.divider(card);
        card.addView(feature("spark", "Answers with a human voice", "Supertonic 3, a neural voice in 31 languages, "
                + "also runs on your phone."));
        c.addView(card, a.lp(Ui.F, Ui.W));
        return c;
    }

    View mic() {
        LinearLayout c = pageBox();
        heading(c, "Microphone", "Owlbit needs the microphone while a call or voice input is on. It's never used "
                + "in the background.");
        LinearLayout card = a.card();
        FrameLayout slot = new FrameLayout(a);
        card.addView(a.settingRow("Microphone", "Used only while you talk to Owlbit.", slot));
        c.addView(card, a.lp(Ui.F, Ui.W));
        boolean[] first = {true}, was = {false};
        refresher = () -> {
            boolean ok = micOk();
            if (!first[0] && ok == was[0]) return;
            slot.removeAllViews();
            if (ok) {
                LinearLayout g = a.row();
                g.addView(new Onboarding.Tick(a, !first[0]), a.lp(20, 20));
                a.gap(g, 6);
                g.addView(a.label("Allowed", a.ts(13.5f), Ui.GREEN));
                slot.addView(g);
            } else
                slot.addView(a.chip("Allow", () -> a.requestPermissions(
                        new String[] {android.Manifest.permission.RECORD_AUDIO}, 42)));
            was[0] = ok;
            first[0] = false;
        };
        refresher.run();
        return c;
    }

    View languages() {
        LinearLayout c = pageBox();
        heading(c, "Your languages", "Pick the languages you'll speak. Each pack is about 30 MB and works offline.");
        LinearLayout card = a.card();
        TextView total = a.label("", a.ts(12.5f), Ui.MUTED);
        View[] autoRowRef = new View[1];
        Runnable sum = () -> {
            long mb = 0;
            for (String id : packs) if (!vp.installed(id)) mb += sizeOf(id);
            total.setText(packs.isEmpty() ? "Nothing chosen yet" : packs.size() + (packs.size() == 1 ? " pack" : " packs")
                    + (mb > 0 ? " · " + (mb / 1048576) + " MB to download" : " · already downloaded"));
        };
        for (VoicePacks.Pack p : VoicePacks.PACKS) {
            LinearLayout r = a.row();
            r.setPadding(a.dp(14), a.dp(11), a.dp(12), a.dp(11));
            r.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout t = a.col();
            t.addView(a.label(p.label, a.ts(14), Ui.TEXT));
            t.addView(a.label(vp.installed(p.id) ? "Downloaded" : (p.size / 1048576) + " MB", a.ts(12),
                    vp.installed(p.id) ? Ui.GREEN : Ui.MUTED));
            r.addView(t, a.weight(0, Ui.W));
            View box = new View(a);
            r.addView(box, a.lp(22, 22));
            Runnable paint = () -> box.setBackground(packs.contains(p.id)
                    ? a.bg(Ui.ACCENT, 11, 0) : a.bg(0, 11, 0xff4a4a50));
            paint.run();
            a.press(r, 0, 0, 0, () -> {
                if (packs.contains(p.id)) packs.remove(p.id); else packs.add(p.id);
                paint.run();
                if (packs.size() > 1 && !Prefs.has("voice.auto")) auto = true;
                sum.run();
                if (autoRowRef[0] != null) autoRowRef[0].setAlpha(packs.size() > 1 ? 1f : .45f);
            });
            card.addView(r);
            a.divider(card);
        }
        c.addView(total, a.margin(Ui.F, Ui.W, 4, 0, 4, 10));
        LinearLayout ac = a.card();
        View autoRow = a.settingRow("Detect the language", "Speak any of your languages; Owlbit picks the right one "
                + "each time (4 MB detector).", a.toggle(auto, on -> auto = on));
        autoRowRef[0] = autoRow;
        autoRow.setAlpha(packs.size() > 1 ? 1f : .45f);
        ac.addView(autoRow);
        c.addView(ac, a.margin(Ui.F, Ui.W, 0, 0, 0, 14));
        c.addView(card, a.lp(Ui.F, Ui.W));
        sum.run();
        return c;
    }
    static long sizeOf(String id) {
        for (VoicePacks.Pack p : VoicePacks.PACKS) if (p.id.equals(id)) return p.size;
        return 0;
    }

    View replyVoice() {
        LinearLayout c = pageBox();
        heading(c, "Reply voice", "How Owlbit sounds when it answers in a call.");
        java.io.File fd = a.getFilesDir();
        List<Runnable> paints = new ArrayList<>();
        LinearLayout opts = a.col();
        // Neural option with its own download
        LinearLayout nr = a.col();
        nr.setPadding(a.dp(14), a.dp(13), a.dp(14), a.dp(13));
        LinearLayout ntop = a.row();
        ntop.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout nt = a.col();
        nt.addView(a.label("Neural voice  · Recommended", a.ts(14.5f), Ui.TEXT));
        TextView nds = a.label("Supertonic 3 · natural, 31 languages, on your phone", a.ts(12.5f), Ui.MUTED);
        nt.addView(nds, a.margin(Ui.F, Ui.W, 0, 3, 0, 0));
        ntop.addView(nt, a.weight(0, Ui.W));
        TextView dl = a.label("", a.ts(12.5f), Ui.ACCENT);
        dl.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
        ntop.addView(dl);
        nr.addView(ntop);
        ProgressBar nbar = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        nbar.setMax(1000);
        nbar.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
        nbar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff26262b));
        nr.addView(nbar, a.margin(Ui.F, 6, 0, 10, 0, 0));
        Runnable npaint = () -> nr.setBackground(a.bg(neural ? 0xff15213a : 0xff131317, 16, neural ? Ui.ACCENT : Ui.LINE));
        paints.add(npaint);
        a.press(nr, 0, 16, 0, () -> { neural = true; for (Runnable pr : paints) pr.run(); });
        opts.addView(nr, a.margin(Ui.F, Ui.W, 0, 0, 0, 10));
        // Phone voice option
        LinearLayout pr0 = a.col();
        pr0.setPadding(a.dp(14), a.dp(13), a.dp(14), a.dp(13));
        pr0.addView(a.label("Phone's voice", a.ts(14.5f), Ui.TEXT));
        pr0.addView(a.label("Android text-to-speech · no download, sounds robotic", a.ts(12.5f), Ui.MUTED),
                a.margin(Ui.F, Ui.W, 0, 3, 0, 0));
        Runnable ppaint = () -> pr0.setBackground(a.bg(!neural ? 0xff15213a : 0xff131317, 16, !neural ? Ui.ACCENT : Ui.LINE));
        paints.add(ppaint);
        a.press(pr0, 0, 16, 0, () -> { neural = false; stopPreview(); for (Runnable pr : paints) pr.run(); });
        opts.addView(pr0, a.margin(Ui.F, Ui.W, 0, 0, 0, 10));
        c.addView(opts, a.lp(Ui.F, Ui.W));
        // Voices: listen once downloaded
        TextView vt = a.label("Voice", a.ts(15), Ui.TEXT);
        vt.setTypeface(Ui.medium());
        c.addView(vt, a.margin(Ui.F, Ui.W, 4, 14, 0, 4));
        TextView vhint = a.label("", a.ts(12.5f), Ui.MUTED);
        c.addView(vhint, a.margin(Ui.F, Ui.W, 4, 0, 4, 10));
        String[] ids = {"F1", "F2", "F3", "F4", "F5", "M1", "M2", "M3", "M4", "M5"};
        LinearLayout grid = a.col();
        List<Runnable> chips = new ArrayList<>();
        String[] playing = {""};
        for (int row = 0; row < 2; row++) {
            LinearLayout line = a.row();
            for (int k = 0; k < 5; k++) {
                String id = ids[row * 5 + k];
                LinearLayout chip = a.row();
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(0, a.dp(9), 0, a.dp(9));
                View play = a.icon("play", Ui.MUTED, 14);
                chip.addView(play, a.lp(14, 14));
                a.gap(chip, 3);
                chip.addView(a.label((id.startsWith("F") ? "F" : "M") + id.substring(1), a.ts(13), Ui.TEXT));
                Runnable paint = () -> {
                    boolean on = id.equals(voice);
                    chip.setBackground(a.bg(on ? 0xff15213a : 0xff131317, 14, on ? Ui.ACCENT : Ui.LINE));
                    play.setAlpha(id.equals(playing[0]) ? 1f : .6f);
                };
                chips.add(paint);
                a.press(chip, 0, 14, 0, () -> {
                    voice = id;
                    neural = true;
                    for (Runnable pr : paints) pr.run();
                    for (Runnable pr : chips) pr.run();
                    if (!SuperTts.installed(fd)) { a.tip("Download the neural voice to listen"); return; }
                    stopPreview();
                    playing[0] = id;
                    vhint.setText("Loading the voice…");
                    new Thread(() -> {
                        try {
                            SuperTts t = SuperTts.get(fd);
                            t.useVoice(id);
                            SuperTts.Speaker sp = new SuperTts.Speaker(t);
                            a.runOnUiThread(() -> {
                                if (!id.equals(voice) || showing != this) return;
                                preview = sp;
                                vhint.setText("Playing " + (id.startsWith("F") ? "Female " : "Male ") + id.substring(1) + "…");
                                sp.speak("Hi, I'm Owlbit. Ask me anything, and I'll get it done for you.", "en", 1.05f,
                                        () -> a.runOnUiThread(() -> { if (preview == sp) { preview = null; playing[0] = ""; refresh(); } }));
                            });
                        } catch (Throwable e) {
                            a.runOnUiThread(() -> vhint.setText("Couldn't play: " + e.getMessage()));
                        }
                    }, "voice-preview").start();
                });
                LinearLayout.LayoutParams lp = a.weight(0, Ui.W);
                lp.setMargins(k == 0 ? 0 : a.dp(6), 0, 0, a.dp(6));
                line.addView(chip, lp);
            }
            grid.addView(line, a.lp(Ui.F, Ui.W));
        }
        c.addView(grid, a.lp(Ui.F, Ui.W));
        refresher = () -> {
            boolean inst = SuperTts.installed(fd);
            String st = vp.ttsState;
            if (inst) {
                dl.setText("Ready");
                dl.setTextColor(Ui.GREEN);
                dl.setBackground(null);
                dl.setOnClickListener(null);
                nbar.setVisibility(View.GONE);
                nds.setText("Supertonic 3 · downloaded · 31 languages");
            } else if ("downloading".equals(st)) {
                int pc = (int) (vp.ttsProgress() * 100);
                dl.setText(pc + "%");
                dl.setTextColor(Ui.MUTED);
                dl.setBackground(null);
                dl.setOnClickListener(null);
                nbar.setVisibility(View.VISIBLE);
                nbar.setProgress((int) (vp.ttsProgress() * 1000));
                nds.setText("Downloading · you can continue, it keeps going");
            } else {
                dl.setText(st.startsWith("Failed") ? "Retry" : "Download");
                dl.setTextColor(Ui.ACCENT);
                dl.setBackground(a.bg(0, 14, Ui.LINE));
                dl.setOnClickListener(x -> {
                    neural = true;
                    for (Runnable pr : paints) pr.run();
                    vp.downloadTts(fd, this::changed);
                    refresh();
                });
                nbar.setVisibility(View.GONE);
                nds.setText(st.startsWith("Failed") ? st : "Supertonic 3 · natural, 31 languages, on your phone · about 400 MB");
            }
            grid.setAlpha(inst ? 1f : .4f);
            if (!inst) vhint.setText("Download the neural voice to listen to the voices.");
            else if (preview == null && !vhint.getText().toString().startsWith("Loading")) vhint.setText("Tap a voice to hear it.");
            for (Runnable pr : paints) pr.run();
            for (Runnable pr : chips) pr.run();
        };
        refresher.run();
        poll();
        return c;
    }

    View download() {
        Prefs.put("voice.auto", auto && packs.size() > 1);
        Prefs.put("voice.style", voice);
        Prefs.put("voice.tts", neural ? "" : "system");
        if (!packs.isEmpty()) Prefs.put("voice.pack", packs.iterator().next());
        LinearLayout c = pageBox();
        heading(c, "Getting ready", "Downloads run in parallel. You can keep this open or come back later.");
        LinearLayout card = a.card();
        List<Runnable> rows = new ArrayList<>();
        for (String id : packs) rows.add(item(card, labelOf(id), () -> vp.installed(id), () -> vp.progress(id), () -> vp.state.get(id)));
        if (auto && packs.size() > 1)
            rows.add(item(card, "Language detector", () -> vp.lid().isFile(), () -> vp.progress(VoicePacks.LID), () -> null));
        if (neural)
            rows.add(item(card, "Neural reply voice (Supertonic 3)", () -> SuperTts.installed(a.getFilesDir()),
                    vp::ttsProgress, () -> vp.ttsState.startsWith("Failed") ? vp.ttsState : null));
        c.addView(card, a.lp(Ui.F, Ui.W));
        TextView note = a.label(neural ? "The call can start as soon as your languages are ready; until the neural "
                + "voice finishes, replies use the phone's voice." : "", a.ts(12.5f), Ui.DIM);
        note.setLineSpacing(a.dp(2), 1);
        c.addView(note, a.margin(Ui.F, Ui.W, 4, 12, 4, 0));
        startPackDownloads();
        if (neural && !SuperTts.installed(a.getFilesDir())) vp.downloadTts(a.getFilesDir(), this::changed);
        refresher = () -> {
            for (Runnable r : rows) r.run();
            next.setAlpha(ready() ? 1f : .5f);
        };
        refresher.run();
        poll();
        return c;
    }
    String labelOf(String id) {
        for (VoicePacks.Pack p : VoicePacks.PACKS) if (p.id.equals(id)) return p.label;
        return id;
    }
    Runnable item(LinearLayout card, String title, java.util.function.BooleanSupplier done,
                  java.util.function.Supplier<Float> progress, java.util.function.Supplier<String> error) {
        if (card.getChildCount() > 0) a.divider(card);
        LinearLayout r = a.col();
        r.setPadding(a.dp(14), a.dp(11), a.dp(14), a.dp(11));
        LinearLayout top = a.row();
        top.addView(a.label(title, a.ts(14), Ui.TEXT), a.weight(0, Ui.W));
        TextView st = a.label("", a.ts(12.5f), Ui.MUTED);
        top.addView(st);
        r.addView(top);
        ProgressBar bar = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
        bar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff26262b));
        r.addView(bar, a.margin(Ui.F, 6, 0, 8, 0, 0));
        card.addView(r);
        return () -> {
            String err = error.get();
            if (done.getAsBoolean()) {
                st.setText("Ready");
                st.setTextColor(Ui.GREEN);
                bar.setVisibility(View.GONE);
            } else if (err != null && !err.isEmpty() && !"downloading".equals(err) && !"unpacking".equals(err)) {
                st.setText("Failed · tap to retry");
                st.setTextColor(Ui.RED);
                a.press(st, 0, 10, 0, () -> go(PAGES - 1));
            } else {
                float f = progress.get();
                st.setText("unpacking".equals(err) ? "Unpacking…" : (int) (f * 100) + "%");
                st.setTextColor(Ui.MUTED);
                bar.setVisibility(View.VISIBLE);
                bar.setProgress((int) (f * 1000));
            }
        };
    }
}
