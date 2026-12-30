package dev.pocketcode.studio;

import android.content.Context;
import android.graphics.*;
import android.text.*;
import android.text.style.*;
import android.view.Gravity;
import android.widget.EditText;
import java.util.*;
import java.util.regex.*;

final class Code extends EditText {
    private static final Pattern TOKENS = Pattern.compile("(?m)(//[^\\n]*|/\\*[\\s\\S]*?\\*/|^\\s*#[^\\n]*)"
            + "|(\"(?:[^\"\\n\\\\]|\\\\.)*\"|'(?:[^'\\n\\\\]|\\\\.)*'|\u0060[^\u0060]*\u0060)"
            + "|\\b(abstract|async|await|boolean|break|case|catch|class|const|continue|def|default|do|else|"
            + "enum|export|extends|false|final|for|from|fun|function|if|implements|import|in|int|interface|"
            + "let|new|null|package|private|public|return|static|String|switch|this|throw|true|try|type|"
            + "val|var|void|while|yield)\\b"
            + "|\\b(\\d+(?:\\.\\d+)?)\\b|(\\w+)(?=\\s*\\()");
    final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Ui ui;
    final Runnable colorize = this::highlight;
    String original;
    Code(Ui parent, String text) {
        super(parent);
        ui = parent;
        original = text;
        setBackgroundColor(Ui.BG);
        setGravity(Gravity.TOP | Gravity.START);
        setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        setTypeface(Typeface.MONOSPACE);
        setTextSize(13.5f);
        setTextColor(Ui.TEXT);
        setHorizontallyScrolling(true);
        setLineSpacing(ui.dp(4), 1);
        setPadding(ui.dp(49), ui.dp(12), ui.dp(16), ui.dp(100));
        ink.setTextSize(getTextSize() * .81f);
        ink.setTypeface(Typeface.MONOSPACE);
        ink.setTextAlign(Paint.Align.RIGHT);
        setText(text);
        setSelection(0);
        addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int p, int c, int a) {}
            public void onTextChanged(CharSequence s, int p, int b, int c) {}
            public void afterTextChanged(Editable s) {
                removeCallbacks(colorize);
                postDelayed(colorize, 240);
            }
        });
        highlight();
    }
    boolean dirty() {
        return !original.contentEquals(getText());
    }
    void highlight() {
        Editable e = getText();
        for (ForegroundColorSpan s : e.getSpans(0, e.length(), ForegroundColorSpan.class)) e.removeSpan(s);
        if (e.length() > 48000)
            return;
        for (int i = 0, line = 0; i < e.length(); i++) {
            if (e.charAt(i) == '\n')
                line = 0;
            else if (++line > 1800)
                return;
        }
        Matcher m = TOKENS.matcher(e);
        int n = 0;
        while (m.find() && n++ < 3500) {
            int color = m.start(1) >= 0 ? Ui.DIM
                    : m.start(2) >= 0   ? Ui.GREEN
                    : m.start(3) >= 0   ? Ui.ACCENT
                    : m.start(4) >= 0   ? 0xffffbd85
                                        : Ui.BLUE;
            e.setSpan(new ForegroundColorSpan(color), m.start(), m.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }
    @Override
    protected void onDraw(Canvas c) {
        Layout layout = getLayout();
        if (layout == null) {
            super.onDraw(c);
            return;
        }
        int top = getTotalPaddingTop(), left = getScrollX();
        int here = layout.getLineForOffset(Math.max(0, getSelectionStart()));
        ink.setColor(0xff1d2223);
        c.drawRect(left, top + layout.getLineTop(here), left + getWidth(), top + layout.getLineBottom(here),
                ink);
        super.onDraw(c);
        ink.setColor(Ui.BG);
        c.drawRect(left, getScrollY(), left + ui.dp(44), getScrollY() + getHeight(), ink);
        int first = layout.getLineForVertical(getScrollY() - top),
            end = layout.getLineForVertical(getScrollY() + getHeight() - top);
        for (int i = first; i <= end; i++) {
            ink.setColor(i == here ? Ui.ACCENT : Ui.DIM);
            c.drawText("" + (i + 1), left + ui.dp(35), top + layout.getLineBaseline(i), ink);
        }
    }

    static CharSequence diff(String before, String after) {
        String[] x = before.isEmpty() ? new String[0] : before.split("\n", -1);
        String[] y = after.isEmpty() ? new String[0] : after.split("\n", -1);
        int start = 0, m = x.length, n = y.length;
        while (start < m && start < n && x[start].equals(y[start])) start++;
        while (m > start && n > start && x[m - 1].equals(y[n - 1])) {
            m--;
            n--;
        }
        SpannableStringBuilder out = new SpannableStringBuilder();
        if (start > 3)
            append(out, "  …", Ui.DIM);
        for (int i = Math.max(start - 3, 0); i < start; i++) append(out, "  " + x[i], Ui.MUTED);
        int a = m - start, b = n - start;
        int[][] lcs = null;
        if (a > 0 && b > 0 && (long) a * b <= 700000 && a < 5000 && b < 5000) {
            lcs = new int[a + 1][b + 1];
            for (int i = a - 1; i >= 0; i--)
                for (int j = b - 1; j >= 0; j--)
                    lcs[i][j] = x[start + i].equals(y[start + j]) ? lcs[i + 1][j + 1] + 1
                                                                  : Math.max(lcs[i][j + 1], lcs[i + 1][j]);
        }
        int i = 0, j = 0;
        while (i < a || j < b) {
            if (i < a && j < b && x[start + i].equals(y[start + j])) {
                append(out, "  " + x[start + i++], Ui.MUTED);
                j++;
            } else if (j == b || (i < a && (lcs == null || lcs[i + 1][j] >= lcs[i][j + 1]))) {
                append(out, "− " + x[start + i++], Ui.RED);
            } else
                append(out, "+ " + y[start + j++], Ui.GREEN);
            if (out.length() > 65000 || i + j > 1500) {
                append(out, "  … preview truncated", Ui.DIM);
                return out;
            }
        }
        for (int k = m; k < Math.min(x.length, m + 3); k++) append(out, "  " + x[k], Ui.MUTED);
        if (x.length > m + 3)
            append(out, "  …", Ui.DIM);
        return out;
    }
    static void append(SpannableStringBuilder b, String text, int color) {
        int start = b.length();
        b.append(text).append("\n");
        b.setSpan(new ForegroundColorSpan(color), start, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}
