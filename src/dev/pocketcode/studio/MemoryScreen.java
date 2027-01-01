package dev.pocketcode.studio;

import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.*;
import java.text.DateFormat;
import java.util.*;

/**
 * Settings › General › Memory › Manage: search, edit, pin and delete what the agent remembers across chats.
 * Rows: tap to edit, swipe sideways or the trash icon to delete, pin icon to keep it always in the agent's context.
 */
final class MemoryScreen {
    final MainActivity a;
    LinearLayout list;
    TextView count;
    EditText search;

    MemoryScreen(MainActivity a) {
        this.a = a;
    }

    /** The row for Settings › General: on/off switch plus "Manage". */
    View row() {
        LinearLayout controls = a.row();
        controls.addView(a.chip("Manage", this::show), a.lp(Ui.W, Ui.W));
        a.gap(controls, 10);
        controls.addView(a.toggle(MemoryStore.enabled(a), on -> Prefs.put(Prefs.MEMORY, on)), a.lp(40, 22));
        return a.settingRow("Memory", "Let the agent remember facts and preferences you share, across all chats.", controls);
    }

    void show() {
        Ui.Page pg = a.page("Memory", "What the agent remembers about you across chats. Tap a fact to edit it; swipe "
                + "it away or tap the trash to forget it. Pinned facts always stay in the agent's context.");
        LinearLayout c = pg.content;
        c.addView(palaceCard(), a.lp(Ui.F, Ui.W));
        a.gap(c, 14);
        search = a.input("Search memory");
        search.setBackground(a.bg(Ui.SIDEBAR, 22, Ui.LINE));
        search.setTextSize(a.ts(14));
        a.pad(search, 16, 9);
        c.addView(search, a.lp(Ui.F, 42));
        a.gap(c, 12);
        LinearLayout bar = a.row();
        count = a.label("", a.ts(12.5f), Ui.MUTED);
        bar.addView(count, a.weight(0, Ui.W));
        TextView clear = a.label("Clear all", a.ts(13), Ui.RED);
        a.pad(clear, 10, 6);
        a.press(clear, 0, 14, 0, () -> a.confirm("Clear all memory?",
                "The agent forgets every saved fact. This can't be undone.", "Clear all", () -> {
                    MemoryStore.clear(a);
                    refresh();
                }));
        bar.addView(clear, a.lp(Ui.W, Ui.W));
        c.addView(bar, a.lp(Ui.F, Ui.W));
        a.gap(c, 6);
        list = a.card();
        c.addView(list, a.lp(Ui.F, Ui.W));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int p, int x, int y) {}
            public void onTextChanged(CharSequence s, int p, int x, int y) {}
            public void afterTextChanged(Editable s) {
                refresh();
            }
        });
        refresh();
        pg.dialog.show();
    }

    /** Memory palace (verbatim conversations, MemPalace-style): size, search-model state, download and clear. */
    private View palaceCard() {
        LinearLayout card = a.card();
        card.setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12));
        card.addView(a.label("Memory palace", a.ts(14.5f), Ui.TEXT), a.lp(Ui.W, Ui.W));
        a.gap(card, 4);
        TextView info = a.label("", a.ts(12.5f), Ui.MUTED);
        info.setGravity(Gravity.START);
        card.addView(info, a.lp(Ui.F, Ui.W));
        a.gap(card, 10);
        LinearLayout btns = a.row();
        card.addView(btns, a.lp(Ui.F, Ui.W));
        Runnable[] paint = new Runnable[1];
        paint[0] = () -> {
            int n = Palace.count(a);
            String st = Palace.modelState;
            boolean ready = Palace.Embedder.ready(a);
            info.setText("Every finished chat turn is kept word for word, by project and chat, so the agent can look "
                    + "back at earlier work. Deleting a chat removes it here too. " + (n == 0 ? "Nothing stored yet." : n + (n == 1 ? " piece" : " pieces") + " stored.")
                    + "\nSearch: " + (ready ? "smart search on (on this phone, nothing sent)"
                            : st.equals("downloading") ? "downloading smart search (23 MB)\u2026"
                            : st.isEmpty() || st.startsWith("waiting") ? "keywords only (smart search downloads on Wi-Fi)" : st));
            btns.removeAllViews();
            if (!ready && !st.equals("downloading"))
                btns.addView(a.chip("Get smart search", () -> Palace.download(a, () -> a.runOnUiThread(paint[0]))), a.lp(Ui.W, Ui.W));
            if (btns.getChildCount() > 0) a.gap(btns, 10);
            TextView clear = a.label("Clear palace", a.ts(13), Ui.RED);
            a.pad(clear, 10, 6);
            a.press(clear, 0, 14, 0, () -> a.confirm("Clear the memory palace?",
                    "The agent forgets every stored conversation. Saved facts stay. This can't be undone.", "Clear", () -> {
                        Palace.clear(a);
                        paint[0].run();
                    }));
            btns.addView(clear, a.lp(Ui.W, Ui.W));
        };
        paint[0].run();
        return card;
    }

    void refresh() {
        list.removeAllViews();
        String q = search == null ? "" : search.getText().toString().trim();
        List<MemoryStore.Fact> facts;
        int total;
        try {
            facts = MemoryStore.search(a, q, 200);
            total = MemoryStore.count(a);
        } catch (Exception e) {
            facts = Collections.emptyList();
            total = 0;
        }
        count.setText(total == 0 ? "Nothing saved" : q.isEmpty() ? total + (total == 1 ? " fact" : " facts")
                                                    : facts.size() + " of " + total);
        if (facts.isEmpty()) {
            TextView none = a.label(q.isEmpty() ? "The agent hasn't saved anything yet." : "No facts match your search.",
                    a.ts(13.5f), Ui.DIM);
            a.pad(none, 12, 14);
            list.addView(none, a.lp(Ui.F, Ui.W));
            return;
        }
        boolean first = true;
        for (MemoryStore.Fact f : facts) {
            if (!first) a.divider(list);
            first = false;
            list.addView(factRow(f), a.lp(Ui.F, Ui.W));
        }
    }

    private View factRow(MemoryStore.Fact f) {
        LinearLayout r = a.row();
        r.setPadding(a.dp(12), a.dp(9), a.dp(4), a.dp(9));
        LinearLayout text = a.col();
        TextView t = a.label(f.text, a.ts(14), Ui.TEXT);
        t.setGravity(Gravity.START);
        t.setMaxLines(4);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.addView(t, a.lp(Ui.F, Ui.W));
        String meta = DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(f.created))
                + (f.tags.isEmpty() ? "" : "  ·  #" + f.tags.replace(",", " #"));
        a.gap(text, 3);
        TextView m = a.label(meta, a.ts(12), Ui.DIM);
        a.oneLine(m);
        text.addView(m, a.lp(Ui.F, Ui.W));
        r.addView(text, a.weight(0, Ui.W));
        View pin = a.icon("pin", f.pinned ? Ui.BLUE : Ui.DIM, 17);
        a.press(pin, 0, 18, 0, () -> {
            MemoryStore.pin(a, f.id, !f.pinned);
            refresh();
        });
        pin.setContentDescription(f.pinned ? "Unpin" : "Pin");
        r.addView(pin, a.lp(36, 36));
        View trash = a.icon("delete", Ui.DIM, 17);
        a.press(trash, 0, 18, 0, () -> {
            MemoryStore.forget(a, f.id);
            refresh();
        });
        trash.setContentDescription("Forget");
        r.addView(trash, a.lp(36, 36));
        a.press(r, 0, 0, 0, () -> edit(f));
        swipe(r, f);
        return r;
    }

    /** Horizontal swipe past 35% of the width deletes; shorter swipes spring back (vertical drags pass through). */
    private void swipe(View r, MemoryStore.Fact f) {
        final float[] down = new float[2];
        final boolean[] dragging = {false};
        r.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down[0] = e.getRawX();
                down[1] = e.getRawY();
                dragging[0] = false;
                return false;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - down[0], dy = e.getRawY() - down[1];
                if (!dragging[0] && Math.abs(dx) > a.dp(14) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                    dragging[0] = true;
                    v.setPressed(false);
                    if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                }
                if (dragging[0]) {
                    v.setTranslationX(dx);
                    v.setAlpha(Math.max(.25f, 1f - Math.abs(dx) / Math.max(1, v.getWidth())));
                    return true;
                }
                return false;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (!dragging[0]) return false;
                dragging[0] = false;
                float dx = e.getRawX() - down[0];
                if (e.getActionMasked() == MotionEvent.ACTION_UP && Math.abs(dx) > v.getWidth() * .35f) {
                    v.animate().translationX(Math.signum(dx) * v.getWidth()).alpha(0).setDuration(140).withEndAction(() -> {
                        MemoryStore.forget(a, f.id);
                        refresh();
                    }).start();
                } else
                    v.animate().translationX(0).alpha(1).setDuration(140).start();
                return true;
            }
            return false;
        });
    }

    private void edit(MemoryStore.Fact f) {
        LinearLayout body = a.col();
        EditText text = a.input("Fact");
        text.setSingleLine(false);
        text.setMaxLines(6);
        text.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        text.setGravity(Gravity.TOP | Gravity.START);
        text.setText(f.text);
        body.addView(text, a.lp(Ui.F, Ui.W));
        a.gap(body, 8);
        EditText tags = a.input("Tags, comma-separated");
        tags.setText(f.tags.replace(",", ", "));
        body.addView(tags, a.lp(Ui.F, Ui.W));
        a.dialog("Edit memory", null, body, "Delete", () -> {
            MemoryStore.forget(a, f.id);
            refresh();
        }, "Cancel", "Save", false, () -> {
            String s = text.getText().toString().trim();
            if (s.isEmpty()) {
                text.setError("Empty");
                return false;
            }
            MemoryStore.edit(a, f.id, s, tags.getText().toString());
            refresh();
            return true;
        });
    }
}
