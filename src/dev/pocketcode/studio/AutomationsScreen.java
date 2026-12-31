package dev.pocketcode.studio;

import android.app.TimePickerDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.*;

/** Automations page (list, new, edit, run now, pause/resume, delete) + scheduling via AutomationReceiver. */
final class AutomationsScreen {
    final MainActivity a;
    private Ui.Page page;
    private LinearLayout list;
    /** The "Start from a template" section above the list (rebuilt with it). */
    private LinearLayout templates;
    /** Whether the template section is expanded once the user has automations (collapsed by default then). */
    private boolean templatesOpen;
    /** Redraws whatever shows automations: the list page, or the inline card in a chat. */
    private Runnable refresh = () -> {
        if (list != null)
            fill();
    };
    static final String[] SCHEDULES = {"manual", "hourly", "daily", "weekly", AutomationRun.WATCH};
    static final String[] SCHEDULE_LABELS = {"Manual", "Hourly", "Daily", "Weekly", "Watch (every \u2026)"};
    static final String[] DAYS = {"Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"};
    static final String[] RUNS = {"same", "new"};
    static final String[] RUNS_LABELS = {"Its conversation (where it was made)", "New conversation each run"};

    AutomationsScreen(MainActivity a) {
        this.a = a;
    }

    // ------------------------------------------------------------- storage (all writes go through AutomationStore)
    JSONArray all() {
        return AutomationStore.all(a);
    }
    /** Writes back each automation in arr by id (never removes others, never resurrects deleted ones' siblings). */
    void save(JSONArray arr) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null)
                AutomationStore.put(a, o);
        }
    }
    int indexOf(JSONArray arr, String id) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id")))
                return i;
        }
        return -1;
    }
    void upsert(JSONObject o) {
        AutomationStore.put(a, o);
        JSONObject cur = AutomationStore.find(a, o.optString("id"));
        AutomationReceiver.schedule(a, cur != null ? cur : o);
    }
    void delete(String id) {
        AutomationStore.remove(a, id);
        AutomationReceiver.cancel(a, id);
    }
    /** Changes one automation from its stored (fresh) copy and re-arms it; null when it was deleted meanwhile. */
    JSONObject mutate(String id, AutomationStore.Fn fn) {
        JSONObject o = AutomationStore.mutate(a, id, fn);
        if (o != null)
            AutomationReceiver.schedule(a, o);
        return o;
    }

    /**
     * Call from MainActivity.handleIntent (onCreate / onNewIntent): when the intent carries extra "automation" (id),
     * removes it, clears the "Automation due" notification and lets MainActivity start the queued run (the receiver
     * queued it in AutomationQueue). Returns true when the extra was present.
     */
    static boolean handle(MainActivity a, Intent intent) {
        String id = intent == null ? null : intent.getStringExtra(AutomationReceiver.EXTRA);
        if (id == null)
            return false;
        intent.removeExtra(AutomationReceiver.EXTRA);
        if (!id.isEmpty())
            AutomationReceiver.clearNotification(a, id);
        a.drainAutomations();
        return true;
    }
    /** Run now: queues the automation (due now) and lets MainActivity start it once nothing else runs. */
    void run(JSONObject o) {
        String id = o.optString("id", "");
        if (id.isEmpty())
            return;
        AutomationQueue.add(a, id, System.currentTimeMillis(), false);
        if (a.automationRunning() || !a.idle())
            a.tip("Will run when the current task finishes");
        a.drainAutomations();
    }

    // ------------------------------------------------------------- list page
    void show() {
        page = a.page("Automations", "Run prompts on a schedule or on demand. Scheduled runs start on this device.");
        LinearLayout top = a.row();
        top.addView(a.primary("New automation", () -> edit(null)), a.lp(Ui.W, Ui.W));
        page.content.addView(top);
        a.gap(page.content, 20);
        // Android only lets an app open itself from the background with "Display over other apps"
        if (android.os.Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(a)) {
            LinearLayout card = a.card();
            card.addView(a.settingRow("Run on time when Owlbit is closed",
                    "Allow \u201cDisplay over other apps\u201d so a scheduled run opens the app and starts by itself. "
                            + "Without it you get a notification to tap.",
                    a.chip("Allow", () -> {
                        try {
                            a.startActivity(new android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    android.net.Uri.parse("package:" + a.getPackageName())));
                        } catch (Exception ignored) {
                        }
                        page.dialog.dismiss();
                    })));
            page.content.addView(card, a.lp(Ui.F, Ui.W));
            a.gap(page.content, 20);
        }
        templatesOpen = all().length() == 0; // opened from empty: keep the templates open after the first save
        templates = a.col();
        page.content.addView(templates, a.lp(Ui.F, Ui.W));
        list = a.col();
        page.content.addView(list, a.lp(Ui.F, Ui.W));
        fill();
        page.dialog.show();
    }
    private void fill() {
        list.removeAllViews();
        JSONArray arr = all();
        fillTemplates(arr.length() > 0);
        if (arr.length() == 0) {
            LinearLayout card = a.card();
            card.addView(a.settingRow("No automations yet",
                    "Create one to run a prompt hourly, daily, weekly, or whenever you tap Run now.", null));
            list.addView(card, a.lp(Ui.F, Ui.W));
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null)
                continue;
            if (i > 0)
                a.gap(list, 12);
            list.addView(card(o), a.lp(Ui.F, Ui.W));
        }
    }
    /** "Start from a template": always open while there are no automations, collapsible (closed) once there are. */
    private void fillTemplates(boolean any) {
        if (templates == null)
            return;
        templates.removeAllViews();
        boolean open = !any || templatesOpen;
        LinearLayout head = a.row();
        head.addView(a.sectionTitle("Start from a template"), a.weight(0, Ui.W));
        if (any) {
            a.gap(head, 10);
            head.addView(a.chip(open ? "Hide" : "Show", () -> {
                templatesOpen = !templatesOpen;
                fillTemplates(true);
            }));
        }
        templates.addView(head, a.lp(Ui.F, Ui.W));
        a.gap(templates, 10);
        if (open) {
            LinearLayout card = a.card();
            for (int i = 0; i < AutomationTemplates.ROWS.length; i++) {
                final String[] t = AutomationTemplates.ROWS[i];
                if (i > 0)
                    a.divider(card);
                // brief and weekly are one-per-user: an existing one opens instead of making a second
                final JSONObject have = AutomationTemplates.WATCH.equals(t[0]) ? null : AutomationTemplates.find(a, t[0]);
                Runnable go = () -> {
                    JSONObject cur = have == null ? null : AutomationStore.find(a, have.optString("id"));
                    if (cur != null)
                        edit(cur);
                    else
                        edit(null, AutomationTemplates.preset(t[0], null), AutomationTemplates.WATCH.equals(t[0]));
                };
                LinearLayout r = a.settingRow(t[1], t[2], have != null ? a.chip("Open", go) : a.primary("Set up", go));
                a.press(r, 0, 12, 0, go);
                card.addView(r);
            }
            templates.addView(card, a.lp(Ui.F, Ui.W));
            a.gap(templates, 20);
        } else {
            a.gap(templates, 6);
        }
    }
    static String scheduleText(JSONObject o) {
        String on = NotifyWatcher.describe(o.optJSONObject("trigger")); // "On notification from WhatsApp"
        if (!on.isEmpty())
            return "manual".equals(o.optString("schedule", "manual")) ? on : on + "  \u00b7  " + scheduleText(stripTrigger(o));
        String s = o.optString("schedule", "manual");
        String t = o.optString("time", "09:00");
        if ("hourly".equals(s))
            return "Every hour";
        if ("daily".equals(s))
            return "Daily at " + t;
        if (AutomationRun.WATCH.equals(s))
            return "Watching every " + AutomationRun.every(o);
        if ("weekly".equals(s))
            return "Weekly on " + DAYS[Math.max(0, Math.min(6, o.optInt("day", 2) - 1))] + " at " + t;
        return "Manual";
    }
    private static JSONObject stripTrigger(JSONObject o) {
        try {
            JSONObject c = new JSONObject(o.toString());
            c.remove("trigger");
            return c;
        } catch (JSONException e) {
            return new JSONObject();
        }
    }
    private View pill(String text, int color) {
        TextView p = a.label(text, a.sp(12.5f), color);
        p.setTypeface(Ui.medium());
        a.pad(p, 10, 5);
        p.setBackground(a.bg((color & 0x00ffffff) | 0x22000000, 12, 0));
        return p;
    }
    private View card(JSONObject o) {
        LinearLayout c = a.card();
        a.pad(c, 16, 14);
        boolean enabled = o.optBoolean("enabled", true);
        boolean manual = "manual".equals(o.optString("schedule", "manual"));
        LinearLayout head = a.row();
        TextView name = a.label(o.optString("name", "Automation"), a.sp(16.5f), Ui.TEXT);
        name.setTypeface(Ui.medium());
        a.oneLine(name);
        head.addView(name, a.weight(0, Ui.W));
        a.gap(head, 10);
        boolean onNotify = o.optJSONObject("trigger") != null;
        head.addView(!enabled ? pill("Paused", Ui.YELLOW) : manual && onNotify ? pill("On notification", Ui.BLUE)
                : manual ? pill("Manual", Ui.NAV)
                : AutomationRun.isWatch(o) ? pill("Watching", Ui.BLUE) : pill("Scheduled", Ui.BLUE));
        c.addView(head);
        a.gap(c, 6);
        String meta = scheduleText(o) + watchMeta(o) + "  ·  " + projectLabel(o.optString("project", ""));
        long next = AutomationReceiver.next(o, System.currentTimeMillis());
        if (next > 0)
            meta += "\nNext run " + new SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault()).format(new Date(next));
        long last = o.optLong("lastRun", 0);
        long ended = o.optLong("lastEnded", 0);
        boolean done = ended > 0 && ended >= last; // lastRun after lastEnded: a run is still going
        if (last > 0 || ended > 0)
            meta += (next > 0 ? "  ·  " : "\n") + "Last run " + Artifacts.ago(Math.max(last, ended))
                    + (done && !o.optString("lastStatus", "").isEmpty() ? "  ·  " + o.optString("lastStatus", "") : "");
        if (done && !o.optString("lastSummary", "").isEmpty())
            meta += "\n" + o.optString("lastSummary", "");
        TextView m = a.label(meta, a.sp(13.5f), Ui.MUTED);
        c.addView(m);
        String prompt = o.optString("prompt").trim().replace('\n', ' ');
        if (!prompt.isEmpty()) {
            a.gap(c, 8);
            TextView p = a.label(prompt, a.sp(14), Ui.NAV);
            p.setMaxLines(2);
            p.setEllipsize(android.text.TextUtils.TruncateAt.END);
            c.addView(p);
        }
        a.gap(c, 14);
        HorizontalScrollView hs = new HorizontalScrollView(a);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout actions = a.row();
        final String id = o.optString("id");
        actions.addView(a.primary("Run now", () -> {
            JSONObject cur = AutomationStore.find(a, id);
            if (cur == null) {
                refresh.run();
                return;
            }
            if (page != null)
                page.dialog.dismiss();
            run(cur);
        }));
        a.gap(actions, 8);
        actions.addView(a.chip(enabled ? "Pause" : "Resume", () -> {
            mutate(id, x -> x.put("enabled", !enabled)); // only this field; the rest stays as stored now
            refresh.run();
        }));
        a.gap(actions, 8);
        String chatFile = o.optString("chat", "");
        String chatProject = o.optString("project", "").isEmpty() ? MainActivity.SCRATCH : o.optString("project");
        if (!chatFile.isEmpty() && new File(new File(new File(a.projects, chatProject), "chats"), chatFile).isFile()) {
            actions.addView(a.chip("Open chat", () -> {
                if (page != null)
                    page.dialog.dismiss();
                a.openConversation(chatProject, chatFile);
            }));
            a.gap(actions, 8);
        }
        actions.addView(a.chip("Edit", () -> {
            JSONObject cur = AutomationStore.find(a, id);
            if (cur == null)
                refresh.run();
            else
                edit(cur);
        }));
        a.gap(actions, 8);
        actions.addView(a.chip("Delete", () -> a.confirm("Delete automation?", o.optString("name"), "Delete", () -> {
            delete(id);
            refresh.run();
        })));
        hs.addView(actions);
        c.addView(hs);
        return c;
    }

    /**
     * The automation as a card inside a chat (shown under the agent's automation_create/update): the same card as the
     * list page, redrawn in place after Pause/Edit/Delete; a deleted automation leaves a one-line note.
     */
    static View inline(MainActivity a, String id) {
        LinearLayout box = a.col();
        AutomationsScreen s = new AutomationsScreen(a);
        s.refresh = () -> {
            box.removeAllViews();
            JSONObject o = AutomationStore.find(a, id);
            if (o == null) {
                LinearLayout c = a.card();
                a.pad(c, 16, 12);
                c.addView(a.label("Automation deleted", a.sp(13.5f), Ui.MUTED));
                box.addView(c, a.lp(Ui.F, Ui.W));
                return;
            }
            box.addView(s.card(o), a.lp(Ui.F, Ui.W));
        };
        s.refresh.run();
        return box;
    }

    // ------------------------------------------------------------- editor
    /** Project folders, standalone Conversations (SCRATCH) first. */
    private List<String> projectNames() {
        List<String> out = new ArrayList<>();
        File[] dirs = a.projects == null ? null : a.projects.listFiles();
        if (dirs != null)
            for (File d : dirs)
                if (d.isDirectory() && !d.getName().startsWith(".") && !d.getName().equals(MainActivity.SCRATCH))
                    out.add(d.getName());
        Collections.sort(out, String.CASE_INSENSITIVE_ORDER);
        out.add(0, MainActivity.SCRATCH);
        return out;
    }
    static String projectLabel(String p) {
        return p == null || p.isEmpty() || p.equals(MainActivity.SCRATCH) ? "Conversations" : p;
    }
    private static int index(String[] arr, String v) {
        for (int i = 0; i < arr.length; i++)
            if (arr[i].equals(v))
                return i;
        return 0;
    }
    private LinearLayout field(LinearLayout parent, String title, String desc) {
        parent.addView(a.sectionTitle(title));
        if (desc != null) {
            a.gap(parent, 4);
            parent.addView(a.label(desc, a.sp(13.5f), Ui.MUTED));
        }
        a.gap(parent, 10);
        return parent;
    }
    void edit(JSONObject existing) {
        edit(existing, null, false);
    }
    /**
     * The editor. With existing null, {@code preset} (a template, see AutomationTemplates) fills a new automation
     * the user adjusts and saves; {@code focusUrl} puts the cursor in the watch schedule's page field.
     */
    void edit(JSONObject existing, JSONObject preset, boolean focusUrl) {
        final JSONObject o;
        try {
            o = existing != null ? new JSONObject(existing.toString())
                : preset != null ? new JSONObject(preset.toString()).put("id", "a" + System.currentTimeMillis())
                : new JSONObject().put("id", "a" + System.currentTimeMillis()).put("enabled", true);
        } catch (JSONException e) {
            return;
        }
        Ui.Page pg = a.page(existing == null ? "New automation" : "Edit automation",
                "The prompt is sent to the agent in the chosen project each time it runs.");
        LinearLayout c = pg.content;

        field(c, "Name", null);
        EditText name = a.input("e.g. Morning dependency check");
        name.setText(o.optString("name"));
        c.addView(name, a.lp(Ui.F, Ui.W));
        a.gap(c, 22);

        field(c, "Prompt", null);
        EditText prompt = a.input("What should the agent do?");
        prompt.setSingleLine(false);
        prompt.setMinLines(5);
        prompt.setGravity(Gravity.TOP | Gravity.START);
        prompt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        prompt.setText(o.optString("prompt"));
        c.addView(prompt, a.lp(Ui.F, Ui.W));
        a.gap(c, 22);

        LinearLayout card = a.card();
        List<String> names = projectNames();
        String[] projects = names.toArray(new String[0]);
        String[] labels = new String[projects.length];
        for (int i = 0; i < projects.length; i++)
            labels[i] = projectLabel(projects[i]);
        String startProject = o.optString("project", a.project != null ? a.project.root.getName() : projects[0]);
        final String[] project = {startProject.isEmpty() ? MainActivity.SCRATCH : startProject};
        if (!names.contains(project[0]))
            project[0] = projects[0];
        card.addView(a.settingRow("Project", "Where the agent works", a.dropdown(labels, names.indexOf(project[0]), i -> {
            if (!project[0].equals(projects[i]))
                o.remove("chat"); // another project: its runs start their own conversation there
            project[0] = projects[i];
        })));
        a.divider(card);

        final String[] schedule = {o.optString("schedule", "manual")};
        final String[] time = {o.optString("time", "09:00")};
        final int[] day = {o.optInt("day", Calendar.MONDAY)};
        LinearLayout timeRow = a.settingRow("Time", "Local time on this phone", null);
        TextView timeChip = a.chip(time[0], () -> {});
        timeChip.setOnClickListener(v -> {
            String[] t = time[0].split(":");
            int h = 9, m = 0;
            try {
                h = Integer.parseInt(t[0]);
                m = Integer.parseInt(t[1]);
            } catch (Exception ignored) {
            }
            new TimePickerDialog(a, (tp, hh, mm) -> {
                time[0] = String.format(Locale.ROOT, "%02d:%02d", hh, mm);
                timeChip.setText(time[0]);
            }, h, m, true).show();
        });
        a.gap(timeRow, 12);
        timeRow.addView(timeChip, a.lp(Ui.W, Ui.W));
        View timeLine = new View(a);
        timeLine.setBackgroundColor(Ui.LINE);
        LinearLayout dayRow = a.settingRow("Day", null, a.dropdown(DAYS, Math.max(0, Math.min(6, day[0] - 1)), i -> day[0] = i + 1));
        View dayLine = new View(a);
        dayLine.setBackgroundColor(Ui.LINE);
        WatchRows watch = new WatchRows(o);
        Runnable vis = () -> {
            boolean timed = "daily".equals(schedule[0]) || "weekly".equals(schedule[0]);
            boolean weekly = "weekly".equals(schedule[0]);
            timeRow.setVisibility(timed ? View.VISIBLE : View.GONE);
            timeLine.setVisibility(timed ? View.VISIBLE : View.GONE);
            dayRow.setVisibility(weekly ? View.VISIBLE : View.GONE);
            dayLine.setVisibility(weekly ? View.VISIBLE : View.GONE);
            watch.show(AutomationRun.WATCH.equals(schedule[0]));
        };
        card.addView(a.settingRow("Schedule", "When it runs", a.dropdown(SCHEDULE_LABELS, index(SCHEDULES, schedule[0]), i -> {
            schedule[0] = SCHEDULES[i];
            vis.run();
        })));
        card.addView(dayLine, new LinearLayout.LayoutParams(Ui.F, Math.max(1, a.dp(.8f))));
        card.addView(dayRow);
        card.addView(timeLine, new LinearLayout.LayoutParams(Ui.F, Math.max(1, a.dp(.8f))));
        card.addView(timeRow);
        watch.attach(card);
        a.divider(card);
        final String[] runs = {o.optString("runsIn", "same")};
        card.addView(a.settingRow("Runs in", null, a.dropdown(RUNS_LABELS, index(RUNS, runs[0]), i -> runs[0] = RUNS[i])));
        vis.run();
        c.addView(card, a.lp(Ui.F, Ui.W));
        a.gap(c, 24);
        final NotifyTriggerEditor notifyTrigger = NotifyTriggerEditor.add(a, c, o); // "When a notification arrives"

        LinearLayout bar = a.row();
        if (existing != null) {
            bar.addView(a.chip("Delete", () -> a.confirm("Delete automation?", o.optString("name"), "Delete", () -> {
                delete(o.optString("id"));
                pg.dialog.dismiss();
                refresh.run();
            })));
        }
        a.spacer(bar);
        bar.addView(a.chip("Cancel", pg.dialog::dismiss));
        a.gap(bar, 10);
        bar.addView(a.primary("Save", () -> {
            String n = name.getText().toString().trim(), p = prompt.getText().toString().trim();
            if (n.isEmpty() || p.isEmpty()) {
                a.tip("Name and prompt are required");
                return;
            }
            String watchProblem = watch.error(schedule[0]);
            if (watchProblem == null)
                watchProblem = notifyTrigger.error();
            if (watchProblem != null) {
                a.tip(watchProblem);
                return;
            }
            if (existing == null) {
                try {
                    o.put("name", n).put("prompt", p).put("project", project[0]).put("schedule", schedule[0])
                            .put("time", time[0]).put("day", day[0]).put("runsIn", runs[0]);
                    watch.apply(o, schedule[0]);
                    notifyTrigger.apply(o);
                } catch (JSONException e) {
                    return;
                }
                upsert(o);
            } else {
                // only the fields this editor shows; enabled/lastRun/etc. keep whatever is stored now
                final boolean dropChat = !o.has("chat") && existing.has("chat");
                JSONObject cur = mutate(o.optString("id"), x -> {
                    x.put("name", n).put("prompt", p).put("project", project[0]).put("schedule", schedule[0])
                            .put("time", time[0]).put("day", day[0]).put("runsIn", runs[0]);
                    watch.apply(x, schedule[0]);
                    notifyTrigger.apply(x);
                    if (dropChat)
                        x.remove("chat");
                });
                if (cur == null) {
                    a.tip("This automation was deleted");
                    pg.dialog.dismiss();
                    refresh.run();
                    return;
                }
            }
            a.hideIme();
            pg.dialog.dismiss();
            refresh.run();
        }));
        c.addView(bar, a.lp(Ui.F, Ui.W));
        pg.dialog.show();
        if (focusUrl && existing == null && AutomationRun.WATCH.equals(schedule[0]))
            a.focus(watch.url);
    }
    // ------------------------------------------------------------- watch schedule (self-contained editor block)
    /** The editor rows of a "watch" schedule: check interval and optional page URL (AutomationRun). */
    private final class WatchRows {
        final String[] every = new String[1];
        final View line = new View(a), urlLine = new View(a);
        final LinearLayout everyRow, urlBox;
        final EditText url;

        WatchRows(JSONObject o) {
            every[0] = AutomationRun.every(o);
            int sel = 2;
            for (int i = 0; i < AutomationRun.EVERY.length; i++)
                if (AutomationRun.EVERY[i].equals(every[0]))
                    sel = i;
            everyRow = a.settingRow("Check", "Speaks only when something changed",
                    a.dropdown(AutomationRun.EVERY_LABELS, sel, i -> every[0] = AutomationRun.EVERY[i]));
            urlBox = a.col();
            urlBox.addView(a.settingRow("Page to watch (optional)",
                    "The app checks this page itself and runs the prompt only when its text changed", null));
            url = a.input("https://\u2026");
            url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            url.setText(AutomationRun.url(o));
            LinearLayout.LayoutParams lp = a.lp(Ui.F, Ui.W);
            lp.setMargins(a.dp(12), 0, a.dp(12), a.dp(12));
            urlBox.addView(url, lp);
            line.setBackgroundColor(Ui.LINE);
            urlLine.setBackgroundColor(Ui.LINE);
        }
        void attach(LinearLayout card) {
            card.addView(line, new LinearLayout.LayoutParams(Ui.F, Math.max(1, a.dp(.8f))));
            card.addView(everyRow);
            card.addView(urlLine, new LinearLayout.LayoutParams(Ui.F, Math.max(1, a.dp(.8f))));
            card.addView(urlBox);
        }
        void show(boolean on) {
            int v = on ? View.VISIBLE : View.GONE;
            line.setVisibility(v);
            everyRow.setVisibility(v);
            urlLine.setVisibility(v);
            urlBox.setVisibility(v);
        }
        /** A problem to show instead of saving, or null. */
        String error(String schedule) {
            String u = url.getText().toString().trim();
            if (AutomationRun.WATCH.equals(schedule) && !u.isEmpty() && !u.matches("(?i)https?://\\S+"))
                return "The page to watch must start with http:// or https://";
            return null;
        }
        /** Writes every/url for a watch schedule (a new url drops the stored page hash); other schedules keep them. */
        void apply(JSONObject x, String schedule) throws JSONException {
            if (!AutomationRun.WATCH.equals(schedule))
                return;
            String u = url.getText().toString().trim();
            x.put("every", every[0]);
            if (!u.equals(AutomationRun.url(x))) {
                x.remove("watchHash");
                x.remove("watchPending");
                x.remove("watchError");
            }
            if (u.isEmpty())
                x.remove("url");
            else
                x.put("url", u);
        }
    }
    /** Card meta after "Watching every 1h": "  ·  last checked 5m ago" (or the last check's problem). */
    static String watchMeta(JSONObject o) {
        if (!AutomationRun.isWatch(o))
            return "";
        long last = Math.max(o.optLong("lastChecked", 0), o.optLong("lastRun", 0));
        String s = "  \u00b7  last checked " + (last > 0 ? Artifacts.ago(last) : "never");
        if (!o.optString("watchError", "").isEmpty() && o.optLong("lastChecked", 0) >= o.optLong("lastRun", 0))
            s += " (couldn\u2019t load the page)";
        return s;
    }
}
