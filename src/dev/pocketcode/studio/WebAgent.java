package dev.pocketcode.studio;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The agent's browser on Android's own Chromium (System WebView): every site that works in Chrome works here, and it
 * shares cookies with the page the user sees in a handoff, so a login made there is simply there. Pages are read as
 * text with numbered interactive elements ([12] button "Sign in"); clicks are real touch events, keys real key events.
 * One off-screen WebView, driven from the MCP front's threads through the main looper.
 */
final class WebAgent {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WebAgent one;

    static boolean on() {
        return !"lightpanda".equals(Prefs.str("browser.engine", "chrome"));
    }
    static synchronized WebAgent get(Context c) {
        if (one == null)
            one = new WebAgent(c.getApplicationContext());
        return one;
    }

    private final Context c;
    private WebView web;
    private volatile boolean loading;
    private volatile long lastFinish;
    /** Bumped on every navigation start or history change, so an action can tell whether it navigated. */
    private volatile int navSeq;
    private final ArrayDeque<String> console = new ArrayDeque<>();
    private int w, h;

    private WebAgent(Context c) {
        this.c = c;
    }

    /**
     * The user agent for the agent and the handoff page alike: WebView's own, unchanged. Google lets a sign-in through
     * in a WebView that says it is one, but blocks one claiming to be Chrome ("browser may not be secure"), and a
     * sign-in started under one identity and finished under another fails with its cookie error.
     */
    static String ua(String base) {
        return base;
    }
    static <T> T onMain(Callable<T> f, long ms) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper())
            return f.call();
        FutureTask<T> t = new FutureTask<>(f);
        MAIN.post(t);
        return t.get(ms, TimeUnit.MILLISECONDS);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void ensure() throws Exception {
        onMain(() -> {
            if (web != null)
                return null;
            web = new WebView(c);
            WebSettings s = web.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setDatabaseEnabled(true);
            s.setLoadWithOverviewMode(true);
            s.setUseWideViewPort(true);
            s.setMediaPlaybackRequiresUserGesture(false);
            s.setJavaScriptCanOpenWindowsAutomatically(false);
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
            // look like Chrome, not an embedded WebView (some sign-in pages refuse "; wv")
            s.setUserAgentString(ua(s.getUserAgentString()));
            CookieManager.getInstance().setAcceptCookie(true);
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
            web.setWebViewClient(new WebViewClient() {
                @Override
                public void onPageStarted(WebView v, String url, Bitmap icon) {
                    loading = true;
                    navSeq++;
                }
                @Override
                public void doUpdateVisitedHistory(WebView v, String url, boolean reload) {
                    navSeq++;
                }
                @Override
                public void onPageFinished(WebView v, String url) {
                    loading = false;
                    lastFinish = SystemClock.uptimeMillis();
                    CookieManager.getInstance().flush();
                }
                @Override
                public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                    String sc = r.getUrl().getScheme();
                    return sc == null || !(sc.equals("http") || sc.equals("https") || sc.equals("about") || sc.equals("data")
                            || sc.equals("blob") || sc.equals("javascript"));
                }
            });
            web.setWebChromeClient(new WebChromeClient() {
                @Override
                public boolean onConsoleMessage(ConsoleMessage m) {
                    synchronized (console) {
                        console.add(m.messageLevel() + ": " + m.message());
                        while (console.size() > 200)
                            console.poll();
                    }
                    return true;
                }
            });
            android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
            w = Math.min(dm.widthPixels, dm.heightPixels);
            h = Math.max(dm.widthPixels, dm.heightPixels);
            web.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            web.layout(0, 0, w, h);
            web.onResume();
            web.resumeTimers();
            return null;
        }, 15_000);
    }

    // ------------------------------------------------------------------ JS helpers
    private String evalRaw(String js, long ms) throws Exception {
        java.util.concurrent.CompletableFuture<String> f = new java.util.concurrent.CompletableFuture<>();
        onMain(() -> {
            web.evaluateJavascript(js, f::complete);
            return null;
        }, 10_000);
        return f.get(ms, TimeUnit.MILLISECONDS);
    }
    private static String unq(String json) {
        try {
            Object v = new org.json.JSONTokener(json).nextValue();
            return v instanceof String ? (String) v : json;
        } catch (Exception e) {
            return json;
        }
    }
    /** Runs page code with the helper library loaded; the code's value is returned as text. */
    private String page(String body) throws Exception {
        return unq(evalRaw("(function(){" + LIB + "var T=window.__owlT;" + body + "})()", 20_000));
    }
    /**
     * After a tap or key press: a link starts its navigation a moment later, so first wait (up to 2.5 s) for a
     * navigation start, a history change or a new URL, then for the load. Without this the result named the old page.
     */
    private void settle(int seq, String before, long maxMs) throws Exception {
        long end = SystemClock.uptimeMillis() + 2500;
        while (SystemClock.uptimeMillis() < end) {
            if (navSeq != seq || loading)
                break;
            Thread.sleep(100);
            try {
                if (!String.valueOf(url()).equals(before))
                    break;
            } catch (Exception ignored) {
            }
        }
        waitLoad(maxMs);
    }
    private void waitLoad(long maxMs) throws InterruptedException {
        long end = SystemClock.uptimeMillis() + maxMs;
        Thread.sleep(300);
        while (SystemClock.uptimeMillis() < end) {
            if (!loading && SystemClock.uptimeMillis() - lastFinish > 600)
                break;
            Thread.sleep(150);
        }
        // let scripts render (SPAs keep working after onPageFinished)
        try {
            for (int i = 0; i < 10; i++) {
                String rs = unq(evalRaw("document.readyState", 3000));
                if ("complete".equals(rs))
                    break;
                Thread.sleep(200);
            }
        } catch (Exception ignored) {
        }
        Thread.sleep(400);
    }

    // ------------------------------------------------------------------ tools
    synchronized JSONObject call(String tool, JSONObject a) {
        try {
            ensure();
            switch (tool) {
            case "goto": {
                String url = a.optString("url");
                go(url);
                return text("Navigated to " + url() + ". Title: " + page("return document.title;"));
            }
            case "markdown":
            case "tree": {
                if (!a.optString("url").isEmpty())
                    go(a.optString("url"));
                String md = page("return T.md(" + a.optInt("maxChars", 40000) + ");");
                return text("URL: " + url() + "\n\n" + md);
            }
            case "interactiveElements":
                return text(page("return T.all().map(T.desc).join('\\n')||'(none visible)';"));
            case "findElement": {
                String q = a.optString("text", a.optString("query", ""));
                String sel = a.optString("selector", "");
                return text(page("var q=" + JSONObject.quote(q.toLowerCase()) + ",s=" + JSONObject.quote(sel)
                        + ";var els=s?Array.prototype.slice.call(document.querySelectorAll(s)):T.all().filter(function(e){return T.label(e).toLowerCase().indexOf(q)>=0});"
                        + "return els.slice(0,30).map(T.desc).join('\\n')||'(no match)';"));
            }
            case "click": {
                String r = page("var e=T.pick(" + target(a) + ");if(!e)return 'none';e.scrollIntoView({block:'center',inline:'center'});"
                        + "var b=e.getBoundingClientRect(),vv=window.visualViewport||{offsetLeft:0,offsetTop:0,scale:1},d=window.devicePixelRatio||1;"
                        + "if(b.width<1||b.height<1){e.click();return 'js';}"
                        + "return JSON.stringify({x:(b.left+b.width/2-vv.offsetLeft)*vv.scale*d,y:(b.top+b.height/2-vv.offsetTop)*vv.scale*d,d:T.desc(e)});");
                if ("none".equals(r))
                    return error("No such element. Read the page again (ids change after navigation).");
                if (!"js".equals(r)) {
                    JSONObject p = new JSONObject(r);
                    int seq = navSeq;
                    String before = url();
                    tap((float) p.getDouble("x"), (float) p.getDouble("y"));
                    settle(seq, before, 15_000);
                    return text("Clicked " + p.optString("d") + ". Now on " + url() + nav(before));
                }
                waitLoad(15_000);
                return text("Clicked. Now on " + url());
            }
            case "fill": {
                String v = a.optString("value", a.optString("text", ""));
                String r = page("var e=T.pick(" + target(a) + ");if(!e)return 'none';e.scrollIntoView({block:'center'});e.focus();"
                        + "var v=" + JSONObject.quote(v) + ";"
                        + "if(e.isContentEditable){e.textContent=v;}else{var p=Object.getPrototypeOf(e),d=Object.getOwnPropertyDescriptor(p,'value');"
                        + "if(d&&d.set)d.set.call(e,v);else e.value=v;}"
                        + "e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return T.desc(e);");
                if ("none".equals(r))
                    return error("No such element. Read the page again (ids change after navigation).");
                return text("Filled " + r);
            }
            case "press": {
                String key = a.optString("key", "Enter");
                if (a.has("id") || a.has("selector"))
                    page("var e=T.pick(" + target(a) + ");if(e)e.focus();return '';");
                int seq = navSeq;
                String before = url();
                key(key);
                settle(seq, before, 10_000);
                return text("Pressed " + key + ". Now on " + url() + nav(before));
            }
            case "selectOption": {
                String v = a.optString("value", a.optString("option", ""));
                String r = page("var e=T.pick(" + target(a) + ");if(!e||!e.options)return 'none';var v=" + JSONObject.quote(v)
                        + ";for(var i=0;i<e.options.length;i++){var o=e.options[i];if(o.value==v||o.text.trim()==v){e.selectedIndex=i;"
                        + "e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return o.text;}}return 'nooption';");
                if ("none".equals(r))
                    return error("No such select element.");
                if ("nooption".equals(r))
                    return error("No option with that value or text.");
                return text("Selected " + r);
            }
            case "setChecked": {
                boolean want = a.optBoolean("checked", true);
                String r = page("var e=T.pick(" + target(a) + ");if(!e)return 'none';return String(!!(e.checked||e.getAttribute('aria-checked')=='true'));");
                if ("none".equals(r))
                    return error("No such element.");
                if (Boolean.parseBoolean(r) != want)
                    return call("click", a);
                return text("Already " + (want ? "checked" : "unchecked"));
            }
            case "scroll": {
                int y = a.has("y") ? a.optInt("y") : 0;
                String dir = a.optString("direction", "down");
                page("var y=" + y + "||Math.round(innerHeight*0.8);window.scrollBy(0," + ("up".equals(dir) ? "-" : "") + "y);return '';");
                Thread.sleep(500);
                return text("Scrolled " + dir);
            }
            case "back":
                onMain(() -> {
                    if (web.canGoBack())
                        web.goBack();
                    return null;
                }, 5000);
                waitLoad(15_000);
                return text("Back on " + url());
            case "waitForSelector": {
                String sel = a.optString("selector");
                long end = SystemClock.uptimeMillis() + Math.min(a.optLong("timeout", 10_000), 60_000);
                while (SystemClock.uptimeMillis() < end) {
                    if ("1".equals(page("return document.querySelector(" + JSONObject.quote(sel) + ")?'1':'0';")))
                        return text("Found " + sel);
                    Thread.sleep(300);
                }
                return error("Timed out waiting for " + sel);
            }
            case "evaluate":
                return text(evaluate(a.optString("script", a.optString("expression", ""))));
            case "links":
                return text(page("var o=[];document.querySelectorAll('a[href]').forEach(function(e){if(o.length<300)o.push(T.label(e)+' -> '+e.href)});return o.join('\\n');"));
            case "getUrl":
                return text(url());
            case "acceptCookies": {
                String r = page("var re=/^(accept|accept all|allow all|agree|i agree|ok|got it|godkänn|acceptera|alle akzeptieren|tout accepter)/i;"
                        + "var b=T.all().filter(function(e){return re.test(T.label(e))})[0];if(!b)return 'none';b.click();return T.label(b);");
                return text("none".equals(r) ? "No cookie banner button found." : "Clicked " + r);
            }
            case "screenshot":
                return shot();
            case "consoleLogs": {
                StringBuilder s = new StringBuilder();
                synchronized (console) {
                    for (String l : console)
                        s.append(l).append('\n');
                }
                return text(s.length() == 0 ? "(no console messages)" : s.toString());
            }
            default:
                return error("Unknown tool " + tool);
            }
        } catch (Exception e) {
            return error("Browser error: " + e);
        }
    }

    void go(String url) throws Exception {
        ensure();
        if (!url.matches("(?i)^[a-z][a-z0-9+.-]*:.*"))
            url = "https://" + url;
        final String u = url;
        loading = true;
        onMain(() -> {
            web.loadUrl(u);
            return null;
        }, 5000);
        waitLoad(45_000);
    }
    /** Names the page title when the action moved to another page. */
    private String nav(String before) {
        try {
            String now = url();
            if (now.equals(before))
                return " (same page)";
            return ". Title: " + page("return document.title;");
        } catch (Exception e) {
            return "";
        }
    }
    String url() throws Exception {
        ensure();
        return onMain(() -> String.valueOf(web.getUrl()), 5000);
    }
    /** True when the page store holds a login-like cookie for this URL. */
    static boolean hasLogin(String url) {
        String ck = CookieManager.getInstance().getCookie(url);
        if (ck == null)
            return false;
        for (String p : ck.split(";")) {
            String n = p.split("=", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
            if (n.contains("sid") || n.contains("session") || n.contains("auth") || n.contains("token") || n.equals("li_at")
                    || n.equals("c_user") || n.equals("sessionid"))
                return true;
        }
        return false;
    }

    private String target(JSONObject a) {
        JSONObject t = new JSONObject();
        try {
            if (a.has("id"))
                t.put("id", a.opt("id"));
            if (a.has("nodeId"))
                t.put("id", a.opt("nodeId"));
            if (a.has("backendNodeId"))
                t.put("id", a.opt("backendNodeId"));
            if (a.has("selector"))
                t.put("selector", a.optString("selector"));
            if (a.has("text"))
                t.put("text", a.optString("text"));
        } catch (Exception ignored) {
        }
        return t.toString();
    }

    private String evaluate(String src) throws Exception {
        String k = "e" + SystemClock.uptimeMillis();
        String store = "function(x){window.__owl['" + k + "']=(function(){try{return JSON.stringify({v:x===undefined?null:x})}catch(e){return JSON.stringify({v:String(x)})}})()}";
        String err = "function(e){window.__owl['" + k + "']=JSON.stringify({err:String(e&&e.stack||e)})}";
        String asExpr = "(function(){window.__owl=window.__owl||{};try{Promise.resolve((function(){return (" + src + "\n)})()).then(" + store + "," + err + ")}catch(e){(" + err + ")(e)}})()";
        String asBody = "(function(){window.__owl=window.__owl||{};try{Promise.resolve((function(){" + src + "\n})()).then(" + store + "," + err + ")}catch(e){(" + err + ")(e)}})()";
        evalRaw(asExpr, 10_000);
        for (int pass = 0; pass < 2; pass++) {
            long end = SystemClock.uptimeMillis() + (pass == 0 ? 400 : 30_000);
            while (SystemClock.uptimeMillis() < end) {
                String r = unq(evalRaw("(window.__owl&&window.__owl['" + k + "'])||''", 5000));
                if (r != null && !r.isEmpty() && !"null".equals(r)) {
                    JSONObject o = new JSONObject(r);
                    if (o.has("err"))
                        return "Error: " + o.getString("err");
                    Object v = o.opt("v");
                    return v == null || v == JSONObject.NULL ? "undefined" : String.valueOf(v);
                }
                Thread.sleep(100);
            }
            if (pass == 0) // not an expression (a syntax error runs nothing): try it as a function body
                evalRaw(asBody, 10_000);
        }
        return "Error: no result (syntax error, or the code never finished)";
    }

    private void tap(float x, float y) throws Exception {
        onMain(() -> {
            long t = SystemClock.uptimeMillis();
            MotionEvent d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0);
            d.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            web.dispatchTouchEvent(d);
            d.recycle();
            MotionEvent u = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0);
            u.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            web.dispatchTouchEvent(u);
            u.recycle();
            return null;
        }, 5000);
    }
    private void key(String name) throws Exception {
        int code;
        switch (name.toLowerCase(java.util.Locale.ROOT)) {
        case "enter": case "return": code = KeyEvent.KEYCODE_ENTER; break;
        case "tab": code = KeyEvent.KEYCODE_TAB; break;
        case "escape": case "esc": code = KeyEvent.KEYCODE_ESCAPE; break;
        case "backspace": code = KeyEvent.KEYCODE_DEL; break;
        case "delete": code = KeyEvent.KEYCODE_FORWARD_DEL; break;
        case "arrowdown": case "down": code = KeyEvent.KEYCODE_DPAD_DOWN; break;
        case "arrowup": case "up": code = KeyEvent.KEYCODE_DPAD_UP; break;
        case "arrowleft": case "left": code = KeyEvent.KEYCODE_DPAD_LEFT; break;
        case "arrowright": case "right": code = KeyEvent.KEYCODE_DPAD_RIGHT; break;
        case "space": code = KeyEvent.KEYCODE_SPACE; break;
        case "pagedown": code = KeyEvent.KEYCODE_PAGE_DOWN; break;
        case "pageup": code = KeyEvent.KEYCODE_PAGE_UP; break;
        default: code = KeyEvent.KEYCODE_ENTER;
        }
        final int kc = code;
        onMain(() -> {
            web.requestFocus();
            long t = SystemClock.uptimeMillis();
            web.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, kc, 0));
            web.dispatchKeyEvent(new KeyEvent(t, t + 30, KeyEvent.ACTION_UP, kc, 0));
            return null;
        }, 5000);
    }
    private JSONObject shot() throws Exception {
        Bitmap b = onMain(() -> {
            Bitmap full = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(full);
            cv.translate(-web.getScrollX(), -web.getScrollY());
            web.draw(cv);
            int tw = Math.min(720, w);
            return Bitmap.createScaledBitmap(full, tw, Math.round(h * (tw / (float) w)), true);
        }, 10_000);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 70, out);
        JSONObject res = new JSONObject();
        res.put("content", new JSONArray().put(new JSONObject().put("type", "image").put("mimeType", "image/jpeg")
                                                       .put("data", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))));
        res.put("isError", false);
        return res;
    }

    static JSONObject text(String t) {
        try {
            return new JSONObject().put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", t)))
                    .put("isError", false);
        } catch (Exception e) {
            return new JSONObject();
        }
    }
    static JSONObject error(String t) {
        JSONObject o = text(t);
        try {
            o.put("isError", true);
        } catch (Exception ignored) {
        }
        return o;
    }

    // ------------------------------------------------------------------ tool list
    private static JSONObject tool(String name, String desc, String props, String... req) throws Exception {
        JSONObject schema = new JSONObject("{\"type\":\"object\",\"properties\":{" + props + "}}");
        if (req.length > 0)
            schema.put("required", new JSONArray(java.util.Arrays.asList(req)));
        return new JSONObject().put("name", name).put("description", desc).put("inputSchema", schema);
    }
    static JSONArray tools() {
        String id = "\"id\":{\"type\":\"integer\",\"description\":\"Element id from markdown/interactiveElements ([12])\"},"
                + "\"selector\":{\"type\":\"string\",\"description\":\"CSS selector (instead of id)\"},"
                + "\"text\":{\"type\":\"string\",\"description\":\"Visible text of the element (instead of id)\"}";
        JSONArray a = new JSONArray();
        try {
            a.put(tool("goto", "Open a URL in the browser (real Chrome engine; logins persist).", "\"url\":{\"type\":\"string\"}", "url"));
            a.put(tool("markdown", "Read the page as markdown with interactive elements numbered like [12] button \"Sign in\". Pass url to open and read in one call.",
                    "\"url\":{\"type\":\"string\"},\"maxChars\":{\"type\":\"integer\"}"));
            a.put(tool("interactiveElements", "List visible clickable/fillable elements with their ids.", ""));
            a.put(tool("findElement", "Find elements by visible text or CSS selector; returns ids.",
                    "\"text\":{\"type\":\"string\"},\"selector\":{\"type\":\"string\"}"));
            a.put(tool("click", "Click an element (a real tap). Waits for any navigation.", id));
            a.put(tool("fill", "Type a value into an input, textarea or editable element.", id + ",\"value\":{\"type\":\"string\"}", "value"));
            a.put(tool("press", "Press a key (Enter, Tab, Escape, Backspace, ArrowDown, ArrowUp, Space, PageDown), optionally after focusing an element.",
                    id + ",\"key\":{\"type\":\"string\"}", "key"));
            a.put(tool("selectOption", "Choose an option of a <select> by value or visible text.", id + ",\"value\":{\"type\":\"string\"}", "value"));
            a.put(tool("setChecked", "Check or uncheck a checkbox, radio or switch.", id + ",\"checked\":{\"type\":\"boolean\"}"));
            a.put(tool("scroll", "Scroll the page.", "\"direction\":{\"type\":\"string\",\"enum\":[\"down\",\"up\"]},\"y\":{\"type\":\"integer\"}"));
            a.put(tool("back", "Go back in history.", ""));
            a.put(tool("waitForSelector", "Wait until a CSS selector appears.", "\"selector\":{\"type\":\"string\"},\"timeout\":{\"type\":\"integer\"}", "selector"));
            a.put(tool("evaluate", "Run JavaScript in the page (an expression, or a function body using return; promises are awaited).",
                    "\"script\":{\"type\":\"string\"}", "script"));
            a.put(tool("links", "List the page's links.", ""));
            a.put(tool("getUrl", "Current URL.", ""));
            a.put(tool("acceptCookies", "Click a cookie-consent accept button if one is shown.", ""));
            a.put(tool("screenshot", "Screenshot of the visible page (only when the look matters; reading text is cheaper).", ""));
            a.put(tool("consoleLogs", "The page's recent console messages.", ""));
        } catch (Exception ignored) {
        }
        return a;
    }

    // ------------------------------------------------------------------ page library
    static final String LIB = "if(!window.__owlT){window.__owlT=(function(){var n=0;"
            + "function vis(e){var r=e.getBoundingClientRect();if(r.width<=0||r.height<=0)return false;var s=getComputedStyle(e);return s.visibility!='hidden'&&s.display!='none'&&s.opacity!='0';}"
            + "function inter(e){var t=e.tagName;if(/^(A|BUTTON|INPUT|SELECT|TEXTAREA|SUMMARY)$/.test(t))return !(t=='INPUT'&&e.type=='hidden');"
            + "var r=e.getAttribute('role');if(r&&/^(button|link|checkbox|radio|tab|menuitem|menuitemcheckbox|option|switch|textbox|combobox|searchbox|slider|treeitem)$/.test(r))return true;"
            + "if(e.isContentEditable&&e.hasAttribute('contenteditable'))return true;if(e.hasAttribute('onclick'))return true;"
            + "if(e.hasAttribute('tabindex')&&e.tabIndex>=0&&e.innerText&&e.innerText.length<80)return true;return false;}"
            + "function id(e){if(!e.__owlId){e.__owlId=++n;try{e.setAttribute('data-owl',e.__owlId)}catch(x){}}return e.__owlId;}"
            + "function label(e){var s=e.getAttribute('aria-label')||(e.tagName=='INPUT'||e.tagName=='TEXTAREA'?'':e.innerText)||e.placeholder||e.title||e.alt||e.getAttribute('name')||e.value||'';"
            + "if(!s&&e.labels&&e.labels[0])s=e.labels[0].innerText;return String(s).replace(/\\s+/g,' ').trim().slice(0,80);}"
            + "function desc(e){var t=e.tagName.toLowerCase(),r=e.getAttribute('role'),k=r||(t=='input'?'input '+(e.type||'text'):t),x='';"
            + "if(t=='input'||t=='textarea'){if(e.type=='checkbox'||e.type=='radio')x=e.checked?' [checked]':' [unchecked]';else if(e.value&&e.type!='password')x=' value=\"'+String(e.value).slice(0,40)+'\"';"
            + "if(e.placeholder&&label(e)!=e.placeholder)x+=' placeholder=\"'+e.placeholder.slice(0,40)+'\"';}"
            + "if(t=='select'&&e.selectedOptions&&e.selectedOptions[0])x=' selected=\"'+e.selectedOptions[0].text.trim().slice(0,40)+'\"';"
            + "if(e.disabled)x+=' [disabled]';if(t=='a'&&e.getAttribute('href'))x+=' -> '+e.href.slice(0,100);return '['+id(e)+'] '+k+' \"'+label(e)+'\"'+x;}"
            + "function docs(){var d=[document];document.querySelectorAll('iframe').forEach(function(f){try{if(f.contentDocument)d.push(f.contentDocument)}catch(x){}});return d;}"
            + "function all(){var o=[];docs().forEach(function(d){d.querySelectorAll('*').forEach(function(e){if(inter(e)&&vis(e))o.push(e)})});return o;}"
            + "function md(max){var out=[],len=0;function push(s){if(len>max)return;out.push(s);len+=s.length;}"
            + "function walk(node,depth){if(len>max)return;if(node.nodeType==3){var t=node.nodeValue.replace(/\\s+/g,' ');if(t.trim())push(t);return;}"
            + "if(node.nodeType!=1)return;var e=node,t=e.tagName;if(/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|SVG|HEAD|META|LINK)$/.test(t))return;"
            + "var s=getComputedStyle(e);if(s.display=='none'||s.visibility=='hidden')return;"
            + "if(inter(e)&&vis(e)&&t!='A'){push(' '+desc(e)+' ');return;}"
            + "if(t=='A'&&vis(e)){var l=label(e);push(' ['+id(e)+'] ['+l+']('+(e.href||'').slice(0,120)+') ');return;}"
            + "if(t=='IMG'){if(e.alt)push(' ![' + e.alt.slice(0,60) + '] ');return;}"
            + "if(t=='IFRAME'){try{if(e.contentDocument&&e.contentDocument.body)walk(e.contentDocument.body,depth)}catch(x){}return;}"
            + "var h=/^H([1-6])$/.exec(t),blk=/^(P|DIV|SECTION|ARTICLE|MAIN|HEADER|FOOTER|NAV|ASIDE|UL|OL|TABLE|FORM|FIELDSET|DL|BLOCKQUOTE|PRE|TR|BR|HR|DIALOG)$/.test(t)||s.display=='block'||s.display=='flex'||s.display=='grid';"
            + "if(h)push('\\n\\n'+'######'.slice(0,+h[1])+' ');else if(t=='LI')push('\\n- ');else if(t=='TD'||t=='TH')push(' | ');else if(blk)push('\\n');"
            + "for(var c=e.firstChild;c;c=c.nextSibling)walk(c,depth+1);if(e.shadowRoot)for(var c2=e.shadowRoot.firstChild;c2;c2=c2.nextSibling)walk(c2,depth+1);"
            + "if(h||blk)push('\\n');}"
            + "walk(document.body||document.documentElement,0);var r=out.join('').replace(/[ \\t]+\\n/g,'\\n').replace(/\\n{3,}/g,'\\n\\n').replace(/ {2,}/g,' ').trim();"
            + "return (document.title?'# '+document.title+'\\n\\n':'')+(len>max?r.slice(0,max)+'\\n\\n[truncated: scroll or use findElement for more]':r);}"
            + "function pick(t){if(t.id!=null){var q='[data-owl=\"'+t.id+'\"]',f=null;docs().forEach(function(d){f=f||d.querySelector(q)});if(f)return f;}"
            + "if(t.selector){try{return document.querySelector(t.selector)}catch(x){}}"
            + "if(t.text){var w=t.text.toLowerCase();return all().filter(function(e){return label(e).toLowerCase()==w})[0]||all().filter(function(e){return label(e).toLowerCase().indexOf(w)>=0})[0];}return null;}"
            + "return {all:all,desc:desc,md:md,pick:pick,label:label};})();}";
}
