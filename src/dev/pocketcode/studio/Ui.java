package dev.pocketcode.studio;

import android.app.*;
import android.animation.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.text.*;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.function.Consumer;

abstract class Ui extends Activity {
    // Dark palette. Old names kept for existing code.
    static final int BG = 0xff070708, SIDEBAR = 0xff111114, ELEVATED = 0xff131317, COMPOSER = 0xff15151a,
                     PANEL = 0xff111112, CONTROL = 0xff1f2024, NAV_SEL = 0xff262629, SEG_BG = 0xff111115,
                     SEG_ON = 0xff23242a, LIGHT = 0xff1f2024, LINE = 0xff1e1e20, STRONG_LINE = 0xff2a2a2e,
                     TEXT = 0xffffffff, MUTED = 0xff87888f, NAV = 0xffbcbdc5, DIM = 0xff6b6c72,
                     ACCENT = 0xff2f71e3, SEL_BG = 0xff0b121e, SEL_EDGE = 0xff2f71e3, LINK = 0xff6fa7d5,
                     CODE_FG = 0xff839bc6, CODE_BG = 0xff101011, GREEN = 0xff81c995, RED = 0xfff28b82,
                     BLUE = 0xff8ab4f8, YELLOW = 0xfffdd663, W = -2, F = -1;
    // Google Sans Flex (OFL); Google Sans Code for code.
    static Typeface SANS = Typeface.DEFAULT, MEDIUM = Typeface.create("sans-serif-medium", 0), CODE = Typeface.MONOSPACE;
    void loadFonts() {
        try {
            int r = getResources().getIdentifier("gsans", "font", getPackageName());
            int m = getResources().getIdentifier("gsans_medium", "font", getPackageName());
            int c = getResources().getIdentifier("gsans_code", "font", getPackageName());
            if (r != 0)
                SANS = getResources().getFont(r);
            if (m != 0)
                MEDIUM = getResources().getFont(m);
            if (c != 0)
                CODE = getResources().getFont(c);
        } catch (Exception ignored) {
        }
    }
    static Typeface medium() {
        return MEDIUM;
    }
    int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
    int size(int v) {
        return v < 0 ? v : dp(v);
    }
    LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(size(w), size(h));
    }
    LinearLayout.LayoutParams weight(int w, int h) {
        return new LinearLayout.LayoutParams(size(w), size(h), 1);
    }
    LinearLayout.LayoutParams margin(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = lp(w, h);
        p.setMargins(dp(l), dp(t), dp(r), dp(b));
        return p;
    }
    void pad(View v, int x, int y) {
        v.setPadding(dp(x), dp(y), dp(x), dp(y));
    }
    LinearLayout col() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }
    LinearLayout row() {
        LinearLayout h = new LinearLayout(this);
        h.setGravity(Gravity.CENTER_VERTICAL);
        return h;
    }
    void gap(LinearLayout parent, int n) {
        parent.addView(new Space(this), lp(n, n));
    }
    void spacer(LinearLayout parent) {
        parent.addView(new Space(this), weight(0, 0));
    }
    void line(LinearLayout parent) {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        parent.addView(v, new LinearLayout.LayoutParams(F, Math.max(1, dp(.65f))));
    }
    TextView label(String text, float sp, int color) {
        TextView v = new CodeText(this);
        v.setText(text);
        v.setTextSize(sp);
        v.setTextColor(color);
        v.setTypeface(SANS);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setIncludeFontPadding(false);
        v.setLineSpacing(dp(2), 1);
        return v;
    }
    /** Marker span for inline `code`: CodeText draws a tight rounded background behind it, per wrapped line. */
    static final class InlineCode {}
    static final int INLINE_CODE_BG = 0xff1d1e22;
    /** Make an inline code span (monospace, code colour, slightly smaller) that wraps cleanly. */
    static void inlineCode(SpannableStringBuilder out, int start) {
        out.setSpan(new android.text.style.TypefaceSpan("monospace"), start, out.length(), 33);
        out.setSpan(new android.text.style.ForegroundColorSpan(CODE_FG), start, out.length(), 33);
        out.setSpan(new android.text.style.RelativeSizeSpan(.92f), start, out.length(), 33);
        out.setSpan(new InlineCode(), start, out.length(), 33);
    }
    /** TextView that paints InlineCode backgrounds glyph-tight (no full-line blocks, no gaps where it wraps). */
    static class CodeText extends TextView {
        final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        CodeText(Context c) {
            super(c);
            bgPaint.setColor(INLINE_CODE_BG);
        }
        @Override
        protected void onDraw(Canvas c) {
            CharSequence t = getText();
            Layout l = getLayout();
            if (t instanceof Spanned && l != null) {
                Spanned sp = (Spanned) t;
                InlineCode[] codes = sp.getSpans(0, sp.length(), InlineCode.class);
                if (codes.length > 0) {
                    float d = getResources().getDisplayMetrics().density;
                    Paint.FontMetrics fm = getPaint().getFontMetrics();
                    float asc = fm.ascent * .92f, desc = fm.descent * .92f;
                    c.save();
                    c.translate(getTotalPaddingLeft(), getTotalPaddingTop());
                    for (InlineCode code : codes) {
                        int st = sp.getSpanStart(code), en = sp.getSpanEnd(code);
                        if (st < 0 || en <= st)
                            continue;
                        for (int line = l.getLineForOffset(st); line <= l.getLineForOffset(en); line++) {
                            int ls = l.getLineStart(line), le = l.getLineEnd(line);
                            int a = Math.max(st, ls), b = Math.min(en, le);
                            while (b > a && Character.isWhitespace(t.charAt(b - 1)))
                                b--;
                            while (a < b && Character.isWhitespace(t.charAt(a)))
                                a++;
                            if (a >= b)
                                continue;
                            float x1 = l.getPrimaryHorizontal(a);
                            float x2 = b >= le || b == le - 1 && Character.isWhitespace(t.charAt(le - 1))
                                    ? l.getLineLeft(line) + l.getLineMax(line)
                                    : l.getPrimaryHorizontal(b);
                            if (x2 < x1) {
                                float x = x1;
                                x1 = x2;
                                x2 = x;
                            }
                            float base = l.getLineBaseline(line);
                            r.set(x1 - 2.5f * d, base + asc - 1.5f * d, x2 + 2.5f * d, base + desc + 1.5f * d);
                            c.drawRoundRect(r, 4 * d, 4 * d, bgPaint);
                        }
                    }
                    c.restore();
                }
            }
            super.onDraw(c);
        }
    }
    TextView strong(String text, float sp, int color) {
        TextView v = label(text, sp, color);
        v.setTypeface(MEDIUM);
        return v;
    }
    TextView mono(String text, int sp, int color) {
        TextView v = label(text, sp, color);
        v.setTypeface(CODE);
        return v;
    }
    TextView title(String text) {
        TextView v = strong(text, ts(17), TEXT);
        v.setLetterSpacing(-.025f);
        oneLine(v);
        return v;
    }
    void oneLine(TextView v) {
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
    }
    GradientDrawable bg(int color, int r, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(r));
        if (stroke != 0)
            d.setStroke(Math.max(dp(.8f), 1), stroke);
        return d;
    }
    /** Motion: --ease-expo-out cubic-bezier(0.16, 1, 0.3, 1); default transitions 150–200 ms. */
    final android.view.animation.Interpolator ease =
            new android.view.animation.PathInterpolator(.16f, 1f, .3f, 1f);
    final android.view.animation.Interpolator easeIn =
            new android.view.animation.PathInterpolator(.4f, 0f, 1f, 1f);
    int sheetAnim() {
        int id = getResources().getIdentifier("SheetMotion", "style", getPackageName());
        return id != 0 ? id : android.R.style.Animation_InputMethod;
    }

    void enter(View view, int x, int y, int duration) {
        view.animate().cancel();
        boolean motion = ValueAnimator.areAnimatorsEnabled();
        view.setTranslationX(motion ? dp(x) : 0);
        view.setTranslationY(motion ? dp(y) : 0);
        view.setAlpha(motion ? 0f : 1f);
        view.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        if (motion)
            view.animate()
                    .withEndAction(() -> view.setLayerType(View.LAYER_TYPE_NONE, null))
                    .translationX(0)
                    .translationY(0)
                    .alpha(1)
                    .setDuration(duration)
                    .setInterpolator(ease)
                    .start();
    }

    private ObjectAnimator scale(float value, int ms) {
        ObjectAnimator animator = ObjectAnimator.ofPropertyValuesHolder((Object) null,
                PropertyValuesHolder.ofFloat(View.SCALE_X, value),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, value));
        animator.setDuration(ms);
        animator.setInterpolator(ease);
        return animator;
    }

    void press(View v, int color, int r, int edge, Runnable fn) {
        v.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x22ffffff),
                bg(color, r, edge), bg(0xffffffff, r, 0)));
        if (!(v instanceof LinearLayout)) {
            // Small controls get a subtle press scale; full-width rows only ripple (no layout jitter).
            StateListAnimator press = new StateListAnimator();
            press.addState(new int[] {android.R.attr.state_pressed}, scale(.94f, 90));
            press.addState(new int[] {}, scale(1f, 160));
            v.setStateListAnimator(press);
        }
        v.setClickable(true);
        v.setOnClickListener(x -> fn.run());
        v.setFocusable(true);
    }
    TextView button(String s, boolean filled, Runnable fn) {
        TextView v = strong(s, 14, filled ? BG : ACCENT);
        pad(v, 15, 10);
        v.setGravity(Gravity.CENTER);
        press(v, filled ? ACCENT : LIGHT, 8, 0, fn);
        return v;
    }
    EditText input(String hint) {
        EditText v = new EditText(this);
        v.setSingleLine(true);
        v.setBackground(bg(PANEL, 12, LINE));
        v.setTextColor(TEXT);
        v.setTextSize(15);
        v.setTypeface(SANS);
        pad(v, 12, 11);
        v.setHint(hint);
        v.setHintTextColor(DIM);
        v.setSaveEnabled(false);
        v.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        return v;
    }
    ScrollView scroll(View content) {
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.setVerticalScrollBarEnabled(false);
        s.addView(content, new ScrollView.LayoutParams(F, W));
        return s;
    }
    void hideIme() {
        View v = getCurrentFocus();
        if (v != null) {
            ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(v.getWindowToken(), 0);
            v.clearFocus();
        }
    }
    void focus(EditText v) {
        v.requestFocus();
        v.post(()
                        -> ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                                .showSoftInput(v, InputMethodManager.SHOW_IMPLICIT));
    }
    void tip(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
    static String message(Throwable t) {
        return t.getMessage() == null ? t.toString() : t.getMessage();
    }
    /** ScrollView that never grows past a share of the screen, so long text scrolls inside a dialog. */
    static final class MaxScroll extends ScrollView {
        final int max;
        MaxScroll(Context c, int max) { super(c); this.max = max; }
        @Override protected void onMeasure(int w, int h) {
            super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.AT_MOST));
        }
    }
    /**
     * The app's own dialog (dark card, rounded, app buttons) in place of the system AlertDialog. onOk returns false to
     * keep the dialog open (e.g. a missing field). neutral sits on the left (e.g. Delete).
     */
    Dialog dialog(String title, CharSequence message, View body, String neutral, Runnable onNeutral, String cancel,
                  String ok, boolean danger, java.util.function.BooleanSupplier onOk) {
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout card = col();
        card.setBackground(bg(0xff17171c, 24, LINE));
        card.setPadding(dp(22), dp(20), dp(18), dp(14));
        if (title != null && !title.isEmpty()) {
            TextView t = label(title, ts(18), TEXT);
            t.setTypeface(medium());
            t.setTextDirection(View.TEXT_DIRECTION_LOCALE);
            card.addView(t, lp(F, W));
        }
        if (message != null && message.length() > 0) {
            TextView m = label("", ts(14.5f), MUTED);
            m.setText(message);
            m.setLineSpacing(dp(2.5f), 1);
            m.setTextDirection(View.TEXT_DIRECTION_LOCALE);
            m.setTextIsSelectable(message.length() > 400);
            MaxScroll sc = new MaxScroll(this, (int) (getResources().getDisplayMetrics().heightPixels * .55f));
            sc.addView(m);
            card.addView(sc, margin(F, W, 0, title == null ? 0 : 8, 4, 0));
        }
        if (body != null) card.addView(body, margin(F, W, 0, 14, 4, 0));
        LinearLayout bar = row();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        if (neutral != null) {
            TextView n = label(neutral, ts(14), neutral.matches("(?i)delete|remove|discard") ? RED : NAV);
            pad(n, 10, 8);
            press(n, 0, 16, 0, () -> { d.dismiss(); if (onNeutral != null) onNeutral.run(); });
            bar.addView(n, lp(W, 38));
        }
        bar.addView(new View(this), weight(0, 1));
        if (cancel != null) {
            TextView c = label(cancel, ts(14), TEXT);
            c.setGravity(Gravity.CENTER);
            pad(c, 16, 8);
            press(c, CONTROL, 19, 0, d::dismiss);
            bar.addView(c, lp(W, 38));
            gap(bar, 8);
        }
        TextView o = label(ok, ts(14), 0xffffffff);
        o.setTypeface(medium());
        o.setGravity(Gravity.CENTER);
        pad(o, 18, 8);
        press(o, danger ? 0xffc5372c : ACCENT, 19, 0, () -> {
            if (onOk == null || onOk.getAsBoolean()) d.dismiss();
        });
        bar.addView(o, lp(W, 38));
        card.addView(bar, margin(F, W, 0, 20, 0, 0));
        d.setContentView(card);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0));
            int width = Math.min(getResources().getDisplayMetrics().widthPixels - dp(36), dp(440));
            w.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(.6f);
        }
        if (!isFinishing() && !isDestroyed()) {
            d.show();
            if (w != null) w.setLayout(Math.min(getResources().getDisplayMetrics().widthPixels - dp(36), dp(440)),
                    WindowManager.LayoutParams.WRAP_CONTENT);
        }
        return d;
    }
    static boolean destructive(String action) {
        return action != null && action.matches("(?i)(delete|remove|discard|reset|clear|erase).*");
    }
    void alert(String title, String message) {
        dialog(title, message, null, null, null, null, "OK", false, null);
    }
    void confirm(String heading, String message, String action, Runnable run) {
        dialog(heading, message, null, null, null, "Cancel", action, destructive(action), () -> { run.run(); return true; });
    }
    void prompt(String heading, String hint, String value, Consumer<String> fn) {
        EditText input = input(hint);
        input.setText(value);
        input.setSelection(value.length());
        Dialog d = dialog(heading, null, input, null, null, "Cancel", heading.startsWith("Rename") ? "Rename" : "Create",
                false, () -> { fn.accept(input.getText().toString().trim()); return true; });
        input.requestFocus();
        if (d.getWindow() != null) d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
    }
    Dialog sheet(String title, LinearLayout content) {
        SheetDialog box = new SheetDialog();
        LinearLayout parent = col();
        parent.setPadding(dp(18), dp(4), dp(18), dp(16));
        LinearLayout head = row();
        head.addView(title(title), weight(0, 44));
        head.addView(iconButton("close", "Close", box::dismiss), lp(42, 42));
        parent.addView(head);
        gap(parent, 8);
        ScrollView sc = scroll(content);
        parent.addView(sc, lp(F, W));
        box.prepare(parent, sc, PANEL, 0);
        return box;
    }
    LinearLayout item(String symbol, String text, int color, Runnable click) {
        LinearLayout h = row();
        pad(h, 10, 0);
        h.setMinimumHeight(dp(50));
        h.addView(icon(symbol, color, 21), lp(26, 42));
        gap(h, 10);
        TextView v = strong(text, 15, TEXT);
        oneLine(v);
        h.addView(v, weight(0, W));
        h.addView(icon("right", DIM, 16), lp(20, 40));
        press(h, 0, 12, 0, click);
        return h;
    }

    // ---------- Design system (shared by every screen) ----------
    /** Font scale from Settings › Appearance › Font size (12/14/16px → .86/1/1.14). */
    float fontScale = 1f;
    /** Legacy sizes are ~10% larger; sp() scales them down. ts() = exact size. */
    float sp(float v) {
        return v * fontScale * .9f;
    }
    float ts(float v) {
        return v * fontScale;
    }
    /** Card: subtle 1px border, 16dp radius, used to group setting rows. */
    LinearLayout card() {
        LinearLayout c = col();
        c.setBackground(bg(BG, 12, LINE));
        return c;
    }
    /** Hairline divider inside a card. */
    void divider(LinearLayout card) {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        card.addView(v, new LinearLayout.LayoutParams(F, Math.max(1, dp(.8f))));
    }
    /** Section heading above a card ("Interface Layout", "Input Box"). */
    TextView sectionTitle(String text) {
        TextView v = label(text, ts(15), TEXT);
        v.setTypeface(Ui.medium());
        return v;
    }
    /** Small amber "Experimental" pill for features that aren't stable yet (voice). */
    TextView experimental() {
        TextView v = label("Experimental", ts(11), 0xffe8b04a);
        v.setPadding(dp(8), dp(2), dp(8), dp(3));
        v.setBackground(bg(0x22e8b04a, 10, 0x55e8b04a));
        v.setSingleLine(true);
        return v;
    }
    /** Title with the "Experimental" pill after it. */
    LinearLayout experimentalTitle(View title) {
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.addView(title, lp(W, W));
        gap(r, 8);
        r.addView(experimental(), lp(W, W));
        return r;
    }
    /** Small uppercase grey label (PREFERENCES, AGENT, "Worked"). */
    TextView caps(String text) {
        TextView v = label(text.toUpperCase(java.util.Locale.ROOT), ts(11), MUTED);
        v.setLetterSpacing(.08f);
        return v;
    }
    /** A setting row: title + grey description on the left, control on the right (control may be null). */
    LinearLayout settingRow(String title, String desc, View control) {
        LinearLayout r = row();
        r.setPadding(dp(12), dp(11), dp(12), dp(11));
        LinearLayout text = col();
        text.addView(label(title, ts(14.5f), TEXT));
        if (desc != null && !desc.isEmpty()) {
            gap(text, 3);
            TextView d = label(desc, ts(13), MUTED);
            d.setLineSpacing(dp(1.5f), 1);
            text.addView(d);
        }
        r.addView(text, weight(0, W));
        if (control != null) {
            gap(r, 12);
            r.addView(control, lp(W, W));
        }
        return r;
    }
    /** Pill switch: blue track when on, dark track when off, white knob. */
    View toggle(boolean on, java.util.function.Consumer<Boolean> changed) {
        final boolean[] state = {on};
        FrameLayout track = new FrameLayout(this);
        View knob = new View(this);
        GradientDrawable k = new GradientDrawable();
        k.setShape(GradientDrawable.OVAL);
        k.setColor(0xffffffff);
        knob.setBackground(k);
        FrameLayout.LayoutParams kp = new FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER_VERTICAL);
        track.addView(knob, kp);
        Runnable paint = () -> {
            track.setBackground(bg(state[0] ? ACCENT : 0xff1c1c1f, 16, 0));
            knob.setTranslationX(state[0] ? dp(21) : dp(3));
        };
        paint.run();
        track.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(22)));
        track.setMinimumWidth(dp(40));
        track.setMinimumHeight(dp(22));
        track.setOnClickListener(v -> {
            state[0] = !state[0];
            knob.animate().translationX(state[0] ? dp(21) : dp(3)).setDuration(140).setInterpolator(ease).start();
            track.setBackground(bg(state[0] ? ACCENT : 0xff1c1c1f, 16, 0));
            changed.accept(state[0]);
        });
        track.setContentDescription("Toggle");
        return track;
    }
    /** Segmented pill control ("Queue | Send Immediately"). */
    LinearLayout segmented(String[] options, int selected, java.util.function.IntConsumer changed) {
        LinearLayout box = row();
        box.setBackground(bg(SEG_BG, 22, LINE));
        pad(box, 3, 3);
        final TextView[] items = new TextView[options.length];
        for (int i = 0; i < options.length; i++) {
            int index = i;
            TextView t = label(options[i], ts(13.5f), TEXT);
            t.setGravity(Gravity.CENTER);
            pad(t, 11, 5);
            items[i] = t;
            t.setOnClickListener(v -> {
                for (int j = 0; j < items.length; j++) {
                    items[j].setBackground(j == index ? bg(SEG_ON, 19, 0) : null);
                    items[j].setTextColor(j == index ? TEXT : NAV);
                }
                changed.accept(index);
            });
            t.setBackground(i == selected ? bg(SEG_ON, 19, 0) : null);
            t.setTextColor(i == selected ? TEXT : NAV);
            box.addView(t, lp(W, W));
        }
        return box;
    }
    /** Dropdown pill ("Yolo ˅"). Tapping opens a radio sheet . */
    TextView dropdown(String[] options, int selected, java.util.function.IntConsumer changed) {
        TextView v = label(options[Math.max(0, Math.min(selected, options.length - 1))] + "   ˅", ts(13.5f), TEXT);
        pad(v, 12, 6);
        v.setBackground(bg(CONTROL, 16, 0));
        final int[] current = {selected};
        v.setOnClickListener(x -> choose(null, options, current[0], i -> {
            current[0] = i;
            v.setText(options[i] + "   ˅");
            changed.accept(i);
        }));
        return v;
    }
    /** Small rounded secondary button ("Edit", "Open", "Change…"). */
    TextView chip(String text, Runnable fn) {
        TextView v = label(text, ts(13.5f), TEXT);
        pad(v, 13, 6);
        v.setGravity(Gravity.CENTER);
        press(v, CONTROL, 16, 0, fn);
        return v;
    }
    /** Primary blue button ("Proceed"). */
    TextView primary(String text, Runnable fn) {
        TextView v = label(text, ts(13.5f), 0xffffffff);
        v.setTypeface(Ui.medium());
        pad(v, 14, 6);
        v.setGravity(Gravity.CENTER);
        press(v, ACCENT, 20, 0, fn);
        return v;
    }
    /** Radio list sheet (the "Request Review ○ / Yolo ◉" popup). */
    void choose(String title, String[] options, int selected, java.util.function.IntConsumer picked) {
        SheetDialog d = new SheetDialog();
        LinearLayout box = col();
        box.setPadding(0, 0, 0, dp(8));
        boolean searchable = options.length > 12; // long lists get search (owner rule)
        LinearLayout top = col();
        if (title != null) {
            TextView t = label(title, ts(13), MUTED);
            pad(t, 20, 11);
            (searchable ? top : box).addView(t);
        }
        EditText search = null;
        java.util.List<View[]> rows = new java.util.ArrayList<>();
        if (searchable) {
            search = input("Search");
            search.setBackground(bg(0xff0f0f12, 22, LINE));
            search.setTextSize(14);
            pad(search, 16, 9);
            top.addView(search, margin(F, 42, 16, 0, 16, 8));
        }
        for (int i = 0; i < options.length; i++) {
            int index = i;
            View line = null;
            if (i > 0 || (title != null && !searchable)) {
                line = new View(this);
                line.setBackgroundColor(0xff2c2d31);
                box.addView(line, new LinearLayout.LayoutParams(F, 1));
            }
            LinearLayout r = row();
            pad(r, 20, 12);
            r.addView(label(options[i], ts(14.5f), TEXT), weight(0, W));
            View radio = new View(this) {
                final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                @Override
                protected void onDraw(Canvas c) {
                    float cx = getWidth() / 2f, cy = getHeight() / 2f, rr = dp(9);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(dp(2));
                    p.setColor(index == selected ? 0xffe3e3ff : 0xff9a9ba1);
                    c.drawCircle(cx, cy, rr, p);
                    if (index == selected) {
                        p.setStyle(Paint.Style.FILL);
                        c.drawCircle(cx, cy, dp(4.5f), p);
                    }
                }
            };
            r.addView(radio, lp(24, 24));
            r.setOnClickListener(v -> {
                d.dismiss();
                picked.accept(index);
            });
            box.addView(r);
            rows.add(new View[] {line, r});
        }
        ScrollView sc = scroll(box);
        if (!searchable) {
            d.prepare(sc, sc, 0xff1d1e22, 0);
            d.show();
            return;
        }
        EditText q = search;
        q.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence a, int b, int c, int e) {}
            public void onTextChanged(CharSequence a, int b, int c, int e) {}
            public void afterTextChanged(android.text.Editable e) {
                String f = e.toString().trim().toLowerCase(java.util.Locale.ROOT);
                boolean first = true;
                for (int i = 0; i < rows.size(); i++) {
                    boolean show = f.isEmpty() || options[i].toLowerCase(java.util.Locale.ROOT).contains(f);
                    View[] v = rows.get(i);
                    v[1].setVisibility(show ? View.VISIBLE : View.GONE);
                    if (v[0] != null)
                        v[0].setVisibility(show && !first ? View.VISIBLE : View.GONE);
                    if (show)
                        first = false;
                }
                sc.scrollTo(0, 0);
            }
        });
        LinearLayout whole = col();
        whole.addView(top);
        whole.addView(sc, weight(F, 0));
        d.prepare(whole, sc, 0xff1d1e22, (int) (getResources().getDisplayMetrics().heightPixels * 0.8f));
        d.show();
    }
    /**
     * Full-screen page: rounded top sheet with grab handle, "‹ Back" row, big title + grey subtitle.
     * Put content into the returned page's `content` column. Back/close dismisses.
     */
    static final class Page {
        Dialog dialog;
        LinearLayout content;
        LinearLayout head;
    }
    Page page(String title, String subtitle) {
        Page pg = new Page();
        Dialog d = new Dialog(this, android.R.style.Theme_Black_NoTitleBar);
        pg.dialog = d;
        DragSheet outer = new DragSheet(this, d);
        LinearLayout sheet = col();
        GradientDrawable sbg = new GradientDrawable();
        sbg.setColor(BG);
        sbg.setStroke(Math.max(1, dp(1)), STRONG_LINE);
        float rr = dp(22);
        sbg.setCornerRadii(new float[] {rr, rr, rr, rr, 0, 0, 0, 0});
        sheet.setBackground(sbg);
        View handle = new View(this);
        handle.setBackground(bg(0xff3a3a3e, 3, 0));
        LinearLayout.LayoutParams hp = lp(36, 4);
        hp.gravity = Gravity.CENTER_HORIZONTAL;
        hp.topMargin = dp(8);
        sheet.addView(handle, hp);
        LinearLayout back = row();
        pad(back, 14, 0);
        View chevBack = sym("chevron_left", MUTED, 20);
        if (chevBack != null)
            back.addView(chevBack, lp(20, 44));
        else
            back.addView(label("‹", ts(22), MUTED), lp(W, 44));
        gap(back, 10);
        back.addView(label("Back", ts(15), NAV), lp(W, 44));
        back.setOnClickListener(v -> d.dismiss());
        pg.head = back;
        sheet.addView(back, lp(F, 46));
        View sep = new View(this);
        sep.setBackgroundColor(LINE);
        sheet.addView(sep, new LinearLayout.LayoutParams(F, 1));
        LinearLayout c = col();
        c.setPadding(dp(18), dp(18), dp(18), dp(24));
        if (title != null && !title.isEmpty()) {
            TextView t = label(title, ts(20), TEXT);
            c.addView(t);
            gap(c, 8);
        }
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView st = label(subtitle, ts(14), MUTED);
            st.setLineSpacing(dp(3), 1);
            c.addView(st);
            gap(c, 20);
        }
        pg.content = c;
        ScrollView sc = scroll(c);
        sheet.addView(sc, weight(F, 0));
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(F, F);
        outer.addView(sheet, sp);
        outer.sheet = sheet;
        outer.scroller = sc;
        outer.grip = dp(46 + 14);
        outer.setBackgroundColor(Color.TRANSPARENT);
        d.setContentView(outer);
        // Edge-to-edge (Android 15+): keep the page content above the nav bar / keyboard, sides clear of cutouts.
        fitInsets(sheet, SIDE_L | SIDE_R | SIDE_B, true);
        Window w = d.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.setNavigationBarColor(BG);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        // The page is a sheet that slides up under the app bar; the status bar and the
        // app bar (logo, search, settings) stay visible above it.
        int top = sheetTop();
        WindowManager.LayoutParams attrs = w.getAttributes();
        attrs.gravity = Gravity.TOP;
        attrs.y = top;
        attrs.width = WindowManager.LayoutParams.MATCH_PARENT;
        attrs.height = Math.max(dp(300), screenHeight() - top);
        attrs.dimAmount = 0f;
        attrs.windowAnimations = sheetAnim();
        w.setAttributes(attrs);
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        return pg;
    }
    /**
     * Bottom-sheet container: dragging the handle/header, or the content while it is scrolled to the top, moves
     * the sheet with the finger; release past 25% of its height or a downward fling dismisses it.
     */
    final class DragSheet extends FrameLayout {
        final Dialog dialog;
        View sheet;
        /** Scrollable content (ScrollView, ListView…): the sheet drags from it only while it is scrolled to the top. */
        View scroller;
        int grip;
        float downY, downX, lastY;
        boolean dragging, fromGrip;
        /** Bottom-sheet mode: sheet sits at the bottom over a dim scrim; tapping the scrim closes it. */
        boolean bottom, outside, closing;
        int maxWidth;
        final ColorDrawable scrim = new ColorDrawable(0x99000000);
        float sheetY(MotionEvent e) {
            return e.getY() - (sheet == null ? 0 : sheet.getTop() + sheet.getTranslationY());
        }
        void dimFor(float ty) {
            if (!bottom || sheet == null)
                return;
            int h = Math.max(1, sheet.getHeight());
            scrim.setAlpha((int) (255 * Math.max(0f, Math.min(1f, 1f - ty / h))));
            setBackground(scrim);
            invalidate();
        }
        /** Slide the sheet up from the bottom edge (bottom sheets). */
        void open() {
            if (sheet == null)
                return;
            sheet.setVisibility(INVISIBLE);
            post(() -> {
                int h = Math.max(sheet.getHeight(), dp(200));
                sheet.setTranslationY(h);
                dimFor(h);
                sheet.setVisibility(VISIBLE);
                sheet.animate().translationY(0).setDuration(260).setInterpolator(ease)
                        .setUpdateListener(a -> dimFor(sheet.getTranslationY())).start();
            });
        }
        /** Animated close (back, scrim tap); rows still call dialog.dismiss() for an instant close. */
        void close() {
            if (closing)
                return;
            closing = true;
            if (sheet == null) {
                dialog.dismiss();
                return;
            }
            int h = Math.max(1, sheet.getHeight());
            sheet.animate().translationY(h).setDuration(180).setInterpolator(easeIn)
                    .setUpdateListener(a -> dimFor(sheet.getTranslationY())).withEndAction(() -> {
                        Window w = dialog.getWindow();
                        if (w != null)
                            w.setWindowAnimations(0);
                        if (dialog.isShowing())
                            dialog.dismiss();
                    }).start();
        }
        @Override
        protected void onMeasure(int ws, int hs) {
            if (bottom && sheet != null && maxWidth > 0) {
                ViewGroup.LayoutParams p = sheet.getLayoutParams();
                int avail = MeasureSpec.getSize(ws) - getPaddingLeft() - getPaddingRight();
                int want = avail > maxWidth ? maxWidth : ViewGroup.LayoutParams.MATCH_PARENT;
                if (p.width != want)
                    p.width = want;
            }
            super.onMeasure(ws, hs);
        }
        VelocityTracker vt;
        final int slop = android.view.ViewConfiguration.get(Ui.this).getScaledTouchSlop();
        DragSheet(Context c, Dialog d) {
            super(c);
            dialog = d;
        }
        @Override
        public boolean onInterceptTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downY = lastY = e.getRawY();
                    downX = e.getRawX();
                    dragging = false;
                    float sy = sheetY(e);
                    fromGrip = sy >= 0 && sy < grip;
                    if (vt != null)
                        vt.recycle();
                    vt = VelocityTracker.obtain();
                    vt.addMovement(e);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (vt != null)
                        vt.addMovement(e);
                    float dy = e.getRawY() - downY, dx = Math.abs(e.getRawX() - downX);
                    boolean atTop = scroller == null || !scroller.canScrollVertically(-1);
                    if (dy > slop && dy > dx && (fromGrip || atTop)) {
                        dragging = true;
                        downY = e.getRawY();
                        return true;
                    }
                    break;
            }
            return false;
        }
        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (vt != null)
                vt.addMovement(e);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    downY = e.getRawY();
                    float sy = sheetY(e);
                    outside = bottom && sy < 0;
                    fromGrip = sy >= 0 && sy < grip;
                    return bottom || fromGrip;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (outside)
                        return true;
                    float dy = Math.max(0, e.getRawY() - downY);
                    if (!dragging && dy > slop)
                        dragging = true;
                    if (dragging && sheet != null) {
                        sheet.setTranslationY(dy);
                        dimFor(dy);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (outside) {
                        outside = false;
                        if (vt != null) {
                            vt.recycle();
                            vt = null;
                        }
                        if (e.getActionMasked() == MotionEvent.ACTION_UP)
                            close();
                        return true;
                    }
                    float ty = sheet == null ? 0 : sheet.getTranslationY();
                    float v = 0;
                    if (vt != null) {
                        vt.computeCurrentVelocity(1000);
                        v = vt.getYVelocity();
                        vt.recycle();
                        vt = null;
                    }
                    if (!dragging) {
                        if (e.getActionMasked() == MotionEvent.ACTION_UP)
                            performClick();
                        return true;
                    }
                    dragging = false;
                    int h = Math.max(1, sheet.getHeight());
                    if (ty > h * .25f || v > dp(900)) {
                        closing = true;
                        long ms = (long) Math.max(90, Math.min(240, (h - ty) / Math.max(1f, Math.abs(v) / 1000f)));
                        sheet.animate().translationY(h).setDuration(ms).setInterpolator(easeIn)
                                .setUpdateListener(a -> dimFor(sheet.getTranslationY())).withEndAction(() -> {
                            Window w = dialog.getWindow();
                            if (w != null)
                                w.setWindowAnimations(0);
                            dialog.dismiss();
                        }).start();
                    } else
                        sheet.animate().translationY(0).setDuration(220).setInterpolator(ease)
                                .setUpdateListener(a -> dimFor(sheet.getTranslationY())).start();
                    return true;
                }
            }
            return true;
        }
        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }
    // ---------- Window insets (edge-to-edge is forced for targetSdk 35+ on Android 15+) ----------
    static final int SIDE_L = 1, SIDE_T = 2, SIDE_R = 4, SIDE_B = 8, SIDE_ALL = 15;
    /** System bars + display cutout (+ IME) insets of a dispatch, as {left, top, right, bottom}. */
    static int[] insetsOf(WindowInsets in, boolean ime) {
        if (Build.VERSION.SDK_INT >= 30) {
            int types = WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout();
            if (ime)
                types |= WindowInsets.Type.ime();
            Insets i = in.getInsets(types);
            return new int[] {i.left, i.top, i.right, i.bottom};
        }
        int l = in.getSystemWindowInsetLeft(), t = in.getSystemWindowInsetTop(), r = in.getSystemWindowInsetRight(),
            b = in.getSystemWindowInsetBottom();
        DisplayCutout c = in.getDisplayCutout();
        if (c != null) {
            l = Math.max(l, c.getSafeInsetLeft());
            t = Math.max(t, c.getSafeInsetTop());
            r = Math.max(r, c.getSafeInsetRight());
            b = Math.max(b, c.getSafeInsetBottom());
        }
        if (!ime && b > 0) {
            // legacy system-window insets include the keyboard; keep only the nav bar part
            int nav = in.getStableInsetBottom();
            b = Math.min(b, Math.max(nav, 0));
        }
        return new int[] {l, t, r, b};
    }
    /**
     * Pads `v` (on top of its current padding) by the system-bar/cutout (and optionally IME) insets on the given
     * sides, and keeps it updated (rotation, nav mode, keyboard). Call after the view's own padding is set.
     */
    static void fitInsets(View v, int sides, boolean ime) {
        final int pl = v.getPaddingLeft(), pt = v.getPaddingTop(), pr = v.getPaddingRight(), pb = v.getPaddingBottom();
        v.setOnApplyWindowInsetsListener((x, in) -> {
            int[] i = insetsOf(in, ime);
            x.setPadding(pl + ((sides & SIDE_L) != 0 ? i[0] : 0), pt + ((sides & SIDE_T) != 0 ? i[1] : 0),
                    pr + ((sides & SIDE_R) != 0 ? i[2] : 0), pb + ((sides & SIDE_B) != 0 ? i[3] : 0));
            return in;
        });
        if (v.isAttachedToWindow())
            v.requestApplyInsets();
        else
            v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                public void onViewAttachedToWindow(View a) {
                    a.requestApplyInsets();
                }
                public void onViewDetachedFromWindow(View a) {}
            });
    }
    /** Lets a dialog window draw edge-to-edge on every API level, with transparent bars, so insets do the layout. */
    static void edgeToEdge(Window w) {
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) {
            w.setNavigationBarContrastEnforced(false);
            w.setStatusBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= 30)
            w.setDecorFitsSystemWindows(false);
        else
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        WindowManager.LayoutParams a = w.getAttributes();
        a.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        w.setAttributes(a);
    }

    /**
     * The app's one bottom sheet: full-window dialog with a dim scrim, the sheet pinned to the bottom with a grab
     * handle. Drag the handle/header, or the content while it is scrolled to the top: the sheet follows the finger and
     * closes past 25% or on a downward fling. Tap the scrim or press back to close. Sits above the nav bar and the
     * keyboard (insets), max 600dp wide (landscape/tablets). Build content, then prepare(), then show().
     */
    final class SheetDialog extends Dialog {
        DragSheet outer;
        LinearLayout sheet;
        SheetDialog() {
            super(Ui.this, android.R.style.Theme_Black_NoTitleBar);
        }
        @Override
        public void onBackPressed() {
            if (outer != null)
                outer.close();
            else
                super.onBackPressed();
        }
        /** @param height fixed sheet height in px, or 0 to wrap content (capped below the status bar). */
        void prepare(View content, View scroller, int color, int height) {
            outer = new DragSheet(Ui.this, this);
            outer.bottom = true;
            outer.maxWidth = dp(600);
            sheet = col();
            GradientDrawable g = new GradientDrawable();
            g.setColor(color);
            g.setStroke(Math.max(1, dp(1)), STRONG_LINE);
            float rr = dp(24);
            g.setCornerRadii(new float[] {rr, rr, rr, rr, 0, 0, 0, 0});
            sheet.setBackground(g);
            sheet.setClickable(false);
            View handle = new View(Ui.this);
            handle.setBackground(bg(0xff3a3a3e, 3, 0));
            LinearLayout.LayoutParams hp = lp(36, 4);
            hp.gravity = Gravity.CENTER_HORIZONTAL;
            hp.topMargin = dp(8);
            hp.bottomMargin = dp(6);
            sheet.addView(handle, hp);
            if (height > 0)
                sheet.addView(content, weight(F, 0));
            else
                sheet.addView(content, lp(F, W));
            FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(F, height > 0 ? height : W,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            outer.addView(sheet, sp);
            outer.sheet = sheet;
            outer.scroller = scroller;
            outer.grip = dp(18 + 36);
            outer.scrim.setAlpha(0);
            outer.setBackground(outer.scrim);
            final int top = dp(36);
            outer.setOnApplyWindowInsetsListener((x, in) -> {
                int[] i = insetsOf(in, true);
                x.setPadding(i[0], i[1] + top, i[2], 0);
                sheet.setPadding(0, 0, 0, i[3]);
                return in;
            });
            setContentView(outer, new ViewGroup.LayoutParams(F, F));
            Window w = getWindow();
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setWindowAnimations(0);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            edgeToEdge(w);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            setOnShowListener(x -> {
                outer.requestApplyInsets();
                outer.open();
            });
        }
    }
    /** Height of the app bar under the status bar (logo, search, settings). */
    static final int APP_BAR = 48;
    int statusBarHeight() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsets in = getWindow().getDecorView().getRootWindowInsets();
                if (in != null)
                    return in.getInsets(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
            }
        } catch (Exception ignored) {
        }
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : dp(24);
    }
    int screenHeight() {
        if (Build.VERSION.SDK_INT >= 30)
            return getWindowManager().getCurrentWindowMetrics().getBounds().height();
        android.util.DisplayMetrics m = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(m);
        return m.heightPixels;
    }
    /** Where full-screen pages start: right below the app bar. */
    int sheetTop() {
        return statusBarHeight() + dp(APP_BAR) - dp(4);
    }
    /** Gradient mark (unused legacy logo). */
    /** Owlbit mark: owl face (ears, brow, two eyes) in the brand gradient, 24-unit grid. */
    static android.graphics.Path owlStroke, owlFill;
    static void owlPaths() {
        if (owlStroke != null) return;
        android.graphics.Path b = new android.graphics.Path();
        b.moveTo(6f, 4.6f); b.lineTo(8.9f, 7.5f); b.quadTo(12f, 6.6f, 15.1f, 7.5f); b.lineTo(18f, 4.6f);
        b.quadTo(19.7f, 8.8f, 19.4f, 13f); b.quadTo(19f, 20.3f, 12f, 20.7f); b.quadTo(5f, 20.3f, 4.6f, 13f);
        b.quadTo(4.3f, 8.8f, 6f, 4.6f); b.close();
        b.moveTo(6.3f, 9.4f); b.quadTo(9.2f, 8.2f, 12f, 10.7f); b.quadTo(14.8f, 8.2f, 17.7f, 9.4f);
        b.addCircle(9.1f, 12.6f, 2.6f, android.graphics.Path.Direction.CW);
        b.addCircle(14.9f, 12.6f, 2.6f, android.graphics.Path.Direction.CW);
        android.graphics.Path f = new android.graphics.Path();
        f.addCircle(9.1f, 12.6f, 1.05f, android.graphics.Path.Direction.CW);
        f.addCircle(14.9f, 12.6f, 1.05f, android.graphics.Path.Direction.CW);
        f.moveTo(11.1f, 15f); f.lineTo(12.9f, 15f); f.lineTo(12f, 16.7f); f.close();
        owlStroke = b; owlFill = f;
    }
    View logo(int side) {
        owlPaths();
        return new View(this) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            final Paint q = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override
            protected void onDraw(Canvas c) {
                float s = dp(side) / 24f;
                c.translate(getWidth() / 2f - 12 * s, getHeight() / 2f - 12 * s);
                c.scale(s, s);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(side <= 16 ? 2.1f : 1.8f);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeJoin(Paint.Join.ROUND);
                p.setShader(new LinearGradient(4, 21, 20, 4,
                        new int[] {0xff3b82f6, 0xff22c55e, 0xfffacc15, 0xffef4444, 0xff8b5cf6}, null,
                        Shader.TileMode.CLAMP));
                c.drawPath(owlStroke, p);
                q.setColor(0xffe8e9ee);
                c.drawPath(owlFill, q);
            }
        };
    }
    View iconButton(String kind, String desc, Runnable run) {
        View v = icon(kind, TEXT, 21);
        press(v, 0, 24, 0, run);
        v.setContentDescription(desc);
        return v;
    }
    /** Kind names used across the app mapped to the app's Lucide icons (res/drawable/ag_ic_*). */
    static final java.util.Map<String, String> SYMBOLS = new java.util.HashMap<>();
    static {
        String[] m = {"folder", "folder", "file", "draft", "agent", "spark", "copy", "content_copy", "chat", "chat_bubble",
                "compose", "edit_note", "changes", "difference", "terminal", "terminal", "settings", "settings",
                "history", "history", "add", "add", "new", "add", "close", "close", "back", "arrow_back",
                "right", "chevron_right", "down", "keyboard_arrow_down", "send", "arrow_upward", "enter", "keyboard_return",
                "code", "code", "search", "search", "play", "play_arrow", "check", "check", "export", "ios_share",
                "plan", "description", "gear", "settings", "clock", "schedule", "grid", "dashboard_customize",
                "folderOutline", "folder", "folderOpen", "folder_open", "folderPlus", "create_new_folder",
                "filter", "filter_list", "plus", "add", "chevron", "keyboard_arrow_down", "pin", "keep",
                "dots", "more_vert", "overview", "dock_to_right", "review", "difference", "doc", "description",
                "book", "menu_book", "lock", "lock", "mic", "mic", "call", "call", "globe", "language", "thumbUp", "thumb_up",
                "thumbDown", "thumb_down", "arrowUp", "arrow_upward", "computer", "computer", "phone", "smartphone",
                "folderOff", "folder_off", "speed", "speed", "bolt", "bolt", "checklist", "checklist", "refresh", "refresh",
                "tune", "tune", "bell", "notifications", "keyboard", "keyboard", "shield", "shield", "palette", "palette",
                "extension", "extension", "feedback", "feedback", "edit", "edit", "delete", "delete", "spark", "spark",
                "fork", "fork_right", "archive", "archive", "task", "task_alt", "link", "link", "external", "open_in_new",
                "info", "info", "inbox", "inbox", "bulb", "lightbulb", "brain", "neurology", "rocket", "rocket_launch",
                "chevronLeft", "chevron_left", "split", "call_split", "hub", "hub"};
        for (int i = 0; i < m.length; i += 2) SYMBOLS.put(m[i], m[i + 1]);
    }
    /** Lucide icon (vector drawable ag_ic_<name>) drawn centered at side dp; null if missing. */
    View sym(String name, int color, int side) {
        int id = getResources().getIdentifier("ag_ic_" + name, "drawable", getPackageName());
        if (id == 0)
            return null;
        android.graphics.drawable.Drawable d = getDrawable(id).mutate();
        d.setTint(color);
        return new View(this) {
            @Override
            protected void onDraw(Canvas c) {
                int s = dp(side);
                int l = (getWidth() - s) / 2, t = (getHeight() - s) / 2;
                d.setBounds(l, t, l + s, t + s);
                d.draw(c);
            }
        };
    }
    View icon(String kind, int color, int side) {
        String symbol = SYMBOLS.get(kind);
        if (symbol != null) {
            View v = sym(symbol, color, side);
            if (v != null)
                return v;
        }
        return new View(this) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            void trace(Canvas c, float... xy) {
                Path path = new Path();
                path.moveTo(xy[0], xy[1]);
                for (int i = 2; i < xy.length; i += 2) path.lineTo(xy[i], xy[i + 1]);
                c.drawPath(path, p);
            }
            void sparkle(Canvas c, float x, float y, float r) {
                trace(c, x, y - r, x + .28f * r, y - .28f * r, x + r, y, x + .28f * r, y + .28f * r, x, y + r,
                        x - .28f * r, y + .28f * r, x - r, y, x - .28f * r, y - .28f * r, x, y - r);
            }
            @Override
            protected void onDraw(Canvas c) {
                float scale = dp(side) / 24f;
                c.translate(getWidth() / 2f - scale * 12, getHeight() / 2f - scale * 12);
                c.scale(scale, scale);
                p.setStyle(Paint.Style.STROKE);
                p.setColor(color);
                p.setStrokeWidth(1.75f);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeJoin(Paint.Join.ROUND);
                switch (kind) {
                    case "folder":
                        trace(c, 2, 7, 2, 5, 3, 4, 9, 4, 11, 6.5f, 20, 6.5f, 22, 8, 22, 18, 20, 20, 4, 20, 2,
                                18, 2, 7);
                        break;
                    case "file":
                        trace(c, 5, 3, 14, 3, 19, 8, 19, 21, 5, 21, 5, 3);
                        trace(c, 13, 3, 13, 9, 19, 9);
                        trace(c, 9, 13, 15, 13);
                        trace(c, 9, 16, 13, 16);
                        break;
                    case "agent":
                        p.setStrokeWidth(2.4f);
                        trace(c, 14, 3, 4, 3, 4, 21, 20, 21, 20, 12);
                        trace(c, 10, 9, 10, 15, 14, 15);
                        p.setStyle(Paint.Style.FILL);
                        c.drawRect(17, 2, 22, 7, p);
                        break;
                    case "copy":
                        c.drawRoundRect(8, 8, 21, 21, 2, 2, p);
                        trace(c, 15, 5, 15, 3, 3, 3, 3, 15, 5, 15);
                        break;
                    case "chat":
                        trace(c, 3, 4, 21, 4, 21, 17, 9, 17, 4, 21, 4, 17, 3, 17, 3, 4);
                        break;
                    case "compose":
                        trace(c, 12, 4, 4, 4, 4, 20, 20, 20, 20, 13);
                        trace(c, 10, 14, 11, 10, 19, 2, 22, 5, 14, 13, 10, 14);
                        break;
                    case "changes":
                        c.drawCircle(6, 5, 2.4f, p);
                        c.drawCircle(6, 19, 2.4f, p);
                        c.drawCircle(18, 6, 2.4f, p);
                        trace(c, 6, 7.5f, 6, 16.5f);
                        Path a = new Path();
                        a.moveTo(18, 8.5f);
                        a.cubicTo(18, 16, 6, 10, 6, 16);
                        c.drawPath(a, p);
                        break;
                    case "terminal":
                        c.drawRoundRect(2, 4, 22, 20, 3, 3, p);
                        trace(c, 6, 9, 9, 12, 6, 15);
                        trace(c, 12, 15, 17, 15);
                        break;
                    case "settings":
                        trace(c, 3, 7, 6, 7);
                        trace(c, 12, 7, 21, 7);
                        trace(c, 3, 17, 12, 17);
                        trace(c, 18, 17, 21, 17);
                        c.drawCircle(9, 7, 3, p);
                        c.drawCircle(15, 17, 3, p);
                        break;
                    case "history":
                        c.drawArc(3, 3, 21, 21, 216, 305, false, p);
                        trace(c, 3, 3, 3, 9, 9, 9);
                        trace(c, 12, 7, 12, 12, 15.5f, 14);
                        break;
                    case "add":
                        trace(c, 5, 12, 19, 12);
                        trace(c, 12, 5, 12, 19);
                        break;
                    case "new":
                        c.drawRoundRect(3, 3, 21, 21, 5, 5, p);
                        trace(c, 8, 12, 16, 12);
                        trace(c, 12, 8, 12, 16);
                        break;
                    case "close":
                        trace(c, 6, 6, 18, 18);
                        trace(c, 18, 6, 6, 18);
                        break;
                    case "back":
                        trace(c, 14, 5, 7, 12, 14, 19);
                        break;
                    case "right":
                        trace(c, 9, 6, 15, 12, 9, 18);
                        break;
                    case "down":
                        trace(c, 6, 9, 12, 15, 18, 9);
                        break;
                    case "send":
                        p.setStrokeWidth(2.2f);
                        trace(c, 12, 20, 12, 4);
                        trace(c, 5, 11, 12, 4, 19, 11);
                        break;
                    case "stop":
                        p.setStyle(Paint.Style.FILL);
                        c.drawRoundRect(5, 5, 19, 19, 3, 3, p);
                        break;
                    case "enter":
                        trace(c, 19, 5, 5, 19);
                        trace(c, 5, 9, 5, 19, 15, 19);
                        break;
                    case "code":
                        trace(c, 7, 6, 1.8f, 12, 7, 18);
                        trace(c, 17, 6, 22.2f, 12, 17, 18);
                        trace(c, 14, 4, 10, 20);
                        break;
                    case "search":
                        c.drawCircle(10, 10, 7, p);
                        trace(c, 15, 15, 21, 21);
                        break;
                    case "play":
                        trace(c, 6, 4, 20, 12, 6, 20, 6, 4);
                        break;
                    case "check":
                        trace(c, 4, 12, 10, 18, 20, 6);
                        break;
                    case "export":
                        trace(c, 12, 3, 12, 15);
                        trace(c, 7, 10, 12, 15, 17, 10);
                        trace(c, 4, 14, 4, 20, 20, 20, 20, 14);
                        break;
                    case "plan":
                        trace(c, 10, 6, 21, 6);
                        trace(c, 10, 12, 21, 12);
                        trace(c, 10, 18, 21, 18);
                        for (int y = 6; y < 19; y += 6) c.drawCircle(4, y, .8f, p);
                        break;
                }
            }
        };
    }
}
