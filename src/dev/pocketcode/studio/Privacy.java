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
    private static volatile Set<String> names = Collections.emptySet();
    private static volatile boolean loaded, fetching;

    private Privacy() {
    }

    /** True when OpenCode says this model's data may be used for training. */
    static boolean trains(Catalog.Model m) {
        return m != null && m.provider.id.equals("opencode") && names.contains(key(m.name));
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
                names = read(f);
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
                        Set<String> got = parse(get(src));
                        if (got.isEmpty())
                            continue;
                        File tmp = new File(f.getPath() + ".tmp");
                        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8")) {
                            for (String n : got)
                                w.write(n + "\n");
                        }
                        if (tmp.renameTo(f))
                            names = got;
                        break;
                    } catch (Exception ignored) {
                    }
                }
            } finally {
                fetching = false;
            }
        }, "owl-privacy").start();
    }

    private static Set<String> read(File f) throws IOException {
        Set<String> s = new HashSet<>();
        if (!f.isFile())
            return s;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            for (String l; (l = r.readLine()) != null;)
                if (!l.trim().isEmpty())
                    s.add(l.trim());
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
    static Set<String> parse(String doc) {
        String t = doc;
        if (t.contains("<li")) { // HTML page: one item per line, tags removed
            t = t.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ")
                    .replaceAll("(?i)<li[^>]*>", "\n- ")
                    .replaceAll("(?i)</li>|<br\\s*/?>|</p>|</h\\d>", "\n")
                    .replaceAll("<[^>]+>", "")
                    .replace("&amp;", "&").replace("&#39;", "'").replace("&rsquo;", "'").replace("&nbsp;", " ")
                    .replace("&quot;", "\"");
        }
        Set<String> out = new HashSet<>();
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
                    out.add(key(name));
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
