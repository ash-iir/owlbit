package dev.pocketcode.studio;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.*;
import android.net.Uri;
import android.text.*;
import android.text.style.*;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.util.*;
import java.util.regex.*;

/** Per-conversation artifacts (task.md, implementation_plan.md, walkthrough.md, others): cards, viewer, comments. */
final class Artifacts {
    static final class Item {
        String name, title, kind; // kind: "task" | "plan" | "walkthrough" | "other"
        File file;
        long updated;
    }
    final MainActivity a;
    final File brain;
    /** Comments queued on artifacts, attached to the next message ("N Comments" chip). */
    List<String> comments = new ArrayList<>();
    /** Called whenever {@link #comments} changes (MainActivity re-renders its "N Comments" chip). */
    Runnable onCommentsChanged;
    /** Called by the viewer's "Review" button (send the queued comments now). If null, comments stay queued. */
    Runnable onReview;

    // currently open viewer (for live refresh)
    private Ui.Page openPage;
    private Item openItem;
    private Runnable openProceed;
    private LinearLayout openBody;
    private long openStamp;
    private TextView reviewButton;

    Artifacts(MainActivity a, File brain) {
        this.a = a;
        this.brain = brain;
    }
    /** brain dir for a conversation: <chats>/<chatName without .json>.brain */
    static File brain(File chats, String chatName) {
        String base = chatName.endsWith(".json") ? chatName.substring(0, chatName.length() - 5) : chatName;
        return new File(chats, base + ".brain");
    }

    // ---------------------------------------------------------------- data
    List<Item> list() {
        List<Item> out = new ArrayList<>();
        File[] files = brain == null ? null : brain.listFiles();
        if (files == null)
            return out;
        for (File f : files) {
            if (!f.isFile() || !f.getName().toLowerCase(Locale.ROOT).endsWith(".md"))
                continue;
            out.add(item(f));
        }
        Collections.sort(out, (x, y) -> Long.compare(y.updated, x.updated));
        return out;
    }
    Item find(String name) {
        if (brain == null || name == null)
            return null;
        File f = new File(brain, new File(name).getName());
        return f.isFile() ? item(f) : null;
    }
    static Item item(File f) {
        Item it = new Item();
        it.file = f;
        it.name = f.getName();
        it.updated = f.lastModified();
        String n = it.name.toLowerCase(Locale.ROOT);
        if (n.equals("task.md")) {
            it.kind = "task";
            it.title = "Task";
        } else if (n.equals("implementation_plan.md")) {
            it.kind = "plan";
            it.title = "Implementation Plan";
        } else if (n.equals("walkthrough.md")) {
            it.kind = "walkthrough";
            it.title = "Walkthrough";
        } else {
            it.kind = "other";
            String h = null;
            for (String line : read(f).split("\n")) {
                String t = line.trim();
                if (t.startsWith("# ")) {
                    h = plain(t.substring(2).trim());
                    break;
                }
            }
            if (h == null || h.isEmpty()) {
                h = it.name.substring(0, it.name.length() - 3).replace('_', ' ').replace('-', ' ').trim();
                if (!h.isEmpty())
                    h = Character.toUpperCase(h.charAt(0)) + h.substring(1);
            }
            it.title = h;
        }
        return it;
    }
    static String read(File f) {
        try {
            return Project.read(f);
        } catch (Exception e) {
            return "";
        }
    }
    /** Strip inline markdown markers for one-line previews. */
    static String plain(String s) {
        return s.replaceAll("\\*\\*|__|`", "")
                .replaceAll("!?\\[([^\\]]*)\\]\\([^)]*\\)", "$1")
                .replaceAll("^\\s*([-*+]|\\d+[.)])\\s+(\\[[ xX/]\\]\\s*)?", "")
                .trim();
    }
    static final Pattern TASK_LINE = Pattern.compile("^\\s*([-*+]|\\d+[.)])\\s+\\[([ xX/])\\]");
    /** "3 of 7 done" for task lists, else first meaningful line. */
    String describe(Item it) {
        String md = read(it.file);
        if ("task".equals(it.kind)) {
            int done = 0, total = 0;
            for (String line : md.split("\n")) {
                Matcher m = TASK_LINE.matcher(line);
                if (m.find()) {
                    total++;
                    if (!m.group(2).equals(" ") && !m.group(2).equals("/"))
                        done++;
                }
            }
            if (total > 0)
                return done + " of " + total + " done";
        }
        String heading = null;
        boolean fence = false;
        for (String line : md.split("\n")) {
            String t = line.trim();
            if (t.startsWith("```")) {
                fence = !fence;
                continue;
            }
            if (fence || t.isEmpty() || t.matches("^(-{3,}|\\*{3,}|_{3,})$") || t.startsWith("|") || t.startsWith(">"))
                continue;
            if (t.startsWith("#")) {
                if (heading == null)
                    heading = plain(t.replaceFirst("^#+\\s*", ""));
                continue;
            }
            String p = plain(t);
            if (!p.isEmpty())
                return p;
        }
        return heading != null ? heading : "Empty";
    }

