package dev.pocketcode.studio;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Agent text (markdown) for notifications, which show plain text only: every notification that carries words from
 * the agent goes through here (owner 2026-12-31 20:27: no raw markdown in notifications). {@link #rich} keeps bold and
 * italic as spans for the expanded view, {@link #line} is one clean line for the collapsed view. Code fences, quote
 * marks, heading hashes, list markers, tables, emphasis markers and link syntax are removed; long URLs become their
 * site and a short path; whitespace is collapsed.
 */
final class NotifyText {
    private NotifyText() {}

    private static final Pattern LINK = Pattern.compile("!?\\[([^\\]\\n]*)\\]\\(([^)\\s]+)[^)]*\\)");
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>()\\[\\]]+");
    private static final Pattern BOLD = Pattern.compile("(\\*\\*|__)(?=\\S)(.+?)(?<=\\S)\\1");
    private static final Pattern ITALIC = Pattern.compile("(?<![\\w*])([*_])(?=\\S)([^*_\\n]+?)(?<=\\S)\\1(?![\\w*])");
    private static final Pattern STRIKE = Pattern.compile("~~(?=\\S)(.+?)(?<=\\S)~~");
    private static final Pattern CODE = Pattern.compile("`+([^`\\n]+)`+");

    /** The text with bold/italic kept as spans; null or blank gives "". */
    static CharSequence rich(String md) {
        String s = blocks(md);
        SpannableStringBuilder b = new SpannableStringBuilder();
        // inline: links and URLs first (their text must not be styled by accident), then code, then emphasis
        s = links(s);
        s = CODE.matcher(s).replaceAll("$1");
        s = STRIKE.matcher(s).replaceAll("$1");
        int at = 0;
        Matcher m = BOLD.matcher(s);
        while (m.find()) {
            italic(b, s.substring(at, m.start()));
            int start = b.length();
            italic(b, m.group(2));
            b.setSpan(new StyleSpan(Typeface.BOLD), start, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            at = m.end();
        }
        italic(b, s.substring(at));
        return trim(b);
    }

    /** One plain line (collapsed notification, status text). */
    static String line(String md) {
        return rich(md).toString().replaceAll("\\s+", " ").trim();
    }

    private static void italic(SpannableStringBuilder b, String s) {
        int at = 0;
        Matcher m = ITALIC.matcher(s);
        while (m.find()) {
            b.append(s, at, m.start());
            int start = b.length();
            b.append(m.group(2));
            b.setSpan(new StyleSpan(Typeface.ITALIC), start, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            at = m.end();
        }
        b.append(s.substring(at));
    }

    /** Line-level markdown: fences, headings, quotes, lists, tables, rules; blank runs collapse to one empty line. */
    private static String blocks(String md) {
        if (md == null)
            return "";
        StringBuilder out = new StringBuilder();
        boolean blank = false;
        for (String raw : md.replace("\r", "").split("\n", -1)) {
            String l = raw.trim();
            if (l.startsWith("```") || l.startsWith("~~~"))
                continue; // fence lines; the code inside stays as text
            if (l.matches("^([-*_]\\s*){3,}$") || l.matches("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?$"))
                continue; // horizontal rule / table separator
            while (l.startsWith(">"))
                l = l.substring(1).trim();
            l = l.replaceFirst("^#{1,6}\\s+", "");
            l = l.replaceFirst("^[-*+]\\s+\\[( |x|X)\\]\\s+", "\u2022 ");
            l = l.replaceFirst("^[-*+]\\s+", "\u2022 ");
            if (l.startsWith("|") && l.endsWith("|") && l.length() > 1) // table row: cells joined
                l = l.substring(1, l.length() - 1).trim().replaceAll("\\s*\\|\\s*", " \u00b7 ");
            if (l.isEmpty()) {
                if (!blank && out.length() > 0)
                    out.append('\n');
                blank = true;
                continue;
            }
            blank = false;
            out.append(l).append('\n');
        }
        return out.toString();
    }

    private static String links(String s) {
        Matcher m = LINK.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String text = m.group(1).trim();
            m.appendReplacement(sb, Matcher.quoteReplacement(text.isEmpty() ? shortUrl(m.group(2)) : text));
        }
        m.appendTail(sb);
        m = URL.matcher(sb.toString());
        StringBuffer sb2 = new StringBuffer();
        while (m.find())
            m.appendReplacement(sb2, Matcher.quoteReplacement(shortUrl(m.group())));
        m.appendTail(sb2);
        return sb2.toString();
    }

    /** https://www.site.com/a/very/long/path?x=1#y → site.com/a/… (the host alone when the path is long). */
    static String shortUrl(String url) {
        String u = url.replaceFirst("^https?://", "").replaceFirst("^www\\.", "");
        while (!u.isEmpty() && ".,;:!?'\"".indexOf(u.charAt(u.length() - 1)) >= 0)
            u = u.substring(0, u.length() - 1);
        int slash = u.indexOf('/');
        if (slash < 0)
            return u;
        String host = u.substring(0, slash), path = u.substring(slash).replaceFirst("[?#].*$", "");
        if (path.length() <= 1)
            return host;
        return path.length() <= 24 ? host + path : host + "/\u2026";
    }

    private static CharSequence trim(SpannableStringBuilder b) {
        int s = 0, e = b.length();
        while (s < e && Character.isWhitespace(b.charAt(s)))
            s++;
        while (e > s && Character.isWhitespace(b.charAt(e - 1)))
            e--;
        return b.subSequence(s, e);
    }
}
