package dev.pocketcode.studio;

import android.content.Context;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Which OpenCode models may use the user's data for training. Nothing is hardcoded: the list is read from OpenCode's
 * own published model docs (Privacy and Free models sections) and cached, so new or changed models are labelled
 * automatically. A model is flagged when its entry has a sentence saying data is used to improve the model or for
 * training (or to improve the provider's products) and that sentence does not negate it.
 */
final class Privacy {
    private static final String[] SOURCES = {
        "https://raw.githubusercontent.com/anomalyco/opencode/dev/services/site/src/docs/content/console/models.mdx",
        "https://opencode.ai/docs/console/models",
    };
    private static final long MAX_AGE = 6 * 3600_000L;
    private static final Pattern YES = Pattern.compile(
            "(?i)(improve (the|this) model|used (for|in) (model )?training|for training|to train|improve \\S+ products)");
    private static final Pattern NO = Pattern.compile("(?i)(not used|does not use|do not use|never used|won.t be used)");
    private static volatile Map<String, String> notes = Collections.emptyMap();
    private static volatile boolean loaded, fetching;

    private Privacy() {
    }

    /** True when OpenCode says this model's data may be used for training. */
    static boolean trains(Catalog.Model m) {
        return m != null && m.provider.id.equals("opencode") && notes.containsKey(key(m.name));
    }

    /** OpenCode's own sentence about this model's data, for the label's details. */
    static String note(Catalog.Model m) {
        String n = m == null ? null : notes.get(key(m.name));
        return n == null || n.isEmpty() ? label() + "." : n;
    }

    /** Shows OpenCode's sentence for this model (tap on the label). */
    static void show(Ui ui, Catalog.Model m) {
        ui.alert(label(), m.name + "\n\n\u201c" + note(m) + "\u201d\n\nFrom OpenCode's model privacy notes, checked every few hours.");
    }

    static String label() {
        return "Data may be used for training";
    }

    /** Loads the cached list once and refreshes it in the background when it is older than a few hours. */
    static void init(Context c) {
        File f = new File(c.getFilesDir(), "privacy.list");
        if (!loaded) {
            loaded = true;
            try {
                notes = read(f);
            } catch (Exception ignored) {
            }
        }
        if (fetching || (f.isFile() && System.currentTimeMillis() - f.lastModified() < MAX_AGE))
            return;
        fetching = true;
        new Thread(() -> {
            try {
                for (String src : SOURCES) {
                    try {
                        Map<String, String> got = parse(get(src));
                        if (got.isEmpty())
                            continue;
                        File tmp = new File(f.getPath() + ".tmp");
                        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8")) {
                            for (Map.Entry<String, String> e : got.entrySet())
                                w.write(e.getKey() + "\t" + e.getValue().replace('\t', ' ') + "\n");
                        }
                        if (tmp.renameTo(f))
                            notes = got;
                        break;
                    } catch (Exception ignored) {
                    }
                }
            } finally {
                fetching = false;
            }
        }, "owl-privacy").start();
    }

    private static Map<String, String> read(File f) throws IOException {
        Map<String, String> s = new HashMap<>();
        if (!f.isFile())
            return s;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            for (String l; (l = r.readLine()) != null;)
                if (!l.trim().isEmpty()) {
                    int t = l.indexOf('\t');
                    s.put((t < 0 ? l : l.substring(0, t)).trim(), t < 0 ? "" : l.substring(t + 1).trim());
                }
        }
        return s;
    }

    private static String get(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "Owlbit");
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0;)
                b.write(buf, 0, n);
            return b.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    /** Reads list items ("Name: text" or "Name is ... text") from the docs (Markdown or HTML). */
    static Map<String, String> parse(String doc) {
        String t = doc;
        if (t.contains("<li")) { // HTML page: one item per line, tags removed
            t = t.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ")
                    .replaceAll("(?i)<li[^>]*>", "\n- ")
                    .replaceAll("(?i)</li>|<br\\s*/?>|</p>|</h\\d>", "\n")
                    .replaceAll("<[^>]+>", "")
                    .replace("&amp;", "&").replace("&#39;", "'").replace("&rsquo;", "'").replace("&nbsp;", " ")
                    .replace("&quot;", "\"");
        }
        Map<String, String> out = new HashMap<>();
        for (String line : t.split("\n")) {
            line = line.trim();
            if (!line.startsWith("- ") && !line.startsWith("* "))
                continue;
            line = line.substring(2).replaceAll("\\[([^\\]]*)\\]\\([^)]*\\)", "$1").trim();
            String name, text;
            int colon = line.indexOf(": ");
            int is = line.indexOf(" is ");
            if (colon > 0 && (is < 0 || colon < is)) {
                name = line.substring(0, colon);
                text = line.substring(colon + 2);
            } else if (is > 0) {
                name = line.substring(0, is);
                text = line.substring(is + 4);
            } else
                continue;
            name = name.replaceAll("\\s*\\([^)]*\\)\\s*$", "").trim();
            if (name.isEmpty() || name.length() > 60)
                continue;
            for (String sentence : text.split("(?<=[.;])\\s+")) {
                if (YES.matcher(sentence).find() && !NO.matcher(sentence).find()) {
                    if (!out.containsKey(key(name)))
                        out.put(key(name), sentence.trim());
                    break;
                }
            }
        }
        return out;
    }

    private static String key(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }
}
