package dev.pocketcode.studio;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.ConnectivityManager;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.*;

/**
 * Memory palace: a native port of MemPalace's model (https://github.com/MemPalace/mempalace, MIT) for the phone,
 * where its Python/ChromaDB stack can't run. Every finished conversation turn is stored verbatim (never summarized)
 * as a "drawer"; drawers live in "wings" (one per project) and "rooms" (one per chat), so searches can be scoped.
 * Retrieval is hybrid like MemPalace's: semantic search with all-MiniLM-L6-v2 (ONNX, on the phone, no API calls)
 * plus a full-text keyword boost. Until the 23 MB model is downloaded, search is full-text only. Each agent can keep
 * a diary in its wing (MemPalace "agents"). One SQLite file, safe across the app and MCP-front processes.
 */
final class Palace {
    private Palace() {}

    static final String MODEL_BASE = "https://huggingface.co/Xenova/all-MiniLM-L6-v2/resolve/main/";
    static final int DIM = 384, MAX_TOKENS = 256, CHUNK = 900, OVERLAP = 120, SCAN = 6000;
    private static Helper helper;
    private static boolean fts = true;
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "palace");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    /** "" (idle) | "downloading" | "waiting for Wi-Fi" | error text. */
    static volatile String modelState = "";

    /** One stored piece of verbatim text. */
    static final class Drawer {
        long id, created;
        String wing = "", room = "", chat = "", kind = "", agent = "", text = "";
        double score;
        JSONObject json(boolean full) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id).put("wing", wing).put("room", room).put("kind", kind)
                        .put("when", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date(created)))
                        .put("text", full || text.length() <= 1500 ? text : text.substring(0, 1500) + "…");
                if (!agent.isEmpty()) o.put("agent", agent);
                if (!chat.isEmpty()) o.put("chat", chat);
                if (score > 0) o.put("score", Math.round(score * 1000) / 1000.0);
            } catch (JSONException ignored) {
            }
            return o;
        }
    }

    private static final class Helper extends SQLiteOpenHelper {
        Helper(Context c) {
            super(c, "palace.db", null, 1);
            setWriteAheadLoggingEnabled(true);
        }
        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE drawers (id INTEGER PRIMARY KEY AUTOINCREMENT, wing TEXT NOT NULL, room TEXT NOT NULL "
                    + "DEFAULT '', chat TEXT NOT NULL DEFAULT '', kind TEXT NOT NULL, agent TEXT NOT NULL DEFAULT '', "
                    + "text TEXT NOT NULL, created INTEGER NOT NULL, emb BLOB)");
            db.execSQL("CREATE INDEX drawers_wing ON drawers(wing, room, created)");
            db.execSQL("CREATE INDEX drawers_chat ON drawers(chat)");
            try {
                db.execSQL("CREATE VIRTUAL TABLE drawers_fts USING fts4(text, wing, room)");
            } catch (Exception ignored) {
            }
        }
        @Override public void onUpgrade(SQLiteDatabase db, int o, int n) {}
        @Override public void onOpen(SQLiteDatabase db) {
            try (Cursor c = db.rawQuery("SELECT 1 FROM sqlite_master WHERE name='drawers_fts'", null)) {
                fts = c.moveToFirst();
            }
        }
    }

    private static synchronized SQLiteDatabase db(Context c) {
        if (helper == null) {
            Context app = c != null ? c.getApplicationContext() : AppTools.app;
            if (app == null) throw new IllegalStateException("Memory not ready");
            helper = new Helper(app);
        }
        return helper.getWritableDatabase();
    }

    // ------------------------------------------------------------------ writes
    /** After a finished turn: the user's message and the reply, verbatim, into wing = project, room = chat title. */
    static void saveTurn(Context c, String project, String chatTitle, String chat, String user, String reply) {
        if (!MemoryStore.enabled(c)) return;
        String u = user == null ? "" : user.trim(), r = reply == null ? "" : reply.trim();
        if (u.isEmpty() && r.isEmpty()) return;
        Context app = c.getApplicationContext();
        String text = (u.isEmpty() ? "" : "User: " + u + "\n\n") + (r.isEmpty() ? "" : "Assistant: " + r);
        WORK.execute(() -> {
            try {
                add(app, project, chatTitle, chat, "turn", "", text);
                embedPending(app);
            } catch (Exception ignored) {
            }
        });
    }

    /** A finished exchange already laid out as "User: … Assistant: …", filed off the main thread. */
    static void saveText(Context c, String project, String chatTitle, String chat, String text) {
        if (!MemoryStore.enabled(c) || text == null || text.trim().isEmpty()) return;
        Context app = c.getApplicationContext();
        WORK.execute(() -> {
            try {
                add(app, project, chatTitle, chat, "turn", "", text);
                embedPending(app);
            } catch (Exception ignored) {
            }
        });
    }

    /** Stores text (split into overlapping chunks when long); returns the first drawer's id. */
    static long add(Context c, String wing, String room, String chat, String kind, String agent, String text) {
        text = redact(text == null ? "" : text.trim());
        if (text.isEmpty()) throw new IllegalArgumentException("text is empty");
        wing = name(wing, "general");
        room = name(room, "");
        SQLiteDatabase db = db(c);
        long first = -1, now = System.currentTimeMillis();
        db.beginTransaction();
        try {
            for (String part : chunks(text)) {
                ContentValues v = new ContentValues();
                v.put("wing", wing);
                v.put("room", room);
                v.put("chat", chat == null ? "" : chat);
                v.put("kind", kind);
                v.put("agent", agent == null ? "" : agent.trim());
                v.put("text", part);
                v.put("created", now);
                long id = db.insert("drawers", null, v);
                if (first < 0) first = id;
                if (fts) {
                    ContentValues f = new ContentValues();
                    f.put("docid", id);
                    f.put("text", part);
                    f.put("wing", wing);
                    f.put("room", room);
                    db.insert("drawers_fts", null, f);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return first;
    }

    static boolean forget(Context c, long id) {
        SQLiteDatabase db = db(c);
        if (fts) db.delete("drawers_fts", "docid=?", new String[] {"" + id});
        return db.delete("drawers", "id=?", new String[] {"" + id}) > 0;
    }

    /** When a chat is deleted, its conversation leaves the palace too. */
    static void forgetChat(Context c, String chat) {
        if (chat == null || chat.isEmpty()) return;
        Context app = c.getApplicationContext();
        WORK.execute(() -> {
            try {
                SQLiteDatabase db = db(app);
                if (fts) db.execSQL("DELETE FROM drawers_fts WHERE docid IN (SELECT id FROM drawers WHERE chat=?)", new Object[] {chat});
                db.delete("drawers", "chat=?", new String[] {chat});
            } catch (Exception ignored) {
            }
        });
    }

    static void clear(Context c) {
        SQLiteDatabase db = db(c);
        db.delete("drawers", null, null);
        if (fts) db.delete("drawers_fts", null, null);
    }

    // ------------------------------------------------------------------ reads
    static int count(Context c) {
        try (Cursor k = db(c).rawQuery("SELECT COUNT(*) FROM drawers", null)) {
            return k.moveToFirst() ? k.getInt(0) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /** Wings with their rooms and drawer counts, newest activity first. */
    static JSONArray wings(Context c, String only) throws JSONException {
        LinkedHashMap<String, JSONObject> out = new LinkedHashMap<>();
        String sql = "SELECT wing, room, COUNT(*), MAX(created) FROM drawers" + (only.isEmpty() ? "" : " WHERE wing=?")
                + " GROUP BY wing, room ORDER BY MAX(created) DESC";
        try (Cursor k = db(c).rawQuery(sql, only.isEmpty() ? null : new String[] {only})) {
            while (k.moveToNext()) {
                JSONObject w = out.get(k.getString(0));
                if (w == null) {
                    w = new JSONObject().put("wing", k.getString(0)).put("drawers", 0).put("rooms", new JSONArray());
                    out.put(k.getString(0), w);
                }
                w.put("drawers", w.getInt("drawers") + k.getInt(2));
                JSONArray rooms = w.getJSONArray("rooms");
                if (rooms.length() < 40) rooms.put(new JSONObject().put("room", k.getString(1)).put("drawers", k.getInt(2)));
            }
        }
        JSONArray a = new JSONArray();
        for (JSONObject w : out.values()) a.put(w);
        return a;
    }

    /** Hybrid search: cosine similarity on MiniLM vectors plus a keyword boost; keyword-only until the model is in. */
    static List<Drawer> search(Context c, String query, String wing, String room, String kind, String agent, int limit) {
        query = query == null ? "" : query.trim();
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<String> args = new ArrayList<>();
        if (wing != null && !wing.trim().isEmpty()) { where.append(" AND wing=?"); args.add(name(wing, "")); }
        if (room != null && !room.trim().isEmpty()) { where.append(" AND room=?"); args.add(name(room, "")); }
        if (kind != null && !kind.isEmpty()) { where.append(" AND kind=?"); args.add(kind); }
        if (agent != null && !agent.trim().isEmpty()) { where.append(" AND agent=?"); args.add(agent.trim()); }
        SQLiteDatabase db = db(c);
        String cols = "SELECT id, wing, room, chat, kind, agent, text, created";
        if (query.isEmpty()) {
            List<Drawer> out = new ArrayList<>();
            try (Cursor k = db.rawQuery(cols + " FROM drawers" + where + " ORDER BY created DESC, id DESC LIMIT " + limit,
                         args.toArray(new String[0]))) {
                while (k.moveToNext()) out.add(row(k));
            }
            return out;
        }
        Map<Long, Drawer> hits = new HashMap<>();
        // keyword candidates
        Set<Long> keyword = new HashSet<>();
        String match = ftsQuery(query);
        if (fts && !match.isEmpty()) {
            List<String> a2 = new ArrayList<>();
            a2.add(match);
            a2.addAll(args);
            try (Cursor k = db.rawQuery(cols + " FROM drawers" + where.toString().replace(" WHERE 1=1",
                                 " WHERE id IN (SELECT docid FROM drawers_fts WHERE drawers_fts MATCH ?)")
                                 + " ORDER BY created DESC LIMIT 200", a2.toArray(new String[0]))) {
                while (k.moveToNext()) { Drawer d = row(k); hits.put(d.id, d); keyword.add(d.id); }
            } catch (Exception ignored) {
            }
        }
        if (keyword.isEmpty()) { // LIKE fallback on the longest word
            String w = "";
            for (String s : query.split("\\s+")) if (s.length() > w.length()) w = s;
            if (w.length() >= 3) {
                List<String> a2 = new ArrayList<>(args);
                a2.add("%" + w + "%");
                try (Cursor k = db.rawQuery(cols + " FROM drawers" + where + " AND text LIKE ? ORDER BY created DESC LIMIT 100",
                             a2.toArray(new String[0]))) {
                    while (k.moveToNext()) { Drawer d = row(k); hits.put(d.id, d); keyword.add(d.id); }
                }
            }
        }
        float[] q = null;
        try {
            if (Embedder.ready(c)) q = Embedder.get(c).embed(query);
        } catch (Throwable ignored) {
        }
        if (q != null) {
            try (Cursor k = db.rawQuery("SELECT id, emb FROM drawers" + where + " AND emb IS NOT NULL ORDER BY created DESC LIMIT " + SCAN,
                         args.toArray(new String[0]))) {
                Map<Long, Double> sims = new HashMap<>();
                while (k.moveToNext()) {
                    float[] v = floats(k.getBlob(1));
                    if (v.length != DIM) continue;
                    double s = 0;
                    for (int i = 0; i < DIM; i++) s += q[i] * v[i];
                    sims.put(k.getLong(0), s);
                }
                List<Map.Entry<Long, Double>> top = new ArrayList<>(sims.entrySet());
                for (Map.Entry<Long, Double> e : top) if (keyword.contains(e.getKey())) e.setValue(e.getValue() + 0.15);
                Collections.sort(top, (x, y) -> Double.compare(y.getValue(), x.getValue()));
                List<Drawer> out = new ArrayList<>();
                for (Map.Entry<Long, Double> e : top) {
                    if (out.size() >= limit) break;
                    Drawer d = hits.get(e.getKey());
                    if (d == null) d = get(db, e.getKey());
                    if (d == null) continue;
                    d.score = e.getValue();
                    out.add(d);
                }
                // keyword hits whose vectors aren't computed yet still count
                for (long id : keyword) {
                    if (out.size() >= limit) break;
                    if (!sims.containsKey(id)) { Drawer d = hits.get(id); d.score = 0.15; out.add(d); }
                }
                return out;
            }
        }
        List<Drawer> out = new ArrayList<>(hits.values());
        Collections.sort(out, (x, y) -> Long.compare(y.created, x.created));
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    /** MemPalace "wake-up": a short map of the palace for the system prompt (no drawer text, just where things are). */
    static String instructions(Context c) {
        if (!MemoryStore.enabled(c)) return "";
        StringBuilder map = new StringBuilder();
        try {
            JSONArray w = wings(c, "");
            for (int i = 0; i < w.length() && i < 12; i++) {
                JSONObject o = w.getJSONObject(i);
                map.append("- ").append(o.getString("wing")).append(" (").append(o.getInt("drawers")).append(" drawers, ")
                        .append(o.getJSONArray("rooms").length()).append(" rooms)\n");
            }
        } catch (Exception ignored) {
        }
        return "\n# Memory palace\n\nEvery finished turn of every chat is kept verbatim in the memory palace: wing = project "
                + "(your project folder name), room = chat title. Wings so far:\n"
                + (map.length() == 0 ? "- (empty yet)\n" : map.toString())
                + "\nBefore answering anything that depends on earlier conversations or work (\"last time\", \"like "
                + "before\", past decisions, why something was done, what was tried), call `owlbit_palace_search` first, "
                + "scoped to the current project's wing; widen to all wings if nothing fits. Quote what you find instead "
                + "of guessing. Use `owlbit_palace_add` to file something worth keeping verbatim that isn't in a chat "
                + "(a decision, a spec, a result). Per-project agent: if this project has an agent name (AGENTS.md or the "
                + "user named one), act as that agent, read its diary with `owlbit_palace_diary_read` when you start "
                + "work here, and after meaningful work write one short entry with `owlbit_palace_diary_write` (what was "
                + "done, decisions, next steps). Don't announce routine saves or searches.\n";
    }

    // ------------------------------------------------------------------ embeddings
    /** Computes missing vectors (newest first) once the model is available; downloads it on unmetered networks. */
    static void embedPending(Context c) {
        if (!Embedder.ready(c)) {
            if (unmetered(c)) download(c, null);
            else if (modelState.isEmpty()) modelState = "waiting for Wi-Fi";
            return;
        }
        Embedder e;
        try {
            e = Embedder.get(c);
        } catch (Throwable t) {
            modelState = "Search model failed: " + t.getMessage();
            return;
        }
        SQLiteDatabase db = db(c);
        for (int round = 0; round < 50; round++) {
            List<long[]> ids = new ArrayList<>();
            List<String> texts = new ArrayList<>();
            try (Cursor k = db.rawQuery("SELECT id, text FROM drawers WHERE emb IS NULL ORDER BY id DESC LIMIT 32", null)) {
                while (k.moveToNext()) { ids.add(new long[] {k.getLong(0)}); texts.add(k.getString(1)); }
            }
            if (ids.isEmpty()) return;
            for (int i = 0; i < ids.size(); i++) {
                ContentValues v = new ContentValues();
                try {
                    v.put("emb", bytes(e.embed(texts.get(i))));
                } catch (Throwable t) {
                    v.put("emb", new byte[0]); // never retried in a loop
                }
                db.update("drawers", v, "id=?", new String[] {"" + ids.get(i)[0]});
            }
        }
    }

    static boolean unmetered(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.getActiveNetworkInfo() != null && cm.getActiveNetworkInfo().isConnected()
                    && !cm.isActiveNetworkMetered();
        } catch (Exception e) {
            return false;
        }
    }

    /** Fetches the model (23 MB) and vocabulary into files/palace/minilm; onChange (may be null) runs on this thread. */
    static void download(Context c, Runnable onChange) {
        if ("downloading".equals(modelState) || Embedder.ready(c)) return;
        modelState = "downloading";
        if (onChange != null) onChange.run();
        Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                File d = Embedder.dir(app);
                Project.mkdir(d);
                fetch(MODEL_BASE + "vocab.txt", new File(d, "vocab.txt"));
                fetch(MODEL_BASE + "onnx/model_quantized.onnx", new File(d, "model.onnx"));
                modelState = "";
                WORK.execute(() -> embedPending(app));
            } catch (Exception e) {
                modelState = "Couldn't download the search model: " + e.getMessage();
            }
            if (onChange != null) onChange.run();
        }, "palace-download").start();
    }

    private static void fetch(String url, File to) throws IOException {
        if (to.isFile() && to.length() > 0) return;
        File part = new File(to.getPath() + ".part");
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(20000);
        h.setReadTimeout(60000);
        h.setInstanceFollowRedirects(true);
        if (h.getResponseCode() != 200) throw new IOException("HTTP " + h.getResponseCode());
        try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(part)) {
            byte[] b = new byte[65536];
            for (int n; (n = in.read(b)) > 0;) out.write(b, 0, n);
        } finally {
            h.disconnect();
        }
        if (!part.renameTo(to)) throw new IOException("rename failed");
    }

    /** all-MiniLM-L6-v2 with a BERT WordPiece tokenizer (uncased), mean pooling, L2-normalized: MemPalace's minilm. */
    static final class Embedder {
        private static Embedder one;
        final OrtEnvironment env;
        final OrtSession session;
        final Map<String, Integer> vocab = new HashMap<>();
        final boolean typeIds;
        final int cls, sep, unk;

        static File dir(Context c) {
            return new File(c.getApplicationContext().getFilesDir(), "palace/minilm");
        }
        static boolean ready(Context c) {
            File d = dir(c);
            return new File(d, "model.onnx").isFile() && new File(d, "vocab.txt").isFile();
        }
        static synchronized Embedder get(Context c) throws Exception {
            if (one == null) one = new Embedder(dir(c));
            return one;
        }
        private Embedder(File d) throws Exception {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(new File(d, "vocab.txt")), "UTF-8"))) {
                int i = 0;
                for (String l; (l = r.readLine()) != null; i++) vocab.put(l, i);
            }
            cls = vocab.getOrDefault("[CLS]", 101);
            sep = vocab.getOrDefault("[SEP]", 102);
            unk = vocab.getOrDefault("[UNK]", 100);
            env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions o = new OrtSession.SessionOptions();
            o.setIntraOpNumThreads(2);
            session = env.createSession(new File(d, "model.onnx").getPath(), o);
            typeIds = session.getInputNames().contains("token_type_ids");
        }

        synchronized float[] embed(String text) throws Exception {
            List<Integer> ids = new ArrayList<>();
            ids.add(cls);
            for (String w : basic(text)) {
                for (int t : wordpiece(w)) {
                    if (ids.size() >= MAX_TOKENS - 1) break;
                    ids.add(t);
                }
                if (ids.size() >= MAX_TOKENS - 1) break;
            }
            ids.add(sep);
            int n = ids.size();
            long[] in = new long[n], mask = new long[n], type = new long[n];
            for (int i = 0; i < n; i++) { in[i] = ids.get(i); mask[i] = 1; }
            long[] shape = {1, n};
            Map<String, OnnxTensor> inputs = new HashMap<>();
            try (OnnxTensor a = OnnxTensor.createTensor(env, LongBuffer.wrap(in), shape);
                 OnnxTensor b = OnnxTensor.createTensor(env, LongBuffer.wrap(mask), shape);
                 OnnxTensor t = OnnxTensor.createTensor(env, LongBuffer.wrap(type), shape)) {
                inputs.put("input_ids", a);
                inputs.put("attention_mask", b);
                if (typeIds) inputs.put("token_type_ids", t);
                try (OrtSession.Result r = session.run(inputs)) {
                    float[][][] h = (float[][][]) r.get(0).getValue();
                    float[] v = new float[DIM];
                    for (int i = 0; i < n; i++) for (int j = 0; j < DIM; j++) v[j] += h[0][i][j];
                    double norm = 0;
                    for (int j = 0; j < DIM; j++) { v[j] /= n; norm += v[j] * v[j]; }
                    norm = Math.sqrt(norm);
                    if (norm > 0) for (int j = 0; j < DIM; j++) v[j] /= norm;
                    return v;
                }
            }
        }

        /** BERT basic tokenizer: lowercase, strip accents, split on whitespace, punctuation and CJK characters. */
        static List<String> basic(String text) {
            String s = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
            List<String> out = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            for (int i = 0; i < s.length();) {
                int cp = s.codePointAt(i);
                i += Character.charCount(cp);
                int type = Character.getType(cp);
                if (type == Character.NON_SPACING_MARK || cp == 0 || cp == 0xfffd || Character.isISOControl(cp) && !Character.isWhitespace(cp))
                    continue;
                if (Character.isWhitespace(cp)) {
                    if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
                } else if (punct(cp, type) || cjk(cp)) {
                    if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
                    out.add(new String(Character.toChars(cp)));
                } else
                    cur.appendCodePoint(cp);
            }
            if (cur.length() > 0) out.add(cur.toString());
            return out;
        }
        private static boolean punct(int cp, int type) {
            if (cp >= 33 && cp <= 47 || cp >= 58 && cp <= 64 || cp >= 91 && cp <= 96 || cp >= 123 && cp <= 126) return true;
            return type == Character.CONNECTOR_PUNCTUATION || type == Character.DASH_PUNCTUATION
                    || type == Character.START_PUNCTUATION || type == Character.END_PUNCTUATION
                    || type == Character.INITIAL_QUOTE_PUNCTUATION || type == Character.FINAL_QUOTE_PUNCTUATION
                    || type == Character.OTHER_PUNCTUATION;
        }
        private static boolean cjk(int cp) {
            return cp >= 0x4E00 && cp <= 0x9FFF || cp >= 0x3400 && cp <= 0x4DBF || cp >= 0x20000 && cp <= 0x2A6DF
                    || cp >= 0xF900 && cp <= 0xFAFF || cp >= 0x2F800 && cp <= 0x2FA1F;
        }
        /** Greedy longest-match-first WordPiece. */
        List<Integer> wordpiece(String w) {
            List<Integer> out = new ArrayList<>();
            if (w.length() > 100) { out.add(unk); return out; }
            int start = 0;
            while (start < w.length()) {
                int end = w.length();
                Integer hit = null;
                while (start < end) {
                    String sub = (start > 0 ? "##" : "") + w.substring(start, end);
                    hit = vocab.get(sub);
                    if (hit != null) break;
                    end--;
                }
                if (hit == null) { out.clear(); out.add(unk); return out; }
                out.add(hit);
                start = end;
            }
            return out;
        }
    }

    // ------------------------------------------------------------------ helpers
    private static Drawer row(Cursor k) {
        Drawer d = new Drawer();
        d.id = k.getLong(0);
        d.wing = k.getString(1);
        d.room = k.getString(2);
        d.chat = k.getString(3);
        d.kind = k.getString(4);
        d.agent = k.getString(5);
        d.text = k.getString(6);
        d.created = k.getLong(7);
        return d;
    }
    private static Drawer get(SQLiteDatabase db, long id) {
        try (Cursor k = db.rawQuery("SELECT id, wing, room, chat, kind, agent, text, created FROM drawers WHERE id=?",
                     new String[] {"" + id})) {
            return k.moveToFirst() ? row(k) : null;
        }
    }
    static String name(String s, String dflt) {
        s = s == null ? "" : s.trim().replaceAll("\\s+", " ");
        if (s.length() > 120) s = s.substring(0, 120);
        return s.isEmpty() ? dflt : s;
    }
    /** Overlapping chunks so long turns stay searchable past the model's 256-token window. */
    static List<String> chunks(String t) {
        List<String> out = new ArrayList<>();
        if (t.length() <= CHUNK + OVERLAP) { out.add(t); return out; }
        int i = 0;
        while (i < t.length()) {
            int end = Math.min(t.length(), i + CHUNK);
            if (end < t.length()) { // break at a paragraph, line or sentence end when one is near
                int b = Math.max(t.lastIndexOf("\n\n", end), Math.max(t.lastIndexOf('\n', end), t.lastIndexOf(". ", end)));
                if (b > i + CHUNK / 2) end = b + 1;
            }
            out.add(t.substring(i, end).trim());
            if (end >= t.length()) break;
            i = Math.max(i + 1, end - OVERLAP);
        }
        return out;
    }
    /** Keys, tokens, one-time codes and card numbers never enter the palace. */
    static String redact(String t) {
        t = t.replaceAll("\\b(sk-[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16}|xox[abpr]-[A-Za-z0-9-]{10,}|AIza[0-9A-Za-z_-]{30,})\\b", "[redacted key]");
        t = t.replaceAll("(?i)\\b(password|passwd|passcode|pin|otp|api[ _-]?key|token|secret|cvv)(\\s*(?:is|:|=)\\s*)\\S{4,}", "$1$2[redacted]");
        return t.replaceAll("\\b(?:\\d[ -]?){13,19}\\b", "[redacted number]");
    }
    private static String ftsQuery(String q) {
        StringBuilder s = new StringBuilder();
        for (String w : q.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (w.length() < 2) continue;
            if (s.length() > 0) s.append(" OR ");
            s.append(w).append('*');
        }
        return s.toString();
    }
    private static byte[] bytes(float[] v) {
        ByteBuffer b = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float f : v) b.putFloat(f);
        return b.array();
    }
    private static float[] floats(byte[] b) {
        if (b == null) return new float[0];
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        float[] v = new float[b.length / 4];
        for (int i = 0; i < v.length; i++) v[i] = bb.getFloat();
        return v;
    }
}
