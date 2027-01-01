package dev.pocketcode.studio;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.util.*;
import org.json.*;

/** Plugins page: Marketplace | Installed (MCP Servers, Rules, Skills, Custom Agents). */
final class PluginsScreen {
    final MainActivity a;
    private LinearLayout body;
    private int tab = 0;
    private final Set<String> open = new HashSet<>(Arrays.asList("mcp"));

    /** Curated remote MCP servers, all checked to answer MCP initialize (2026-12-30). */
    static final class Plug {
        final String id, url, name, logo, maker, desc, about, auth, tokenHint, tokenUrl;
        String header = "Authorization", template = "Bearer {token}", icon = "";
        /** Package servers (npm/PyPI) run as this command in the developer workspace instead of a URL. */
        String command = "";
        List<String> needs = new ArrayList<>();
        Plug(String id, String url, String name, String logo, String maker, String desc, String about, String auth,
                String tokenHint, String tokenUrl) {
            this.id = id; this.url = url; this.name = name; this.logo = logo; this.maker = maker; this.desc = desc;
            this.about = about; this.auth = auth; this.tokenHint = tokenHint; this.tokenUrl = tokenUrl;
        }
    }
    static final Plug[] MARKET = {
        new Plug("context7", "https://mcp.context7.com/mcp", "Context7", "context7_com", "Upstash",
                "Current docs for any library", "Pulls up-to-date, version-specific documentation and code examples for "
                + "libraries and frameworks, so the agent doesn't rely on stale training data.", "optional",
                "Context7 API key (optional, higher limits)", "https://context7.com/dashboard"),
        new Plug("deepwiki", "https://mcp.deepwiki.com/mcp", "DeepWiki", "deepwiki_com", "Cognition",
                "Ask about any public GitHub repo", "Reads the generated wiki of a public GitHub repository and answers "
                + "questions about its structure and code.", "none", "", ""),
        new Plug("github", "https://api.githubcopilot.com/mcp/", "GitHub", "github_com", "GitHub",
                "Issues, pull requests, code search", "Lets the agent read and manage your repositories, issues and pull "
                + "requests and search code on GitHub.", "required", "GitHub personal access token",
                "https://github.com/settings/personal-access-tokens"),
        new Plug("jina", "https://mcp.jina.ai/v1", "Jina AI", "jina_ai", "Jina AI",
                "Read web pages as clean text", "Turns any URL into clean Markdown and searches the web, arXiv and images. "
                + "Reading works without a key; search needs one.", "optional", "Jina API key (optional, for search)",
                "https://jina.ai/api-dashboard"),
        new Plug("exa", "https://mcp.exa.ai/mcp", "Exa", "exa_ai", "Exa Labs",
                "Web and code search for agents", "Searches the web and code examples with results made for agents.",
                "none", "", ""),
        new Plug("huggingface", "https://huggingface.co/mcp", "Hugging Face", "huggingface_co", "Hugging Face",
                "Models, datasets, Spaces, papers", "Searches the Hugging Face Hub for models, datasets, Spaces and "
                + "papers. Add a token to use your own account.", "optional", "Hugging Face token (optional)",
                "https://huggingface.co/settings/tokens"),
        new Plug("cloudflare-docs", "https://docs.mcp.cloudflare.com/mcp", "Cloudflare Docs", "cloudflare_com",
                "Cloudflare", "Cloudflare developer docs", "Searches Cloudflare's developer documentation (Workers, "
                + "Pages, R2, D1 and more).", "none", "", ""),
        new Plug("microsoft-learn", "https://learn.microsoft.com/api/mcp", "Microsoft Learn", "learn_microsoft_com",
                "Microsoft", "Microsoft and Azure docs", "Searches official Microsoft Learn documentation and code "
                + "samples (.NET, Azure, Windows, TypeScript…).", "none", "", ""),
        new Plug("aws-knowledge", "https://knowledge-mcp.global.api.aws", "AWS Knowledge", "aws_amazon_com",
                "Amazon Web Services", "AWS docs and guidance", "Searches AWS documentation, best practices and "
                + "regional availability.", "none", "", ""),
        new Plug("gitmcp", "https://gitmcp.io/docs", "GitMCP", "gitmcp_io", "GitMCP",
                "Docs from any GitHub project", "Fetches documentation and code from any GitHub project on demand.",
                "none", "", ""),
    };
    static Plug plug(String id) {
        for (Plug p : MARKET) if (p.id.equals(id)) return p;
        JSONObject e = mcp().optJSONObject(id);
        if (e == null || !e.has("title")) return null;
        Plug p = saved(id, e);
        if ("local".equals(e.optString("type"))) p.command = e.optString("command");
        return p;
    }
    /** A server added from the registry or a plugin, described by what was saved with it. */
    static Plug saved(String id, JSONObject e) {
        String th = e.optString("tokenHeader", "");
        Plug p = new Plug(id, e.optString("url"), e.optString("title", id), null, e.optString("maker", ""),
                e.optString("desc", e.optString("url")), e.optString("desc", ""), th.isEmpty() ? "none" : "required",
                th.isEmpty() ? "" : th + " value", e.optString("website", ""));
        if (!th.isEmpty()) p.header = th;
        String tpl = e.optString("tokenTemplate", "");
        p.template = tpl.isEmpty() ? (th.equalsIgnoreCase("Authorization") ? "Bearer {token}" : "{token}") : tpl;
        p.icon = e.optString("icon", "");
        return p;
    }
    static Plug fromRegistry(Market.Server v) {
        Plug p = new Plug(v.id.replaceAll("[^A-Za-z0-9_.-]+", "-"), v.url, v.title, null, v.id, v.desc, v.desc,
                v.tokenHeader.isEmpty() ? "none" : "required", v.tokenHeader.isEmpty() ? "" : v.tokenHeader + " value",
                v.website);
        if (!v.tokenHeader.isEmpty()) p.header = v.tokenHeader;
        p.template = v.tokenTemplate.isEmpty() ? (v.tokenHeader.equalsIgnoreCase("Authorization") ? "Bearer {token}" : "{token}")
                : v.tokenTemplate.replaceAll("\\{[^}]*\\}", "{token}").replaceAll("\\$\\{[^}]*\\}", "{token}");
        p.icon = v.icon == null ? "" : v.icon;
        p.command = v.command == null ? "" : v.command;
        p.needs = v.needs;
        return p;
    }
    /** The saved entry for a marketplace server: a URL, or a command that runs in the developer workspace. */
    static JSONObject entryFor(Plug m) throws JSONException {
        if (m.command.isEmpty())
            return new JSONObject().put("type", "remote").put("url", m.url).put("enabled", true);
        JSONObject e = new JSONObject().put("type", "local").put("command", m.command).put("enabled", true);
        return e;
    }

    PluginsScreen(MainActivity a) {
        this.a = a;
    }