    // ---------------------------------------------------------------- card
    /** Stream card: icon + title + one-line description; Implementation Plan gets a blue Proceed button. */
    View card(Item it, Runnable onProceed) {
        LinearLayout c = a.col();
        a.pad(c, 16, 14);
        LinearLayout head = a.row();
        head.addView(new ArtIcon(a, it.kind, Ui.TEXT, 18), a.lp(22, 22));
        a.gap(head, 10);
        TextView t = a.label(it.title, a.sp(16), Ui.TEXT);
        t.setTypeface(Ui.medium());
        a.oneLine(t);
        head.addView(t, a.weight(0, Ui.W));
        c.addView(head);
        a.gap(c, 8);
        TextView d = a.label(describe(it), a.sp(14.5f), Ui.MUTED);
        a.oneLine(d);
        c.addView(d);
        if ("plan".equals(it.kind) && onProceed != null) {
            a.gap(c, 14);
            LinearLayout r = a.row();
            r.addView(a.primary("Proceed", onProceed), a.lp(Ui.W, Ui.W));
            c.addView(r);
        }
        a.press(c, Ui.ELEVATED, 16, Ui.LINE, () -> open(it, onProceed));
        c.setStateListAnimator(null);
        return c;
    }

    // ---------------------------------------------------------------- viewer
    /** Full-screen viewer with rendered markdown, Proceed (plans) and select-text Comment. */
    void open(Item it, Runnable onProceed) {
        Ui.Page pg = a.page(null, null);
        openPage = pg;
        openItem = it;
        openProceed = onProceed;
        // header: ‹ Back ........ Review  Proceed
        a.spacer(pg.head);
        reviewButton = a.chip(reviewLabel(), this::review);
        pg.head.addView(reviewButton, a.lp(Ui.W, Ui.W));
        if ("plan".equals(it.kind) && onProceed != null) {
            a.gap(pg.head, 8);
            pg.head.addView(a.primary("Proceed", () -> {
                pg.dialog.dismiss();
                onProceed.run();
            }), a.lp(Ui.W, Ui.W));
        }
        // small artifact label row
        LinearLayout lab = a.row();
        lab.addView(new ArtIcon(a, it.kind, Ui.MUTED, 16), a.lp(20, 20));
        a.gap(lab, 8);
        lab.addView(a.label(it.title, a.sp(14), Ui.MUTED), a.weight(0, Ui.W));
        lab.addView(a.label(ago(it.file.lastModified()), a.sp(13), Ui.DIM));
        pg.content.addView(lab);
        a.gap(pg.content, 14);
        openBody = a.col();
        pg.content.addView(openBody, a.lp(Ui.F, Ui.W));
        fill();
        pg.dialog.setOnDismissListener(d -> {
            if (openPage == pg)
                openPage = null;
        });
        pg.dialog.show();
        poll(pg);
    }
    private void fill() {
        openBody.removeAllViews();
        openStamp = openItem.file.lastModified();
        openBody.addView(markdown(read(openItem.file), openItem.title), a.lp(Ui.F, Ui.W));
    }
    private void poll(Ui.Page pg) {
        openBody.postDelayed(() -> {
            if (openPage != pg || !pg.dialog.isShowing())
                return;
            if (openItem.file.lastModified() != openStamp)
                fill();
            poll(pg);
        }, 1500);
    }
    /** Re-read the open artifact (if any) from disk. */
    void refresh() {
        if (openPage != null && openPage.dialog.isShowing())
            fill();
    }
    private String reviewLabel() {
        return comments.isEmpty() ? "Review" : "Review (" + comments.size() + ")";
    }
    private void review() {
        if (comments.isEmpty()) {
            a.tip("Select text and tap Comment to leave feedback");
            return;
        }
        if (openPage != null)
            openPage.dialog.dismiss();
        if (onReview != null)
            onReview.run();
        else
            {}
    }
    /** Formats queued comments as one block for the next prompt and clears them. */
    String takeComments() {
        if (comments.isEmpty())
            return "";
        StringBuilder b = new StringBuilder("Comments on artifacts:\n");
        for (String c : comments) b.append("- ").append(c).append('\n');
        comments.clear();
        changed();
        return b.toString();
    }
    private void changed() {
        if (reviewButton != null)
            reviewButton.setText(reviewLabel());
        if (onCommentsChanged != null)
            onCommentsChanged.run();
    }
    static String ago(long t) {
        long s = Math.max(0, (System.currentTimeMillis() - t) / 1000);
        if (s < 60)
            return "just now";
        if (s < 3600)
            return (s / 60) + "m ago";
        if (s < 86400)
            return (s / 3600) + "h ago";
        return (s / 86400) + "d ago";
    }

