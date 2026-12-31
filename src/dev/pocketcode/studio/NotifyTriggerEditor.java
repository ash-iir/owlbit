package dev.pocketcode.studio;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.*;
import java.util.*;
import org.json.*;

/**
 * Self-contained "When a notification arrives" block of the automation editor (AutomationsScreen.edit): on/off,
 * app (picker over launchable apps, with search), "contains" text, cooldown, and an "Allow notification access" row
 * while access is off. {@link #error()} says what is missing; {@link #apply} writes or removes the "trigger" field.
 */
final class NotifyTriggerEditor {
    private static final String[] COOL_LABELS = {"Every time", "1 min", "5 min", "15 min", "1 hour"};
    private static final int[] COOL = {0, 1, 5, 15, 60};

    private final MainActivity a;
    private boolean on;
    private String app = "", appLabel = "";
    private int cool = 5;
    private EditText contains;

    private NotifyTriggerEditor(MainActivity a) {
        this.a = a;
    }

    /** Adds the block to {@code parent}, filled from automation {@code o}'s "trigger". */
    static NotifyTriggerEditor add(MainActivity a, LinearLayout parent, JSONObject o) {
        NotifyTriggerEditor e = new NotifyTriggerEditor(a);
        JSONObject t = o == null ? null : o.optJSONObject("trigger");
        if (t != null && "notification".equals(t.optString("type"))) {
            e.on = true;
            e.app = t.optString("app", "");
            e.appLabel = t.optString("appLabel", "");
            e.cool = Math.max(0, t.optInt("cooldownMin", 5));
        }
        e.build(parent, t);
        return e;
    }

    private void build(LinearLayout parent, JSONObject t) {
        parent.addView(a.sectionTitle("When a notification arrives"));
        a.gap(parent, 4);
        parent.addView(a.label("Also run this automation when a matching notification arrives on this phone. "
                + "Its app, title and text are added to the prompt.", a.sp(13.5f), Ui.MUTED));
        a.gap(parent, 10);
        LinearLayout card = a.card();
        LinearLayout body = a.col();
        card.addView(a.settingRow("Run on a notification", null, a.toggle(on, v -> {
            on = v;
            body.setVisibility(v ? View.VISIBLE : View.GONE);
        })));

        // access row: shown while access is off, hidden once the user comes back with it allowed
        LinearLayout access = a.col();
        a.divider(access);
        access.addView(a.settingRow("Allow notification access",
                "Owlbit needs it to see notifications. If Android calls it a restricted setting: App info \u203a \u22ee \u203a "
                        + "Allow restricted settings.",
                a.chip("Allow", () -> NotifyWatcher.openSettings(a))));
        access.setVisibility(NotifyWatcher.granted(a) ? View.GONE : View.VISIBLE);
        access.getViewTreeObserver().addOnWindowFocusChangeListener(new ViewTreeObserver.OnWindowFocusChangeListener() {
            @Override
            public void onWindowFocusChanged(boolean hasFocus) {
                if (hasFocus)
                    access.setVisibility(NotifyWatcher.granted(a) ? View.GONE : View.VISIBLE);
            }
        });
        body.addView(access);

        a.divider(body);
        TextView appChip = a.chip(appText(), () -> {});
        appChip.setOnClickListener(v -> pickApp(appChip));
        body.addView(a.settingRow("App", "Whose notifications", appChip));
        a.divider(body);
        LinearLayout hasBox = a.col();
        a.pad(hasBox, 12, 10);
        hasBox.addView(a.label("Contains (optional)", a.ts(14.5f), Ui.TEXT));
        a.gap(hasBox, 8);
        contains = a.input("e.g. invoice, delivered, a name");
        contains.setText(t == null ? "" : t.optString("contains", ""));
        hasBox.addView(contains, a.lp(Ui.F, Ui.W));
        body.addView(hasBox);
        a.divider(body);
        int ci = 2;
        for (int i = 0; i < COOL.length; i++)
            if (COOL[i] == cool)
                ci = i;
        if (COOL[ci] != cool)
            cool = 5; // an odd value set by the agent shows as the default until changed
        body.addView(a.settingRow("At most", "How often it may run from notifications",
                a.dropdown(COOL_LABELS, ci, i -> cool = COOL[i])));
        body.setVisibility(on ? View.VISIBLE : View.GONE);
        card.addView(body);
        parent.addView(card, a.lp(Ui.F, Ui.W));
        a.gap(parent, 24);
    }