    // ------------------------------------------------------------- prefs
    static JSONObject mcp() {
        try {
            JSONObject o = new JSONObject(Prefs.str(Prefs.MCP, "{}"));
            // servers that went away or now need sign-in (2026-12): Fetch, Semgrep
            boolean changed = false;
            for (String dead : new String[] {"fetch", "semgrep"}) {
                JSONObject e = o.optJSONObject(dead);
                if (e != null && e.optString("url").matches(".*(remote\\.mcpservers\\.org/fetch|mcp\\.semgrep\\.ai).*")) {
                    o.remove(dead);
                    changed = true;
                }
            }
            if (changed) saveMcp(o);
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }
    static void saveMcp(JSONObject o) {
        Prefs.put(Prefs.MCP, o.toString());
    }
    static JSONArray skills() {
        try {
            return new JSONArray(Prefs.str(Prefs.SKILLS, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }
    static void saveSkills(JSONArray s) {
        Prefs.put(Prefs.SKILLS, s.toString());
    }

    // ------------------------------------------------------------- page
    void show() {
        Ui.Page pg = a.page("Plugins", "Extend the agent with MCP servers, rules and skills.");
        LinearLayout segRow = a.row();
        segRow.addView(a.segmented(new String[] {"Plugins", "Skills", "MCP", "Installed"}, tab, i -> {
            tab = i;
            fill();
        }), a.lp(Ui.W, Ui.W));
        pg.content.addView(segRow);
        a.gap(pg.content, 20);
        body = a.col();
        pg.content.addView(body, a.lp(Ui.F, Ui.W));
        fill();
        pg.dialog.show();
    }
    private void fill() {
        body.removeAllViews();
        if (tab == 0)
            pluginsTab();
        else if (tab == 1)
            skillsTab();
        else if (tab == 2)
            marketplace();
        else
            installed();
    }

    // ------------------------------------------------------------- cards
    /** Rounded logo tile: bundled brand logo, the Owlbit mark for Co mode, or a letter. */
    View logo(String logoKey, String name, int size) {
        if ("co".equals(logoKey)) {
            View l = a.logo(size * 5 / 9);
            l.setBackground(a.bg(Ui.CONTROL, size / 4, Ui.LINE));
            return l;
        }
        if (logoKey != null && logoKey.startsWith("http")) {
            FrameLayout f = new FrameLayout(a);
            TextView t = a.label(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT), a.sp(size / 2.4f), Ui.TEXT);
            t.setTypeface(Ui.medium());
            t.setGravity(Gravity.CENTER);
            f.addView(t, new FrameLayout.LayoutParams(Ui.F, Ui.F));
            ImageView iv = new ImageView(a);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            f.addView(iv, new FrameLayout.LayoutParams(Ui.F, Ui.F));
            f.setBackground(a.bg(Ui.CONTROL, size / 4, Ui.LINE));
            f.setClipToOutline(true);
            Market.image(iv, logoKey);
            return f;
        }
        int res = logoKey == null ? 0 : a.getResources().getIdentifier("plug_" + logoKey, "drawable", a.getPackageName());
        if (res != 0) {
            ImageView iv = new ImageView(a);
            iv.setImageResource(res);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackground(a.bg(0xffffffff, size / 4, 0));
            iv.setClipToOutline(true);
            return iv;
        }
        TextView t = a.label(name.substring(0, 1).toUpperCase(Locale.ROOT), a.sp(size / 2.4f), Ui.TEXT);
        t.setTypeface(Ui.medium());
        t.setGravity(Gravity.CENTER);
        t.setBackground(a.bg(Ui.CONTROL, size / 4, Ui.LINE));
        return t;
    }
    /** One list row: logo, name, one line, and a state on the right. Tapping opens the plugin's page. */
    private View row(String logoKey, String name, String line, View right, Runnable open) {
        LinearLayout r = a.row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(a.dp(14), a.dp(12), a.dp(12), a.dp(12));
        r.addView(logo(logoKey, name, 40), a.lp(40, 40));
        a.gap(r, 14);
        LinearLayout t = a.col();
        t.addView(a.label(name, a.sp(15.5f), Ui.TEXT));
        TextView d = a.label(line, a.sp(13), Ui.MUTED);
        d.setSingleLine(true);
        d.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.addView(d, a.margin(Ui.F, Ui.W, 0, 2, 0, 0));
        r.addView(t, a.weight(0, Ui.W));
        if (right != null) {
            a.gap(r, 10);
            r.addView(right);
        }
        a.press(r, 0, 0, 0, open);
        return r;
    }
    private TextView pill(String text, int color) {
        TextView t = a.label(text, a.sp(12.5f), color);
        t.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
        t.setBackground(a.bg(0, 12, Ui.LINE));
        return t;
    }
    private View coRow() {
        boolean on = Prefs.bool("ag.swarm.enabled", true);
        return row("co", "Co mode", "A team of co-workers and a verifier · /co",
                on ? pill("On", Ui.GREEN) : pill("Off", Ui.MUTED), this::coPage);
    }
    private void marketplace() {
        LinearLayout results = a.col();
        search("Search the MCP Registry", q -> {
            results.removeAllViews();
            if (q.isEmpty()) { featured(results); registryList(results, ""); return; }
            registryList(results, q);
        });
        body.addView(results, a.lp(Ui.F, Ui.W));
        featured(results);
        registryList(results, "");
    }
    /** Registry servers (all, or matching q), loading the next page as the list scrolls. */
    private void registryList(LinearLayout results, String q) {
        String[] next = {null};
        load(results, () -> Market.registry(q, null, next), list -> {
            if (list.isEmpty() && next[0] == null) {
                if (!q.isEmpty()) empty(results, "No remote servers match “" + q + "”.");
                return;
            }
            if (q.isEmpty()) results.addView(a.label("ALL SERVERS", a.sp(12), Ui.DIM), a.margin(Ui.F, Ui.W, 4, 16, 0, 8));
            LinearLayout card = a.card();
            JSONObject have = mcp();
            java.util.function.Function<List<Market.Server>, List<Runnable>> rows = vs -> {
                List<Runnable> out = new ArrayList<>();
                for (Market.Server v : vs) out.add(() -> {
                    Plug m = fromRegistry(v);
                    if (card.getChildCount() > 0) a.divider(card);
                    View right = have.has(m.id) ? pill("Added", Ui.MUTED) : a.chip("Add", () -> addPlug(m, null));
                    card.addView(row(m.icon, m.name, m.desc, right, () -> plugPage(m)));
                });
                return out;
            };
            for (Runnable r : rows.apply(list)) r.run();
            results.addView(card, a.lp(Ui.F, Ui.W));
            if (next[0] != null) endless(results, card, () -> {
                List<Runnable> out = new ArrayList<>();
                // pages can hold only computer-run servers; skip ahead until something shows or the registry ends
                while (out.isEmpty() && next[0] != null) out = rows.apply(Market.registry(q, next[0], next));
                return out;
            });
            note(results, "From the official MCP Registry. Online servers, and npm / PyPI servers that run on this phone.");
        });
    }
    private void featured(LinearLayout body) {
        body.addView(a.label("FEATURED", a.sp(12), Ui.DIM), a.margin(Ui.F, Ui.W, 4, 0, 0, 8));
        LinearLayout card = a.card();
        JSONObject have = mcp();
        for (int i = 0; i < MARKET.length; i++) {
            Plug m = MARKET[i];
            if (i > 0) a.divider(card);
            View right = have.has(m.id) ? pill("Added", Ui.MUTED) : a.chip("Add", () -> addPlug(m, null));
            card.addView(row(m.logo, m.name, m.desc, right, () -> plugPage(m)));
        }
        body.addView(card, a.lp(Ui.F, Ui.W));
        TextView foot = a.label("These run on their makers' servers; nothing is installed on your phone. "
                + "Add your own server under Installed.", a.sp(12.5f), Ui.DIM);
        body.addView(foot, a.margin(Ui.F, Ui.W, 4, 12, 4, 0));
    }
    // ------------------------------------------------------------- discovery helpers
    /** Search box at the top of a tab; calls back 400 ms after typing stops. */
    private void search(String hint, java.util.function.Consumer<String> run) {
        EditText e = a.input(hint);
        e.setSingleLine(true);
        e.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        Runnable[] pending = {null};
        e.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence x, int b, int c, int d) {}
            public void onTextChanged(CharSequence x, int b, int c, int d) {}
            public void afterTextChanged(android.text.Editable x) {
                if (pending[0] != null) e.removeCallbacks(pending[0]);
                String q = x.toString().trim();
                pending[0] = () -> run.accept(q);
                e.postDelayed(pending[0], 400);
            }
        });
        body.addView(e, a.margin(Ui.F, Ui.W, 0, 0, 0, 14));
    }
    private void empty(LinearLayout into, String text) {
        TextView t = a.label(text, a.sp(14), Ui.MUTED);
        into.addView(t, a.margin(Ui.F, Ui.W, 4, 8, 4, 8));
    }
    private void note(LinearLayout into, String text) {
        into.addView(a.label(text, a.sp(12.5f), Ui.DIM), a.margin(Ui.F, Ui.W, 4, 12, 4, 0));
    }
    /** Loads off the main thread with a quiet "Loading…" line, then shows the result (or the error with Retry). */
    private <T> void load(LinearLayout into, java.util.concurrent.Callable<T> work, java.util.function.Consumer<T> show) {
        TextView wait = a.label("Loading…", a.sp(14), Ui.MUTED);
        into.addView(wait, a.margin(Ui.F, Ui.W, 4, 8, 4, 8));
        Market.IO.submit(() -> {
            try {
                T r = work.call();
                a.runOnUiThread(() -> {
                    if (wait.getParent() != into) return; // the list changed meanwhile
                    into.removeView(wait);
                    show.accept(r);
                });
            } catch (Exception ex) {
                a.runOnUiThread(() -> {
                    if (wait.getParent() != into) return;
                    wait.setText("Couldn't load · " + Ui.message(ex) + " · Tap to retry");
                    wait.setTextColor(Ui.RED);
                    wait.setOnClickListener(v -> { into.removeView(wait); load(into, work, show); });
                });
            }
        });
    }
    /**
     * Endless list: when the footer under {@code card} scrolls into view, the next page is fetched and its rows
     * are added; an empty page ends the list. {@code next} runs off the main thread and returns row adders.
     */
    private void endless(LinearLayout results, LinearLayout card, java.util.concurrent.Callable<List<Runnable>> next) {
        TextView foot = a.label("Loading more…", a.sp(14), Ui.MUTED);
        results.addView(foot, results.indexOfChild(card) + 1, a.margin(Ui.F, Ui.W, 4, 10, 4, 4));
        android.view.ViewTreeObserver vto = a.getWindow().getDecorView().getViewTreeObserver();
        boolean[] busy = {false};
        android.view.ViewTreeObserver.OnScrollChangedListener[] l = new android.view.ViewTreeObserver.OnScrollChangedListener[1];
        Runnable[] check = new Runnable[1];
        check[0] = () -> {
            if (foot.getParent() != results || !foot.isAttachedToWindow()) {
                if (l[0] != null && vto.isAlive()) vto.removeOnScrollChangedListener(l[0]);
                return;
            }
            if (busy[0] || !foot.getGlobalVisibleRect(new android.graphics.Rect())) return;
            busy[0] = true;
            foot.setText("Loading more…");
            foot.setTextColor(Ui.MUTED);
            Market.IO.submit(() -> {
                try {
                    List<Runnable> rows = next.call();
                    a.runOnUiThread(() -> {
                        if (foot.getParent() != results) return;
                        if (rows == null || rows.isEmpty()) {
                            results.removeView(foot);
                            if (vto.isAlive()) vto.removeOnScrollChangedListener(l[0]);
                            return;
                        }
                        for (Runnable r : rows) r.run();
                        busy[0] = false;
                        foot.post(check[0]); // still on screen (short page): keep going
                    });
                } catch (Exception ex) {
                    a.runOnUiThread(() -> {
                        foot.setText("Couldn't load more · " + Ui.message(ex) + " · Tap to retry");
                        foot.setTextColor(Ui.RED);
                        foot.setOnClickListener(v -> { busy[0] = false; check[0].run(); });
                    });
                }
            });
        };
        l[0] = () -> check[0].run();
        vto.addOnScrollChangedListener(l[0]);
        foot.post(check[0]);
    }
    static String count(long n) {
        return n >= 1_000_000 ? String.format(Locale.ROOT, "%.1fM", n / 1e6) : n >= 1000 ? String.format(Locale.ROOT, "%.1fk", n / 1e3) : String.valueOf(n);
    }

