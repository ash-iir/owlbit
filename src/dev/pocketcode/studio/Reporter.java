package dev.pocketcode.studio;

import android.content.Context;
import android.os.Build;
import java.io.*;
import java.util.*;
import java.util.regex.*;

/**
 * "Report" under a failed request: opens GitHub's new-issue page for Owlbit in the app's own browser (the user signs
 * in to GitHub once; the WebView keeps the cookies), fills the title and the log, and submits it by itself.
 */
final class Reporter {
    static final String REPO = "ash-iir/owlbit";

    static String title(String error) {
        String first = error == null ? "" : error.trim().split("\n", 2)[0];
        first = first.replaceAll("\\s*(Mon|Tue|Wed|Thu|Fri|Sat|Sun) \\d{4}-\\d{2}-\\d{2}.*$", "").trim();
        if (first.length() > 90) first = first.substring(0, 90) + "…";
        return "Error: " + (first.isEmpty() ? "request stopped" : first);
    }

    static String url(String error) {
        try {
            return "https://github.com/" + REPO + "/issues/new?title=" + java.net.URLEncoder.encode(title(error), "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return "https://github.com/" + REPO + "/issues/new";
        }
    }

    /** The new-issue link with title and body in it, for Chrome (where passkeys work); GitHub takes about 8 KB. */
    static String prefilled(String title, String body) {
        try {
            String b = body;
            for (;;) {
                String u = "https://github.com/" + REPO + "/issues/new?title=" + java.net.URLEncoder.encode(title, "UTF-8")
                        + "&body=" + java.net.URLEncoder.encode(b, "UTF-8");
                if (u.length() <= 7500 || b.length() < 200) return u;
                b = b.substring(0, (int) (b.length() * 0.8)) + "\n…(cut)\n```\n";
            }
        } catch (UnsupportedEncodingException e) {
            return url(title);
        }
    }

    /** The issue text: what failed, the app and phone, and the last engine and app log lines, secrets removed. */
    static String body(Context c, String error, String model) {
        return body(c, error, model, "", true, true, true);
    }

    /** What the user chose to share: the endpoint URL, the model ID, the phone details and the logs. */
    static String body(Context c, String error, String model, String endpoint, boolean device, boolean logs,
            boolean showModel) {
        StringBuilder b = new StringBuilder();
        b.append("Reported from inside Owlbit.\n\n### Error\n```\n").append(error == null ? "" : error.trim()).append("\n```\n\n");
        b.append("### App\n");
        b.append("- Owlbit: ").append(version(c)).append('\n');
        b.append("- Model: ").append(!showModel ? "(not shared)" : model == null ? "?" : model).append('\n');
        if (endpoint != null && !endpoint.isEmpty()) b.append("- Endpoint: ").append(endpoint).append('\n');
        if (device) {
            b.append("- Phone: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    .append(", Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
            b.append("- ABI: ").append(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?").append('\n');
        } else
            b.append("- Phone: (not shared)\n");
        b.append('\n');
        if (!logs) {
            String s = redact(b.toString()) + "Logs: (not shared)\n";
            if (!showModel && model != null && !model.isEmpty()) s = s.replace(model, "[model]");
            return s;
        }
        File log = new File(c.getFilesDir(), "home/.local/share/opencode/log/opencode.log");
        List<String> engine = tail(log, 4000);
        List<String> errors = new ArrayList<>();
        for (String l : engine) {
            if (l.contains("process daemon unavailable")) continue; // harmless, floods the log
            if (l.contains("level=ERROR") || l.startsWith("ERROR") || l.contains("UnexpectedStatus")
                    || (l.contains("level=WARN") && l.contains("error=")) || l.contains("HTTP 4") || l.contains("HTTP 5"))
                errors.add(l);
        }
        // newest first, each distinct error once (the same failure repeats dozens of times)
        LinkedHashMap<String, String> seen = new LinkedHashMap<>();
        for (int i = errors.size() - 1; i >= 0 && seen.size() < 15; i--) {
            String l = errors.get(i);
            String key = l.replaceAll("timestamp=\\S+|run=\\S+|\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z", "").trim();
            key = key.substring(0, Math.min(160, key.length()));
            if (!seen.containsKey(key)) seen.put(key, l);
        }
        errors = new ArrayList<>(seen.values());
        b.append("### Engine errors\n```\n").append(clip(String.join("\n", errors), 12000)).append("\n```\n\n");
        List<String> last = engine.subList(Math.max(0, engine.size() - 120), engine.size());
        b.append("<details><summary>Engine log (last lines)</summary>\n\n```\n").append(clip(String.join("\n", last), 20000))
                .append("\n```\n</details>\n\n");
        b.append("<details><summary>App log</summary>\n\n```\n").append(clip(logcat(), 15000)).append("\n```\n</details>\n");
        String s = redact(b.toString());
        if (!showModel && model != null && model.contains("/")) {
            s = s.replace(model, "[model]");
            s = s.replace(model.substring(model.indexOf('/') + 1), "[model]");
        }
        if (!device) s = s.replace(Build.MODEL, "[phone]");
        return s.length() > 60000 ? s.substring(0, 60000) + "\n…(cut)" : s;
    }

    static String version(Context c) {
        try {
            android.content.pm.PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return p.versionName + " (" + (Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode) + ")";
        } catch (Exception e) {
            return "?";
        }
    }

    static List<String> tail(File f, int max) {
        ArrayDeque<String> q = new ArrayDeque<>();
        if (!f.isFile()) return new ArrayList<>(q);
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length(), from = Math.max(0, len - 600_000);
            r.seek(from);
            byte[] buf = new byte[(int) (len - from)];
            r.readFully(buf);
            for (String l : new String(buf, "UTF-8").split("\n")) {
                q.add(l.length() > 400 ? l.substring(0, 400) + "…" : l);
                if (q.size() > max) q.poll();
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>(q);
    }

    static String logcat() {
        try {
            Process p = new ProcessBuilder("logcat", "-d", "-t", "200", "--pid", String.valueOf(android.os.Process.myPid()))
                    .redirectErrorStream(true).start();
            StringBuilder s = new StringBuilder();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"))) {
                for (String l; (l = in.readLine()) != null;) s.append(l).append('\n');
            }
            p.waitFor();
            return s.toString().trim();
        } catch (Exception e) {
            return "(no app log: " + e.getMessage() + ")";
        }
    }

    static String clip(String s, int max) {
        s = s.replace("```", "'''");
        return s.length() <= max ? s : "…" + s.substring(s.length() - max);
    }

    private static final Pattern[] SECRETS = {
            Pattern.compile("(?i)(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{20,}"),
            Pattern.compile("\\b(sk|pk|rk)-[A-Za-z0-9_-]{12,}"),
            Pattern.compile("\\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}"),
            Pattern.compile("\\bgithub_pat_[A-Za-z0-9_]{20,}"),
            Pattern.compile("\\bAIza[0-9A-Za-z_-]{20,}"),
            Pattern.compile("\\bxox[abposr]-[A-Za-z0-9-]{10,}"),
            Pattern.compile("(?i)(\"?(?:api[_-]?key|apikey|key|token|secret|password|passwd|authorization|cookie)\"?\\s*[:=]\\s*\"?)[^\"\\s,}&]{4,}"),
            Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
    };

    static String redact(String s) {
        for (int i = 0; i < SECRETS.length; i++) {
            Matcher m = SECRETS[i].matcher(s);
            StringBuffer out = new StringBuffer();
            while (m.find()) {
                String rep = i == 6 ? m.group(1) + "[hidden]" : i == 0 ? m.group(1) + " [hidden]" : "[hidden]";
                m.appendReplacement(out, Matcher.quoteReplacement(rep));
            }
            m.appendTail(out);
            s = out.toString();
        }
        return s;
    }

    /**
     * Runs on every page of the report browser. On the new-issue page it fills the title and the body the way a
     * person typing would (React reads the native setter plus an input event), then presses Create.
     */
    static String fillScript(String title, String body) {
        return "(function(){if(window.__owlReport)return;window.__owlReport=1;var T=" + org.json.JSONObject.quote(title)
                + ",B=" + org.json.JSONObject.quote(body) + ",n=0;"
                + "function set(el,v){var p=el.tagName=='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;"
                + "Object.getOwnPropertyDescriptor(p,'value').set.call(el,v);el.dispatchEvent(new Event('input',{bubbles:true}));"
                + "el.dispatchEvent(new Event('change',{bubbles:true}));}"
                + "function go(){n++;if(n>60)return;"
                + "var t=document.querySelector('input[aria-label=\"Add a title\"],input#issue_title,input[name=\"issue[title]\"],input[placeholder=\"Title\"]');"
                + "var b=document.querySelector('textarea[aria-label=\"Markdown value\"],textarea#issue_body,textarea[name=\"issue[body]\"],textarea[placeholder*=\"description\" i],main textarea');"
                + "if(!t||!b){setTimeout(go,500);return;}"
                + "if(!t.value)set(t,T);set(b,B);"
                + "setTimeout(function(){var bs=[].slice.call(document.querySelectorAll('button'));"
                + "var c=bs.filter(function(x){var s=(x.innerText||'').trim();return /^(Create|Submit new issue)$/.test(s)&&!x.disabled;})[0];"
                + "if(c)c.click();else{window.__owlReport=0;setTimeout(go,700);}},900);}"
                + "go();})();";
    }
}
