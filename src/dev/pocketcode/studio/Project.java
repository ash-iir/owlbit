package dev.pocketcode.studio;

import java.io.*;
import java.util.*;
import java.util.zip.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;

final class Project {
    final File root, files, stage, ready, backup;
    static final int MAX_FILE = 512 * 1024;
    static final int MAX_COUNT = 5000;
    static final long MAX_BYTES = 64L * 1024 * 1024;

    Project(File parent, String name) throws IOException {
        if (!valid(name))
            throw new IOException("Choose a shorter project name without slashes.");
        root = new File(parent, name);
        files = new File(root, "files");
        stage = new File(root, "proposal");
        backup = new File(root, "previous");
        ready = new File(root, "pending");
        if (backup.exists()) {
            if (!files.exists())
                move(backup, files);
            else
                erase(backup);
            if (!stage.exists())
                ready.delete();
        }
        mkdir(files);
    }

    static boolean valid(String name) {
        return name.length() > 0 && name.length() <= 80 && !name.startsWith(".")
                && name.matches("[\\p{L}\\p{N}_ .+()-]+");
    }

    static File child(File root, String path) throws IOException {
        if (path.isEmpty() || path.startsWith("/") || path.contains("\\") || path.indexOf(0) >= 0)
            throw new IOException("Invalid file path");
        String[] parts = path.split("/", -1);
        if (parts.length > 40)
            throw new IOException("Folders are nested too deeply");
        File f = root;
        for (String p : parts) {
            if (p.isEmpty() || p.equals(".") || p.equals(".."))
                throw new IOException("Invalid path component");
            f = new File(f, p);
            if (Files.isSymbolicLink(f.toPath()))
                throw new IOException("Symbolic links are unsupported");
        }
        if (!f.getCanonicalPath().startsWith(root.getCanonicalPath() + "/"))
            throw new IOException("Path outside workspace");
        return f;
    }