    // ------------------------------------------------------------- Plugins tab (Claude Code plugin marketplace)
    private List<Market.Plugin> pluginCache;
    static JSONObject installedPlugins() {
        try { return new JSONObject(Prefs.str("plugins.installed", "{}")); } catch (Exception e) { return new JSONObject(); }
    }
    private void pluginsTab() {
        LinearLayout built = a.card();
        built.addView(coRow());
        body.addView(built, a.margin(Ui.F, Ui.W, 0, 0, 0, 16));
        LinearLayout results = a.col();
        int[] shown = {40};
        String[] query = {""};
        Runnable[] render = new Runnable[1];
        render[0] = () -> {
            results.removeAllViews();
            if (pluginCache == null) {
                load(results, Market::plugins, list -> { pluginCache = list; render[0].run(); });
                return;
            }
            String q = query[0].toLowerCase(Locale.ROOT);
            List<Market.Plugin> list = new ArrayList<>();
            for (Market.Plugin p : pluginCache)
                if (q.isEmpty() || (p.name + " " + p.desc + " " + p.category + " " + p.author).toLowerCase(Locale.ROOT).contains(q))
                    list.add(p);
            if (list.isEmpty()) { empty(results, "No plugins match “" + query[0] + "”."); return; }
            JSONObject have = installedPlugins();
            LinearLayout card = a.card();
            int[] at = {0};
            java.util.function.Supplier<List<Runnable>> page = () -> {
                List<Runnable> rows = new ArrayList<>();
                for (int k = 0; k < 40 && at[0] < list.size(); k++) {
                    Market.Plugin p = list.get(at[0]++);
                    rows.add(() -> {
                        if (card.getChildCount() > 0) a.divider(card);
                        View right = have.has(p.name) ? pill("Installed", Ui.MUTED) : null;
                        card.addView(row(p.logo(), p.name, p.includes.isEmpty() ? p.desc : p.includes + " · " + p.desc, right,
                                () -> pluginPage(p)));
                    });
                }
                return rows;
            };
            for (Runnable r : page.get()) r.run();
            results.addView(card, a.lp(Ui.F, Ui.W));
            if (at[0] < list.size()) endless(results, card, page::get);
            note(results, pluginCache.size() + " plugins from Anthropic's open plugin marketplace that work on your phone. "
                    + "Plugins that only run on a computer aren't shown.");
        };
        search("Search plugins", q -> { query[0] = q; shown[0] = 40; render[0].run(); });
        body.addView(results, a.lp(Ui.F, Ui.W));
        render[0].run();
    }
    void pluginPage(Market.Plugin p) {
        Ui.Page pg = a.page(p.name, null);
        hero(pg, p.logo(), p.name, p.author + (p.category.isEmpty() ? "" : " · " + p.category));
        para(pg, p.desc);
        LinearLayout box = a.col();
        pg.content.addView(box, a.lp(Ui.F, Ui.W));
        Runnable[] render = new Runnable[1];
        render[0] = () -> {
            box.removeAllViews();
            boolean has = installedPlugins().has(p.name);
            LinearLayout inc = a.card();
            TextView what = a.label("Checking what it includes…", a.sp(13.5f), Ui.MUTED);
            what.setPadding(a.dp(16), a.dp(14), a.dp(16), a.dp(14));
            inc.addView(what);
            box.addView(inc, a.margin(Ui.F, Ui.W, 0, 0, 0, 14));
            Market.Contents[] got = {null};
            TextView act = a.primary(has ? "Remove" : "Install", () -> {});
            LinearLayout ar = a.row();
            ar.addView(act, a.weight(0, Ui.W));
            box.addView(ar, a.lp(Ui.F, Ui.W));
            act.setAlpha(has ? 1f : .5f);
            act.setOnClickListener(v -> {
                if (has) { uninstallPlugin(p.name); render[0].run(); fill(); return; }
                if (got[0] == null) return;
                act.setText("Installing…");
                act.setOnClickListener(null);
                Market.IO.submit(() -> {
                    String err = installPlugin(p, got[0]);
                    a.runOnUiThread(() -> {
                        if (err != null) a.tip(err);
                        render[0].run();
                        fill();
                    });
                });
            });
            Market.IO.submit(() -> {
                try {
                    Market.Contents c = Market.contents(p);
                    a.runOnUiThread(() -> {
                        got[0] = c;
                        List<String> parts = new ArrayList<>();
                        if (!c.skills.isEmpty()) parts.add(c.skills.size() + (c.skills.size() == 1 ? " skill" : " skills"));
                        if (!c.commands.isEmpty()) parts.add(c.commands.size() + (c.commands.size() == 1 ? " command" : " commands"));
                        int servers = c.remote.length() + c.local.length();
                        if (servers > 0) parts.add(servers + (servers == 1 ? " MCP server" : " MCP servers"));
                        String s0 = parts.isEmpty() ? "Nothing Owlbit can use" : String.join(" · ", parts);
                        what.setText("Includes " + s0);
                        what.setTextColor(Ui.TEXT);
                        boolean usable = !c.skills.isEmpty() || !c.commands.isEmpty() || c.remote.length() > 0
                                || c.local.length() > 0;
                        if (!has) act.setAlpha(usable ? 1f : .35f);
                        if (!usable && !has) act.setOnClickListener(null);
                    });
                } catch (Exception e) {
                    a.runOnUiThread(() -> { what.setText("Couldn't read the plugin · " + Ui.message(e)); what.setTextColor(Ui.RED); });
                }
            });
        };
        render[0].run();
        pg.dialog.show();
    }
    /** Installs a plugin's skills, commands (as skills) and online MCP servers. Returns an error or null. */
    String installPlugin(Market.Plugin p, Market.Contents c) {
        try {
            JSONArray skillIds = new JSONArray(), mcpIds = new JSONArray();
            List<String> files = new ArrayList<>(c.skills);
            files.addAll(c.commands);
            for (String f : files) {
                String md = Market.file(p.repo, c.ref, f);
                java.util.Map<String, String> fm = Market.front(md);
                boolean cmd = c.commands.contains(f);
                String base = f.replaceAll("/SKILL\\.md$", "").replaceAll("\\.md$", "");
                String nm = fm.containsKey("name") ? fm.get("name") : base.substring(base.lastIndexOf('/') + 1);
                if (cmd) nm = "/" + nm;
                String id = "plugin:" + p.name + ":" + nm;
                saveSkillFile(id, nm, fm.containsKey("description") ? fm.get("description") : firstLine(Market.body(md)), md, p.name);
                skillIds.put(id);
            }
            JSONObject o = mcp();
            for (java.util.Iterator<String> it = c.remote.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONObject sv = c.remote.getJSONObject(k);
                String id = o.has(k) && !p.name.equals(o.getJSONObject(k).optString("plugin")) ? p.name + "-" + k : k;
                JSONObject e = new JSONObject().put("type", "remote").put("url", sv.getString("url")).put("enabled", true)
                        .put("title", k).put("maker", p.author).put("desc", "From the " + p.name + " plugin")
                        .put("icon", p.logo()).put("plugin", p.name);
                JSONObject h = sv.optJSONObject("headers");
                if (h != null) {
                    JSONObject keep = new JSONObject();
                    for (java.util.Iterator<String> hk = h.keys(); hk.hasNext(); ) {
                        String name = hk.next();
                        String val = h.optString(name);
                        if (val.contains("${")) { // a secret the user has to give
                            e.put("tokenHeader", name).put("tokenTemplate", val.replaceAll("\\$\\{[^}]*\\}", "{token}"));
                            e.put("enabled", false);
                        } else keep.put(name, val);
                    }
                    if (keep.length() > 0) e.put("headers", keep);
                }
                o.put(id, e);
                mcpIds.put(id);
            }
            // servers the plugin starts as a command (npx -y …, uvx …): run in the developer workspace
            for (java.util.Iterator<String> it = c.local.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONObject sv = c.local.getJSONObject(k);
                String id = o.has(k) && !p.name.equals(o.getJSONObject(k).optString("plugin")) ? p.name + "-" + k : k;
                StringBuilder cmd = new StringBuilder(sv.optString("command"));
                JSONArray args = sv.optJSONArray("args");
                for (int i = 0; args != null && i < args.length(); i++) {
                    String x = args.optString(i);
                    cmd.append(' ').append(Policy.quote(x));
                }
                JSONObject e = new JSONObject().put("type", "local").put("command", cmd.toString()).put("enabled", true)
                        .put("title", k).put("maker", p.author).put("desc", "From the " + p.name + " plugin")
                        .put("icon", p.logo()).put("plugin", p.name);
                JSONObject env = sv.optJSONObject("env");
                List<String> needs = new ArrayList<>();
                if (env != null) {
                    JSONObject keep = new JSONObject();
                    for (java.util.Iterator<String> ek = env.keys(); ek.hasNext(); ) {
                        String name = ek.next();
                        String val = env.optString(name);
                        if (val.contains("${")) needs.add(name); // comes from Settings › Environments
                        else keep.put(name, val);
                    }
                    if (keep.length() > 0) e.put("environment", keep);
                }
                if (!needs.isEmpty())
                    e.put("desc", "From the " + p.name + " plugin · set " + String.join(", ", needs)
                            + " in Settings › Environments");
                o.put(id, e);
                mcpIds.put(id);
            }
            saveMcp(o);
            JSONObject inst = installedPlugins();
            inst.put(p.name, new JSONObject().put("skills", skillIds).put("mcp", mcpIds).put("logo", p.logo())
                    .put("author", p.author).put("desc", p.desc).put("at", System.currentTimeMillis()));
            Prefs.put("plugins.installed", inst.toString());
            return null;
        } catch (Exception e) {
            return "Couldn't install " + p.name + ": " + Ui.message(e);
        }
    }
    void uninstallPlugin(String name) {
        JSONObject inst = installedPlugins();
        JSONObject x = inst.optJSONObject(name);
        if (x == null) return;
        JSONArray sk = x.optJSONArray("skills"), mc = x.optJSONArray("mcp");
        for (int i = 0; sk != null && i < sk.length(); i++) removeSkill(sk.optString(i));
        JSONObject o = mcp();
        for (int i = 0; mc != null && i < mc.length(); i++) o.remove(mc.optString(i));
        saveMcp(o);
        inst.remove(name);
        Prefs.put("plugins.installed", inst.toString());
    }
    static String firstLine(String t) {
        for (String l : t.split("\n")) {
            l = l.replaceAll("^[#>*\\-\\s]+", "").trim();
            if (!l.isEmpty()) return l.length() > 160 ? l.substring(0, 160) + "…" : l;
        }
        return "";
    }

