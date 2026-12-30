package dev.pocketcode.studio;

import android.graphics.*;
import android.text.*;
import android.text.style.*;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;

/** Review (file list M/A/D, unified diff, accept/discard all, per-file discard). */
final class ReviewScreen {
    final MainActivity a;
    private Ui.Page page;
    private LinearLayout list;
    private TextView subtitle;

    ReviewScreen(MainActivity a) {
        this.a = a;
    }

    // ------------------------------------------------------------- diff model
    static final int SAME = 0, ADD = 1, DEL = 2;
    static final class Line {
        final int type, oldNo, newNo;
        final String text;
        Line(int type, int oldNo, int newNo, String text) {
            this.type = type;
            this.oldNo = oldNo;
            this.newNo = newNo;
            this.text = text;
        }
    }
    static String[] split(String s) {
        if (s.isEmpty())
            return new String[0];
        if (s.endsWith("\n"))
            s = s.substring(0, s.length() - 1);
        return s.split("\n", -1);
    }
    /** Line diff: common prefix/suffix trimmed, LCS in the middle (falls back to replace-all when huge). */
    static List<Line> diff(String before, String after) {
        String[] x = split(before), y = split(after);
        int start = 0, m = x.length, n = y.length;
        while (start < m && start < n && x[start].equals(y[start])) start++;
        while (m > start && n > start && x[m - 1].equals(y[n - 1])) {
            m--;
            n--;
        }
        List<Line> out = new ArrayList<>();
        for (int i = 0; i < start; i++) out.add(new Line(SAME, i + 1, i + 1, x[i]));
        int A = m - start, B = n - start;
        int[][] lcs = null;
        if (A > 0 && B > 0 && (long) A * B <= 1500000L)
            {
                lcs = new int[A + 1][B + 1];
                for (int i = A - 1; i >= 0; i--)
                    for (int j = B - 1; j >= 0; j--)
                        lcs[i][j] = x[start + i].equals(y[start + j]) ? lcs[i + 1][j + 1] + 1
                                                                      : Math.max(lcs[i][j + 1], lcs[i + 1][j]);
            }
        int i = 0, j = 0;
        while (i < A || j < B) {
            if (i < A && j < B && x[start + i].equals(y[start + j]) && lcs != null) {
                out.add(new Line(SAME, start + i + 1, start + j + 1, x[start + i]));
                i++;
                j++;
            } else if (j == B || (i < A && (lcs == null || lcs[i + 1][j] >= lcs[i][j + 1]))) {
                out.add(new Line(DEL, start + i + 1, 0, x[start + i]));
                i++;
            } else {
                out.add(new Line(ADD, 0, start + j + 1, y[start + j]));
                j++;
            }
        }
        for (int k = m, l = n; k < x.length; k++, l++) out.add(new Line(SAME, k + 1, l + 1, x[k]));
        return out;
    }
    static int[] counts(List<Line> d) {
        int[] c = new int[2];
        for (Line l : d) {
            if (l.type == ADD)
                c[0]++;
            else if (l.type == DEL)
                c[1]++;
        }
        return c;
    }
    static String text(File f) {
        if (!f.isFile())
            return "";
        try {
            return Project.read(f);
        } catch (Exception e) {
            return null; // binary / too large
        }
    }
    String status(String path) {
        boolean saved = new File(a.project.files, path).isFile(), staged = new File(a.project.stage, path).isFile();
        return !saved ? "A" : !staged ? "D" : "M";
    }
    static int color(String status) {
        return "A".equals(status) ? Ui.GREEN : "D".equals(status) ? Ui.RED : Ui.BLUE;
    }

