package dev.pocketcode.studio;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Minimal streamable-HTTP MCP client: initialize, then tools/list. Used to show a server's tools and status. */
final class McpProbe {
    private McpProbe() {}

    static List<String> tools(String url, JSONObject headers) throws Exception {
        String[] session = {null};
        call(url, headers, session, new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
                .put("params", new JSONObject().put("protocolVersion", "2025-03-26").put("capabilities", new JSONObject())
                        .put("clientInfo", new JSONObject().put("name", "Owlbit").put("version", "1"))));
        try {
            call(url, headers, session, new JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"));
        } catch (Exception ignored) {
        }
        JSONObject r = call(url, headers, session, new JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list"));
        List<String> out = new ArrayList<>();
        JSONArray t = r == null ? null : r.optJSONObject("result") == null ? null : r.optJSONObject("result").optJSONArray("tools");
        if (t != null) for (int i = 0; i < t.length(); i++) out.add(t.getJSONObject(i).optString("name"));
        return out;
    }

    private static JSONObject call(String url, JSONObject headers, String[] session, JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(15000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json, text/event-stream");
        if (session[0] != null) c.setRequestProperty("Mcp-Session-Id", session[0]);
        if (headers != null)
            for (Iterator<String> it = headers.keys(); it.hasNext(); ) {
                String k = it.next();
                c.setRequestProperty(k, headers.optString(k));
            }
        c.getOutputStream().write(body.toString().getBytes(StandardCharsets.UTF_8));
        int code = c.getResponseCode();
        String sid = c.getHeaderField("Mcp-Session-Id");
        if (sid != null) session[0] = sid;
        if (code == 401 || code == 403) throw new Exception("token missing or not accepted");
        if (code == 202 || code == 204) return null;
        if (code >= 400) throw new Exception("server answered " + code);
        String type = String.valueOf(c.getContentType());
        InputStream in = c.getInputStream();
        if (type.contains("event-stream")) {
            // read events until the response for our id arrives
            StringBuilder line = new StringBuilder();
            int b;
            Object id = body.opt("id");
            while ((b = in.read()) != -1) {
                if (b != '\n') { line.append((char) b); continue; }
                String l = new String(line.toString().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8).trim();
                line.setLength(0);
                if (!l.startsWith("data:")) continue;
                JSONObject o = new JSONObject(l.substring(5).trim());
                if (id == null || String.valueOf(id).equals(String.valueOf(o.opt("id")))) {
                    c.disconnect();
                    if (o.has("error")) throw new Exception(o.getJSONObject("error").optString("message"));
                    return o;
                }
            }
            return null;
        }
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) bo.write(buf, 0, n);
        String s = bo.toString("UTF-8").trim();
        if (s.isEmpty()) return null;
        JSONObject o = new JSONObject(s);
        if (o.has("error")) throw new Exception(o.getJSONObject("error").optString("message"));
        return o;
    }
}
