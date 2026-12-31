package dev.pocketcode.studio;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.util.*;
import org.json.*;

/**
 * Long-term memory across chats: short facts about the user (preferences, names, setups) in SQLite, with an FTS4
 * mirror for search (LIKE fallback when FTS is missing or the query has no usable words). One helper per process;
 * every method is synchronized on the class, so callers on any thread (MCP front, UI, engine) are safe.
 */
final class MemoryStore {
    /** One remembered fact. */
    static final class Fact {
        long id, created;
        String text, tags, chat;
        boolean pinned;
        JSONObject json() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id).put("text", text).put("tags", tags).put("created", created).put("pinned", pinned);
                if (chat != null && !chat.isEmpty()) o.put("chat", chat);
            } catch (JSONException ignored) {
            }
            return o;
        }
    }

    static final int MAX_TEXT = 1000;
    private static Helper helper;
    private static boolean fts = true;

    private static final class Helper extends SQLiteOpenHelper {
        Helper(Context c) {
            super(c, "memory.db", null, 1);
        }
        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS memory (id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT NOT NULL, "
                    + "tags TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL, pinned INTEGER NOT NULL DEFAULT 0, "
                    + "chat TEXT NOT NULL DEFAULT '', norm TEXT NOT NULL DEFAULT '')");
            createFts(db);
        }
        @Override
        public void onOpen(SQLiteDatabase db) {
            super.onOpen(db);
            createFts(db); // no-op when present; marks FTS unavailable on builds without it
        }
        @Override
        public void onUpgrade(SQLiteDatabase db, int from, int to) {}
    }

    private static void createFts(SQLiteDatabase db) {
        try {
            db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts4(text, tags)");
            fts = true;
        } catch (Exception e) {
            fts = false;
        }
    }

    private static SQLiteDatabase db(Context c) {
        if (helper == null) {
            Context app = c != null ? c.getApplicationContext() : AppTools.app;
            if (app == null) throw new IllegalStateException("Memory not ready");
            helper = new Helper(app);
        }
        return helper.getWritableDatabase();
    }

    // ------------------------------------------------------------------ settings
    /** Prefs 'memory.enabled' (default true); also works before Prefs.p was set (MCP front in another entry point). */
    static boolean enabled(Context c) {
        if (Prefs.p == null) {
            Context app = c != null ? c.getApplicationContext() : AppTools.app;
            if (app == null) return true;
            return app.getSharedPreferences("studio", Context.MODE_PRIVATE).getBoolean(Prefs.MEMORY, true);
        }
        return Prefs.bool(Prefs.MEMORY, true);
    }

    // ------------------------------------------------------------------ writes
    /** Saves a fact; a near-identical one is updated instead (tags merged, longer text kept). Returns it. */
    static synchronized Fact save(Context c, String text, String tags, String chat) {
        text = clean(text);
        if (text.isEmpty()) throw new IllegalArgumentException("text is empty");
        if (text.length() > MAX_TEXT) text = text.substring(0, MAX_TEXT);
        tags = tags(tags);
        String norm = norm(text);
        SQLiteDatabase db = db(c);
        Fact dup = similar(db, norm);
        if (dup != null) {
            String merged = mergeTags(dup.tags, tags);
            String keep = text.length() > dup.text.length() ? text : dup.text;
            update(db, dup.id, keep, merged);
            dup.text = keep;
            dup.tags = merged;
            return dup;
        }
        Fact f = new Fact();
        f.text = text;
        f.tags = tags;
        f.chat = chat == null ? "" : chat.trim();
        f.created = System.currentTimeMillis();
        db.beginTransaction();
        try {
            ContentValues v = new ContentValues();
            v.put("text", f.text);
            v.put("tags", f.tags);
            v.put("created", f.created);
            v.put("pinned", 0);
            v.put("chat", f.chat);
            v.put("norm", norm);
            f.id = db.insertOrThrow("memory", null, v);
            if (fts) {
                ContentValues x = new ContentValues();
                x.put("docid", f.id);
                x.put("text", f.text);
                x.put("tags", f.tags);
                db.insert("memory_fts", null, x);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return f;
    }

    /** Edits a fact's text and tags. False when the id is unknown. */
    static synchronized boolean edit(Context c, long id, String text, String tags) {
        text = clean(text);
        if (text.isEmpty()) return false;
        if (text.length() > MAX_TEXT) text = text.substring(0, MAX_TEXT);
        return update(db(c), id, text, tags(tags));
    }

    private static boolean update(SQLiteDatabase db, long id, String text, String tags) {
        db.beginTransaction();
        try {
            ContentValues v = new ContentValues();
            v.put("text", text);
            v.put("tags", tags);
            v.put("norm", norm(text));
            int n = db.update("memory", v, "id=?", new String[] {String.valueOf(id)});
            if (n > 0 && fts) {
                ContentValues x = new ContentValues();
                x.put("text", text);
                x.put("tags", tags);
                if (db.update("memory_fts", x, "docid=?", new String[] {String.valueOf(id)}) == 0) {
                    x.put("docid", id);
                    db.insert("memory_fts", null, x);
                }
            }
            db.setTransactionSuccessful();
            return n > 0;
        } finally {
            db.endTransaction();
        }
    }

    static synchronized boolean pin(Context c, long id, boolean pinned) {
        ContentValues v = new ContentValues();
        v.put("pinned", pinned ? 1 : 0);
        return db(c).update("memory", v, "id=?", new String[] {String.valueOf(id)}) > 0;
    }

    /** Deletes one fact; false when the id is unknown. */
    static synchronized boolean forget(Context c, long id) {
        SQLiteDatabase db = db(c);
        db.beginTransaction();
        try {
            int n = db.delete("memory", "id=?", new String[] {String.valueOf(id)});
            if (fts) db.delete("memory_fts", "docid=?", new String[] {String.valueOf(id)});
            db.setTransactionSuccessful();
            return n > 0;
        } finally {
            db.endTransaction();
        }
    }

    static synchronized void clear(Context c) {
        SQLiteDatabase db = db(c);
        db.beginTransaction();
        try {
            db.delete("memory", null, null);
            if (fts) db.delete("memory_fts", null, null);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    // ------------------------------------------------------------------ reads
    static synchronized Fact get(Context c, long id) {
        List<Fact> l = query(db(c), "SELECT " + COLS + " FROM memory WHERE id=?", new String[] {String.valueOf(id)});
        return l.isEmpty() ? null : l.get(0);
    }

    /** Pinned first, then newest. */
    static synchronized List<Fact> all(Context c) {
        return query(db(c), "SELECT " + COLS + " FROM memory ORDER BY pinned DESC, created DESC, id DESC", null);
    }

    /** The n newest facts (pinned or not). */
    static synchronized List<Fact> recent(Context c, int n) {
        return query(db(c), "SELECT " + COLS + " FROM memory ORDER BY created DESC, id DESC LIMIT " + Math.max(1, n), null);
    }

    static synchronized List<Fact> pinned(Context c) {
        return query(db(c), "SELECT " + COLS + " FROM memory WHERE pinned=1 ORDER BY created DESC, id DESC", null);
    }

    static synchronized int count(Context c) {
        try (Cursor k = db(c).rawQuery("SELECT COUNT(*) FROM memory", null)) {
            return k.moveToFirst() ? k.getInt(0) : 0;
        }
    }

    /**
     * Full-text search: all words (prefix match) first, then any word, then a LIKE scan on text and tags. Empty
     * query = all facts. Pinned first, then newest.
     */
    static synchronized List<Fact> search(Context c, String query, int limit) {
        SQLiteDatabase db = db(c);
        int lim = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 200));
        String q = query == null ? "" : query.trim();
        if (q.isEmpty())
            return query(db, "SELECT " + COLS + " FROM memory ORDER BY pinned DESC, created DESC, id DESC LIMIT " + lim, null);
        List<String> words = words(q);
        if (fts && !words.isEmpty()) {
            for (String join : new String[] {" ", " OR "}) {
                StringBuilder m = new StringBuilder();
                for (String w : words) m.append(m.length() == 0 ? "" : join).append(w).append('*');
                try {
                    List<Fact> r = query(db, "SELECT " + COLS + " FROM memory WHERE id IN (SELECT docid FROM memory_fts "
                                    + "WHERE memory_fts MATCH ?) ORDER BY pinned DESC, created DESC, id DESC LIMIT " + lim,
                            new String[] {m.toString()});
                    if (!r.isEmpty()) return r;
                } catch (Exception ignored) {
                    break; // malformed MATCH: fall back to LIKE
                }
                if (words.size() == 1) break;
            }
        }
        StringBuilder where = new StringBuilder();
        List<String> args = new ArrayList<>();
        List<String> terms = words.isEmpty() ? Collections.singletonList(q) : words;
        for (String w : terms) {
            if (where.length() > 0) where.append(" OR ");
            where.append("text LIKE ? ESCAPE '\\' OR tags LIKE ? ESCAPE '\\'");
            String like = "%" + w.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            args.add(like);
            args.add(like);
        }
        return query(db, "SELECT " + COLS + " FROM memory WHERE " + where + " ORDER BY pinned DESC, created DESC, id DESC LIMIT "
                        + lim, args.toArray(new String[0]));
    }

    /**
     * The block for the agent's instructions: pinned facts plus the 15 newest, at most ~1500 chars. Empty when
     * memory is off. The tool names are the ones the agent sees (owlbit_ prefix from the MCP server name).
     */
    static String instructions(Context c) {
        if (!enabled(c)) return "";
        StringBuilder facts = new StringBuilder();
        try {
            LinkedHashMap<Long, Fact> pick = new LinkedHashMap<>();
            for (Fact f : pinned(c)) pick.put(f.id, f);
            for (Fact f : recent(c, 15)) if (!pick.containsKey(f.id)) pick.put(f.id, f);
            for (Fact f : pick.values()) {
                String line = "- [" + f.id + "] " + (f.pinned ? "(pinned) " : "") + f.text.replace('\n', ' ')
                        + (f.tags.isEmpty() ? "" : " #" + f.tags.replace(",", " #")) + "\n";
                if (facts.length() + line.length() > 1500) break;
                facts.append(line);
            }
        } catch (Exception ignored) {
        }
        return "\n# What you remember about the user\n\n"
                + (facts.length() == 0 ? "Nothing saved yet.\n" : facts.toString())
                + "\nLong-term memory spans all chats. When the user states a durable fact or preference (name, role, "
                + "tools, setup, tastes, recurring people or projects), save it with `owlbit_memory_save` as one short "
                + "self-contained sentence (pass `chat` = your brain folder name). Never save secrets, passwords, "
                + "one-time codes, keys or card numbers, nor one-off task details. Before asking the user something "
                + "they may have told you before, check the list above and `owlbit_memory_search`. When they say "
                + "\"forget X\", find it and call `owlbit_memory_forget` with its id, then confirm in one line. Don't "
                + "announce routine saves.\n";
    }

    // ------------------------------------------------------------------ helpers
    private static final String COLS = "id, text, tags, created, pinned, chat";

    private static List<Fact> query(SQLiteDatabase db, String sql, String[] args) {
        List<Fact> out = new ArrayList<>();
        try (Cursor k = db.rawQuery(sql, args)) {
            while (k.moveToNext()) {
                Fact f = new Fact();
                f.id = k.getLong(0);
                f.text = k.getString(1);
                f.tags = k.isNull(2) ? "" : k.getString(2);
                f.created = k.getLong(3);
                f.pinned = k.getInt(4) != 0;
                f.chat = k.isNull(5) ? "" : k.getString(5);
                out.add(f);
            }
        }
        return out;
    }

    /** Existing fact that says the same thing: equal normalized text, or ≥85% word overlap (Jaccard). */
    private static Fact similar(SQLiteDatabase db, String norm) {
        if (norm.isEmpty()) return null;
        Set<String> a = new HashSet<>(Arrays.asList(norm.split(" ")));
        Fact best = null;
        double bestScore = 0;
        try (Cursor k = db.rawQuery("SELECT id, norm FROM memory ORDER BY id DESC LIMIT 2000", null)) {
            while (k.moveToNext()) {
                String n = k.getString(1);
                double score;
                if (norm.equals(n))
                    score = 1;
                else {
                    Set<String> b = new HashSet<>(Arrays.asList(n.split(" ")));
                    int inter = 0;
                    for (String w : a) if (b.contains(w)) inter++;
                    int union = a.size() + b.size() - inter;
                    score = union == 0 ? 0 : (double) inter / union;
                    if (Math.min(a.size(), b.size()) < 4 && score < 1) score = 0; // short facts must match exactly
                }
                if (score >= 0.85 && score > bestScore) {
                    bestScore = score;
                    best = new Fact();
                    best.id = k.getLong(0);
                }
            }
        }
        if (best == null) return null;
        List<Fact> l = query(db, "SELECT " + COLS + " FROM memory WHERE id=?", new String[] {String.valueOf(best.id)});
        return l.isEmpty() ? null : l.get(0);
    }

    static String norm(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim().replaceAll("[ \\t]+", " ");
    }

    /** "a, B ,#c" → "a,b,c" (lowercase, unique, no '#'). */
    static String tags(String raw) {
        if (raw == null) return "";
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String t : raw.split("[,;\\s]+")) {
            t = t.replace("#", "").trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty() && t.length() <= 40) out.add(t);
        }
        return String.join(",", out);
    }

    private static String mergeTags(String a, String b) {
        return tags(a + "," + b);
    }

    private static List<String> words(String q) {
        List<String> out = new ArrayList<>();
        for (String w : q.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+"))
            if (!w.isEmpty() && !"or".equals(w) && !"and".equals(w) && !"not".equals(w) && !"near".equals(w)) out.add(w);
        return out.size() > 8 ? out.subList(0, 8) : out;
    }
}
