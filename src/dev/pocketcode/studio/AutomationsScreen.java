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
    /** Redraws whatever shows automations: the list page, or the inline card in a chat. */
    private Runnable refresh = () -> {
        if (list != null)
            fill();
    };
    static final String[] SCHEDULES = {"manual", "hourly", "daily", "weekly"};
    static final String[] SCHEDULE_LABELS = {"Manual", "Hourly", "Daily", "Weekly"};
    static final String[] DAYS = {"Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"};
    static final String[] RUNS = {"same", "new"};
    static final String[] RUNS_LABELS = {"Its conversation (where it was made)", "New conversation each run"};

    AutomationsScreen(MainActivity a) {
        this.a = a;
    }

    // ------------------------------------------------------------- storage
    JSONArray all() {
        return AutomationReceiver.all(a);
    }
    void save(JSONArray arr) {
        Prefs.put(Prefs.AUTOMATIONS, arr.toString());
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
        JSONArray arr = all();
        int i = indexOf(arr, o.optString("id"));
        try {
            if (i >= 0)
                arr.put(i, o);
            else
                arr.put(o);
        } catch (JSONException ignored) {
        }
        save(arr);
        AutomationReceiver.schedule(a, o);
    }
    void delete(String id) {
        JSONArray arr = all();
        int i = indexOf(arr, id);
        if (i >= 0)
            arr.remove(i);
        save(arr);
        AutomationReceiver.cancel(a, id);
    }

    /**
     * Call from MainActivity.onCreate / onNewIntent: if the intent carries extra "automation" (id), runs it via
     * a.runPrompt and removes the extra. Returns true when it handled one.
     */
    static boolean handle(MainActivity a, Intent intent) {
        String id = intent == null ? null : intent.getStringExtra(AutomationReceiver.EXTRA);
        if (id == null)
            return false;
        intent.removeExtra(AutomationReceiver.EXTRA);
        AutomationReceiver.clearNotification(a, id);
        JSONObject o = AutomationReceiver.find(a, id);
        if (o == null)
            return false;
        new AutomationsScreen(a).run(o);
        return true;
    }
    /** Runs an automation now: records lastRun and starts the conversation. */
    void run(JSONObject o) {
        try {
            o.put("lastRun", System.currentTimeMillis());
        } catch (JSONException ignored) {
        }
        JSONArray arr = all();
        int i = indexOf(arr, o.optString("id"));
        if (i >= 0) {
            try {
                arr.put(i, o);
            } catch (JSONException ignored) {
            }
            save(arr);
        }
        String chat = "new".equals(o.optString("runsIn", "same")) ? "" : o.optString("chat", "");
        a.runPrompt(o.optString("project", ""), o.optString("prompt"), o.optString("id"), chat);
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
        list = a.col();
        page.content.addView(list, a.lp(Ui.F, Ui.W));
        fill();
        page.dialog.show();
    }
    private void fill() {
        list.removeAllViews();
        JSONArray arr = all();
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
    static String scheduleText(JSONObject o) {
        String s = o.optString("schedule", "manual");
        String t = o.optString("time", "09:00");
        if ("hourly".equals(s))
            return "Every hour";
        if ("daily".equals(s))
            return "Daily at " + t;
        if ("weekly".equals(s))
            return "Weekly on " + DAYS[Math.max(0, Math.min(6, o.optInt("day", 2) - 1))] + " at " + t;
        return "Manual";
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
        head.addView(!enabled ? pill("Paused", Ui.YELLOW) : manual ? pill("Manual", Ui.NAV) : pill("Scheduled", Ui.BLUE));
        c.addView(head);
        a.gap(c, 6);
        String meta = scheduleText(o) + "  ·  " + projectLabel(o.optString("project", ""));
        long next = AutomationReceiver.next(o, System.currentTimeMillis());
        if (next > 0)
            meta += "\nNext run " + new SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault()).format(new Date(next));
        long last = o.optLong("lastRun", 0);
        if (last > 0)
            meta += (next > 0 ? "  ·  " : "\n") + "Last run " + Artifacts.ago(last);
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
        actions.addView(a.primary("Run now", () -> {
            if (page != null)
                page.dialog.dismiss();
            run(o);
        }));
        a.gap(actions, 8);
        actions.addView(a.chip(enabled ? "Pause" : "Resume", () -> {
            try {
                o.put("enabled", !enabled);
            } catch (JSONException ignored) {
            }
            upsert(o);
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
        actions.addView(a.chip("Edit", () -> edit(o)));
        a.gap(actions, 8);
        actions.addView(a.chip("Delete", () -> a.confirm("Delete automation?", o.optString("name"), "Delete", () -> {
            delete(o.optString("id"));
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
            JSONObject o = AutomationReceiver.find(a, id);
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
        final JSONObject o;
        try {
            o = existing == null ? new JSONObject().put("id", "a" + System.currentTimeMillis()).put("enabled", true)
                                 : new JSONObject(existing.toString());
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
        Runnable vis = () -> {
            boolean timed = "daily".equals(schedule[0]) || "weekly".equals(schedule[0]);
            boolean weekly = "weekly".equals(schedule[0]);
            timeRow.setVisibility(timed ? View.VISIBLE : View.GONE);
            timeLine.setVisibility(timed ? View.VISIBLE : View.GONE);
            dayRow.setVisibility(weekly ? View.VISIBLE : View.GONE);
            dayLine.setVisibility(weekly ? View.VISIBLE : View.GONE);
        };
        card.addView(a.settingRow("Schedule", "When it runs", a.dropdown(SCHEDULE_LABELS, index(SCHEDULES, schedule[0]), i -> {
            schedule[0] = SCHEDULES[i];
            vis.run();
        })));
        card.addView(dayLine, new LinearLayout.LayoutParams(Ui.F, Math.max(1, a.dp(.8f))));
        card.addView(dayRow);
        card.addView(timeLine, new LinearLayout.LayoutParams(Ui.F, Math.max(1, a.dp(.8f))));
        card.addView(timeRow);
        a.divider(card);
        final String[] runs = {o.optString("runsIn", "same")};
        card.addView(a.settingRow("Runs in", null, a.dropdown(RUNS_LABELS, index(RUNS, runs[0]), i -> runs[0] = RUNS[i])));
        vis.run();
        c.addView(card, a.lp(Ui.F, Ui.W));
        a.gap(c, 24);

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
            try {
                o.put("name", n).put("prompt", p).put("project", project[0]).put("schedule", schedule[0])
                        .put("time", time[0]).put("day", day[0]).put("runsIn", runs[0]);
            } catch (JSONException e) {
                return;
            }
            upsert(o);
            a.hideIme();
            pg.dialog.dismiss();
            refresh.run();
        }));
        c.addView(bar, a.lp(Ui.F, Ui.W));
        pg.dialog.show();
    }
}
