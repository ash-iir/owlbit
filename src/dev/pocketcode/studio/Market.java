package dev.pocketcode.studio;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Open catalogs for the Plugins page:
 *  • Skills: the open skills.sh directory (Vercel) of SKILL.md files in public GitHub repos.
 *  • Plugins: Anthropic's open Claude Code plugin marketplace (anthropics/claude-plugins-official) — each plugin's
 *    skills, commands and remote MCP servers are installed; local (npx) servers can't run on the phone.
 *  • MCP servers: the official MCP Registry (registry.modelcontextprotocol.io), remote servers only.
 * Files are read through jsDelivr's GitHub CDN (no GitHub rate limit).
 */
final class Market {
    private Market() {}
    static File root;            // files/market (installed skill files live in files/market/skills)
    static File cache;           // cache/market
    static final ExecutorService IO = Executors.newFixedThreadPool(4);
    static final Handler UI = new Handler(Looper.getMainLooper());

    /** Plugins checked to contain something Owlbit can use (skills, commands, online MCP), with counts. */
    static JSONObject usable = new JSONObject();
    static void init(android.content.Context c) {
        try {
            int id = c.getResources().getIdentifier("plugins_usable", "raw", c.getPackageName());
            if (id != 0) try (InputStream in = c.getResources().openRawResource(id)) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[16384];
                for (int n; (n = in.read(b)) > 0; ) bo.write(b, 0, n);
                usable = new JSONObject(bo.toString("UTF-8")).optJSONObject("plugins");
                if (usable == null) usable = new JSONObject();
            }
        } catch (Exception ignored) {
        }
        root = new File(c.getFilesDir(), "market");
        cache = new File(c.getCacheDir(), "market");
        root.mkdirs();
        cache.mkdirs();
    }
    static File skillsDir() { return new File(root, "skills"); }

    // ------------------------------------------------------------------ http
    static byte[] get(String url, int timeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "Owlbit");
        c.setRequestProperty("Accept", "application/json, text/plain, */*");
        int code = c.getResponseCode();
        if (code >= 300 && code < 400) { // cross-host redirect
            String loc = c.getHeaderField("Location");
            c.disconnect();
            if (loc != null) return get(loc, timeoutMs);
        }
        if (code >= 400) throw new Exception("HTTP " + code);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            for (int n; (n = in.read(b)) > 0; ) bo.write(b, 0, n);
            return bo.toByteArray();
        }
    }
    /** GET as text, cached on disk for maxAgeMs (stale copy used when offline). */
    static String text(String url, long maxAgeMs) throws Exception {
        File f = new File(cache, Integer.toHexString(url.hashCode()) + ".txt");
        if (f.isFile() && System.currentTimeMillis() - f.lastModified() < maxAgeMs)
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        try {
            byte[] b = get(url, 15000);
            Files.write(f.toPath(), b);
            return new String(b, StandardCharsets.UTF_8);
        } catch (Exception e) {
            if (f.isFile()) return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            throw e;
        }
    }
    static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    // ------------------------------------------------------------------ images
    static final LruCache<String, Bitmap> MEM = new LruCache<>(80);
    /** Loads a logo into the view (memory + disk cache); keeps the placeholder on failure. */
    static void image(ImageView v, String url) {
        if (url == null || url.isEmpty()) return;
        v.setTag(url);
        Bitmap hit = MEM.get(url);
        if (hit != null) { v.setImageBitmap(hit); return; }
        IO.submit(() -> {
            try {
                File f = new File(cache, "img-" + Integer.toHexString(url.hashCode()));
                byte[] b = f.isFile() ? Files.readAllBytes(f.toPath()) : get(url, 12000);
                if (!f.isFile()) Files.write(f.toPath(), b);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(b, 0, b.length, o);
                int s = 1;
                while (o.outWidth / (s * 2) >= 128) s *= 2;
                o = new BitmapFactory.Options();
                o.inSampleSize = s;
                Bitmap bm = BitmapFactory.decodeByteArray(b, 0, b.length, o);
                if (bm == null) return;
                MEM.put(url, bm);
                UI.post(() -> { if (url.equals(v.getTag())) v.setImageBitmap(bm); });
            } catch (Exception ignored) {
            }
        });
    }
    static String avatar(String owner) { return "https://github.com/" + owner + ".png?size=96"; }
    static String favicon(String domain) { return "https://www.google.com/s2/favicons?domain=" + domain + "&sz=128"; }

    // ------------------------------------------------------------------ GitHub files via jsDelivr
    /** File paths of a repo at a ref ("" → main, then master). Returns {ref, paths...}. */
    static List<String> listing(String repo, String ref) throws Exception {
        List<String> refs = new ArrayList<>();
        if (ref != null && !ref.isEmpty()) refs.add(ref);
        refs.add("main");
        refs.add("master");
        Exception last = null;
        // GitHub's own tree first: jsDelivr's branch listings can be days old, so moved skills 404'd
        try {
            String r = ref != null && !ref.isEmpty() ? ref : "HEAD";
            JSONObject o = new JSONObject(text("https://api.github.com/repos/" + repo + "/git/trees/" + enc(r) + "?recursive=1",
                    3600_000L));
            JSONArray tree = o.getJSONArray("tree");
            List<String> out = new ArrayList<>();
            out.add(r);
            for (int i = 0; i < tree.length(); i++) {
                JSONObject t = tree.getJSONObject(i);
                if ("blob".equals(t.optString("type"))) out.add("/" + t.getString("path"));
            }
            if (!o.optBoolean("truncated") || out.size() > 1) return out;
        } catch (Exception e) {
            last = e;
        }
        for (String r : refs) {
            try {
                JSONObject o = new JSONObject(text("https://data.jsdelivr.com/v1/packages/gh/" + repo + "@" + r + "?structure=flat",
                        6 * 3600_000L));
                JSONArray files = o.getJSONArray("files");
                List<String> out = new ArrayList<>();
                out.add(r);
                for (int i = 0; i < files.length(); i++) out.add(files.getJSONObject(i).getString("name"));
                return out;
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new Exception("Not found") : last;
    }
    static String file(String repo, String ref, String path) throws Exception {
        if (path.startsWith("/")) path = path.substring(1);
        try {
            return text("https://raw.githubusercontent.com/" + repo + "/" + ref + "/" + path, 3600_000L);
        } catch (Exception e) {
            return text("https://cdn.jsdelivr.net/gh/" + repo + "@" + (ref.equals("HEAD") ? "main" : ref) + "/" + path, 6 * 3600_000L);
        }
    }
    /** YAML front matter fields (flat "key: value") of a SKILL.md / command file. */
    static Map<String, String> front(String md) {
        Map<String, String> m = new HashMap<>();
        if (!md.startsWith("---")) return m;
        int end = md.indexOf("\n---", 3);
        if (end < 0) return m;
        String key = null;
        for (String line : md.substring(3, end).split("\n")) {
            if (line.matches("^[A-Za-z_-]+:.*")) {
                int c = line.indexOf(':');
                key = line.substring(0, c).trim();
                String v = line.substring(c + 1).trim();
                if (v.equals("|") || v.equals(">") || v.equals(">-") || v.equals("|-")) v = "";
                m.put(key, v.replaceAll("^[\"']|[\"']$", ""));
            } else if (key != null && line.startsWith(" ")) {
                m.put(key, (m.get(key) + " " + line.trim()).trim());
            }
        }
        return m;
    }
    static String body(String md) {
        if (!md.startsWith("---")) return md;
        int end = md.indexOf("\n---", 3);
        return end < 0 ? md : md.substring(md.indexOf('\n', end + 1) + 1);
    }

    // ------------------------------------------------------------------ skills (skills.sh)
    static final class Skill {
        String id, source, skillId, name;
        long installs;
        String owner() { return source.contains("/") ? source.substring(0, source.indexOf('/')) : source; }
    }
    static List<Skill> searchSkills(String q) throws Exception {
        JSONObject o = new JSONObject(text("https://skills.sh/api/search?q=" + enc(q) + "&limit=200", 3600_000L));
        JSONArray a = o.optJSONArray("skills");
        List<Skill> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject x = a.getJSONObject(i);
            Skill s = new Skill();
            s.id = x.optString("id");
            s.source = x.optString("source");
            s.skillId = x.optString("skillId");
            s.name = x.optString("name", s.skillId);
            s.installs = x.optLong("installs");
            if (!s.source.isEmpty() && !s.skillId.isEmpty()) out.add(s);
        }
        return out;
    }
    static final String[] POPULAR = {"frontend", "react", "pdf", "test", "python", "design", "git", "docs", "api", "data"};
    /** The most-installed skills across common topics (the directory has no "top" endpoint). */
    static List<Skill> popularSkills() throws Exception {
        List<Future<List<Skill>>> fs = new ArrayList<>();
        for (String q : POPULAR) fs.add(IO.submit(() -> searchSkills(q)));
        Map<String, Skill> all = new LinkedHashMap<>();
        for (Future<List<Skill>> f : fs) {
            try { for (Skill s : f.get()) all.put(s.id, s); } catch (Exception ignored) {}
        }
        List<Skill> out = new ArrayList<>(all.values());
        Collections.sort(out, (x, y) -> Long.compare(y.installs, x.installs));
        return out.size() > 60 ? out.subList(0, 60) : out;
    }
    /** One page (200) of the whole skills.sh directory, most installed first; empty past the end. */
    static List<Skill> topSkills(int page) throws Exception {
        JSONObject o = new JSONObject(text("https://skills.sh/api/skills/all-time/" + page, 3600_000L));
        JSONArray a = o.optJSONArray("skills");
        List<Skill> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject x = a.getJSONObject(i);
            Skill s = new Skill();
            s.source = x.optString("source");
            s.skillId = x.optString("skillId");
            s.id = s.source + "/" + s.skillId;
            s.name = x.optString("name", s.skillId);
            s.installs = x.optLong("installs");
            if (!s.source.isEmpty() && !s.skillId.isEmpty()) out.add(s);
        }
        return out;
    }
    /** Path of a skill's SKILL.md in its repo: {ref, path}. */
    static String[] skillPath(Skill s) throws Exception {
        List<String> l = listing(s.source, "");
        String best = null;
        String want = "/" + s.skillId.toLowerCase(Locale.ROOT) + "/skill.md";
        for (int i = 1; i < l.size(); i++) {
            String p = l.get(i);
            String low = p.toLowerCase(Locale.ROOT);
            if (low.endsWith(want) && (best == null || p.length() < best.length())) best = p;
        }
        if (best == null)
            for (int i = 1; i < l.size(); i++) // a repo whose root is the skill
                if (l.get(i).equalsIgnoreCase("/SKILL.md")) best = l.get(i);
        if (best == null) throw new Exception("SKILL.md not found in " + s.source);
        return new String[] {l.get(0), best};
    }

    // ------------------------------------------------------------------ plugins (Claude Code marketplace)
    static final String MARKET_REPO = "anthropics/claude-plugins-official";
    static final class Plugin {
        String name, desc, category, author, homepage, repo, ref, path, includes = "";
        String logo() {
            if (path.startsWith("external_plugins/") && repo.equals(MARKET_REPO)) return favicon(name.replaceAll("-.*", "") + ".com");
            return avatar(repo.substring(0, repo.indexOf('/')));
        }
    }
    static List<Plugin> plugins() throws Exception {
        JSONObject o = new JSONObject(text("https://cdn.jsdelivr.net/gh/" + MARKET_REPO + "@main/.claude-plugin/marketplace.json",
                12 * 3600_000L));
        JSONArray a = o.getJSONArray("plugins");
        List<Plugin> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.getJSONObject(i);
            Plugin p = new Plugin();
            p.name = x.optString("name");
            p.desc = x.optString("description");
            p.category = x.optString("category", "");
            JSONObject au = x.optJSONObject("author");
            p.author = au == null ? "" : au.optString("name");
            p.homepage = x.optString("homepage", "");
            Object src = x.opt("source");
            p.ref = "";
            if (src instanceof String) {
                p.repo = MARKET_REPO;
                p.ref = "main";
                p.path = ((String) src).replaceFirst("^\\./", "");
            } else if (src instanceof JSONObject) {
                JSONObject so = (JSONObject) src;
                String url = so.optString("url", so.optString("repo", ""));
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("github\\.com[/:]([^/]+/[^/.]+)").matcher(url);
                if (m.find()) p.repo = m.group(1);
                else if (url.matches("^[^/]+/[^/]+$")) p.repo = url;
                else continue; // not on GitHub
                p.ref = so.optString("sha", so.optString("ref", ""));
                p.path = so.optString("path", "").replaceFirst("^\\./", "").replaceAll("/$", "");
            } else continue;
            if (p.author.isEmpty()) p.author = p.repo.substring(0, p.repo.indexOf('/'));
            JSONObject u = usable.optJSONObject(p.name);
            if (usable.length() > 0 && u == null) continue; // nothing in it runs on a phone
            if (u != null) {
                List<String> parts = new ArrayList<>();
                int sk = u.optInt("skills"), cm = u.optInt("commands"), mc = u.optInt("mcp");
                if (sk > 0) parts.add(sk + (sk == 1 ? " skill" : " skills"));
                if (cm > 0) parts.add(cm + (cm == 1 ? " command" : " commands"));
                if (mc > 0) parts.add(mc + (mc == 1 ? " MCP server" : " MCP servers"));
                p.includes = String.join(" · ", parts);
            }
            out.add(p);
        }
        return out;
    }
    /** What a plugin brings: skills (SKILL.md), commands (*.md) and remote MCP servers. */
    static final class Contents {
        String ref;
        List<String> skills = new ArrayList<>(), commands = new ArrayList<>();
        JSONObject remote = new JSONObject();
        /** Servers the plugin runs as a command (npx, uvx, node…): they run in the agent's developer workspace. */
        JSONObject local = new JSONObject();
        int localServers;
    }
    static Contents contents(Plugin p) throws Exception {
        Contents c = new Contents();
        List<String> l = listing(p.repo, p.ref);
        c.ref = l.get(0);
        String base = p.path.isEmpty() ? "/" : "/" + p.path + "/";
        String mcpFile = null, pluginJson = null;
        for (int i = 1; i < l.size(); i++) {
            String f = l.get(i);
            if (!f.startsWith(base)) continue;
            String rel = f.substring(base.length());
            if (rel.matches("(?i)skills/[^/]+/SKILL\\.md")) c.skills.add(f);
            else if (rel.matches("(?i)commands/[^/]+\\.md")) c.commands.add(f);
            else if (rel.equals(".mcp.json")) mcpFile = f;
            else if (rel.equals(".claude-plugin/plugin.json")) pluginJson = f;
        }
        JSONObject servers = new JSONObject();
        if (mcpFile != null) {
            JSONObject m = new JSONObject(file(p.repo, c.ref, mcpFile));
            servers = m.optJSONObject("mcpServers") != null ? m.optJSONObject("mcpServers") : m;
        }
        if (pluginJson != null) {
            try {
                JSONObject pj = new JSONObject(file(p.repo, c.ref, pluginJson));
                JSONObject inline = pj.optJSONObject("mcpServers");
                if (inline != null) for (java.util.Iterator<String> it = inline.keys(); it.hasNext(); ) {
                    String k = it.next();
                    servers.put(k, inline.get(k));
                }
            } catch (Exception ignored) {
            }
        }
        for (java.util.Iterator<String> it = servers.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONObject s = servers.optJSONObject(k);
            if (s == null) continue;
            if (!s.optString("url").isEmpty()) c.remote.put(k, s);
            else if (!s.optString("command").isEmpty()) { c.local.put(k, s); c.localServers++; }
        }
        return c;
    }

    // ------------------------------------------------------------------ MCP Registry
    static final class Server {
        String id, title, desc, url, icon, website, tokenHeader = "", tokenTemplate = "";
        /** For a package-only server: the command that runs it in the developer workspace (npx -y …, uvx …). */
        String command = "";
        /** Environment variables it needs (set in Settings › Environments). */
        List<String> needs = new ArrayList<>();
    }
    static List<Server> registry(String q) throws Exception { return registry(q, null, new String[1]); }
    /** A registry server shipped as an npm or PyPI package with stdio transport, or null. */
    static Server packaged(JSONObject v) {
        JSONArray pk = v.optJSONArray("packages");
        for (int i = 0; pk != null && i < pk.length(); i++) {
            JSONObject p = pk.optJSONObject(i);
            if (p == null) continue;
            JSONObject tr = p.optJSONObject("transport");
            if (tr != null && !"stdio".equals(tr.optString("type", "stdio"))) continue;
            String type = p.optString("registryType", p.optString("registry_type", "")), idf = p.optString("identifier"),
                   ver = p.optString("version", "");
            if (idf.isEmpty() || !idf.matches("[@A-Za-z0-9_./-]+") || !ver.matches("[A-Za-z0-9_.+-]*")) continue;
            String cmd;
            if ("npm".equals(type)) cmd = "npx -y " + idf + (ver.isEmpty() ? "" : "@" + ver);
            else if ("pypi".equals(type)) cmd = "uvx " + idf + (ver.isEmpty() ? "" : "==" + ver);
            else continue;
            JSONArray pa = p.optJSONArray("packageArguments");
            boolean unsupported = false;
            for (int k = 0; pa != null && k < pa.length(); k++) {
                JSONObject x = pa.optJSONObject(k);
                if (x == null) continue;
                if (x.optBoolean("isRequired", false) && x.optString("value", x.optString("default", "")).isEmpty()) unsupported = true;
                else if (!x.optString("value", "").isEmpty())
                    cmd += " " + ("named".equals(x.optString("type")) ? x.optString("name") + " " : "") + Policy.quote(x.optString("value"));
            }
            if (unsupported) continue;
            Server s = new Server();
            s.id = v.optString("name");
            s.title = v.optString("title", "");
            if (s.title.isEmpty()) {
                String n = s.id.substring(s.id.lastIndexOf('/') + 1).replace('-', ' ');
                s.title = n.isEmpty() ? s.id : Character.toUpperCase(n.charAt(0)) + n.substring(1);
            }
            s.desc = v.optString("description");
            s.url = "";
            s.command = cmd;
            s.website = v.optString("websiteUrl", "");
            JSONArray ev = p.optJSONArray("environmentVariables");
            for (int k = 0; ev != null && k < ev.length(); k++) {
                JSONObject x = ev.optJSONObject(k);
                if (x != null && x.optBoolean("isRequired", false)) s.needs.add(x.optString("name"));
            }
            JSONArray icons = v.optJSONArray("icons");
            if (icons != null && icons.length() > 0) s.icon = icons.optJSONObject(0).optString("src");
            else try { s.icon = favicon(new URL(s.website).getHost()); } catch (Exception ignored) { s.icon = ""; }
            return s;
        }
        return null;
    }
    /** One page of the registry after {@code cursor}; next[0] gets the following cursor (null at the end). */
    static List<Server> registry(String q, String cursor, String[] next) throws Exception {
        String url = "https://registry.modelcontextprotocol.io/v0/servers?limit=100&version=latest"
                + (q == null || q.isEmpty() ? "" : "&search=" + enc(q))
                + (cursor == null || cursor.isEmpty() ? "" : "&cursor=" + enc(cursor));
        JSONObject o = new JSONObject(text(url, 3 * 3600_000L));
        JSONObject meta = o.optJSONObject("metadata");
        next[0] = meta == null ? null : meta.optString("nextCursor", null);
        if (next[0] != null && next[0].isEmpty()) next[0] = null;
        JSONArray a = o.optJSONArray("servers");
        List<Server> out = new ArrayList<>();
        java.util.Set<String> seenUrl = new java.util.HashSet<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject v = a.getJSONObject(i).optJSONObject("server");
            if (v == null) continue;
            JSONArray rem = v.optJSONArray("remotes");
            if (rem == null || rem.length() == 0) { // package-only: runs as a command in the developer workspace
                Server s = packaged(v);
                if (s != null && seenUrl.add("pkg:" + s.command)) out.add(s);
                continue;
            }
            JSONObject r = null;
            for (int k = 0; k < rem.length(); k++) {
                JSONObject x = rem.getJSONObject(k);
                if ("streamable-http".equals(x.optString("type"))) { r = x; break; }
                if (r == null) r = x;
            }
            if (r == null || r.optString("url").contains("{")) continue; // URL needs values we don't have
            Server s = new Server();
            s.id = v.optString("name");
            s.title = v.optString("title", "");
            if (s.title.isEmpty()) {
                String n = s.id.substring(s.id.lastIndexOf('/') + 1).replace('-', ' ');
                s.title = n.isEmpty() ? s.id : Character.toUpperCase(n.charAt(0)) + n.substring(1);
            }
            s.desc = v.optString("description");
            s.url = r.optString("url");
            s.website = v.optString("websiteUrl", "");
            JSONArray icons = v.optJSONArray("icons");
            if (icons != null && icons.length() > 0) s.icon = icons.getJSONObject(0).optString("src");
            else {
                try { s.icon = favicon(new URL(s.website.isEmpty() ? s.url : s.website).getHost()); } catch (Exception ignored) {}
            }
            JSONArray h = r.optJSONArray("headers");
            for (int k = 0; h != null && k < h.length(); k++) {
                JSONObject x = h.getJSONObject(k);
                if (x.optBoolean("isRequired", false) || x.optBoolean("isSecret", false)) {
                    s.tokenHeader = x.optString("name");
                    s.tokenTemplate = x.optString("value", "");
                    break;
                }
            }
            if (seenUrl.add(s.url)) out.add(s);
        }
        return out;
    }
}