    // ------------------------------------------------------------- list page
    void show() {
        page = a.page("Review", "");
        // subtitle (computed)
        subtitle = a.label("", a.sp(16), Ui.MUTED);
        page.content.addView(subtitle, 2);
        a.gap(page.content, 22);
        list = a.col();
        page.content.addView(list, a.lp(Ui.F, Ui.W));
        // bottom bar outside the scroll
        ViewGroup sheet = (ViewGroup) page.content.getParent().getParent();
        LinearLayout bar = a.row();
        a.pad(bar, 20, 12);
        View sep = new View(a);
        sep.setBackgroundColor(Ui.LINE);
        sheet.addView(sep, new LinearLayout.LayoutParams(Ui.F, 1));
        bar.addView(a.chip("Discard all", () -> a.confirm("Discard all changes?",
                "The agent’s proposed edits will be thrown away. Your saved files stay as they are.", "Discard", () -> {
                    page.dialog.dismiss();
                    a.resolve(false);
                })), a.weight(0, Ui.W));
        a.gap(bar, 12);
        bar.addView(a.primary("Accept all", () -> {
            page.dialog.dismiss();
            a.resolve(true);
        }), a.weight(0, Ui.W));
        sheet.addView(bar, a.lp(Ui.F, Ui.W));
        fillList();
        page.dialog.show();
    }
    private void fillList() {
        list.removeAllViews();
        int adds = 0, dels = 0;
        List<String> paths = new ArrayList<>(a.changed);
        if (paths.isEmpty()) {
            subtitle.setText("No pending changes");
            list.addView(a.label("The agent’s proposed edits will appear here for review.", a.sp(15), Ui.MUTED));
            return;
        }
        LinearLayout card = a.card();
        boolean first = true;
        for (String path : paths) {
            String st = status(path);
            String before = text(new File(a.project.files, path)), after = text(new File(a.project.stage, path));
            int[] c = before == null || after == null ? new int[] {0, 0} : counts(diff(before, after));
            adds += c[0];
            dels += c[1];
            if (!first)
                a.divider(card);
            first = false;
            card.addView(fileRow(path, st, c, before == null || after == null));
        }
        subtitle.setText("+" + adds + " \u2212" + dels + " across " + paths.size() + (paths.size() == 1 ? " file" : " files"));
        list.addView(card, a.lp(Ui.F, Ui.W));
    }
    private View badge(String st) {
        TextView b = a.label(st, a.sp(12.5f), color(st));
        b.setTypeface(Ui.medium());
        b.setGravity(Gravity.CENTER);
        b.setBackground(a.bg((color(st) & 0x00ffffff) | 0x22000000, 6, 0));
        return b;
    }
    private View fileRow(String path, String st, int[] c, boolean binary) {
        LinearLayout r = a.row();
        a.pad(r, 14, 12);
        r.addView(badge(st), a.lp(24, 24));
        a.gap(r, 12);
        LinearLayout t = a.col();
        int slash = path.lastIndexOf('/');
        TextView name = a.label(slash < 0 ? path : path.substring(slash + 1), a.sp(15.5f), Ui.TEXT);
        a.oneLine(name);
        t.addView(name);
        if (slash > 0) {
            a.gap(t, 3);
            TextView dir = a.label(path.substring(0, slash), a.sp(12.5f), Ui.MUTED);
            dir.setEllipsize(TextUtils.TruncateAt.START);
            dir.setSingleLine(true);
            t.addView(dir);
        }
        r.addView(t, a.weight(0, Ui.W));
        a.gap(r, 8);
        SpannableStringBuilder n = new SpannableStringBuilder();
        if (binary)
            n.append("binary");
        else {
            n.append("+" + c[0]);
            n.setSpan(new ForegroundColorSpan(Ui.GREEN), 0, n.length(), 33);
            int s = n.length();
            n.append(" \u2212" + c[1]);
            n.setSpan(new ForegroundColorSpan(Ui.RED), s, n.length(), 33);
        }
        TextView counts = a.mono("", 12, Ui.MUTED);
        counts.setText(n);
        r.addView(counts);
        a.gap(r, 4);
        r.addView(a.icon("right", Ui.DIM, 16), a.lp(20, 36));
        a.press(r, 0, 0, 0, () -> openFile(path));
        r.setStateListAnimator(null);
        r.setOnLongClickListener(v -> {
            discardFile(path, null);
            return true;
        });
        return r;
    }