    static void mkdir(File f) throws IOException {
        if (!f.isDirectory() && !f.mkdirs())
            throw new IOException("Can't create " + f.getName());
    }
    static void move(File from, File to) throws IOException {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE);
    }
    static void erase(File f) throws IOException {
        if (!Files.isSymbolicLink(f.toPath()) && f.isDirectory())
            for (File c : children(f)) erase(c);
        Files.deleteIfExists(f.toPath());
    }
    static File[] children(File dir) throws IOException {
        File[] list = dir.listFiles();
        if (list == null)
            throw new IOException("Can't open " + dir.getName());
        Arrays.sort(list,
                (x, y)
                        -> x.isDirectory() != y.isDirectory() ? (x.isDirectory() ? -1 : 1)
                                                              : x.getName().compareToIgnoreCase(y.getName()));
        return list;
    }
    static String read(File f) throws IOException {
        if (f.length() > MAX_FILE)
            throw new IOException("Editor limit is 512 KB per file");
        byte[] bytes = Files.readAllBytes(f.toPath());
        String s = new String(bytes, StandardCharsets.UTF_8);
        if (s.indexOf(0) >= 0 || !Arrays.equals(s.getBytes(StandardCharsets.UTF_8), bytes))
            throw new IOException("Only UTF-8 text files can be edited");
        return s;
    }
    static void write(File f, String value) throws IOException {
        mkdir(f.getParentFile());
        File tmp = File.createTempFile(".save-", null, f.getParentFile());
        try {
            Files.write(tmp.toPath(), value.getBytes(StandardCharsets.UTF_8));
            move(tmp, f);
        } finally {
            tmp.delete();
        }
    }

    static class Limit {
        int count;
        long remaining = MAX_BYTES;
        void add(long size) throws IOException {
            if (++count > MAX_COUNT || (remaining -= size) < 0)
                throw new IOException("Project limit is 5,000 entries or 64 MB");
        }
        void receive(InputStream in, File target) throws IOException {
            if (in == null)
                throw new IOException("Can't read the selected file");
            mkdir(target.getParentFile());
            if (!target.createNewFile())
                throw new IOException("Duplicate path");
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(target))) {
                byte[] buf = new byte[32768];
                for (int n; (n = in.read(buf)) != -1;) {
                    if ((remaining -= n) < 0)
                        throw new IOException("Project exceeds 64 MB");
                    out.write(buf, 0, n);
                }
            }
        }
    }

    static boolean ignored(String path) {
        for (String p : path.split("/")) {
            if (p.equals(".git") || p.equals("node_modules") || p.equals(".gradle") || p.equals(".opencode")
                    || p.equals(".env") || p.startsWith(".env.") || p.equals("__MACOSX"))
                return true;
        }
        return false;
    }
    void importZip(InputStream stream) throws IOException {
        Limit limit = new Limit();
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(stream))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null;) {
                limit.add(0);
                String path = e.getName();
                if (e.isDirectory() || ignored(path)) {
                    byte[] buf = new byte[8192];
                    for (int n; (n = zip.read(buf)) != -1;)
                        if ((limit.remaining -= n) < 0)
                            throw new IOException("ZIP expands beyond 64 MB");
                    continue;
                }
                limit.receive(zip, child(files, path));
            }
        }
        if (list(files).isEmpty())
            throw new IOException("No project files found in ZIP");
    }
    void exportZip(OutputStream out) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(out))) {
            for (String path : list(files)) {
                zip.putNextEntry(new ZipEntry(path));
                Files.copy(child(files, path).toPath(), zip);
                zip.closeEntry();
            }
        }
    }

    static Set<String> list(File dir) throws IOException {
        Set<String> result = new TreeSet<>();
        scan(dir, "", result, new Limit());
        return result;
    }
    static void scan(File root, String prefix, Set<String> result, Limit limit) throws IOException {
        for (File f : children(prefix.isEmpty() ? root : child(root, prefix))) {
            String path = prefix.isEmpty() ? f.getName() : prefix + "/" + f.getName();
            if (Files.isSymbolicLink(f.toPath()))
                throw new IOException("Links are unsupported");
            limit.add(f.length());
            if (f.isDirectory())
                scan(root, path, result, limit);
            else if (f.isFile()) {
                child(root, path);
                result.add(path);
            } else
                throw new IOException("Unsupported file in project");
        }
    }

    boolean pending() {
        return ready.isFile() && stage.isDirectory();
    }
    /** Marks the staging folder as in use by live runs; left behind only when the app was killed mid-run. */
    File inUse() { return new File(root, "staging"); }
    /** A run was cut off by an app restart while working here: its staging folder still holds that work. */
    boolean interrupted() { return inUse().isFile() && stage.isDirectory() && !pending(); }
    void prepare() throws IOException {
        if (pending())
            throw new IOException("Review changes first");
        Files.deleteIfExists(ready.toPath());
        erase(stage);
        mkdir(stage);
        for (String path : list(files)) {
            File dest = child(stage, path);
            mkdir(dest.getParentFile());
            Files.copy(child(files, path).toPath(), dest.toPath());
        }
    }
    List<String> differences() throws IOException {
        Set<String> paths = list(files);
        paths.addAll(list(stage));
        ArrayList<String> changed = new ArrayList<>();
        for (String path : paths) {
            File a = child(files, path), b = child(stage, path);
            if (!a.isFile() || !b.isFile() || a.length() != b.length() || !equal(a, b))
                changed.add(path);
        }
        return changed;
    }
    static boolean equal(File a, File b) throws IOException {
        try (InputStream x = new FileInputStream(a); InputStream y = new FileInputStream(b)) {
            byte[] p = new byte[32768], q = new byte[p.length];
            for (int n; (n = x.read(p)) != -1;) {
                if (n != y.read(q) || !Arrays.equals(p, q))
                    return false;
            }
            return y.read() == -1;
        }
    }
    List<String> finish() throws IOException {
        Files.deleteIfExists(inUse().toPath());
        List<String> changes = differences();
        if (changes.isEmpty())
            discard();
        else
            write(ready, "review");
        return changes;
    }
    void accept() throws IOException {
        if (!pending())
            throw new IOException("No changes to apply");
        list(stage);
        erase(backup);
        move(files, backup);
        try {
            move(stage, files);
        } catch (IOException e) {
            move(backup, files);
            throw e;
        }
        ready.delete();
        erase(backup);
        new History(this).snapshot("Agent changes kept", "");
    }
    void discard() throws IOException {
        Files.deleteIfExists(inUse().toPath());
        Files.deleteIfExists(ready.toPath());
        erase(stage);
    }
}