    private String appText() {
        return app.isEmpty() ? "Any app   \u02c5" : (appLabel.isEmpty() ? app : appLabel) + "   \u02c5";
    }

    /** Searchable list of launchable apps; "Any app" clears the filter. */
    private void pickApp(TextView chip) {
        Ui.Page pg = a.page("Choose app", null);
        EditText q = a.input("Search apps");
        pg.content.addView(q, a.lp(Ui.F, Ui.W));
        a.gap(pg.content, 12);
        LinearLayout results = a.col();
        pg.content.addView(results, a.lp(Ui.F, Ui.W));
        results.addView(a.label("Loading\u2026", a.sp(14), Ui.MUTED), a.lp(Ui.F, 44));
        final List<String[]> apps = new ArrayList<>(); // {label, package}
        Runnable fill = () -> {
            results.removeAllViews();
            String s = q.getText().toString().trim().toLowerCase(Locale.ROOT);
            if (s.isEmpty())
                results.addView(row("Any app", "Every app (then \u201cContains\u201d is needed)", () -> {
                    app = "";
                    appLabel = "";
                    chip.setText(appText());
                    pg.dialog.dismiss();
                }), a.lp(Ui.F, Ui.W));
            int n = 0;
            for (String[] x : apps) {
                if (!s.isEmpty() && !x[0].toLowerCase(Locale.ROOT).contains(s) && !x[1].toLowerCase(Locale.ROOT).contains(s))
                    continue;
                if (n++ >= 200)
                    break;
                results.addView(row(x[0], x[1], () -> {
                    app = x[1];
                    appLabel = x[0];
                    chip.setText(appText());
                    pg.dialog.dismiss();
                }), a.lp(Ui.F, Ui.W));
            }
            if (n == 0 && !s.isEmpty())
                results.addView(a.label("No apps found", a.sp(14), Ui.MUTED), a.lp(Ui.F, 44));
        };
        q.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int st, int c, int af) {}
            public void onTextChanged(CharSequence s, int st, int b, int c) {}
            public void afterTextChanged(Editable s) {
                fill.run();
            }
        });
        new Thread(() -> {
            List<String[]> found = launchable();
            a.runOnUiThread(() -> {
                apps.addAll(found);
                fill.run();
            });
        }, "app-list").start();
        pg.dialog.show();
    }

    private View row(String title, String sub, Runnable click) {
        LinearLayout r = a.col();
        a.pad(r, 10, 8);
        TextView t = a.label(title, a.sp(15.5f), Ui.TEXT);
        a.oneLine(t);
        r.addView(t);
        a.gap(r, 3);
        TextView d = a.label(sub, a.sp(13), Ui.MUTED);
        a.oneLine(d);
        r.addView(d);
        a.press(r, 0, 12, 0, click);
        return r;
    }

    /** {label, package} of every app with a launcher icon (not Owlbit), sorted by label. */
    private List<String[]> launchable() {
        List<String[]> out = new ArrayList<>();
        try {
            PackageManager pm = a.getPackageManager();
            Set<String> seen = new HashSet<>();
            seen.add(a.getPackageName());
            for (ResolveInfo ri : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
                String pkg = ri.activityInfo == null ? null : ri.activityInfo.packageName;
                if (pkg == null || !seen.add(pkg))
                    continue;
                CharSequence l = ri.loadLabel(pm);
                out.add(new String[] {l == null || l.length() == 0 ? pkg : l.toString(), pkg});
            }
        } catch (Exception ignored) {
        }
        Collections.sort(out, (x, y) -> x[0].compareToIgnoreCase(y[0]));
        return out;
    }

    /** What keeps the trigger from saving, or null. */
    String error() {
        if (on && app.isEmpty() && contains.getText().toString().trim().isEmpty())
            return "Pick an app or enter text the notification contains";
        return null;
    }

    /** Writes the "trigger" field into {@code x} (removes it when off). */
    void apply(JSONObject x) throws JSONException {
        if (!on) {
            x.remove("trigger");
            return;
        }
        JSONObject t = new JSONObject().put("type", "notification").put("cooldownMin", cool);
        if (!app.isEmpty()) {
            t.put("app", app);
            if (!appLabel.isEmpty())
                t.put("appLabel", appLabel);
        }
        String has = contains.getText().toString().trim();
        if (!has.isEmpty())
            t.put("contains", has);
        x.put("trigger", t);
    }
}
