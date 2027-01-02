package dev.pocketcode.studio;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Built-in version history of a project's files (works without git). Like git it keeps each file's content once,
 * by its SHA-1 ({@code history/objects}), and each snapshot is a small list of path → hash
 * ({@code history/snaps/<id>.json}). A snapshot is taken before every agent turn, after agent changes are kept and
 * after the user saves or runs a command; identical states are not stored twice. Restoring writes a snapshot's
 * files back (after saving the current state, so a restore can itself be undone).
 */
final class History {
    static final int KEEP = 300; // newest snapshots kept per project
    final Project project;
    final File dir, objects, snaps;

    History(Project p) {
        project = p;
        dir = new File(p.home, "history");
        objects = new File(dir, "objects");
        snaps = new File(dir, "snaps");
    }

    static final class Snap {
        String id, label, chat;
        long t;
        Map<String, String> files = new TreeMap<>();
    }

    /** Saves the project's files now; returns the snapshot id (the newest one when nothing changed), or "". */
    synchronized String snapshot(String label, String chat) {
        try {
            objects.mkdirs();
            snaps.mkdirs();
            Map<String, String> map = new TreeMap<>();
            for (String path : tracked()) {
                File f = Project.child(project.files, path);
                String h = sha1(f); // streamed: any file size
                File obj = new File(objects, h.substring(0, 2) + "/" + h.substring(2));
                if (!obj.isFile()) {
                    obj.getParentFile().mkdirs();
                    File tmp = new File(obj.getPath() + ".part");
                    try (OutputStream o = new GZIPOutputStream(new FileOutputStream(tmp), 65536)) {
                        Files.copy(f.toPath(), o);
                    } catch (IOException e) {
                        tmp.delete();
                        throw e;
                    }
                    if (!tmp.renameTo(obj)) throw new IOException("history write failed");
                }
                map.put(path, h);
            }
            Snap last = latest();
            if (last != null && last.files.equals(map))
                return last.id;
            Snap s = new Snap();
            s.t = System.currentTimeMillis();
            s.id = Long.toString(s.t, 36);
            s.label = label == null ? "" : label;
            s.chat = chat == null ? "" : chat;
            s.files = map;
            JSONObject f = new JSONObject();
            for (Map.Entry<String, String> e : map.entrySet()) f.put(e.getKey(), e.getValue());
            JSONObject o = new JSONObject().put("id", s.id).put("t", s.t).put("label", s.label).put("chat", s.chat)
                    .put("files", f);
            Files.write(new File(snaps, s.id + ".json").toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
            prune();
            return s.id;
        } catch (Exception e) {
            return "";
        }
    }

    /** Newest first. */
    List<Snap> list() {
        List<Snap> out = new ArrayList<>();
        File[] l = snaps.listFiles((d, n) -> n.endsWith(".json"));
        if (l == null) return out;
        for (File f : l) {
            Snap s = read(f);
            if (s != null) out.add(s);
        }
        out.sort((a, b) -> Long.compare(b.t, a.t));
        return out;
    }
    Snap get(String id) {
        return id == null || id.isEmpty() || !id.matches("[a-z0-9]+") ? null : read(new File(snaps, id + ".json"));
    }
    Snap latest() {
        List<Snap> l = list();
        return l.isEmpty() ? null : l.get(0);
    }
    private Snap read(File f) {
        try {
            JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            Snap s = new Snap();
            s.id = o.getString("id");
            s.t = o.optLong("t");
            s.label = o.optString("label");
            s.chat = o.optString("chat");
            JSONObject m = o.optJSONObject("files");
            if (m != null) for (Iterator<String> it = m.keys(); it.hasNext(); ) {
                String k = it.next();
                s.files.put(k, m.getString(k));
            }
            return s;
        } catch (Exception e) {
            return null;
        }
    }

    /** Files that differ between a snapshot and the project now: "+ path", "- path", "~ path". */
    List<String> diff(Snap s) throws IOException {
        List<String> out = new ArrayList<>();
        Set<String> now = tracked();
        for (Map.Entry<String, String> e : s.files.entrySet()) {
            if (!now.contains(e.getKey())) out.add("- " + e.getKey());
            else if (!sha1(Project.child(project.files, e.getKey())).equals(e.getValue()))
                out.add("~ " + e.getKey());
        }
        for (String p : now) if (!s.files.containsKey(p)) out.add("+ " + p);
        return out;
    }

    /** Puts the project's files back to snapshot {@code id}; the current state is saved first. */
    synchronized void restore(String id) throws IOException {
        Snap s = get(id);
        if (s == null) throw new IOException("This version is no longer kept");
        snapshot("Before restoring", s.chat);
        if (project.pending()) project.discard(); // a waiting proposal belongs to the state being left
        for (String p : tracked())
            if (!s.files.containsKey(p)) Files.deleteIfExists(Project.child(project.files, p).toPath());
        try {
            for (Map.Entry<String, String> e : s.files.entrySet()) {
                File dest = Project.child(project.files, e.getKey());
                dest.getParentFile().mkdirs();
                File obj = new File(objects, e.getValue().substring(0, 2) + "/" + e.getValue().substring(2));
                try (InputStream in = new GZIPInputStream(new FileInputStream(obj), 65536)) {
                    Files.copy(in, dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            throw Project.storage(e);
        }
        pruneEmptyDirs(project.files);
    }
    byte[] blob(String h) throws IOException {
        File obj = new File(objects, h.substring(0, 2) + "/" + h.substring(2));
        try (InputStream in = new GZIPInputStream(new FileInputStream(obj))) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int r; (r = in.read(buf)) > 0;) b.write(buf, 0, r);
            return b.toByteArray();
        }
    }
    private static void pruneEmptyDirs(File d) {
        File[] l = d.listFiles();
        if (l == null) return;
        for (File f : l)
            if (f.isDirectory()) {
                pruneEmptyDirs(f);
                String[] left = f.list();
                if (left != null && left.length == 0) f.delete();
            }
    }
    /** Keeps the newest {@link #KEEP} snapshots and deletes objects no snapshot uses any more. */
    private void prune() {
        List<Snap> l = list();
        if (l.size() <= KEEP) return;
        for (Snap s : l.subList(KEEP, l.size())) new File(snaps, s.id + ".json").delete();
        Set<String> used = new HashSet<>();
        for (Snap s : l.subList(0, KEEP)) used.addAll(s.files.values());
        File[] ds = objects.listFiles();
        for (int i = 0; ds != null && i < ds.length; i++) {
            File[] fs = ds[i].listFiles();
            for (int k = 0; fs != null && k < fs.length; k++)
                if (!used.contains(ds[i].getName() + fs[k].getName())) fs[k].delete();
        }
    }
    /**
     * The files history versions: every project file except dependency/tool/VCS folders (node_modules, .git, ...),
     * which are regenerable, would be re-read on every snapshot and are left as they are by a restore.
     */
    Set<String> tracked() throws IOException {
        Set<String> out = new TreeSet<>();
        for (String p : Project.list(project.files))
            if (!Project.bulky(p)) out.add(p);
        return out;
    }
    static String sha1(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) != -1;) md.update(buf, 0, n);
            StringBuilder b = new StringBuilder();
            for (byte x : md.digest()) b.append(String.format("%02x", x));
            return b.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
    static String sha1(byte[] d) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1").digest(d);
            StringBuilder b = new StringBuilder();
            for (byte x : h) b.append(String.format("%02x", x));
            return b.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
