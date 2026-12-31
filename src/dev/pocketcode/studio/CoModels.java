package dev.pocketcode.studio;

import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Co mode member models: which model the co-workers (and the verifier) run, separate from the chat/coordinator model.
 * A choice is stored as a spec string "provider/model" or "provider/model#level" ({@link Prefs#CO_MODEL},
 * {@link Prefs#CO_VERIFIER_MODEL}); "" means "same as chat model" (co-workers) or "same as co-workers" (verifier).
 * The picker sheet mirrors MainActivity.modelSheet (same rows, thinking-level pills) with an extra "Same as…" row and
 * All / Free / Connected filters.
 */
final class CoModels {
    private CoModels() {}

    /** Spec of the chat model the user has now (provider/model#level). */
    static String chatSpec(MainActivity a) {
        String lv = a.currentEffort();
        return a.settings.id() + (lv.isEmpty() ? "" : "#" + lv);
    }
    static String specId(String spec) {
        int h = spec.lastIndexOf('#');
        return h > 0 ? spec.substring(0, h) : spec;
    }
    static String specLevel(String spec) {
        int h = spec.lastIndexOf('#');
        return h > 0 ? spec.substring(h + 1) : "";
    }

    /**
     * Engine settings for a spec, built like MainActivity.selectModel/useModel build the chat settings. Returns a copy
     * of the chat settings when the spec is empty or its model is no longer allowed/available.
     */
    static Engine.Settings resolve(MainActivity a, String spec) {
        Engine.Settings chat = copy(a.settings);
        if (spec == null || spec.isEmpty() || a.engine == null)
            return chat;
        String id = specId(spec);
        Catalog.Model m;
        try {
            m = a.engine.catalog.lookup.get(id);
            if (m == null || !a.allowed(id))
                return chat;
        } catch (Exception e) {
            return chat;
        }
        Engine.Settings s = new Engine.Settings();
        s.provider = m.provider.id;
        s.model = m.id;
        s.url = m.provider.id.equals("studio") ? a.customUrl : "";
        s.key = m.free() ? "" : a.sessionKeys.getOrDefault(m.provider.id, "");
        List<String> levels = a.efforts(m);
        String lv = specLevel(spec);
        s.effort = levels.isEmpty() ? "" : levels.contains(lv) ? lv : a.defaultEffort(m);
        return s;
    }
    static Engine.Settings copy(Engine.Settings src) {
        Engine.Settings s = new Engine.Settings();
        s.provider = src.provider;
        s.model = src.model;
        s.url = src.url;
        s.key = src.key;
        s.effort = src.effort;
        return s;
    }
    /** Spec the resolved settings really use (so state.json records what ran, after any fallback). */
    static String specOf(Engine.Settings s) {
        return s.id() + (s.effort == null || s.effort.isEmpty() ? "" : "#" + s.effort);
    }
    /** "Model name · Level" for the live view and the settings row. */
    static String label(MainActivity a, Engine.Settings s) {
        Catalog.Model m = a.engine == null ? null : a.engine.catalog.lookup.get(s.id());
        String name;
        if (s.model.equals(Engine.Settings.DEFAULT_MODEL))
            name = "DeepSeek Flash";
        else if (s.model.equals("big-pickle"))
            name = "Big Pickle";
        else
            name = m != null && m.name != null && !m.name.isEmpty() ? m.name : s.model;
        String lv = MainActivity.effortLabel(s.effort);
        return name + (lv.isEmpty() ? "" : " · " + lv);
    }
    /** Settings-row text for a stored choice: "Same as chat model" or the model (with a note if it fell back). */
    static String choiceLabel(MainActivity a, String spec, String same) {
        if (spec == null || spec.isEmpty())
            return same;
        if (a.engine == null || a.engine.catalog.all.isEmpty())
            return specId(spec);
        if (!a.allowed(specId(spec)))
            return same + " (chosen model unavailable)";
        return label(a, resolve(a, spec));
    }

    /**
     * model sheet for a Co mode role. {@code picked} gets "" for the "same as" row, otherwise the
     * spec "provider/model[#level]".
     */
    static void pick(MainActivity a, String title, String current, String sameLabel, Consumer<String> picked) {
        a.hideIme();
        if (a.engine == null || a.engine.catalog.all.isEmpty()) {
            a.whenModels(() -> pick(a, title, current, sameLabel, picked));
            return;
        }
        Ui.SheetDialog d = a.new SheetDialog();
        LinearLayout box = a.col();
        LinearLayout head = a.row();
        head.setPadding(a.dp(20), 0, a.dp(12), 0);
        head.addView(a.caps(title), a.weight(0, 34));
        int[] filter = {0};
        LinearLayout list = a.col();
        list.setPadding(a.dp(8), 0, a.dp(8), a.dp(4));
        Runnable[] fill = new Runnable[1];
        head.addView(a.segmented(new String[] {"All", "Free", "Connected"}, 0, i -> {
            filter[0] = i;
            fill[0].run();
        }), a.lp(Ui.W, Ui.W));
        box.addView(head, a.margin(Ui.F, Ui.W, 0, 0, 0, 6));
        String curId = current == null || current.isEmpty() ? "" : specId(current);
        fill[0] = () -> {
            list.removeAllViews();
            boolean sameOn = curId.isEmpty();
            LinearLayout same = a.row();
            same.setPadding(a.dp(12), 0, a.dp(10), 0);
            TextView sn = a.label(sameLabel, a.ts(13.5f), sameOn ? Ui.TEXT : Ui.NAV);
            a.oneLine(sn);
            same.addView(sn, a.weight(0, 36));
            if (sameOn)
                same.addView(a.ag("check", Ui.TEXT, 16), a.lp(20, 28));
            LinearLayout sameItem = a.col();
            sameItem.addView(same, a.lp(Ui.F, 38));
            sameItem.setBackground(a.bg(sameOn ? Ui.NAV_SEL : 0, 14, 0));
            same.setOnClickListener(v -> {
                d.dismiss();
                picked.accept("");
            });
            list.addView(sameItem, a.margin(Ui.F, Ui.W, 0, 1, 0, 1));
            List<Catalog.Model> models = new ArrayList<>();
            Catalog.Model cur = curId.isEmpty() ? null : a.engine.catalog.lookup.get(curId);
            if (cur != null && a.allowed(cur.full) && keep(cur, filter[0]))
                models.add(cur);
            for (Catalog.Model m : a.engine.catalog.all)
                if (m != cur && a.allowed(m.full) && m.chat() && !m.retired() && keep(m, filter[0]))
                    models.add(m);
            for (Catalog.Model m : models)
                list.addView(row(a, d, list, m, m == cur ? specLevel(current) : null, picked),
                        a.margin(Ui.F, Ui.W, 0, 1, 0, 1));
            if (models.isEmpty()) {
                TextView none = a.label(filter[0] == 2 ? "No connected models. Connect a provider from the model "
                                + "picker first." : "No models", a.ts(12.5f), Ui.MUTED);
                a.pad(none, 12, 10);
                list.addView(none);
            }
        };
        fill[0].run();
        ScrollView sc = a.scroll(list);
        box.addView(sc, new LinearLayout.LayoutParams(Ui.F, (int) (a.screenHeight() * .55f)));
        d.prepare(box, sc, 0xff151518, 0);
        d.show();
    }
    private static boolean keep(Catalog.Model m, int filter) {
        return filter == 0 || (filter == 1 ? m.free() : !m.free());
    }
    /** One model row with its thinking-level pills, like MainActivity.modelSheet. selLevel != null marks it chosen. */
    private static View row(MainActivity a, Ui.SheetDialog d, LinearLayout list, Catalog.Model m, String selLevel,
            Consumer<String> picked) {
        boolean selected = selLevel != null;
        LinearLayout item = a.col();
        LinearLayout r = a.row();
        r.setPadding(a.dp(12), 0, a.dp(10), 0);
        TextView n = a.label(m.name, a.ts(13.5f), selected ? Ui.TEXT : Ui.NAV);
        a.oneLine(n);
        r.addView(n, a.weight(0, 36));
        List<String> levels = a.efforts(m);
        String lv = selected ? selLevel : a.prefs.getString("effort/" + m.full, a.defaultEffort(m));
        if (!levels.contains(lv))
            lv = a.defaultEffort(m);
        // Fixed slots so every row lines up: [training mark] [Free] [thinking level >]
        if (Privacy.trains(m)) { // OpenCode says this model's data may be used for training
            View tr = a.ag("brain", Ui.YELLOW, 15); // tap shows OpenCode's statement
            tr.setContentDescription(Privacy.label());
            a.press(tr, 0, 14, 0, () -> Privacy.show(a, m));
            r.addView(tr, a.lp(28, 28));
        } else
            r.addView(new View(a), a.lp(28, 28));
        a.gap(r, 4);
        TextView fr = a.label(m.free() ? "Free" : "", a.ts(11.5f), Ui.DIM);
        fr.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        r.addView(fr, a.lp(34, 28));
        a.gap(r, 8);
        LinearLayout eff = a.row();
        eff.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        if (!levels.isEmpty()) {
            eff.addView(a.label(MainActivity.effortLabel(lv), a.ts(12.5f), Ui.MUTED));
            a.gap(eff, 2);
            View ch = a.ag("chevron", Ui.MUTED, 16);
            ch.setRotation(-90);
            eff.addView(ch, a.lp(18, 28));
        } else if (selected)
            eff.addView(a.ag("check", Ui.TEXT, 16), a.lp(20, 28));
        r.addView(eff, a.lp(86, 28));
        item.addView(r, a.lp(Ui.F, 38));
        LinearLayout pills = a.row();
        pills.setPadding(a.dp(10), a.dp(2), a.dp(10), a.dp(10));
        pills.setVisibility(View.GONE);
        for (String e : levels) {
            boolean on = e.equals(lv);
            TextView pill = a.label(MainActivity.effortLabel(e), a.ts(12.5f), on ? Ui.TEXT : Ui.NAV);
            pill.setGravity(Gravity.CENTER);
            a.pad(pill, 12, 0);
            pill.setBackground(a.bg(on ? Ui.SEG_ON : 0, 16, on ? 0xff3a3b42 : Ui.STRONG_LINE));
            pill.setOnClickListener(v -> {
                d.dismiss();
                picked.accept(m.full + "#" + e);
            });
            pills.addView(pill, a.margin(Ui.W, 28, 0, 0, 8, 0));
        }
        item.addView(pills, a.lp(Ui.F, Ui.W));
        item.setBackground(a.bg(selected ? Ui.NAV_SEL : 0, 14, 0));
        String lvFinal = lv;
        r.setOnClickListener(v -> {
            if (levels.size() < 2) {
                d.dismiss();
                picked.accept(m.full + (lvFinal.isEmpty() ? "" : "#" + lvFinal));
                return;
            }
            boolean open = pills.getVisibility() != View.VISIBLE;
            for (int i = 0; i < list.getChildCount(); i++) {
                View o = list.getChildAt(i);
                if (o instanceof LinearLayout && ((LinearLayout) o).getChildCount() > 1)
                    ((LinearLayout) o).getChildAt(1).setVisibility(View.GONE);
            }
            pills.setVisibility(open ? View.VISIBLE : View.GONE);
            if (open)
                a.enter(pills, 0, -4, 140);
        });
        return item;
    }
}