    // ------------------------------------------------------------- Skills tab (skills.sh directory)
    private void skillsTab() {
        LinearLayout results = a.col();
        java.util.function.Consumer<String> run = q -> {
            results.removeAllViews();
            boolean top = q.length() < 2;
            load(results, () -> top ? Market.topSkills(0) : Market.searchSkills(q), list -> {
                if (list.isEmpty()) { empty(results, "No skills match “" + q + "”."); return; }
                if (top) results.addView(a.label("MOST INSTALLED", a.sp(12), Ui.DIM), a.margin(Ui.F, Ui.W, 4, 0, 0, 8));
                LinearLayout card = a.card();
                java.util.Set<String> seen = new java.util.HashSet<>();
                java.util.function.Function<List<Market.Skill>, List<Runnable>> rows = ks -> {
                    List<Runnable> out = new ArrayList<>();
                    for (Market.Skill k : ks) {
                        if (!seen.add(k.id)) continue;
                        out.add(() -> {
                            if (card.getChildCount() > 0) a.divider(card);
                            View right = hasSkill(k.id) ? pill("Added", Ui.MUTED) : null;
                            card.addView(row(Market.avatar(k.owner()), k.name, k.source + " · " + count(k.installs) + " installs",
                                    right, () -> skillPage(k)));
                        });
                    }
                    return out;
                };
                for (Runnable r : rows.apply(list)) r.run();
                results.addView(card, a.lp(Ui.F, Ui.W));
                if (top) {
                    int[] pageNo = {0};
                    endless(results, card, () -> {
                        List<Market.Skill> more = Market.topSkills(++pageNo[0]);
                        List<Runnable> r = rows.apply(more);
                        // a page of repeats only: keep the list going unless the directory ended
                        return r.isEmpty() && !more.isEmpty() ? java.util.Collections.singletonList(() -> {}) : r;
                    });
                }
                note(results, "Open-source skills from public GitHub repos, listed by the skills.sh directory.");
            });
        };
        search("Search skills", run);
        body.addView(results, a.lp(Ui.F, Ui.W));
        run.accept("");
    }
    static boolean hasSkill(String id) {
        JSONArray s = skills();
        for (int i = 0; i < s.length(); i++) {
            JSONObject x = s.optJSONObject(i);
            if (x != null && id.equals(x.optString("source"))) return true;
        }
        return false;
    }
    void skillPage(Market.Skill k) {
        Ui.Page pg = a.page(k.name, null);
        hero(pg, Market.avatar(k.owner()), k.name, k.source + " · " + count(k.installs) + " installs");
        TextView desc = a.label("Loading…", a.sp(14.5f), Ui.MUTED);
        desc.setLineSpacing(a.dp(3), 1);
        pg.content.addView(desc, a.lp(Ui.F, Ui.W));
        a.gap(pg.content, 16);
        LinearLayout box = a.col();
        pg.content.addView(box, a.lp(Ui.F, Ui.W));
        String[] md = {null};
        Runnable[] render = new Runnable[1];
        render[0] = () -> {
            box.removeAllViews();
            boolean has = hasSkill(k.id);
            LinearLayout ar = a.row();
            TextView act = a.primary(has ? "Remove" : "Add skill", () -> {});
            ar.addView(act, a.weight(0, Ui.W));
            box.addView(ar, a.lp(Ui.F, Ui.W));
            act.setOnClickListener(v -> {
                if (has) { removeSkill(k.id); render[0].run(); fill(); return; }
                if (md[0] == null) return;
                java.util.Map<String, String> fm = Market.front(md[0]);
                saveSkillFile(k.id, fm.containsKey("name") ? fm.get("name") : k.name,
                        fm.containsKey("description") ? fm.get("description") : firstLine(Market.body(md[0])), md[0], null);
                render[0].run();
                fill();
            });
            if (md[0] != null) {
                a.gap(box, 18);
                box.addView(a.label("SKILL.md", a.sp(12), Ui.DIM), a.margin(Ui.F, Ui.W, 4, 0, 0, 8));
                String b = Market.body(md[0]).trim();
                TextView pre = a.label(b.length() > 2500 ? b.substring(0, 2500) + "\n…" : b, a.sp(12.5f), Ui.MUTED);
                pre.setTypeface(android.graphics.Typeface.MONOSPACE);
                pre.setTextIsSelectable(true);
                pre.setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12));
                pre.setBackground(a.bg(0xff0e0e11, 14, Ui.LINE));
                box.addView(pre, a.lp(Ui.F, Ui.W));
            }
        };
        render[0].run();
        Market.IO.submit(() -> {
            try {
                String[] at = Market.skillPath(k);
                String text = Market.file(k.source, at[0], at[1]);
                a.runOnUiThread(() -> {
                    md[0] = text;
                    java.util.Map<String, String> fm = Market.front(text);
                    desc.setText(fm.containsKey("description") ? fm.get("description") : firstLine(Market.body(text)));
                    desc.setTextColor(Ui.TEXT);
                    render[0].run();
                });
            } catch (Exception e) {
                a.runOnUiThread(() -> { desc.setText("Couldn't load this skill · " + Ui.message(e)); desc.setTextColor(Ui.RED); });
            }
        });
        pg.dialog.show();
    }
    /** Saves a downloaded skill: its SKILL.md on the phone, and a short entry the agent sees until it needs the rest. */
    static void saveSkillFile(String id, String name, String desc, String md, String plugin) {
        try {
            File dir = new File(Market.skillsDir(), id.replaceAll("[^A-Za-z0-9_.-]+", "_"));
            dir.mkdirs();
            File f = new File(dir, "SKILL.md");
            java.nio.file.Files.write(f.toPath(), md.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            JSONArray all = skills();
            for (int i = all.length() - 1; i >= 0; i--) {
                JSONObject x = all.optJSONObject(i);
                if (x != null && id.equals(x.optString("source"))) all.remove(i);
            }
            JSONObject o = new JSONObject().put("name", name).put("text", desc == null ? "" : desc).put("enabled", true)
                    .put("source", id).put("file", f.getAbsolutePath());
            if (plugin != null) o.put("plugin", plugin);
            all.put(o);
            saveSkills(all);
        } catch (Exception ignored) {
        }
    }
    static void removeSkill(String id) {
        JSONArray all = skills();
        for (int i = all.length() - 1; i >= 0; i--) {
            JSONObject x = all.optJSONObject(i);
            if (x != null && id.equals(x.optString("source"))) {
                String f = x.optString("file", "");
                if (!f.isEmpty()) {
                    File ff = new File(f);
                    ff.delete();
                    ff.getParentFile().delete();
                }
                all.remove(i);
            }
        }
        saveSkills(all);
    }

    /** Adds a marketplace server; asks for its token first when it needs one. */
    private void addPlug(Plug m, Runnable after) {
        if ("required".equals(m.auth)) {
            tokenDialog(m, true, after);
            return;
        }
        JSONObject o = mcp();
        try {
            o.put(m.id, describe(m, entryFor(m)));
        } catch (JSONException e) {
            return;
        }
        saveMcp(o);
        fill();
        if (after != null) after.run();
    }
    /** Keeps a non-curated server's name, logo and token needs with it, so its page can be shown later. */
    static JSONObject describe(Plug m, JSONObject e) throws JSONException {
        boolean curated = false;
        for (Plug p : MARKET) if (p.id.equals(m.id)) curated = true;
        if (curated) return e;
        e.put("title", m.name).put("maker", m.maker).put("desc", m.desc).put("icon", m.icon).put("website", m.tokenUrl);
        if (!m.needs.isEmpty())
            e.put("desc", m.desc + " · set " + String.join(", ", m.needs) + " in Settings › Environments");
        if ("required".equals(m.auth)) e.put("tokenHeader", m.header).put("tokenTemplate", m.template);
        return e;
    }
    private void tokenDialog(Plug m, boolean adding, Runnable after) {
        LinearLayout box = a.col();
        a.pad(box, 20, 8);
        EditText t = a.input(m.tokenHint);
        t.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(t, a.lp(Ui.F, Ui.W));
        if (!m.tokenUrl.isEmpty()) {
            TextView get = a.label("Get a token", a.sp(13.5f), Ui.ACCENT);
            a.pad(get, 2, 10);
            get.setOnClickListener(v -> {
                try { a.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(m.tokenUrl))); }
                catch (Exception ignored) {}
            });
            box.addView(get);
        }
        a.dialog(m.name + " token", null, box, null, null, "Cancel", adding ? "Add" : "Save", false, () -> {
                    String tok = t.getText().toString().trim();
                    if (tok.isEmpty() && "required".equals(m.auth)) { a.tip(m.name + " needs a token"); return false; }
                    JSONObject o = mcp();
                    try {
                        JSONObject e = o.optJSONObject(m.id);
                        if (e == null) e = describe(m, entryFor(m));
                        if (tok.isEmpty()) e.remove("headers");
                        else e.put("headers", new JSONObject().put(m.header, m.template.replace("{token}", tok)));
                        e.put("enabled", true);
                        o.put(m.id, e);
                    } catch (JSONException e) {
                        return true;
                    }
                    saveMcp(o);
                    fill();
                    if (after != null) after.run();
                    return true;
                });
    }

    // ------------------------------------------------------------- detail pages
    private LinearLayout hero(Ui.Page pg, String logoKey, String name, String maker) {
        LinearLayout h = a.row();
        h.setGravity(Gravity.CENTER_VERTICAL);
        h.addView(logo(logoKey, name, 56), a.lp(56, 56));
        a.gap(h, 16);
        LinearLayout t = a.col();
        TextView n = a.label(name, a.sp(20), Ui.TEXT);
        n.setTypeface(Ui.medium());
        t.addView(n);
        t.addView(a.label(maker, a.sp(13.5f), Ui.MUTED), a.margin(Ui.F, Ui.W, 0, 2, 0, 0));
        h.addView(t, a.weight(0, Ui.W));
        pg.content.addView(h, a.lp(Ui.F, Ui.W));
        a.gap(pg.content, 16);
        return h;
    }
    private void para(Ui.Page pg, String text) {
        TextView d = a.label(text, a.sp(14.5f), Ui.TEXT);
        d.setLineSpacing(a.dp(3), 1);
        pg.content.addView(d, a.lp(Ui.F, Ui.W));
        a.gap(pg.content, 20);
    }

    void coPage() {
        Ui.Page pg = a.page("Co mode", null);
        hero(pg, "co", "Co mode", "Built in · Owlbit");
        para(pg, "Type /co and a task. This conversation leads a team: it splits the work between named members "
                + "that talk on one shared board, adds a verifier when files change, and reports back here. Members sleep "
                + "without using your quota until a post calls on them. You watch them live and can message any of them.");
        LinearLayout card = a.card();
        card.addView(a.settingRow("Co mode", "Allow /co in conversations.",
                a.toggle(Prefs.bool("ag.swarm.enabled", true), on -> { Prefs.put("ag.swarm.enabled", on); fill(); })));
        a.divider(card);
        String coModel = Prefs.str(Prefs.CO_MODEL, "");
        TextView[] coLbl = new TextView[1];
        card.addView(a.settingRow("Default member model", CoModels.choiceLabel(a, coModel, "Same as chat model"),
                a.chip("Change", () -> CoModels.pick(a, "Default member model", Prefs.str(Prefs.CO_MODEL, ""),
                        "Same as chat model", spec -> { Prefs.put(Prefs.CO_MODEL, spec); pg.dialog.dismiss(); coPage(); }))));
        a.divider(card);
        String vModel = Prefs.str(Prefs.CO_VERIFIER_MODEL, "");
        card.addView(a.settingRow("Default verifier model", CoModels.choiceLabel(a, vModel, "Same as members"),
                a.chip("Change", () -> CoModels.pick(a, "Default verifier model", Prefs.str(Prefs.CO_VERIFIER_MODEL, ""),
                        "Same as members", spec -> { Prefs.put(Prefs.CO_VERIFIER_MODEL, spec); pg.dialog.dismiss(); coPage(); }))));
        if (CoMode.current != null) {
            a.divider(card);
            CoMode co = CoMode.current;
            card.addView(a.settingRow("Latest run", co.title + " · " + (co.live ? "live" : "finished"),
                    a.chip("Open", () -> CoView.open(a, co))));
        }
        pg.content.addView(card, a.lp(Ui.F, Ui.W));
        a.gap(pg.content, 12);
        TextView q = a.label("Every member is its own agent, so Co mode uses your model quota faster. Name a model in your message to run a member on it.", a.sp(12.5f), Ui.DIM);
        pg.content.addView(q, a.margin(Ui.F, Ui.W, 4, 0, 4, 0));
        pg.dialog.show();
    }

    /** A server's page: about, add/remove, on/off, token, and a live check that lists its tools. */
    void plugPage(Plug m) {
        Ui.Page pg = a.page(m.name, null);
        hero(pg, m.logo != null ? m.logo : m.icon, m.name, m.maker);
        para(pg, m.about);
        LinearLayout actions = a.col();
        pg.content.addView(actions, a.lp(Ui.F, Ui.W));
        Runnable[] render = new Runnable[1];
        render[0] = () -> {
            actions.removeAllViews();
            JSONObject e = mcp().optJSONObject(m.id);
            if (e == null) {
                LinearLayout r = a.row();
                TextView add = a.primary("Add to Owlbit", () -> addPlug(m, render[0]));
                r.addView(add, a.weight(0, Ui.W));
                actions.addView(r, a.lp(Ui.F, Ui.W));
                if ("required".equals(m.auth)) {
                    TextView n = a.label("Needs a " + m.tokenHint.toLowerCase(Locale.ROOT) + ".", a.sp(12.5f), Ui.DIM);
                    actions.addView(n, a.margin(Ui.F, Ui.W, 4, 10, 4, 0));
                }
                return;
            }
            LinearLayout card = a.card();
            card.addView(a.settingRow("Enabled", "The agent can use " + m.name + " in every conversation.",
                    a.toggle(e.optBoolean("enabled", true), on -> setEnabled(m.id, on))));
            if (!"none".equals(m.auth)) {
                a.divider(card);
                boolean has = e.optJSONObject("headers") != null;
                card.addView(a.settingRow("Token", has ? "Saved on this phone" : ("required".equals(m.auth) ? "Missing" : "Not set (optional)"),
                        a.chip(has ? "Change" : "Add", () -> tokenDialog(m, false, render[0]))));
            }
            a.divider(card);
            TextView status = a.label("Checking…", a.sp(13), Ui.MUTED);
            LinearLayout st = a.col();
            st.setPadding(a.dp(16), a.dp(14), a.dp(16), a.dp(14));
            st.addView(a.label("Tools", a.sp(15), Ui.TEXT));
            st.addView(status, a.margin(Ui.F, Ui.W, 0, 4, 0, 0));
            card.addView(st);
            actions.addView(card, a.lp(Ui.F, Ui.W));
            a.gap(actions, 14);
            TextView rm = a.label("Remove from Owlbit", a.sp(14), Ui.RED);
            a.pad(rm, 4, 8);
            a.press(rm, 0, 10, 0, () -> a.confirm("Remove " + m.name + "?", "The agent will no longer use it.", "Remove", () -> {
                JSONObject o = mcp();
                o.remove(m.id);
                saveMcp(o);
                fill();
                render[0].run();
            }));
            actions.addView(rm);
            probe(e, status);
        };
        render[0].run();
        pg.dialog.show();
    }
    private void setEnabled(String id, boolean on) {
        JSONObject o = mcp();
        JSONObject e = o.optJSONObject(id);
        if (e == null) return;
        try {
            e.put("enabled", on);
            o.put(id, e);
        } catch (JSONException ignored) {
        }
        saveMcp(o);
        fill();
    }
    /** Connects to a remote server like the agent will and shows its tools, or why it failed. */
    private void probe(JSONObject server, TextView status) {
        if ("local".equals(server.optString("type"))) {
            status.setText("Local server · starts with the agent");
            return;
        }
        new Thread(() -> {
            String out;
            int color;
            try {
                List<String> tools = McpProbe.tools(server.optString("url"), server.optJSONObject("headers"));
                out = "Connected · " + tools.size() + (tools.size() == 1 ? " tool" : " tools")
                        + (tools.isEmpty() ? "" : "\n" + String.join(", ", tools));
                color = Ui.GREEN;
            } catch (Exception ex) {
                out = "Can't connect · " + Ui.message(ex);
                color = Ui.RED;
            }
            String text = out;
            int c = color;
            a.runOnUiThread(() -> { status.setText(text); status.setTextColor(c); });
        }, "mcp-probe").start();
    }

    private void installed() {
        LinearLayout built = a.card();
        built.addView(coRow());
        body.addView(built, a.margin(Ui.F, Ui.W, 0, 0, 0, 14));
        JSONObject inst = installedPlugins();
        if (inst.length() > 0) {
            section("plugins", "Plugins", inst.length(), null, c -> {
                for (java.util.Iterator<String> it = inst.keys(); it.hasNext(); ) {
                    String n = it.next();
                    JSONObject x = inst.optJSONObject(n);
                    if (c.getChildCount() > 0) a.divider(c);
                    int ns = x.optJSONArray("skills") == null ? 0 : x.optJSONArray("skills").length();
                    int nm = x.optJSONArray("mcp") == null ? 0 : x.optJSONArray("mcp").length();
                    String line = (ns > 0 ? ns + (ns == 1 ? " skill" : " skills") : "") + (ns > 0 && nm > 0 ? " · " : "")
                            + (nm > 0 ? nm + (nm == 1 ? " MCP server" : " MCP servers") : "");
                    c.addView(row(x.optString("logo", null), n, line.isEmpty() ? x.optString("desc") : line,
                            a.chip("Remove", () -> a.confirm("Remove " + n + "?", "Its skills and servers are removed too.",
                                    "Remove", () -> { uninstallPlugin(n); fill(); })),
                            () -> {}));
                }
            });
            a.gap(body, 14);
        }
        JSONObject servers = mcp();
        section("mcp", "MCP Servers", servers.length(), this::addServer, c -> {
            Iterator<String> it = servers.keys();
            List<String> names = new ArrayList<>();
            while (it.hasNext()) names.add(it.next());
            Collections.sort(names);
            if (names.isEmpty())
                c.addView(a.settingRow("No MCP servers", "Add one here or from the Marketplace.", null));
            boolean first = true;
            for (String n : names) {
                JSONObject s = servers.optJSONObject(n);
                if (s == null)
                    continue;
                if (!first)
                    a.divider(c);
                first = false;
                boolean remote = !"local".equals(s.optString("type", "remote"));
                Plug m = plug(n);
                String desc = m != null ? m.desc : (remote ? s.optString("url") : "Local · " + s.optString("command"));
                View sw = a.toggle(s.optBoolean("enabled", true), on -> setEnabled(n, on));
                c.addView(row(m != null ? (m.logo != null ? m.logo : m.icon) : null, m != null ? m.name : n, desc, sw,
                        () -> { if (m != null) plugPage(m); else serverDialog(n, s); }));
            }
        });
        a.gap(body, 14);
        section("rules", "Rules", Prefs.str(Prefs.GLOBAL_RULES, "").trim().isEmpty() ? 0 : 1, null, c -> {
            LinearLayout box = a.col();
            a.pad(box, 16, 14);
            box.addView(a.label("Global rules", a.sp(16), Ui.TEXT));
            a.gap(box, 4);
            box.addView(a.label("Instructions the agent follows in every conversation and project.", a.sp(13.5f), Ui.MUTED));
            a.gap(box, 12);
            EditText e = multi("e.g. Always write tests. Prefer small commits.", 6);
            e.setText(Prefs.str(Prefs.GLOBAL_RULES, ""));
            box.addView(e, a.lp(Ui.F, Ui.W));
            a.gap(box, 12);
            LinearLayout r = a.row();
            a.spacer(r);
            r.addView(a.primary("Save", () -> {
                Prefs.put(Prefs.GLOBAL_RULES, e.getText().toString());
                a.hideIme();
                {}
            }));
            box.addView(r, a.lp(Ui.F, Ui.W));
            c.addView(box);
        });
        a.gap(body, 14);
        JSONArray skills = skills();
        section("skills", "Skills", skills.length(), () -> skillDialog(-1), c -> {
            if (skills.length() == 0)
                c.addView(a.settingRow("No skills", "Skills are reusable instructions the agent can apply when relevant.", null));
            for (int i = 0; i < skills.length(); i++) {
                JSONObject s = skills.optJSONObject(i);
                if (s == null)
                    continue;
                if (i > 0)
                    a.divider(c);
                int index = i;
                String text = s.optString("text").trim().replace('\n', ' ');
                LinearLayout r = a.settingRow(s.optString("name", "Skill"),
                        text.length() > 90 ? text.substring(0, 90) + "…" : text,
                        a.toggle(s.optBoolean("enabled", true), on -> {
                            JSONArray all = skills();
                            JSONObject e = all.optJSONObject(index);
                            if (e != null) {
                                try {
                                    e.put("enabled", on);
                                } catch (JSONException ignored) {
                                }
                                saveSkills(all);
                            }
                        }));
                if (s.has("file"))
                    r.setOnClickListener(v -> a.confirm(s.optString("name"), text + "\n\n" + s.optString("source"), "Remove",
                            () -> { removeSkill(s.optString("source")); fill(); }));
                else
                    r.setOnClickListener(v -> skillDialog(index));
                c.addView(r);
            }
        });
        a.gap(body, 14);
        section("agents", "Custom Agents", -1, null,
                c -> c.addView(a.settingRow("Coming soon", "Define specialised agents with their own instructions and tools.", null)));
    }

    /** Collapsible section: header (title, count, +, chevron) and a card body. */
    private void section(String key, String title, int count, Runnable add, java.util.function.Consumer<LinearLayout> content) {
        boolean expanded = open.contains(key);
        LinearLayout head = a.row();
        a.pad(head, 4, 6);
        head.setMinimumHeight(a.dp(48));
        head.addView(a.icon(expanded ? "down" : "right", Ui.MUTED, 16), a.lp(22, 36));
        a.gap(head, 8);
        head.addView(a.sectionTitle(title));
        if (count >= 0) {
            a.gap(head, 8);
            head.addView(a.label(String.valueOf(count), a.sp(14), Ui.MUTED));
        }
        a.spacer(head);
        if (add != null) {
            View plus = a.iconButton("add", "Add", add);
            head.addView(plus, a.lp(40, 40));
        }
        head.setOnClickListener(v -> {
            if (!open.remove(key))
                open.add(key);
            fill();
        });
        body.addView(head, a.lp(Ui.F, Ui.W));
        if (expanded) {
            a.gap(body, 8);
            LinearLayout card = a.card();
            content.accept(card);
            body.addView(card, a.lp(Ui.F, Ui.W));
        }
    }

    private EditText multi(String hint, int lines) {
        EditText e = a.input(hint);
        e.setSingleLine(false);
        e.setMinLines(lines);
        e.setGravity(Gravity.TOP | Gravity.START);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        return e;
    }

    // ------------------------------------------------------------- dialogs
    private void addServer() {
        serverDialog(null, null);
    }
    private void serverDialog(String name, JSONObject existing) {
        LinearLayout box = a.col();
        a.pad(box, 20, 8);
        EditText n = a.input("Name (e.g. context7)");
        if (name != null)
            n.setText(name);
        box.addView(n, a.lp(Ui.F, Ui.W));
        a.gap(box, 12);
        final boolean[] local = {existing != null && "local".equals(existing.optString("type"))};
        EditText target = a.input(local[0] ? "Command (e.g. npx -y @modelcontextprotocol/server-memory)" : "URL (https://…/mcp)");
        if (existing != null)
            target.setText(local[0] ? existing.optString("command") : existing.optString("url"));
        LinearLayout seg = a.row();
        seg.addView(a.segmented(new String[] {"Remote", "Local"}, local[0] ? 1 : 0, i -> {
            local[0] = i == 1;
            target.setHint(local[0] ? "Command (e.g. npx -y @modelcontextprotocol/server-memory)" : "URL (https://…/mcp)");
        }), a.lp(Ui.W, Ui.W));
        box.addView(seg);
        a.gap(box, 12);
        box.addView(target, a.lp(Ui.F, Ui.W));
        Runnable del = name == null ? null : () -> a.confirm("Delete " + name + "?", "The agent will no longer use this server.", "Delete", () -> {
            JSONObject o = mcp();
            o.remove(name);
            saveMcp(o);
            fill();
        });
        a.dialog(name == null ? "Add MCP server" : "Edit MCP server", null, box, name == null ? null : "Delete", del, "Cancel",
                "Save", false, () -> {
                    String nm = n.getText().toString().trim().replaceAll("\\s+", "-");
                    String t = target.getText().toString().trim();
                    if (nm.isEmpty() || t.isEmpty()) {
                        a.tip("Name and " + (local[0] ? "command" : "URL") + " are required");
                        return false;
                    }
                    if (!local[0] && !t.matches("(?i)^https?://.+")) {
                        a.tip("Enter a full http(s) URL");
                        return false;
                    }
                    JSONObject o = mcp();
                    try {
                        if (name != null && !name.equals(nm))
                            o.remove(name);
                        JSONObject sv = new JSONObject().put("type", local[0] ? "local" : "remote")
                                                .put(local[0] ? "command" : "url", t)
                                                .put("enabled", existing == null || existing.optBoolean("enabled", true));
                        o.put(nm, sv);
                    } catch (JSONException e) {
                        return true;
                    }
                    saveMcp(o);
                    fill();
                    return true;
                });
    }
    private void skillDialog(int index) {
        JSONArray all = skills();
        JSONObject s = index >= 0 ? all.optJSONObject(index) : null;
        LinearLayout box = a.col();
        a.pad(box, 20, 8);
        EditText n = a.input("Name (e.g. Release checklist)");
        EditText t = multi("What should the agent do when this skill applies?", 6);
        if (s != null) {
            n.setText(s.optString("name"));
            t.setText(s.optString("text"));
        }
        box.addView(n, a.lp(Ui.F, Ui.W));
        a.gap(box, 12);
        box.addView(t, a.lp(Ui.F, Ui.W));
        Runnable del = s == null ? null : () -> a.confirm("Delete skill?", s.optString("name"), "Delete", () -> {
            JSONArray cur = skills();
            if (index < cur.length())
                cur.remove(index);
            saveSkills(cur);
            fill();
        });
        a.dialog(s == null ? "New skill" : "Edit skill", null, box, s == null ? null : "Delete", del, "Cancel", "Save", false, () -> {
            String nm = n.getText().toString().trim(), tx = t.getText().toString().trim();
            if (nm.isEmpty() || tx.isEmpty()) {
                a.tip("Name and instructions are required");
                return false;
            }
            JSONArray cur = skills();
            try {
                JSONObject o = new JSONObject().put("name", nm).put("text", tx)
                                       .put("enabled", s == null || s.optBoolean("enabled", true));
                if (s != null && s.has("source")) o.put("source", s.optString("source"));
                if (index >= 0 && index < cur.length())
                    cur.put(index, o);
                else
                    cur.put(o);
            } catch (JSONException e) {
                return true;
            }
            saveSkills(cur);
            fill();
            return true;
        });
    }
}
