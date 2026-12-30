package dev.pocketcode.studio;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.util.Log;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.*;
import java.io.File;
import org.json.*;

/**
 * Full-screen live Co mode view: a local page (res/raw/co.html, our own HTML/CSS/JS) in a WebView. The page polls
 * {@link Source#state} and {@link Source#log} through a JavaScript bridge, so it updates in real time while the run
 * works, and sends messages / pause / stop back through the same bridge.
 */
final class CoView {
    interface Source {
        String state(int since);
        String log(String name, int since);
        void send(String text);
        void control(String name, String action);
        boolean isLive();
    }

    /** A finished run read back from its state.json (read-only). */
    static final class Saved implements Source {
        final JSONObject o;
        Saved(JSONObject o) {
            this.o = o;
        }
        public String state(int since) {
            try {
                JSONObject c = new JSONObject(o.toString());
                c.remove("logs");
                JSONArray ps = o.optJSONArray("posts"), out = new JSONArray();
                for (int i = 0; ps != null && i < ps.length(); i++)
                    if (ps.getJSONObject(i).optInt("n") > since)
                        out.put(ps.get(i));
                c.put("posts", out).put("live", false).put("now", System.currentTimeMillis());
                return c.toString();
            } catch (JSONException e) {
                return "{}";
            }
        }
        public String log(String name, int since) {
            JSONObject logs = o.optJSONObject("logs");
            JSONArray arr = logs == null ? null : logs.optJSONArray(name), out = new JSONArray();
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject e = arr.optJSONObject(i);
                if (e != null && e.optInt("i") >= since)
                    out.put(e);
            }
            try {
                return new JSONObject().put("entries", out).put("count", arr == null ? 0 : arr.length() == 0 ? 0
                        : arr.optJSONObject(arr.length() - 1).optInt("i") + 1).toString();
            } catch (JSONException e) {
                return "{\"entries\":[],\"count\":0}";
            }
        }
        public void send(String text) {}
        public void control(String name, String action) {}
        public boolean isLive() {
            return false;
        }
    }

    static Source saved(File dir) {
        try {
            File f = new File(dir, "state.json");
            if (!f.isFile())
                return null;
            return new Saved(new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8")));
        } catch (Exception e) {
            return null;
        }
    }
    static String cap(String s) {
        return s == null || s.isEmpty() ? "" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    final class Bridge {
        @JavascriptInterface
        public String state(int since) {
            return src.state(since);
        }
        @JavascriptInterface
        public String log(String name, int since) {
            return src.log(name, since);
        }
        @JavascriptInterface
        public void send(String text) {
            src.send(text);
        }
        @JavascriptInterface
        public void control(String name, String action) {
            src.control(name, action);
        }
        @JavascriptInterface
        public void close() {
            a.runOnUiThread(() -> d.dismiss());
        }
        @JavascriptInterface
        public float fontScale() {
            return a.ts(1f);
        }
    }

    final MainActivity a;
    final Source src;
    Dialog d;
    WebView web;
    static CoView showing;

    /** Serves the page and its fonts from app resources; everything else is blocked (the page is offline). */
    WebResourceResponse serve(android.net.Uri u) {
        try {
            if ("pocket.local".equals(u.getHost())) {
                String path = u.getPath() == null ? "" : u.getPath();
                android.content.res.Resources res = a.getResources();
                if (path.equals("/co.html")) {
                    int id = res.getIdentifier("co", "raw", a.getPackageName());
                    return new WebResourceResponse("text/html", "UTF-8", res.openRawResource(id));
                }
                if (path.startsWith("/font/") && path.endsWith(".ttf")) {
                    String name = path.substring(6, path.length() - 4);
                    int id = res.getIdentifier(name, "font", a.getPackageName());
                    if (id != 0) {
                        WebResourceResponse w = new WebResourceResponse("font/ttf", null, res.openRawResource(id));
                        w.setResponseHeaders(java.util.Collections.singletonMap("Access-Control-Allow-Origin", "*"));
                        return w;
                    }
                }
            }
        } catch (Exception e) {
            Log.w("CoView", "serve " + u, e);
        }
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not found", null,
                new java.io.ByteArrayInputStream(new byte[0]));
    }

    CoView(MainActivity a, Source src) {
        this.a = a;
        this.src = src;
    }

    static void open(MainActivity a, Source src) {
        if (src == null) {
            a.tip("This Co mode run has no saved view");
            return;
        }
        new CoView(a, src).show();
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    void show() {
        d = new Dialog(a, android.R.style.Theme_Black_NoTitleBar);
        web = new WebView(a);
        web.setBackgroundColor(0xff070708);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        web.addJavascriptInterface(new Bridge(), "Pocket");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i("CoView", m.message() + " @" + m.lineNumber());
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return true;
            }
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return serve(r.getUrl());
            }
        });
        web.loadUrl("https://pocket.local/co.html");
        // Edge-to-edge (forced on Android 15+): the live view sits inside the system bars, display cutout and
        // keyboard via padding on a host frame, in portrait and landscape.
        android.widget.FrameLayout host = new android.widget.FrameLayout(a);
        host.setBackgroundColor(0xff070708);
        host.addView(web, new android.widget.FrameLayout.LayoutParams(-1, -1));
        Ui.fitInsets(host, Ui.SIDE_ALL, true);
        d.setContentView(host);
        d.setOnKeyListener((dialog, code, ev) -> {
            if (code == KeyEvent.KEYCODE_BACK && ev.getAction() == KeyEvent.ACTION_UP) {
                web.evaluateJavascript("window.goBack ? goBack() : false", r -> {
                    if (!"true".equals(r))
                        d.dismiss();
                });
                return true;
            }
            return code == KeyEvent.KEYCODE_BACK;
        });
        d.setOnDismissListener(x -> {
            showing = null;
            web.removeJavascriptInterface("Pocket");
            web.destroy();
        });
        Window w = d.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(0xff070708));
        Ui.edgeToEdge(w);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        w.setWindowAnimations(a.sheetAnim());
        showing = this;
        d.show();
        w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
    }
}
