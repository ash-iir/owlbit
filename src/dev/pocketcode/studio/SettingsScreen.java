package dev.pocketcode.studio;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.io.*;
import java.util.*;
import org.json.*;

/** Settings: searchable nav list (Preferences / Agent / System) and one full-screen page per section. */
final class SettingsScreen {
    final MainActivity a;
    SettingsScreen(MainActivity a) {
        this.a = a;
        if (Prefs.p == null && a.prefs != null)
            Prefs.p = a.prefs;
    }

    static final String FEEDBACK_URL = "https://github.com/ash-iir/owlbit/issues/new";

    /** Nav entry: key, label, group, page subtitle, extra search words (setting names on that page). */
    static final String[][] NAV = {
            {"general", "General", "Preferences",
                    "Configure your interface layout, chat input, application behavior, and workspace defaults.",
                    "plan review policy queued messages steer messages while running enter to send prevent sleep input box agent behavior application memory remember long-term facts forget"},
            {"appearance", "Appearance", "Preferences", "Configure the agent's visual theme and display preferences.",
                    "conversation steps verbose language theme dark contrast font size context quota indicator"},
            {"voice", "Voice", "Preferences", "Experimental · Configure voice input and dictation preferences.",
                    "voice input microphone dictation speech language"},
            {"keyboard", "Keyboard Shortcuts", "Preferences", "View the keyboard shortcuts for a hardware keyboard.",
                    "keyboard shortcuts hardware enter ctrl"},
            {"notifications", "Notifications", "Preferences", "Manage your notification preferences.",
                    "notifications sound volume enable quiet hours automation"},
            {"models", "Models", "Agent", "Choose the model the agent uses and connect model providers.",
                    "models default model provider api key custom endpoint refresh catalog"},
            {"usage", "Usage", "Agent", "Review token usage for this device.", "usage tokens quota turns reset"},
            {"permissions", "Permissions", "Agent", "Control what the agent can access and run without asking for approval.",
                    "permissions preset request review auto yolo turbo tool permissions file access terminal commands mcp network access rules read urls"},
            {"browser", "Browser", "Agent", "Configure built-in browser, link opening, and browser subagent preferences.",
                    "browser open links external built-in javascript execution policy actuation rules"},
            {"environments", "Environments", "System", "Configure environment variables for the agent.",
                    "environments environment variables secrets developer tools workspace python node git apt packages"},
            {"feedback", "Give Feedback", "", "", "give feedback report issue bug"},
    };