    // ---------------------------------------------------------------- comments
    private void selectable(TextView v, String title) {
        v.setTextIsSelectable(true);
        v.setHighlightColor(0x552f71e3);
        CharSequence cs = v.getText();
        if (cs instanceof Spanned && ((Spanned) cs).getSpans(0, cs.length(), ClickableSpan.class).length > 0)
            v.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        v.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                menu.add(Menu.NONE, 0x7c0, 0, "Comment");
                return true;
            }
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return false;
            }
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                if (item.getItemId() != 0x7c0)
                    return false;
                int s = Math.max(0, Math.min(v.getSelectionStart(), v.getSelectionEnd()));
                int e = Math.max(v.getSelectionStart(), v.getSelectionEnd());
                String quote = v.getText().subSequence(s, Math.min(e, v.getText().length())).toString().trim();
                mode.finish();
                if (!quote.isEmpty())
                    comment(title, quote);
                return true;
            }
            public void onDestroyActionMode(ActionMode mode) {}
        });
    }
    void comment(String title, String quote) {
        LinearLayout box = a.col();
        a.pad(box, 20, 8);
        TextView q = a.label("“" + (quote.length() > 160 ? quote.substring(0, 160) + "…" : quote) + "”", a.sp(13.5f), Ui.MUTED);
        q.setBackground(a.bg(Ui.PANEL, 10, Ui.LINE));
        a.pad(q, 12, 10);
        box.addView(q, a.lp(Ui.F, Ui.W));
        a.gap(box, 12);
        EditText in = a.input("Add a comment");
        in.setSingleLine(false);
        in.setMinLines(3);
        in.setGravity(Gravity.TOP | Gravity.START);
        in.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        box.addView(in, a.lp(Ui.F, Ui.W));
        android.app.Dialog d = a.dialog("Comment", null, box, null, null, "Cancel", "Add Comment", false, () -> {
            String text = in.getText().toString().trim();
            if (text.isEmpty())
                return false;
            comments.add("On " + title + ": \"" + quote + "\" — " + text);
            changed();
            return true;
        });
        in.requestFocus();
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
    }

    // ---------------------------------------------------------------- markdown
    /** Rendered markdown (headings, lists, checkboxes, code, diff blocks, links). */
    View markdown(String md) {
        return markdown(md, "artifact");
    }
    static final Pattern LIST = Pattern.compile("^(\\s*)([-*+]|\\d+[.)])\\s+(.*)$");
    static final Pattern BOX = Pattern.compile("^\\[([ xX/])\\]\\s*(.*)$");
    View markdown(String md, String title) {
        LinearLayout out = a.col();
        String[] lines = md.replace("\r", "").split("\n", -1);
        StringBuilder para = new StringBuilder();
        boolean first = true;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i], t = line.trim();
            boolean blockStart = t.isEmpty() || t.startsWith("#") || t.startsWith("```") || t.startsWith(">")
                    || t.startsWith("|") || LIST.matcher(line).matches() || t.matches("^(-{3,}|\\*{3,}|_{3,})$");
            if (blockStart && para.length() > 0) {
                addPara(out, para.toString(), title, first);
                first = false;
                para.setLength(0);
            }
            if (t.isEmpty())
                continue;
            if (t.startsWith("```")) {
                String lang = t.substring(3).trim();
                StringBuilder code = new StringBuilder();
                int j = i + 1;
                for (; j < lines.length && !lines[j].trim().startsWith("```"); j++)
                    code.append(code.length() > 0 || j > i + 1 ? "\n" : "").append(lines[j]);
                i = j;
                out.addView(codeBlock(lang, code.toString(), title), top(first ? 0 : 12));
                first = false;
            } else if (t.matches("^#{1,6}\\s+.*")) {
                int level = t.indexOf(' ');
                String text = t.substring(level).trim();
                float size = level == 1 ? 25 : level == 2 ? 20.5f : level == 3 ? 17.5f : 16;
                TextView h = a.label("", a.sp(size), Ui.TEXT);
                h.setTypeface(Ui.medium());
                h.setText(inline(text, size));
                h.setLineSpacing(a.dp(3), 1);
                selectable(h, title);
                out.addView(h, top(first ? 0 : level <= 2 ? 26 : 18));
                first = false;
            } else if (t.matches("^(-{3,}|\\*{3,}|_{3,})$")) {
                View hr = new View(a);
                hr.setBackgroundColor(Ui.STRONG_LINE);
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(Ui.F, Math.max(1, a.dp(1)));
                p.topMargin = a.dp(18);
                p.bottomMargin = a.dp(4);
                out.addView(hr, p);
            } else if (t.startsWith(">")) {
                StringBuilder q = new StringBuilder();
                int j = i;
                for (; j < lines.length && lines[j].trim().startsWith(">"); j++)
                    q.append(q.length() > 0 ? " " : "").append(lines[j].trim().replaceFirst("^>\\s?", ""));
                i = j - 1;
                LinearLayout r = a.row();
                r.setGravity(Gravity.TOP);
                View bar = new View(a);
                bar.setBackground(a.bg(Ui.STRONG_LINE, 2, 0));
                r.addView(bar, new LinearLayout.LayoutParams(a.dp(3), Ui.F));
                a.gap(r, 12);
                TextView v = body(q.toString(), Ui.MUTED, title);
                r.addView(v, a.weight(0, Ui.W));
                out.addView(r, top(first ? 0 : 12));
                first = false;
            } else if (t.startsWith("|")) {
                List<String> rows = new ArrayList<>();
                int j = i;
                for (; j < lines.length && lines[j].trim().startsWith("|"); j++) rows.add(lines[j].trim());
                i = j - 1;
                out.addView(table(rows, title), top(first ? 0 : 12));
                first = false;
            } else if (LIST.matcher(line).matches()) {
                Matcher m = LIST.matcher(line);
                m.matches();
                int indent = m.group(1).replace("\t", "    ").length() / 2;
                String marker = m.group(2), text = m.group(3);
                // continuation lines (indented, not a new block)
                while (i + 1 < lines.length && !lines[i + 1].trim().isEmpty()
                        && lines[i + 1].startsWith("  ") && !LIST.matcher(lines[i + 1]).matches()
                        && !lines[i + 1].trim().startsWith("```")) {
                    text += " " + lines[++i].trim();
                }
                out.addView(listRow(indent, marker, text, title), top(first ? 0 : 6));
                first = false;
            } else {
                para.append(para.length() > 0 ? " " : "").append(t);
            }
        }
        if (para.length() > 0)
            addPara(out, para.toString(), title, first);
        a.gap(out, 40);
        return out;
    }
    private LinearLayout.LayoutParams top(int dp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(Ui.F, Ui.W);
        p.topMargin = a.dp(dp);
        return p;
    }
    private void addPara(LinearLayout out, String text, String title, boolean first) {
        out.addView(body(text, Ui.TEXT, title), top(first ? 0 : 12));
    }
    private TextView body(String text, int color, String title) {
        TextView v = a.label("", a.sp(15.5f), color);
        v.setGravity(Gravity.START);
        v.setLineSpacing(a.dp(5), 1);
        v.setText(inline(text, 15.5f));
        selectable(v, title);
        return v;
    }
    private View listRow(int indent, String marker, String text, String title) {
        LinearLayout r = a.row();
        r.setGravity(Gravity.TOP);
        r.setPadding(a.dp(4 + indent * 20), 0, 0, 0);
        Matcher b = BOX.matcher(text);
        if (b.matches()) {
            String state = b.group(1);
            boolean done = state.equalsIgnoreCase("x"), doing = state.equals("/");
            r.addView(new CheckMark(a, done, doing), a.margin(20, 20, 0, 2, 10, 0));
            TextView v = body(b.group(2), done ? Ui.MUTED : Ui.TEXT, title);
            if (done) {
                SpannableStringBuilder s = new SpannableStringBuilder(v.getText());
                s.setSpan(new StrikethroughSpan(), 0, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                v.setText(s);
            }
            r.addView(v, a.weight(0, Ui.W));
            return r;
        }
        boolean numbered = Character.isDigit(marker.charAt(0));
        TextView m = a.label(numbered ? marker.replace(")", ".") : (indent % 2 == 0 ? "•" : "◦"), a.sp(15.5f), Ui.MUTED);
        m.setGravity(Gravity.END);
        r.addView(m, a.margin(numbered ? 24 : 14, Ui.W, 0, 1, 10, 0));
        r.addView(body(text, Ui.TEXT, title), a.weight(0, Ui.W));
        return r;
    }
    private View table(List<String> rows, String title) {
        List<String[]> cells = new ArrayList<>();
        for (String r : rows) {
            String s = r.replaceAll("^\\|", "").replaceAll("\\|$", "");
            if (s.matches("^[\\s:|-]+$"))
                continue;
            String[] c = s.split("\\|", -1);
            for (int k = 0; k < c.length; k++) c[k] = c[k].trim();
            cells.add(c);
        }
        TableLayout tl = new TableLayout(a);
        for (int r = 0; r < cells.size(); r++) {
            TableRow tr = new TableRow(a);
            for (String c : cells.get(r)) {
                TextView v = a.label("", a.sp(14), r == 0 ? Ui.TEXT : Ui.NAV);
                if (r == 0)
                    v.setTypeface(Ui.medium());
                v.setText(inline(c, 14));
                a.pad(v, 12, 9);
                v.setMaxWidth(a.dp(260));
                selectable(v, title);
                tr.addView(v);
            }
            if (r > 0)
                tr.setBackground(new LineTop(a.dp(1)));
            tl.addView(tr);
        }
        HorizontalScrollView h = new HorizontalScrollView(a);
        h.setHorizontalScrollBarEnabled(false);
        h.addView(tl);
        h.setBackground(a.bg(Ui.BG, 12, Ui.LINE));
        return h;
    }
    private View codeBlock(String lang, String code, String title) {
        LinearLayout box = a.col();
        box.setBackground(a.bg(Ui.PANEL, 12, Ui.LINE));
        LinearLayout head = a.row();
        a.pad(head, 14, 4);
        head.addView(a.label(lang.isEmpty() ? "code" : lang, a.sp(13), Ui.MUTED), a.weight(0, 36));
        View copy = a.icon("copy", Ui.MUTED, 16);
        a.press(copy, 0, 16, 0, () -> {
            ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText(lang, code));
            copy.animate().alpha(.3f).setDuration(110).withEndAction(() -> copy.animate().alpha(1f).setDuration(220));
        });
        copy.setContentDescription("Copy");
        head.addView(copy, a.lp(36, 36));
        box.addView(head);
        View sep = new View(a);
        sep.setBackgroundColor(Ui.LINE);
        box.addView(sep, new LinearLayout.LayoutParams(Ui.F, 1));
        TextView v = a.mono("", 13, Ui.TEXT);
        v.setTextSize(a.sp(13));
        v.setGravity(Gravity.TOP | Gravity.START);
        v.setLineSpacing(a.dp(4), 1);
        a.pad(v, 14, 12);
        boolean diff = lang.equalsIgnoreCase("diff") || lang.equalsIgnoreCase("patch");
        if (diff) {
            SpannableStringBuilder s = new SpannableStringBuilder();
            for (String l : code.split("\n", -1)) {
                int st = s.length();
                s.append(l).append('\n');
                int color = l.startsWith("+") && !l.startsWith("+++") ? Ui.GREEN
                        : l.startsWith("-") && !l.startsWith("---") ? Ui.RED
                        : l.startsWith("@@") ? Ui.BLUE : Ui.NAV;
                s.setSpan(new ForegroundColorSpan(color), st, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (s.length() > 0)
                s.delete(s.length() - 1, s.length());
            v.setText(s);
        } else {
            v.setText(code);
            v.setTextColor(0xffd5d7de);
        }
        selectable(v, title);
        HorizontalScrollView h = new HorizontalScrollView(a);
        h.setHorizontalScrollBarEnabled(false);
        h.addView(v);
        box.addView(h, a.lp(Ui.F, Ui.W));
        return box;
    }

    static final Pattern INLINE = Pattern.compile(
            "`([^`]+)`|\\*\\*(.+?)\\*\\*|__(.+?)__|!?\\[([^\\]]*)\\]\\(([^)\\s]+)[^)]*\\)|\\[(MODIFY|NEW|DELETE|ADD|UPDATE)\\]"
            + "|(?<![\\w*])\\*([^*\\s][^*]*?)\\*(?!\\w)|(https?://[^\\s)]+)");
    CharSequence inline(String text, float size) {
        SpannableStringBuilder s = new SpannableStringBuilder();
        Matcher m = INLINE.matcher(text);
        int last = 0;
        while (m.find()) {
            s.append(text, last, m.start());
            int st = s.length();
            if (m.group(1) != null) {
                s.append("\u200a");
                int cs = s.length();
                s.append(m.group(1));
                Ui.inlineCode(s, cs);
                s.append("\u200a");
            } else if (m.group(2) != null || m.group(3) != null) {
                s.append(inline(m.group(2) != null ? m.group(2) : m.group(3), size));
                s.setSpan(new StyleSpan(Typeface.BOLD), st, s.length(), 33);
            } else if (m.group(5) != null) {
                String label = m.group(4).isEmpty() ? m.group(5) : m.group(4);
                s.append(label);
                link(s, st, m.group(5));
            } else if (m.group(6) != null) {
                String k = m.group(6);
                int color = k.equals("DELETE") ? Ui.RED : k.equals("MODIFY") || k.equals("UPDATE") ? Ui.BLUE : Ui.GREEN;
                s.append("[" + k + "]");
                s.setSpan(new Badge(color, a.dp(6), a.dp(3)), st, s.length(), 33);
            } else if (m.group(7) != null) {
                s.append(inline(m.group(7), size));
                s.setSpan(new StyleSpan(Typeface.ITALIC), st, s.length(), 33);
            } else {
                s.append(m.group(8));
                link(s, st, m.group(8));
            }
            last = m.end();
        }
        s.append(text, last, text.length());
        return s;
    }
    private void link(SpannableStringBuilder s, int st, String url) {
        s.setSpan(new ClickableSpan() {
            @Override
            public void onClick(View w) {
                try {
                    if (url.startsWith("http"))
                        a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    else {
                        Item target = find(url.replaceFirst("^file://", ""));
                        if (target != null)
                            open(target, null);
                        else
                            a.tip(url);
                    }
                } catch (Exception e) {
                    a.tip(url);
                }
            }
            @Override
            public void updateDrawState(TextPaint p) {
                p.setColor(Ui.LINK);
                p.setUnderlineText(false);
            }
        }, st, s.length(), 33);
    }

    // ---------------------------------------------------------------- small drawables
    /** [MODIFY] / [NEW] / [DELETE] pill badge. */
    static final class Badge extends ReplacementSpan {
        final int color, padX, padY;
        Badge(int color, int padX, int padY) {
            this.color = color;
            this.padX = padX;
            this.padY = padY;
        }
        private String label(CharSequence t, int s, int e) {
            return t.subSequence(s, e).toString().replace("[", "").replace("]", "");
        }
        @Override
        public int getSize(Paint p, CharSequence t, int s, int e, Paint.FontMetricsInt fm) {
            float old = p.getTextSize();
            p.setTextSize(old * .78f);
            int w = Math.round(p.measureText(label(t, s, e))) + padX * 2;
            p.setTextSize(old);
            return w + padX;
        }
        @Override
        public void draw(Canvas c, CharSequence t, int s, int e, float x, int top, int y, int bottom, Paint p) {
            float old = p.getTextSize();
            int oldColor = p.getColor();
            Typeface tf = p.getTypeface();
            p.setTextSize(old * .78f);
            p.setTypeface(Ui.medium());
            String l = label(t, s, e);
            float w = p.measureText(l) + padX * 2;
            Paint.FontMetrics fm = p.getFontMetrics();
            float h = fm.descent - fm.ascent + padY * 2;
            float cy = y + (fm.ascent + fm.descent) / 2f;
            RectF r = new RectF(x, cy - h / 2, x + w, cy + h / 2);
            p.setColor((color & 0x00ffffff) | 0x26000000);
            c.drawRoundRect(r, h / 2, h / 2, p);
            p.setColor(color);
            c.drawText(l, x + padX, y, p);
            p.setTextSize(old);
            p.setColor(oldColor);
            p.setTypeface(tf);
        }
    }
    /** Hairline drawn at the top of a table row. */
    static final class LineTop extends android.graphics.drawable.Drawable {
        final Paint p = new Paint();
        final int h;
        LineTop(int h) {
            this.h = h;
            p.setColor(Ui.LINE);
        }
        public void draw(Canvas c) {
            c.drawRect(getBounds().left, getBounds().top, getBounds().right, getBounds().top + h, p);
        }
        public void setAlpha(int x) {}
        public void setColorFilter(ColorFilter f) {}
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
    /** ☐ / ☑ / in-progress checkbox. */
    static final class CheckMark extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final boolean done, doing;
        CheckMark(Context c, boolean done, boolean doing) {
            super(c);
            this.done = done;
            this.doing = doing;
        }
        @Override
        protected void onDraw(Canvas c) {
            float s = Math.min(getWidth(), getHeight()) / 20f;
            c.scale(s, s);
            p.setStrokeWidth(1.6f);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            RectF r = new RectF(2.5f, 2.5f, 17.5f, 17.5f);
            if (done) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(Ui.ACCENT);
                c.drawRoundRect(r, 4, 4, p);
                p.setStyle(Paint.Style.STROKE);
                p.setColor(0xffffffff);
                Path path = new Path();
                path.moveTo(6, 10.2f);
                path.lineTo(8.8f, 13);
                path.lineTo(14.2f, 7.2f);
                c.drawPath(path, p);
            } else {
                p.setStyle(Paint.Style.STROKE);
                p.setColor(doing ? Ui.BLUE : 0xff8a8b92);
                c.drawRoundRect(r, 4, 4, p);
                if (doing) {
                    p.setStyle(Paint.Style.FILL);
                    c.drawRoundRect(new RectF(6.5f, 6.5f, 13.5f, 13.5f), 2, 2, p);
                }
            }
        }
    }
    /** Outline artifact icons: checklist (task), document (plan/other), map (walkthrough). */
    static final class ArtIcon extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final String kind;
        final int color, side;
        ArtIcon(Context c, String kind, int color, int side) {
            super(c);
            this.kind = kind == null ? "other" : kind;
            this.color = color;
            this.side = side;
        }
        private void line(Canvas c, float... xy) {
            Path path = new Path();
            path.moveTo(xy[0], xy[1]);
            for (int i = 2; i < xy.length; i += 2) path.lineTo(xy[i], xy[i + 1]);
            c.drawPath(path, p);
        }
        @Override
        protected void onDraw(Canvas c) {
            float scale = side * getResources().getDisplayMetrics().density / 24f;
            c.translate(getWidth() / 2f - 12 * scale, getHeight() / 2f - 12 * scale);
            c.scale(scale, scale);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(color);
            p.setStrokeWidth(1.8f);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            switch (kind) {
                case "task":
                    c.drawRoundRect(new RectF(3, 3.5f, 8, 8.5f), 1.2f, 1.2f, p);
                    line(c, 4.3f, 6, 5.4f, 7.1f, 7.2f, 4.9f);
                    c.drawRoundRect(new RectF(3, 13.5f, 8, 18.5f), 1.2f, 1.2f, p);
                    line(c, 11, 6, 21, 6);
                    line(c, 11, 16, 21, 16);
                    break;
                case "walkthrough":
                    line(c, 3, 6, 9, 3.5f, 15, 6, 21, 3.5f, 21, 18, 15, 20.5f, 9, 18, 3, 20.5f, 3, 6);
                    line(c, 9, 3.5f, 9, 18);
                    line(c, 15, 6, 15, 20.5f);
                    break;
                default: // plan / other: document
                    line(c, 6, 2.5f, 14, 2.5f, 19, 7.5f, 19, 21.5f, 6, 21.5f, 6, 2.5f);
                    line(c, 13.5f, 2.5f, 13.5f, 8, 19, 8);
                    line(c, 9, 12.5f, 16, 12.5f);
                    line(c, 9, 16.5f, 16, 16.5f);
                    break;
            }
        }
    }
}