    /** Revert one file in the proposal to its saved version. */
    void discardFile(String path, Runnable after) {
        a.confirm("Discard changes to " + new File(path).getName() + "?", "This file goes back to your saved version.",
                "Discard", () -> {
                    try {
                        File saved = Project.child(a.project.files, path), staged = Project.child(a.project.stage, path);
                        if (saved.isFile()) {
                            Project.mkdir(staged.getParentFile());
                            Files.copy(saved.toPath(), staged.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        } else {
                            Files.deleteIfExists(staged.toPath());
                            // tidy empty parent folders inside the proposal
                            File p = staged.getParentFile();
                            while (p != null && !p.equals(a.project.stage) && p.isDirectory()) {
                                String[] k = p.list();
                                if (k == null || k.length > 0 || !p.delete())
                                    break;
                                p = p.getParentFile();
                            }
                        }
                        a.changed.remove(path);
                        if (after != null)
                            after.run();
                        if (a.changed.isEmpty()) {
                            if (page != null)
                                page.dialog.dismiss();
                            a.resolve(true); // proposal now equals saved files: closes the review cleanly
                        } else {
                            if (list != null)
                                fillList();
                            a.render();
                        }
                    } catch (Exception e) {
                        a.alert("Discard", Ui.message(e));
                    }
                });
    }

    // ------------------------------------------------------------- diff page
    void openFile(String path) {
        String st = status(path);
        Ui.Page pg = a.page(null, null);
        a.spacer(pg.head);
        pg.head.addView(a.chip("Discard", () -> discardFile(path, pg.dialog::dismiss)), a.lp(Ui.W, Ui.W));
        LinearLayout h = a.row();
        h.addView(badge(st), a.lp(24, 24));
        a.gap(h, 12);
        TextView name = a.label(path, a.sp(17), Ui.TEXT);
        name.setEllipsize(TextUtils.TruncateAt.START);
        name.setSingleLine(true);
        h.addView(name, a.weight(0, Ui.W));
        pg.content.addView(h);
        String before = text(new File(a.project.files, path)), after = text(new File(a.project.stage, path));
        if (before == null || after == null) {
            a.gap(pg.content, 18);
            pg.content.addView(a.label("Binary or large file — preview unavailable.", a.sp(15), Ui.MUTED));
            pg.dialog.show();
            return;
        }
        List<Line> d = diff(before, after);
        int[] c = counts(d);
        a.gap(pg.content, 6);
        TextView sub = a.label("+" + c[0] + " \u2212" + c[1] + ("A".equals(st) ? "  ·  new file" : "D".equals(st) ? "  ·  deleted" : ""),
                a.sp(14), Ui.MUTED);
        pg.content.addView(sub);
        a.gap(pg.content, 16);
        pg.content.addView(diffView(d), a.lp(Ui.F, Ui.W));
        pg.dialog.show();
    }

    /** Unified diff block: line numbers, green/red line backgrounds, collapsed context ("N more lines"). */
    View diffView(List<Line> d) {
        int maxNo = 1;
        for (Line l : d) maxNo = Math.max(maxNo, Math.max(l.oldNo, l.newNo));
        int w = String.valueOf(maxNo).length();
        LinearLayout column = a.col();
        column.setMinimumWidth(a.getResources().getDisplayMetrics().widthPixels - a.dp(48));
        // mark lines within 3 of a change as visible
        boolean[] show = new boolean[d.size()];
        for (int i = 0; i < d.size(); i++)
            if (d.get(i).type != SAME)
                for (int k = Math.max(0, i - 3); k <= Math.min(d.size() - 1, i + 3); k++) show[k] = true;
        int i = 0;
        boolean any = false;
        for (boolean s : show) any |= s;
        if (!any)
            Arrays.fill(show, true);
        while (i < d.size()) {
            int j = i;
            boolean vis = show[i];
            while (j < d.size() && show[j] == vis) j++;
            List<Line> seg = d.subList(i, j);
            if (vis)
                column.addView(segment(seg, w), new LinearLayout.LayoutParams(Ui.F, Ui.W));
            else
                column.addView(collapsed(seg, w), new LinearLayout.LayoutParams(Ui.F, Ui.W));
            i = j;
        }
        HorizontalScrollView h = new HorizontalScrollView(a);
        h.setHorizontalScrollBarEnabled(false);
        h.addView(column);
        h.setBackground(a.bg(Ui.PANEL, 12, Ui.LINE));
        h.setPadding(0, a.dp(8), 0, a.dp(8));
        return h;
    }
    private View collapsed(List<Line> seg, int w) {
        TextView v = a.mono("  \u22ef  " + seg.size() + " more line" + (seg.size() == 1 ? "" : "s"), 12, Ui.BLUE);
        v.setTextSize(a.sp(12.5f));
        a.pad(v, 12, 7);
        v.setBackgroundColor(0xff0d1420);
        v.setOnClickListener(x -> {
            ViewGroup parent = (ViewGroup) v.getParent();
            int at = parent.indexOfChild(v);
            parent.removeView(v);
            parent.addView(segment(seg, w), at, new LinearLayout.LayoutParams(Ui.F, Ui.W));
        });
        return v;
    }
    private static String padNo(int n, int w) {
        String s = n <= 0 ? "" : String.valueOf(n);
        StringBuilder b = new StringBuilder();
        for (int k = s.length(); k < w; k++) b.append(' ');
        return b.append(s).toString();
    }
    private TextView segment(List<Line> seg, int w) {
        SpannableStringBuilder s = new SpannableStringBuilder();
        for (Line l : seg) {
            int st = s.length();
            String gutter = padNo(l.oldNo, w) + " " + padNo(l.newNo, w) + " ";
            s.append(gutter);
            s.setSpan(new ForegroundColorSpan(Ui.DIM), st, s.length(), 33);
            int body = s.length();
            String sign = l.type == ADD ? "+ " : l.type == DEL ? "\u2212 " : "  ";
            s.append(sign).append(l.text.replace("\t", "    ")).append("  \n");
            int fg = l.type == ADD ? Ui.GREEN : l.type == DEL ? Ui.RED : 0xffc8cad0;
            s.setSpan(new ForegroundColorSpan(fg), body, s.length(), 33);
            if (l.type != SAME)
                s.setSpan(new FullLine(l.type == ADD ? 0x2a81c995 : 0x2af28b82), st, s.length(), 33);
        }
        if (s.length() > 0)
            s.delete(s.length() - 1, s.length());
        TextView v = a.mono("", 12, Ui.TEXT);
        v.setTextSize(a.sp(12.5f));
        v.setGravity(Gravity.TOP | Gravity.START);
        v.setLineSpacing(a.dp(3), 1);
        v.setPadding(a.dp(10), 0, a.dp(14), 0);
        v.setText(s);
        v.setTextIsSelectable(true);
        return v;
    }
    /** Paints a whole line (full view width) behind changed lines. */
    static final class FullLine implements LineBackgroundSpan {
        final int color;
        FullLine(int color) {
            this.color = color;
        }
        public void drawBackground(Canvas c, Paint p, int left, int right, int top, int baseline, int bottom,
                CharSequence text, int start, int end, int lnum) {
            int old = p.getColor();
            p.setColor(color);
            c.drawRect(left - 100, top, right + 4000, bottom, p);
            p.setColor(old);
        }
    }
}