    // =============================================================== root
    void show() {
        Ui.Page pg = a.page("Settings", null);
        LinearLayout c = pg.content;
        EditText search = a.input("Search settings");
        search.setBackground(a.bg(Ui.SIDEBAR, 22, Ui.LINE));
        search.setTextSize(a.sp(15));
        search.setCompoundDrawablePadding(a.dp(10));
        a.pad(search, 16, 12);
        c.addView(search, a.lp(Ui.F, Ui.W));
        a.gap(c, 18);
        LinearLayout list = a.col();
        c.addView(list, a.lp(Ui.F, Ui.W));
        Map<String, TextView> captions = new LinkedHashMap<>();
        List<Object[]> rows = new ArrayList<>();
        String group = null;
        for (String[] n : NAV) {
            if (!n[2].equals(group)) {
                group = n[2];
                if (!group.isEmpty()) {
                    TextView cap = a.caps(group);
                    a.pad(cap, 12, 0);
                    list.addView(cap, a.margin(Ui.F, 34, 0, captions.isEmpty() ? 0 : 14, 0, 2));
                    captions.put(group, cap);
                } else {
                    View sp = new View(a);
                    list.addView(sp, a.lp(Ui.F, 12));
                }
            }
            View r = navRow(n[0], n[1]);
            list.addView(r, a.lp(Ui.F, 42));
            rows.add(new Object[] {r, n});
        }
        TextView none = a.label("No settings match your search.", a.sp(14), Ui.MUTED);
        a.pad(none, 12, 12);
        none.setVisibility(View.GONE);
        list.addView(none);
        a.gap(c, 22);
        View strong = new View(a);
        strong.setBackgroundColor(Ui.STRONG_LINE);
        c.addView(strong, new LinearLayout.LayoutParams(Ui.F, 1));
        a.gap(c, 22);
        View about = account();
        c.addView(about, a.lp(Ui.F, Ui.W));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int p, int x, int y) {}
            public void onTextChanged(CharSequence s, int p, int x, int y) {}
            public void afterTextChanged(Editable s) {
                String q = s.toString().trim().toLowerCase(Locale.ROOT);
                Set<String> live = new HashSet<>();
                int shown = 0;
                for (Object[] row : rows) {
                    String[] n = (String[]) row[1];
                    boolean ok = q.isEmpty() || (n[1] + " " + n[3] + " " + n[4]).toLowerCase(Locale.ROOT).contains(q);
                    ((View) row[0]).setVisibility(ok ? View.VISIBLE : View.GONE);
                    if (ok) {
                        live.add(n[2]);
                        shown++;
                    }
                }
                for (Map.Entry<String, TextView> e : captions.entrySet())
                    e.getValue().setVisibility(live.contains(e.getKey()) ? View.VISIBLE : View.GONE);
                none.setVisibility(shown == 0 ? View.VISIBLE : View.GONE);
                about.setVisibility(q.isEmpty() || "account about version open source notices engine".contains(q)
                                ? View.VISIBLE
                                : View.GONE);
            }
        });
        pg.dialog.show();
    }
    private View navRow(String key, String title) {
        LinearLayout r = a.row();
        a.pad(r, 12, 0);
        r.addView(glyph(key, Ui.NAV, 17), a.lp(20, 20));
        a.gap(r, 12);
        TextView t = a.label(title, a.ts(14.5f), Ui.NAV);
        a.oneLine(t);
        r.addView(t, a.weight(0, Ui.W));
        if (!"feedback".equals(key))
            r.addView(glyph("chev", Ui.DIM, 14), a.lp(16, 16));
        else
            r.addView(glyph("external", Ui.DIM, 14), a.lp(16, 16));
        a.press(r, 0, 12, 0, () -> show(key));
        r.setContentDescription(title);
        return r;
    }
    private View account() {
        LinearLayout card = a.card();
        LinearLayout head = a.row();
        a.pad(head, 16, 16);
        head.addView(a.logo(30), a.lp(40, 40));
        a.gap(head, 14);
        LinearLayout t = a.col();
        t.addView(a.label("Owlbit", a.sp(17), Ui.TEXT));
        a.gap(t, 4);
        t.addView(a.label("Version " + version() + "  ·  On-device agent", a.sp(13.5f), Ui.MUTED));
        head.addView(t, a.weight(0, Ui.W));
        card.addView(head);
        a.divider(card);
        card.addView(a.settingRow("Engine", "OpenCode 2.6.6  ·  Bun 1.5.0  ·  ARM64", null));
        a.divider(card);
        if (!a.online && (a.diagnostic == null || a.diagnostic.isEmpty()))
            a.boot(); // never started (or still starting): start it now instead of showing a bare failure
        boolean checking = !a.online && (a.diagnostic == null || a.diagnostic.isEmpty());
        TextView status = a.label(a.online ? "●  Ready" : "●  Unavailable", a.sp(14), a.online ? Ui.BLUE : Ui.RED);
        card.addView(a.settingRow("Engine status",
                a.online ? "The on-device OpenCode engine is running."
                         : checking ? "Starting the engine\u2026 reopen Settings in a moment."
                         : MainActivity.firstLine(a.diagnostic),
                a.online ? status : checking ? null : a.chip("Diagnostics", a::showDiagnostic)));
        a.divider(card);
        card.addView(a.settingRow("Updates", "Owlbit " + Updater.current(a) + ". Checks when the app opens.",
                a.chip("Check now", () -> Updater.check(a, true))));
        a.divider(card);
        TextView[] rep = {null};
        rep[0] = a.chip("Report", () -> a.reportError("Manual report from Settings", rep[0]));
        card.addView(a.settingRow("Report a problem", "Send logs to Owlbit's GitHub issues.", rep[0]));
        a.divider(card);
        // shows the real state each time: signed in → Sign out, signed out → Sign in
        TextView[] out = {null};
        TextView[] desc = {null};
        LinearLayout gh = a.settingRow("GitHub", "", null);
        Runnable[] paint = {null};
        paint[0] = () -> {
            boolean in = a.githubSignedIn();
            out[0].setText(in ? "Sign out" : "Sign in");
            if (desc[0] != null) desc[0].setText(in ? "Signed in. Reports send from your account." : "Not signed in. Reports ask you to sign in once.");
        };
        out[0] = a.chip("", () -> {
            if (a.githubSignedIn()) {
                a.githubSignOut();
                paint[0].run();
            } else
                a.handoffPage("https://github.com/login", "Sign in to GitHub", (web, u) -> {
                    android.net.Uri p = android.net.Uri.parse(u);
                    String path = p.getPath() == null ? "" : p.getPath();
                    return "github.com".equals(p.getHost()) && !path.startsWith("/login") && !path.startsWith("/session")
                            && a.githubSignedIn();
                }).thenAccept(x -> a.runOnUiThread(paint[0]));
        });
        LinearLayout ghText = (LinearLayout) gh.getChildAt(0);
        desc[0] = a.label("", a.sp(13), Ui.MUTED);
        a.gap(ghText, 3);
        ghText.addView(desc[0]);
        a.gap(gh, 12);
        gh.addView(out[0], a.lp(Ui.W, Ui.W));
        paint[0].run();
        card.addView(gh);
        a.divider(card);
        card.addView(a.settingRow("Open source notices", "Licenses for the bundled engine and libraries.",
                a.chip("View", this::licenses)));
        return card;
    }
    String version() {
        try {
            return a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }
    void licenses() {
        try {
            String[] names = a.getAssets().list("licenses");
            if (names == null || names.length == 0) {
                a.tip("No notices bundled");
                return;
            }
            a.menu("Licenses", names,
                            i -> {
                                StringBuilder notice = new StringBuilder();
                                try (BufferedReader r = new BufferedReader(
                                             new InputStreamReader(a.getAssets().open("licenses/" + names[i])))) {
                                    for (String line; (line = r.readLine()) != null;)
                                        notice.append(line).append('\n');
                                    a.alert(names[i], notice.toString());
                                } catch (IOException e) {
                                    a.tip(Ui.message(e));
                                }
                            });
        } catch (IOException e) {
            a.tip(Ui.message(e));
        }
    }

    /** Open one page directly: "general","appearance","voice","keyboard","notifications","models","usage","permissions","browser","environments","account","feedback","tools","memory". */
    void show(String page) {
        switch (page == null ? "" : page) {
            case "general": general(); break;
            case "appearance": appearance(); break;
            case "voice": voice(); break;
            case "keyboard": keyboard(); break;
            case "notifications": notifications(); break;
            case "models": models(); break;
            case "usage": usage(); break;
            case "permissions": permissions(); break;
            case "tools": toolPermissions(); break;
            case "browser": browser(); break;
            case "environments": environments(); break;
            case "memory": new MemoryScreen(a).show(); break;
            case "feedback": open(FEEDBACK_URL); break;
            default: show(); break;
        }
    }
    void open(String url) {
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            a.tip("No browser available");
        }
    }

    // =============================================================== helpers
    private Ui.Page page(String key) {
        for (String[] n : NAV)
            if (n[0].equals(key))
                return a.page(n[1], n[3]);
        return a.page(key, null);
    }
    private void section(LinearLayout c, String title, CharSequence desc) {
        if (title != null)
            c.addView(a.sectionTitle(title));
        if (desc != null) {
            a.gap(c, 6);
            TextView d = a.label("", a.ts(13.5f), Ui.MUTED);
            d.setText(desc);
            d.setLineSpacing(a.dp(3), 1);
            d.setGravity(Gravity.START);
            if (desc instanceof android.text.Spanned)
                d.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
            d.setLinkTextColor(Ui.LINK);
            c.addView(d);
        }
        a.gap(c, 10);
    }
    private LinearLayout card(LinearLayout c) {
        LinearLayout card = a.card();
        c.addView(card, a.margin(Ui.F, Ui.W, 0, 0, 0, 22));
        return card;
    }
    private void note(LinearLayout c, String text) {
        TextView t = a.label(text, a.sp(13), Ui.DIM);
        t.setLineSpacing(a.dp(3), 1);
        t.setGravity(Gravity.START);
        c.addView(t, a.margin(Ui.F, Ui.W, 4, 0, 4, 26));
    }
    private void appearanceChanged() {
        try {
            a.applyAppearance();
        } catch (Throwable ignored) {
        }
    }
    private static int index(String[] values, String v) {
        for (int i = 0; i < values.length; i++)
            if (values[i].equals(v))
                return i;
        return 0;
    }
    private CharSequence linked(String text, String link, String url) {
        android.text.SpannableString s = new android.text.SpannableString(text + " " + link + ".");
        int st = text.length() + 1;
        s.setSpan(new android.text.style.ClickableSpan() {
            @Override
            public void onClick(View w) {
                open(url);
            }
            @Override
            public void updateDrawState(android.text.TextPaint ds) {
                ds.setColor(Ui.LINK);
                ds.setUnderlineText(false);
            }
        }, st, st + link.length(), 0);
        return s;
    }

    // =============================================================== General
    void general() {
        Ui.Page pg = page("general");
        LinearLayout c = pg.content;
        section(c, "Input Box", null);
        LinearLayout input = card(c);
        String q = Prefs.str(Prefs.QUEUE, "steer");
        // text on top, the three choices on their own line (side by side squeezed the text into one word a line)
        LinearLayout qr = a.col();
        qr.addView(a.settingRow("Messages while running",
                "Steer: the agent reads your message in the running turn. Queue: sent after it finishes. Stop & Send: "
                        + "stops the turn and sends it.", null));
        qr.addView(a.segmented(new String[] {"Steer", "Queue", "Stop & Send"},
                        "now".equals(q) ? 2 : "queue".equals(q) ? 1 : 0,
                        i -> Prefs.put(Prefs.QUEUE, i == 2 ? "now" : i == 1 ? "queue" : "steer")),
                a.margin(Ui.W, Ui.W, 12, 0, 12, 12));
        input.addView(qr);
        a.divider(input);
        input.addView(a.settingRow("Enter to send",
                "Send messages with the keyboard's Enter key instead of starting a new line.",
                a.toggle(Prefs.bool(Prefs.ENTER_SENDS, false), on -> Prefs.put(Prefs.ENTER_SENDS, on))));

        section(c, "Agent Behavior", null);
        LinearLayout agent = card(c);
        String[] review = {"ask", "proceed"};
        agent.addView(a.settingRow("Plan Review Policy",
                "Choose whether the agent waits for you to review its implementation plan before making changes.",
                a.dropdown(new String[] {"Always Ask", "Always Proceed"}, index(review, Prefs.str(Prefs.PLAN_REVIEW, "ask")),
                        i -> Prefs.put(Prefs.PLAN_REVIEW, review[i]))));
        a.divider(agent);
        agent.addView(a.settingRow("Subagents",
                "Let the agent hand side tasks to helper agents that work in parallel in the background.",
                a.toggle(Prefs.bool(Prefs.SUBAGENTS, true), on -> Prefs.put(Prefs.SUBAGENTS, on))));
        a.divider(agent);
        agent.addView(new MemoryScreen(a).row());

        section(c, "Application", null);
        LinearLayout app = card(c);
        app.addView(a.settingRow("Prevent sleep", "Keep the screen on while the agent works.",
                a.toggle(Prefs.bool(Prefs.PREVENT_SLEEP, false), on -> Prefs.put(Prefs.PREVENT_SLEEP, on))));
        pg.dialog.show();
    }

    // =============================================================== Appearance
    void appearance() {
        Ui.Page pg = page("appearance");
        LinearLayout c = pg.content;
        if (!Prefs.knowledgeWork()) {
            section(c, "Chat", null);
            LinearLayout chat = card(c);
            chat.addView(a.settingRow("Conversation steps", "Choose how much detail is shown during a conversation.",
                    a.segmented(new String[] {"Default", "Verbose"}, "verbose".equals(Prefs.str(Prefs.STEPS, "default")) ? 1 : 0,
                            i -> {
                                Prefs.put(Prefs.STEPS, i == 1 ? "verbose" : "default");
                                appearanceChanged();
                            })));
        }
        section(c, "Appearance", null);
        LinearLayout ap = card(c);
        ap.addView(a.settingRow("Language", "Display language for the application interface",
                a.dropdown(new String[] {"System default"}, 0, i -> Prefs.put(Prefs.LANGUAGE, "system"))));
        a.divider(ap);
        LinearLayout theme = a.segmented(new String[] {"System", "Light", "Dark"}, 2, i -> {});
        for (int i = 0; i < 2; i++) {
            View v = theme.getChildAt(i);
            v.setEnabled(false);
            v.setAlpha(.35f);
        }
        ap.addView(a.settingRow("Theme", "Owlbit uses the dark theme.", theme));
        a.divider(ap);
        ap.addView(a.settingRow("Contrast", null,
                a.segmented(new String[] {"Default", "Strong"}, "strong".equals(Prefs.str(Prefs.CONTRAST, "default")) ? 1 : 0,
                        i -> {
                            Prefs.put(Prefs.CONTRAST, i == 1 ? "strong" : "default");
                            appearanceChanged();
                        })));
        a.divider(ap);
        int[] sizes = {12, 14, 16};
        int fs = Prefs.num(Prefs.FONT_SIZE, 14);
        ap.addView(a.settingRow("Font size", null,
                a.segmented(new String[] {"12px", "14px", "16px"}, fs == 12 ? 0 : fs == 16 ? 2 : 1, i -> {
                    Prefs.put(Prefs.FONT_SIZE, sizes[i]);
                    appearanceChanged();
                })));
        note(c, "The interface follows your phone's language. Other display languages are not available yet.");
        section(c, "Advanced Settings", null);
        LinearLayout adv = card(c);
        adv.addView(a.settingRow("Context and quota indicator",
                "Show a ring next to the send button with how much of the context window is used. Warns at 80%.",
                a.toggle(Prefs.bool(Prefs.CONTEXT_RING, false), on -> {
                    Prefs.put(Prefs.CONTEXT_RING, on);
                    appearanceChanged();
                })));
        pg.dialog.show();
    }

    // =============================================================== Voice
    void voice() {
        Ui.Page pg = page("voice");
        LinearLayout c = pg.content;
        c.addView(a.experimentalTitle(a.sectionTitle("Voice input")));
        LinearLayout v = card(c);
        v.addView(a.settingRow("Microphone button", "Dictate a message in the message box.",
                a.toggle(Prefs.bool(Prefs.VOICE, true), on -> {
                    Prefs.put(Prefs.VOICE, on);
                    appearanceChanged();
                })));
        a.divider(v);
        v.addView(a.settingRow("Call button", "Start a voice call from the message box.",
                a.toggle(Prefs.bool(Prefs.CALL, true), on -> {
                    Prefs.put(Prefs.CALL, on);
                    appearanceChanged();
                })));
        VoicePacks vp = a.voicePacks();
        c.addView(a.experimentalTitle(a.sectionTitle("Voice call")));
        section(c, null, "Talk to the agent and hear the reply. Speech is recognized on your phone; nothing is "
                + "uploaded except the words you say.");
        LinearLayout call = card(c);
        java.util.List<String> have = vp.installedIds();
        boolean auto = Prefs.bool("voice.auto", false);
        String cur = Prefs.str("voice.pack", have.isEmpty() ? "" : have.get(0));
        View change = have.size() < 2 ? null : a.chip("Change", () -> {
            String[] ids = have.toArray(new String[0]);
            String[] names = new String[ids.length];
            for (int i = 0; i < ids.length; i++) names[i] = packLabel(ids[i]);
            a.menu("Language pack", names, i -> {
                Prefs.put("voice.pack", ids[i]);
                pg.dialog.dismiss();
                show("voice");
            });
        });
        LinearLayout packRow = a.settingRow("Language pack", have.isEmpty() ? "Download a pack below to start a call."
                : auto ? "Every installed pack is used" : packLabel(have.contains(cur) ? cur : have.get(0)), change);
        if (auto) {
            packRow.setAlpha(.38f);
            if (change != null) change.setEnabled(false);
        }
        call.addView(packRow);
        a.divider(call);
        TextView[] autoDesc = new TextView[1];
        LinearLayout autoRow = a.settingRow("Detect the language",
                "Use every installed pack: TinyASR's language detector (4 MB) picks the language you speak each turn.",
                a.toggle(auto, on -> {
                    Prefs.put("voice.auto", on);
                    if (on && !vp.lid().isFile()) {
                        {}
                        new Thread(() -> {
                            String err = null;
                            try { vp.ensureBase(); } catch (Exception e) { err = e.getMessage(); }
                            final String fe = err;
                            a.runOnUiThread(() -> {
                                if (fe != null) {
                                    Prefs.put("voice.auto", false);
                                    a.tip("Couldn't download the detector: " + fe);
                                }
                                if (pg.dialog.isShowing()) { pg.dialog.dismiss(); show("voice"); }
                            });
                        }, "voice-lid").start();
                    }
                    pg.dialog.dismiss();
                    show("voice");
                }));
        call.addView(autoRow);
        a.divider(call);
        call.addView(a.settingRow("Voice setup", "Walk through languages, the detector and the reply voice again.",
                a.chip("Open", () -> { pg.dialog.dismiss(); new VoiceSetup(a, false).show(); })));
        a.divider(call);
        call.addView(a.settingRow("Start a voice call", "Or tap the phone icon in the message box.",
                a.chip("Call", () -> { pg.dialog.dismiss(); VoiceCall.start(a); })));
        // Reply voice (Supertonic 3)
        section(c, "Reply voice", "How the agent's reply sounds in a call. Supertonic 3 is a neural voice that runs on "
                + "your phone (31 languages, about 400 MB).");
        LinearLayout rv = card(c);
        java.io.File fd = a.getFilesDir();
        boolean neuralOn = SuperTts.installed(fd);
        TextView rvSub = a.label("", a.ts(12), Ui.MUTED);
        TextView rvAct = a.label("", a.ts(12.5f), Ui.ACCENT);
        rvAct.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
        LinearLayout rvRow = a.row();
        rvRow.setPadding(a.dp(12), a.dp(10), a.dp(10), a.dp(10));
        LinearLayout rvText = a.col();
        rvText.addView(a.label("Supertonic 3", a.ts(14), Ui.TEXT));
        rvText.addView(rvSub);
        rvRow.addView(rvText, a.weight(0, Ui.W));
        rvRow.addView(rvAct);
        rv.addView(rvRow);
        Runnable[] rvRefresh = new Runnable[1];
        rvRefresh[0] = () -> {
            boolean inst = SuperTts.installed(fd);
            String st = vp.ttsState;
            if (inst) {
                rvSub.setText("Installed · used for replies");
                rvSub.setTextColor(Ui.GREEN);
                rvAct.setText("Delete");
                rvAct.setTextColor(Ui.MUTED);
                rvAct.setBackground(a.bg(0, 14, Ui.LINE));
                rvAct.setOnClickListener(x -> a.confirm("Delete Supertonic 3?", "Replies use the phone's voice until you download it again.",
                        "Delete", () -> { vp.deleteTts(fd); rvRefresh[0].run(); }));
            } else if ("downloading".equals(st)) {
                rvSub.setText("Downloading · " + (int) (vp.ttsProgress() * 100) + "% of 400 MB");
                rvSub.setTextColor(Ui.MUTED);
                rvAct.setText("");
                rvAct.setBackground(null);
                rvAct.setOnClickListener(null);
            } else {
                rvSub.setText(st.isEmpty() ? "Not downloaded · replies use the phone's voice" : st);
                rvSub.setTextColor(st.isEmpty() ? Ui.MUTED : Ui.RED);
                rvAct.setText("Download");
                rvAct.setTextColor(Ui.ACCENT);
                rvAct.setBackground(a.bg(0, 14, Ui.LINE));
                rvAct.setOnClickListener(x -> {
                    vp.downloadTts(fd, () -> a.runOnUiThread(rvRefresh[0]));
                    rvRefresh[0].run();
                });
            }
        };
        rvRefresh[0].run();
        a.divider(rv);
        String[] vnames = {"Female 1", "Female 2", "Female 3", "Female 4", "Female 5", "Male 1", "Male 2", "Male 3", "Male 4", "Male 5"};
        String[] vids = {"F1", "F2", "F3", "F4", "F5", "M1", "M2", "M3", "M4", "M5"};
        String curV = Prefs.str("voice.style", "F1");
        int vi = java.util.Arrays.asList(vids).indexOf(curV);
        LinearLayout voiceRow = a.settingRow("Voice", vnames[Math.max(0, vi)], a.chip("Change", () ->
                a.menu("Voice", vnames, i -> {
                    Prefs.put("voice.style", vids[i]);
                    if (SuperTts.loaded != null) try { SuperTts.loaded.useVoice(vids[i]); } catch (Exception ignored) {}
                    pg.dialog.dismiss();
                    show("voice");
                })));
        if (!neuralOn) voiceRow.setAlpha(.38f);
        rv.addView(voiceRow);
        // Packs
        LinearLayout head = a.row();
        TextView ht = a.label("Language packs", a.ts(15), Ui.TEXT);
        ht.setTypeface(Ui.medium());
        head.addView(ht, a.weight(0, Ui.W));
        head.addView(a.chip("Download all", () -> {
            java.util.List<String> all = new java.util.ArrayList<>();
            for (VoicePacks.Pack p : VoicePacks.PACKS) all.add(p.id);
            long mb = 0;
            for (VoicePacks.Pack p : VoicePacks.PACKS) if (!vp.installed(p.id)) mb += p.size;
            a.confirm("Download all packs?", String.format(java.util.Locale.US,
                    "%d packs, about %,d MB. They download in parallel.", VoicePacks.PACKS.length, mb / 1048576),
                    "Download", () -> vp.download(all, () -> a.runOnUiThread(refresher[0])));
        }));
        c.addView(head, a.margin(Ui.F, Ui.W, 4, 24, 0, 10));
        LinearLayout list = card(c);
        java.util.Map<String, View[]> rows = new java.util.HashMap<>();
        for (VoicePacks.Pack p : VoicePacks.PACKS) {
            LinearLayout r = a.row();
            r.setPadding(a.dp(12), a.dp(10), a.dp(10), a.dp(10));
            LinearLayout t = a.col();
            TextView n = a.label(p.label, a.ts(14), Ui.TEXT);
            t.addView(n);
            TextView sub = a.label("", a.ts(12), Ui.MUTED);
            t.addView(sub);
            android.widget.ProgressBar bar = new android.widget.ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(1000);
            bar.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
            bar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff26262b));
            t.addView(bar, a.margin(Ui.F, a.dp(3) > 0 ? 6 : 6, 0, 6, 0, 0));
            r.addView(t, a.weight(0, Ui.W));
            a.gap(r, 10);
            TextView act = a.label("", a.ts(12.5f), Ui.ACCENT);
            act.setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6));
            r.addView(act);
            list.addView(r);
            a.divider(list);
            rows.put(p.id, new View[] {sub, bar, act});
        }
        refresher[0] = () -> {
            for (VoicePacks.Pack p : VoicePacks.PACKS) {
                View[] vv = rows.get(p.id);
                TextView sub = (TextView) vv[0];
                android.widget.ProgressBar bar = (android.widget.ProgressBar) vv[1];
                TextView act = (TextView) vv[2];
                String st = vp.state.get(p.id);
                String size = (p.size / 1048576) + " MB";
                if (vp.installed(p.id)) {
                    sub.setText("Installed · " + size);
                    sub.setTextColor(Ui.GREEN);
                    bar.setVisibility(View.GONE);
                    act.setText("Delete");
                    act.setTextColor(Ui.MUTED);
                    act.setBackground(a.bg(0, 14, Ui.LINE));
                    act.setOnClickListener(x -> a.confirm("Delete " + p.label + "?", "You can download it again later.",
                            "Delete", () -> { vp.delete(p.id); refresher[0].run(); }));
                } else if ("downloading".equals(st) || "unpacking".equals(st)) {
                    int pc = (int) (vp.progress(p.id) * 100);
                    sub.setText("unpacking".equals(st) ? "Unpacking…" : "Downloading · " + pc + "% of " + size);
                    sub.setTextColor(Ui.MUTED);
                    bar.setVisibility(View.VISIBLE);
                    bar.setProgress((int) (vp.progress(p.id) * 1000));
                    act.setText("");
                    act.setBackground(null);
                    act.setOnClickListener(null);
                } else {
                    sub.setText(st != null ? st : size);
                    sub.setTextColor(st != null ? Ui.RED : Ui.MUTED);
                    bar.setVisibility(View.GONE);
                    act.setText("Download");
                    act.setTextColor(Ui.ACCENT);
                    act.setBackground(a.bg(0, 14, Ui.LINE));
                    act.setOnClickListener(x -> vp.download(java.util.Collections.singletonList(p.id),
                            () -> a.runOnUiThread(refresher[0])));
                }
            }
        };
        refresher[0].run();
        note(c, "Each pack holds a few languages. TinyASR by Telegram, Apache-2.0.");
        pg.dialog.setOnDismissListener(x -> refresher[0] = () -> {});
        pg.dialog.show();
    }
    final Runnable[] refresher = {() -> {}};
    static String packLabel(String id) {
        for (VoicePacks.Pack p : VoicePacks.PACKS) if (p.id.equals(id)) return p.label;
        return id;
    }

    // =============================================================== Keyboard Shortcuts
    void keyboard() {
        Ui.Page pg = page("keyboard");
        LinearLayout c = pg.content;
        section(c, "Hardware keyboard", "Shortcuts for a keyboard connected to your phone.");
        LinearLayout k = card(c);
        boolean enter = Prefs.bool(Prefs.ENTER_SENDS, false);
        String[][] rows = {{enter ? "Enter" : "Ctrl+Enter", "Send message"},
                {enter ? "Shift+Enter" : "Enter", "New line"}, {"Esc", "Close the current sheet"}};
        for (int i = 0; i < rows.length; i++) {
            if (i > 0)
                a.divider(k);
            TextView key = a.mono(rows[i][0], (int) a.sp(13), Ui.CODE_FG);
            a.pad(key, 10, 6);
            key.setBackground(a.bg(Ui.CODE_BG, 8, Ui.LINE));
            k.addView(a.settingRow(rows[i][1], null, key));
        }
        note(c, "Change which key sends a message in General › Input Box › Enter to send.");
        pg.dialog.show();
    }

    // =============================================================== Notifications
    void notifications() {
        Ui.Page pg = page("notifications");
        LinearLayout c = pg.content;
        section(c, "General", null);
        LinearLayout g = card(c);
        g.addView(a.settingRow("Enable notifications for agent",
                "Show system notifications when your action is needed or the agent finishes.",
                a.toggle(Prefs.bool(Prefs.NOTIFY, true), on -> {
                    Prefs.put(Prefs.NOTIFY, on);
                    if (on && android.os.Build.VERSION.SDK_INT >= 33
                            && a.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                                    != android.content.pm.PackageManager.PERMISSION_GRANTED)
                        a.requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, 41);
                })));
        a.divider(g);
        quietHoursRow(g);
        android.os.PowerManager pm = (android.os.PowerManager) a.getSystemService(android.content.Context.POWER_SERVICE);
        boolean bgOk = pm.isIgnoringBatteryOptimizations(a.getPackageName());
        a.divider(g);
        g.addView(a.settingRow("Run in the background",
                "Lets responses and Co mode runs continue when you leave the app. A notification shows while it works.",
                bgOk ? a.label("Allowed", a.ts(13.5f), Ui.GREEN) : a.chip("Allow", () -> {
                    try {
                        a.startActivity(new android.content.Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                                .setData(android.net.Uri.parse("package:" + a.getPackageName())));
                    } catch (Exception e) {
                        a.tip("Not available on this phone");
                    }
                })));
        a.divider(g);
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            g.addView(a.settingRow("Alarms & reminders",
                    "Lets automations start exactly on time. Without it Android may run them up to an hour late.",
                    AutomationReceiver.exactAllowed(a) ? a.label("Allowed", a.ts(13.5f), Ui.GREEN)
                            : a.chip("Allow", () -> AutomationReceiver.openExactSettings(a))));
            a.divider(g);
        }
        g.addView(a.settingRow("Notification access",
                "Lets automations run when a notification arrives and the agent read recent notifications when you ask.",
                NotifyWatcher.granted(a) ? a.label("Allowed", a.ts(13.5f), Ui.GREEN)
                        : a.chip("Allow", () -> NotifyWatcher.openSettings(a))));
        section(c, "Sound", null);
        LinearLayout s = card(c);
        s.addView(a.settingRow("Enable sounds for agent", "Play a sound when your action is needed or the agent finishes.",
                a.toggle(Prefs.bool(Prefs.SOUND, false), on -> Prefs.put(Prefs.SOUND, on))));
        a.divider(s);
        LinearLayout vol = a.row();
        SeekBar bar = new SeekBar(a);
        bar.setMax(100);
        bar.setProgress(Prefs.num(Prefs.VOLUME, 100));
        bar.setProgressTintList(ColorStateList.valueOf(Ui.ACCENT));
        bar.setThumbTintList(ColorStateList.valueOf(Ui.ACCENT));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(0xff2a2b30));
        bar.setSplitTrack(false);
        TextView pct = a.label(bar.getProgress() + "%", a.sp(15), Ui.TEXT);
        pct.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean user) {
                pct.setText(p + "%");
            }
            public void onStartTrackingTouch(SeekBar sb) {}
            public void onStopTrackingTouch(SeekBar sb) {
                Prefs.put(Prefs.VOLUME, sb.getProgress());
            }
        });
        vol.addView(bar, a.lp(150, Ui.W));
        vol.addView(pct, a.lp(48, Ui.W));
        s.addView(a.settingRow("Volume", "Set the volume of agent sounds.", vol));
        pg.dialog.show();
    }

    /** "Quiet hours": automation results post silently between two times (urgent ones still alert). */
    void quietHoursRow(LinearLayout g) {
        final TextView[] chips = new TextView[2];
        final Runnable show = () -> {
            String f = Prefs.str(Prefs.QUIET_FROM, ""), t = Prefs.str(Prefs.QUIET_TO, "");
            boolean on = AutomationNotify.minutes(f) >= 0 && AutomationNotify.minutes(t) >= 0 && !f.equals(t);
            chips[0].setText(on ? f + "\u2013" + t : "Off");
            chips[1].setVisibility(on ? View.VISIBLE : View.GONE);
        };
        chips[0] = a.chip("Off", () -> {
            int[] from = hm(Prefs.str(Prefs.QUIET_FROM, ""), 22), to = hm(Prefs.str(Prefs.QUIET_TO, ""), 7);
            android.app.TimePickerDialog d1 = new android.app.TimePickerDialog(a, (tp, h1, m1) -> {
                android.app.TimePickerDialog d2 = new android.app.TimePickerDialog(a, (tp2, h2, m2) -> {
                    Prefs.put(Prefs.QUIET_FROM, String.format(Locale.ROOT, "%02d:%02d", h1, m1));
                    Prefs.put(Prefs.QUIET_TO, String.format(Locale.ROOT, "%02d:%02d", h2, m2));
                    show.run();
                }, to[0], to[1], true);
                d2.setTitle("Quiet until");
                d2.show();
            }, from[0], from[1], true);
            d1.setTitle("Quiet from");
            d1.show();
        });
        chips[1] = a.chip("Clear", () -> {
            Prefs.put(Prefs.QUIET_FROM, "");
            Prefs.put(Prefs.QUIET_TO, "");
            show.run();
        });
        LinearLayout ctl = a.row();
        ctl.addView(chips[0], a.lp(Ui.W, Ui.W));
        a.gap(ctl, 6);
        ctl.addView(chips[1], a.lp(Ui.W, Ui.W));
        show.run();
        g.addView(a.settingRow("Quiet hours", "Automation results arrive silently in this window. Urgent ones still alert.", ctl));
    }
    /** {hour, minute} of "HH:mm", or {defHour, 0}. */
    private static int[] hm(String s, int defHour) {
        int m = AutomationNotify.minutes(s);
        return m < 0 ? new int[] {defHour, 0} : new int[] {m / 60, m % 60};
    }

    // =============================================================== Models
    void models() {
        Ui.Page pg = page("models");
        LinearLayout c = pg.content;
        section(c, "Default model", "New messages use this model. OpenCode's free models need no API key.");
        LinearLayout m = card(c);
        LinearLayout current = a.settingRow(a.settings.id(), "Current model", a.chip("Change", () -> a.modelSheet()));
        m.addView(current);
        TextView currentTitle = (TextView) ((LinearLayout) current.getChildAt(0)).getChildAt(0);
        a.oneLine(currentTitle);
        pg.dialog.getWindow().getDecorView().getViewTreeObserver().addOnWindowFocusChangeListener(f -> {
            if (f)
                currentTitle.setText(a.settings.id());
        });
        section(c, "Providers", null);
        LinearLayout p = card(c);
        p.addView(a.settingRow("Connect provider", "Add an API key for Anthropic, OpenAI, Google, OpenRouter and more.",
                a.chip("Connect", () -> a.providers())));
        a.divider(p);
        p.addView(a.settingRow("Manage models", "Choose which models show in the model menu.",
                a.chip("Manage", () -> a.manageModels())));
        a.divider(p);
        p.addView(a.settingRow("Custom endpoint", "Use any OpenAI-compatible server, such as a local model.",
                a.chip("Configure", () -> a.configure("studio", ""))));
        a.divider(p);
        p.addView(a.settingRow("Model list", "Download the latest OpenCode model catalog.",
                a.chip("Refresh", () -> a.sideJob("Refreshing OpenCode models", a.engine::refresh, () -> {
                    a.addCustom();
                    {}
                }))));
        pg.dialog.show();
    }

    // =============================================================== Usage
    void usage() {
        Ui.Page pg = page("usage");
        LinearLayout c = pg.content;
        section(c, "Tokens", "Counted on this device from every agent step since the last reset.");
        LinearLayout stats = a.row();
        TextView[] values = new TextView[3];
        String[] labels = {"Input", "Output", "Turns"};
        for (int i = 0; i < 3; i++) {
            LinearLayout box = a.card();
            a.pad(box, 14, 16);
            box.addView(a.label(labels[i], a.sp(13), Ui.MUTED));
            a.gap(box, 8);
            values[i] = a.label("", a.sp(22), Ui.TEXT);
            box.addView(values[i]);
            LinearLayout.LayoutParams lp = a.weight(0, Ui.W);
            if (i > 0)
                lp.leftMargin = a.dp(10);
            stats.addView(box, lp);
        }
        Runnable fill = () -> {
            values[0].setText(compact(Prefs.big(Prefs.USAGE_IN)));
            values[1].setText(compact(Prefs.big(Prefs.USAGE_OUT)));
            values[2].setText(String.valueOf(Prefs.num(Prefs.USAGE_TURNS, 0)));
        };
        fill.run();
        c.addView(stats, a.margin(Ui.F, Ui.W, 0, 0, 0, 30));
        section(c, "Plan", null);
        LinearLayout plan = card(c);
        plan.addView(a.settingRow("Model", a.settings.id(), null));
        a.divider(plan);
        plan.addView(a.settingRow("Reset usage", "Set the counters back to zero.",
                a.chip("Reset", () -> a.confirm("Reset usage?", "Token and turn counters go back to zero.", "Reset", () -> {
                    Prefs.remove(Prefs.USAGE_IN, Prefs.USAGE_OUT, Prefs.USAGE_TURNS);
                    c.postDelayed(fill, 50);
                }))));
        note(c, "Free OpenCode models have usage limits set by their providers. When a limit is reached, wait or pick "
                        + "another model. Paid providers bill your own account.");
        pg.dialog.show();
    }
    static String compact(long n) {
        if (n >= 1_000_000)
            return String.format(Locale.US, "%.1fM", n / 1e6);
        if (n >= 10_000)
            return String.format(Locale.US, "%.1fk", n / 1e3);
        return String.valueOf(n);
    }

    // =============================================================== Permissions
    static final String[] PRESETS = {"review", "auto", "yolo"};
    static final String[] PRESET_LABELS = {"Request Review", "Auto", "Yolo"};
    void permissions() {
        Ui.Page pg = page("permissions");
        LinearLayout c = pg.content;
        section(c, "Permissions", "Configure what the agent can do in local and remote conversations.");
        LinearLayout card = card(c);
        card.addView(a.settingRow("This computer", "Controls the actions the agent can take.",
                a.dropdown(PRESET_LABELS, index(PRESETS, Prefs.preset()), i -> Prefs.put(Prefs.PRESET, PRESETS[i]))));
        a.divider(card);
        LinearLayout adv = a.row();
        a.pad(adv, 16, 16);
        adv.addView(a.label("Advanced", a.sp(16), Ui.MUTED));
        a.gap(adv, 8);
        adv.addView(glyph("chev", Ui.MUTED, 14), a.lp(16, 16));
        a.press(adv, 0, 0, 0, this::toolPermissions);
        card.addView(adv);
        note(c, "Request Review: every command, web request and access outside the project asks first.\n"
                        + "Auto: safe read-only commands (ls, cat, grep, git status…) run on their own; anything risky asks.\n"
                        + "Yolo: everything runs without asking (commands, web, the full file system).\n"
                        + "Rules under Advanced always win: Deny > Ask > Allow.");
        pg.dialog.show();
    }
    void toolPermissions() {
        Ui.Page pg = a.page("Tool permissions", "Modify permissions for file, terminal, and MCP tools.");
        LinearLayout c = pg.content;
        section(c, "File access rules", "Paths or globs, relative to the project or absolute (src/**, *.lock, /sdcard/*).");
        ruleList(c, Prefs.RULES, "read", "File reads", "Files the agent can read.", "Path or glob");
        ruleList(c, Prefs.RULES, "write", "File writes", "Files the agent can create, edit or delete.", "Path or glob");
        section(c, "Terminal commands", "Command prefixes such as git, npm test, or regex:^ls\\b.");
        ruleList(c, Prefs.RULES, "command", "Commands", "Commands the agent can run in the terminal.", "Command prefix");
        section(c, "MCP tools", "server/tool, or a server name for all of its tools.");
        ruleList(c, Prefs.RULES, "mcp", "MCP tools", "Tools from your MCP servers.", "server/tool");
        section(c, "Network access rules", "Configure allowed and denied URLs for reading.");
        ruleList(c, Prefs.URL_RULES, "url", "Read URLs", "Domains the agent can fetch.", "example.com");
        pg.dialog.show();
    }
    /** Card listing the rules of one kind with an Add button; × or long-press removes. */
    private void ruleList(LinearLayout c, String key, String kind, String title, String desc, String hint) {
        LinearLayout card = card(c);
        LinearLayout items = a.col();
        Runnable[] fill = new Runnable[1];
        card.addView(a.settingRow(title, desc, a.chip("Add", () -> addRule(key, kind, title, hint, () -> fill[0].run()))));
        card.addView(items);
        fill[0] = () -> {
            items.removeAllViews();
            JSONArray arr = array(key);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || !kind.equals(o.optString("kind")))
                    continue;
                int at = i;
                a.divider(items);
                LinearLayout r = a.row();
                a.pad(r, 16, 10);
                String eff = o.optString("effect", "ask");
                TextView badge = a.label(eff.substring(0, 1).toUpperCase(Locale.ROOT) + eff.substring(1), a.sp(12.5f),
                        "deny".equals(eff) ? Ui.RED : "allow".equals(eff) ? Ui.BLUE : Ui.YELLOW);
                a.pad(badge, 10, 4);
                badge.setBackground(a.bg(Ui.CONTROL, 12, 0));
                r.addView(badge, a.lp(Ui.W, Ui.W));
                a.gap(r, 12);
                TextView v = a.mono(o.optString("value"), (int) a.sp(13.5f), Ui.TEXT);
                a.oneLine(v);
                r.addView(v, a.weight(0, Ui.W));
                Runnable remove = () -> a.confirm("Remove rule?", o.optString("value"), "Remove", () -> {
                    JSONArray now = array(key);
                    now.remove(at);
                    Prefs.put(key, now.toString());
                    fill[0].run();
                });
                r.addView(a.iconButton("close", "Remove rule", remove), a.lp(36, 36));
                r.setOnLongClickListener(x -> {
                    remove.run();
                    return true;
                });
                items.addView(r);
            }
        };
        fill[0].run();
    }
    private static JSONArray array(String key) {
        try {
            return new JSONArray(Prefs.str(key, "[]"));
        } catch (JSONException e) {
            return new JSONArray();
        }
    }
    private void addRule(String key, String kind, String title, String hint, Runnable done) {
        LinearLayout box = a.col();
        String[] effects = {"allow", "ask", "deny"};
        int[] sel = {0};
        box.addView(a.segmented(new String[] {"Allow", "Ask", "Deny"}, 0, i -> sel[0] = i), a.lp(Ui.W, Ui.W));
        a.gap(box, 14);
        EditText value = a.input(hint);
        box.addView(value, a.lp(Ui.F, Ui.W));
        a.gap(box, 16);
        Dialog[] d = new Dialog[1];
        LinearLayout actions = a.row();
        actions.setGravity(Gravity.END);
        actions.addView(a.chip("Cancel", () -> d[0].dismiss()));
        a.gap(actions, 10);
        actions.addView(a.primary("Add", () -> {
            String v = value.getText().toString().trim();
            if (v.isEmpty()) {
                a.tip("Enter a value");
                return;
            }
            try {
                JSONArray arr = array(key);
                arr.put(new JSONObject().put("kind", kind).put("effect", effects[sel[0]]).put("value", v));
                Prefs.put(key, arr.toString());
            } catch (JSONException ignored) {
            }
            d[0].dismiss();
            done.run();
        }));
        box.addView(actions, a.lp(Ui.F, Ui.W));
        d[0] = a.sheet("Add rule · " + title, box);
        d[0].show();
        a.focus(value);
    }

    // =============================================================== Browser
    void browser() {
        Ui.Page pg = page("browser");
        LinearLayout c = pg.content;
        section(c, "Built-in Browser", null);
        LinearLayout b = card(c);
        String[] links = {"external", "builtin"};
        b.addView(a.settingRow("Open links in", "Where links from the agent's replies open.",
                a.dropdown(new String[] {"External Browser", "Built-in Browser"},
                        index(links, Prefs.str(Prefs.OPEN_LINKS, "builtin")), i -> Prefs.put(Prefs.OPEN_LINKS, links[i]))));
        section(c, "AI Browser", null);
        LinearLayout ab = card(c);
        String[] engines = Browser.available(a) ? new String[] {"chrome", "lightpanda"} : new String[] {"chrome"};
        ab.addView(a.settingRow("Agent browser engine",
                "Chrome (built in) works on every site and shares logins with pages you open for the agent. "
                + "Lightpanda is lighter and faster for simple pages, but big sites like Google may refuse it. "
                + "Off when JavaScript execution is Disabled.",
                a.dropdown(Browser.available(a) ? new String[] {"Chrome (works everywhere)", "Lightpanda (fast, light)"}
                                                : new String[] {"Chrome (works everywhere)"},
                        Math.max(0, index(engines, Prefs.str("browser.engine", "chrome"))),
                        i -> Prefs.put("browser.engine", engines[i]))));
        section(c, "Browser Subagent", null);
        LinearLayout s = card(c);
        String[] js = {"review", "proceed", "disabled"};
        s.addView(a.settingRow("Browser JavaScript execution policy",
                "Controls whether the agent can fetch and search the web without asking.",
                a.dropdown(new String[] {"Request Review", "Always Proceed", "Disabled"},
                        index(js, Prefs.str(Prefs.JS_POLICY, "review")), i -> Prefs.put(Prefs.JS_POLICY, js[i]))));
        a.divider(s);
        s.addView(a.settingRow("Browser actuation rules",
                "Configure allowed and denied URLs for the agent's web requests.", a.chip("Edit", () -> {
                    Ui.Page sub = a.page("Browser actuation rules", "Allow, ask or deny web requests by domain. Shared with "
                                    + "Permissions › Network access rules.");
                    ruleList(sub.content, Prefs.URL_RULES, "url", "URLs", "Domains such as github.com.", "example.com");
                    sub.dialog.show();
                })));
        pg.dialog.show();
    }

    // =============================================================== Environments
    void environments() {
        Ui.Page pg = page("environments");
        LinearLayout c = pg.content;
        section(c, "Developer tools", "A real developer workspace for the agent on this phone: it installs what it needs "
                + "(python, node, git, clang…) and runs it natively.");
        LinearLayout tcard = card(c);
        TextView tstate = a.label("", a.sp(13), Ui.MUTED);
        tstate.setLineSpacing(a.dp(1.5f), 1);
        LinearLayout trow = a.settingRow("Workspace", null, null);
        LinearLayout ttext = (LinearLayout) trow.getChildAt(0);
        a.gap(ttext, 3);
        ttext.addView(tstate);
        tcard.addView(trow);
        Runnable tfill = () -> a.runOnUiThread(() -> {
            if (!Toolbox.possible(a)) tstate.setText("Not available on this phone");
            else if (Toolbox.ready(a)) tstate.setText("Installed");
            else if (Toolbox.busy()) tstate.setText(Toolbox.state + (Toolbox.percent >= 0 ? " " + Toolbox.percent + "%" : ""));
            else if (!Toolbox.state.isEmpty()) tstate.setText(Toolbox.state);
            else tstate.setText("Not installed");
        });
        tfill.run();
        Toolbox.listen(tfill);
        tstate.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(android.view.View v) {}
            public void onViewDetachedFromWindow(android.view.View v) { Toolbox.unlisten(tfill); }
        });
        a.divider(tcard);
        tcard.addView(a.settingRow("Reinstall", "Downloads a fresh copy; installed packages are removed.", a.chip("Reinstall", () ->
                a.confirm("Reinstall developer tools?", "Everything the agent installed is removed and set up again.", "Reinstall", () -> {
                    new Thread(() -> { Toolbox.remove(a); Prefs.put("toolbox.enabled", true); Toolbox.ensure(a); tfill.run(); }).start();
                }))));
        section(c, "Environment variables", "Passed to the agent and to the commands it runs. Values are hidden.");
        LinearLayout card = card(c);
        LinearLayout items = a.col();
        Runnable[] fill = new Runnable[1];
        card.addView(a.settingRow("Variables", "Name and value, like API_URL.", a.chip("Add", () -> addEnv(() -> fill[0].run()))));
        card.addView(items);
        fill[0] = () -> {
            items.removeAllViews();
            JSONObject env = env();
            for (Iterator<String> it = env.keys(); it.hasNext();) {
                String name = it.next();
                a.divider(items);
                LinearLayout r = a.row();
                a.pad(r, 16, 10);
                LinearLayout t = a.col();
                TextView n = a.mono(name, (int) a.sp(14), Ui.TEXT);
                a.oneLine(n);
                t.addView(n);
                a.gap(t, 4);
                String val = env.optString(name);
                t.addView(a.label(val.isEmpty() ? "(empty)" : "••••••••", a.sp(13), Ui.MUTED));
                r.addView(t, a.weight(0, Ui.W));
                Runnable remove = () -> a.confirm("Remove " + name + "?", "The agent will no longer receive it.", "Remove", () -> {
                    JSONObject now = env();
                    now.remove(name);
                    Prefs.put(Prefs.ENV, now.toString());
                    fill[0].run();
                });
                r.addView(a.iconButton("close", "Remove variable", remove), a.lp(36, 36));
                r.setOnLongClickListener(x -> {
                    remove.run();
                    return true;
                });
                items.addView(r);
            }
        };
        fill[0].run();
        note(c, "Variables apply to new agent runs. Names may use letters, digits and underscores.");
        pg.dialog.show();
    }
    private static JSONObject env() {
        try {
            return new JSONObject(Prefs.str(Prefs.ENV, "{}"));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }
    private void addEnv(Runnable done) {
        LinearLayout box = a.col();
        EditText name = a.input("NAME");
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.addView(name, a.lp(Ui.F, Ui.W));
        a.gap(box, 10);
        EditText value = a.input("Value");
        value.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(value, a.lp(Ui.F, Ui.W));
        a.gap(box, 16);
        Dialog[] d = new Dialog[1];
        LinearLayout actions = a.row();
        actions.setGravity(Gravity.END);
        actions.addView(a.chip("Cancel", () -> d[0].dismiss()));
        a.gap(actions, 10);
        actions.addView(a.primary("Add", () -> {
            String n = name.getText().toString().trim();
            if (!n.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                a.tip("Use letters, digits and underscores");
                return;
            }
            try {
                JSONObject now = env();
                now.put(n, value.getText().toString());
                Prefs.put(Prefs.ENV, now.toString());
            } catch (JSONException ignored) {
            }
            d[0].dismiss();
            done.run();
        }));
        box.addView(actions, a.lp(Ui.F, Ui.W));
        d[0] = a.sheet("Add environment variable", box);
        d[0].show();
        a.focus(name);
    }

    // =============================================================== icons
    /** Outline icons (24-unit grid) for the nav and the layout cards. */
    View glyph(String kind, int color, int side) {
        return new View(a) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override
            protected void onDraw(Canvas cv) {
                float s = a.dp(side) / 24f;
                cv.translate(getWidth() / 2f - 12 * s, getHeight() / 2f - 12 * s);
                cv.scale(s, s);
                p.setColor(color);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(1.7f);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeJoin(Paint.Join.ROUND);
                Path path = new Path();
                switch (kind) {
                    case "general": // sliders
                        cv.drawLine(4, 7, 20, 7, p);
                        cv.drawLine(4, 17, 20, 17, p);
                        fillCircle(cv, 9, 7);
                        fillCircle(cv, 15, 17);
                        break;
                    case "appearance": // half-filled circle
                        cv.drawCircle(12, 12, 8, p);
                        path.addArc(new RectF(4, 4, 20, 20), 90, 180);
                        p.setStyle(Paint.Style.FILL);
                        cv.drawPath(path, p);
                        break;
                    case "voice": // mic
                        cv.drawRoundRect(new RectF(9, 3, 15, 14), 3, 3, p);
                        path.addArc(new RectF(5.5f, 7, 18.5f, 17.5f), 0, 180);
                        cv.drawPath(path, p);
                        cv.drawLine(12, 17.5f, 12, 21, p);
                        break;
                    case "keyboard":
                        cv.drawRoundRect(new RectF(3, 6, 21, 18), 2.5f, 2.5f, p);
                        for (int i = 0; i < 4; i++) cv.drawPoint(7 + i * 3.3f, 10, p);
                        cv.drawLine(8, 14, 16, 14, p);
                        break;
                    case "notifications": // bell
                        path.moveTo(6, 16.5f);
                        path.lineTo(6, 11);
                        path.cubicTo(6, 7, 8.5f, 4.5f, 12, 4.5f);
                        path.cubicTo(15.5f, 4.5f, 18, 7, 18, 11);
                        path.lineTo(18, 16.5f);
                        path.close();
                        cv.drawPath(path, p);
                        cv.drawLine(10, 19.5f, 14, 19.5f, p);
                        break;
                    case "models": // OpenCode round O (same mark as the app logo), outline style
                        cv.drawCircle(12, 12, 8.2f, p);
                        break;
                    case "usage": // bars
                        cv.drawLine(6, 19, 6, 13, p);
                        cv.drawLine(12, 19, 12, 6, p);
                        cv.drawLine(18, 19, 18, 10, p);
                        break;
                    case "permissions": // shield
                        path.moveTo(12, 3);
                        path.lineTo(19, 6);
                        path.lineTo(19, 11);
                        path.cubicTo(19, 16, 16, 19, 12, 21);
                        path.cubicTo(8, 19, 5, 16, 5, 11);
                        path.lineTo(5, 6);
                        path.close();
                        cv.drawPath(path, p);
                        break;
                    case "browser": // globe
                        cv.drawCircle(12, 12, 8.5f, p);
                        cv.drawOval(new RectF(8.5f, 3.5f, 15.5f, 20.5f), p);
                        cv.drawLine(3.5f, 12, 20.5f, 12, p);
                        break;
                    case "environments": // server
                        cv.drawRoundRect(new RectF(4, 4, 20, 11), 2, 2, p);
                        cv.drawRoundRect(new RectF(4, 13, 20, 20), 2, 2, p);
                        fillCircle(cv, 7.5f, 7.5f);
                        fillCircle(cv, 7.5f, 16.5f);
                        break;
                    case "feedback": // speech bubble
                        path.moveTo(4, 5);
                        path.lineTo(20, 5);
                        path.lineTo(20, 16);
                        path.lineTo(10, 16);
                        path.lineTo(6, 20);
                        path.lineTo(6, 16);
                        path.lineTo(4, 16);
                        path.close();
                        cv.drawPath(path, p);
                        break;
                    case "briefcase":
                        cv.drawRoundRect(new RectF(3, 7.5f, 21, 19), 2, 2, p);
                        path.moveTo(8.5f, 7.5f);
                        path.lineTo(8.5f, 5);
                        path.lineTo(15.5f, 5);
                        path.lineTo(15.5f, 7.5f);
                        cv.drawPath(path, p);
                        break;
                    case "tools": // crossed hammer + wrench
                        cv.drawLine(5, 19, 15, 9, p);
                        path.moveTo(12.5f, 6.5f);
                        path.lineTo(15, 4);
                        path.lineTo(20, 9);
                        path.lineTo(17.5f, 11.5f);
                        path.close();
                        cv.drawPath(path, p);
                        cv.drawLine(19, 19, 9.5f, 9.5f, p);
                        cv.drawCircle(7.5f, 7.5f, 3, p);
                        break;
                    case "chev":
                        path.moveTo(9, 5);
                        path.lineTo(16, 12);
                        path.lineTo(9, 19);
                        cv.drawPath(path, p);
                        break;
                    case "external":
                        path.moveTo(10, 5);
                        path.lineTo(5, 5);
                        path.lineTo(5, 19);
                        path.lineTo(19, 19);
                        path.lineTo(19, 14);
                        cv.drawPath(path, p);
                        cv.drawLine(12, 12, 19, 5, p);
                        cv.drawLine(14, 5, 19, 5, p);
                        cv.drawLine(19, 5, 19, 10, p);
                        break;
                    default:
                        cv.drawCircle(12, 12, 7, p);
                }
            }
            void fillCircle(Canvas cv, float x, float y) {
                Paint f = new Paint(p);
                f.setStyle(Paint.Style.FILL);
                f.setColor(Ui.BG);
                cv.drawCircle(x, y, 2.4f, f);
                cv.drawCircle(x, y, 2.4f, p);
            }
        };
    }
}
