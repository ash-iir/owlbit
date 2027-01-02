package dev.pocketcode.studio;

import java.io.*;
import java.util.*;
import java.util.zip.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;

final class Project {
    final File root, files, stage, ready, backup;
    /** Where this workspace's folders live: the project folder, or a standalone conversation's own folder. */
    final File home;
    /** The conversation whose own workspace this is ("" = the project's shared one). */
    final String space;
    /** Key of this workspace's one staging folder: the project name, or "name#chat" for a conversation's own. */
    final String id;
    /** The in-app text editor's limit per file (not a limit on projects: those have none but the phone's storage). */
    static final int MAX_FILE = 512 * 1024;
    /** Room left free for the phone itself when copying project files. */
    static final long RESERVE = 32L * 1024 * 1024;
    static final String STORAGE_FULL = "Not enough free storage on this phone. Free up some space and try again.";
    /** Standalone conversations (not in a project) each keep their files here, one folder per conversation. */
    static final String SPACES = "spaces", SCRATCH = "_scratch", NEW = "_new";

    Project(File parent, String name) throws IOException {
        this(parent, name, "");
    }
    /** {@code chat}: for standalone conversations, the one whose own files to work on; ignored for projects. */
    Project(File parent, String name, String chat) throws IOException {
        if (!valid(name))
            throw new IOException("Choose a shorter project name without slashes.");
        root = new File(parent, name);
        if (name.equals(SCRATCH))
            since(root); // stamped before any conversation is made in this version
        String sp = name.equals(SCRATCH) ? spaceOf(root, chat) : "";
        space = sp;
        home = sp.isEmpty() ? root : new File(new File(root, SPACES), sp);
        id = sp.isEmpty() ? name : name + "#" + sp;
        files = new File(home, "files");
        stage = new File(home, "proposal");
        backup = new File(home, "previous");
        ready = new File(home, "pending");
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
    /** A standalone conversation's folder name; "" for one made before conversations had their own (shared files). */
    static String spaceOf(File scratch, String chat) {
        String base = chat == null ? "" : chat.endsWith(".json") ? chat.substring(0, chat.length() - 5) : chat;
        if (base.isEmpty())
            return NEW; // a conversation not sent yet: its uploads move to its own folder once it has a name
        if (!base.matches("[\\p{L}\\p{N}_.+()-]{1,80}") || base.startsWith("."))
            return NEW;
        try {
            long made = Long.parseLong(base);
            if (made < since(scratch) && !new File(new File(scratch, SPACES), base).isDirectory())
                return "";
        } catch (NumberFormatException ignored) {
        }
        return base;
    }
    /** When conversations started to get their own folders (older ones keep the shared one). */
    static synchronized long since(File scratch) {
        File f = new File(new File(scratch, SPACES), ".since");
        try {
            return Long.parseLong(text(f).trim());
        } catch (Exception e) {
            long now = System.currentTimeMillis();
            try {
                write(f, String.valueOf(now));
            } catch (IOException ignored) {
            }
            return now;
        }
    }
    /** A standalone conversation's own folder (null when it works in a shared one). */
    static File spaceDir(File projects, String name, String chat) {
        if (!SCRATCH.equals(name))
            return null;
        File root = new File(projects, name);
        String sp = spaceOf(root, chat);
        return sp.isEmpty() || sp.equals(NEW) ? null : new File(new File(root, SPACES), sp);
    }
    /** Copies a folder tree (files and links), checking free storage first. */
    static void copyTree(File from, File to) throws IOException {
        mkdir(to);
        if (!from.isDirectory())
            return;
        Set<String> paths = new TreeSet<>(), links = new TreeSet<>();
        long[] bytes = {0};
        scan(from, "", paths, links, bytes);
        room(to, bytes[0]);
        for (String path : paths) {
            File dest = child(to, path);
            mkdir(dest.getParentFile());
            Files.copy(child(from, path).toPath(), dest.toPath(), StandardCopyOption.COPY_ATTRIBUTES,
                    StandardCopyOption.REPLACE_EXISTING);
        }
        for (String link : links) copyLink(from, to, link);
    }

    static boolean valid(String name) {
        return name.length() > 0 && name.length() <= 80 && !name.startsWith(".")
                && name.matches("[\\p{L}\\p{N}_ .+()-]+");
    }

    static File child(File root, String path) throws IOException {
        if (path.isEmpty() || path.startsWith("/") || path.contains("\\") || path.indexOf(0) >= 0)
            throw new IOException("Invalid file path");
        String[] parts = path.split("/", -1); // no depth limit: deep dependency trees are valid projects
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
        if (!Files.isSymbolicLink(f.toPath()) && f.isDirectory()) {
            File[] list = f.listFiles(); // unsorted: large trees (dependencies) erase fast
            if (list == null)
                throw new IOException("Can't open " + f.getName());
            for (File c : list) erase(c);
        }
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
    /** A file for the in-app editor / diff views: UTF-8 text up to {@link #MAX_FILE}. */
    static String read(File f) throws IOException {
        if (f.length() > MAX_FILE)
            throw new IOException("Editor limit is 512 KB per file");
        byte[] bytes = Files.readAllBytes(f.toPath());
        String s = new String(bytes, StandardCharsets.UTF_8);
        if (s.indexOf(0) >= 0 || !Arrays.equals(s.getBytes(StandardCharsets.UTF_8), bytes))
            throw new IOException("Only UTF-8 text files can be edited");
        return s;
    }
    /** The app's own state files (chats, run state, cookies): any size, no editor limit. */
    static String text(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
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

    // ------------------------------------------------------------------ storage (the only limit on projects)
    /** Fails with {@link #STORAGE_FULL} when writing {@code bytes} more under {@code dir} would fill the phone. */
    static void room(File dir, long bytes) throws IOException {
        File d = dir;
        while (d != null && !d.exists()) d = d.getParentFile();
        if (d == null || d.getTotalSpace() <= 0)
            return; // unknown: the write itself reports a full disk
        if (d.getUsableSpace() - bytes < RESERVE)
            throw new IOException(STORAGE_FULL);
    }
    static boolean full(Throwable e) {
        for (int i = 0; e != null && i < 8; e = e.getCause(), i++) {
            String m = e.getMessage();
            if (m != null && (m.contains("ENOSPC") || m.contains("No space left") || m.equals(STORAGE_FULL)))
                return true;
        }
        return false;
    }
    /** A full disk reads as {@link #STORAGE_FULL}; other errors stay as they are. */
    static IOException storage(IOException e) {
        return full(e) && !STORAGE_FULL.equals(e.getMessage()) ? new IOException(STORAGE_FULL, e) : e;
    }
    /** Writes a new file from a stream (imports, attachments); checks free storage as it goes. */
    static void receive(InputStream in, File target) throws IOException {
        if (in == null)
            throw new IOException("Can't read the selected file");
        mkdir(target.getParentFile());
        room(target.getParentFile(), 0);
        if (!target.createNewFile())
            throw new IOException("Duplicate path");
        boolean ok = false;
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(target))) {
            byte[] buf = new byte[65536];
            long sinceCheck = 0;
            for (int n; (n = in.read(buf)) != -1;) {
                if ((sinceCheck += n) >= 16L * 1024 * 1024) {
                    room(target.getParentFile(), sinceCheck);
                    sinceCheck = 0;
                }
                out.write(buf, 0, n);
            }
            ok = true;
        } catch (IOException e) {
            throw storage(e);
        } finally {
            if (!ok)
                target.delete();
        }
    }

    /** Dependency, tool and VCS folders: regenerable, so left out of version history and file mentions. */
    static boolean bulky(String path) {
        for (String p : path.split("/")) {
            if (p.equals(".git") || p.equals("node_modules") || p.equals(".gradle") || p.equals("__pycache__")
                    || p.equals(".venv"))
                return true;
        }
        return false;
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
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(stream))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null;) {
                String path = e.getName();
                if (e.isDirectory() || ignored(path))
                    continue; // the next entry skips its data
                receive(zip, child(files, path));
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
        } catch (IOException e) {
            throw storage(e);
        }
    }

    /** Every regular file under {@code dir} (relative paths); symbolic links are not followed or listed. */
    static Set<String> list(File dir) throws IOException {
        Set<String> result = new TreeSet<>();
        scan(dir, "", result, null, null);
        return result;
    }
    /**
     * Walks a project tree without following links. Regular files go to {@code result} (their sizes added to
     * {@code bytes[0]}), symbolic links to {@code links} (when given). Nothing here stops a walk: links, sockets and
     * pipes a tool left behind are simply not project files. No count or size limit (only free storage limits copies).
     */
    static void scan(File root, String prefix, Set<String> result, Set<String> links, long[] bytes) throws IOException {
        File dir = prefix.isEmpty() ? root : child(root, prefix);
        File[] list = dir.listFiles();
        if (list == null)
            throw new IOException("Can't open " + dir.getName());
        for (File f : list) {
            String path = prefix.isEmpty() ? f.getName() : prefix + "/" + f.getName();
            if (Files.isSymbolicLink(f.toPath())) {
                if (links != null)
                    links.add(path);
            } else if (f.isDirectory())
                scan(root, path, result, links, bytes);
            else if (f.isFile()) {
                result.add(path);
                if (bytes != null)
                    bytes[0] += f.length();
            }
        }
    }
    /** Recreates the link {@code path} of {@code from} in {@code to}, as a link (its target is never read). */
    static boolean copyLink(File from, File to, String path) {
        try {
            Path target = Files.readSymbolicLink(new File(from, path).toPath());
            File dest = child(to, path);
            mkdir(dest.getParentFile());
            Files.deleteIfExists(dest.toPath());
            Files.createSymbolicLink(dest.toPath(), target);
            return true;
        } catch (Exception e) {
            return false; // a link that can't be made again is skipped, never a reason to stop
        }
    }
    static String linkTarget(File root, String path) {
        try {
            return Files.readSymbolicLink(new File(root, path).toPath()).toString();
        } catch (Exception e) {
            return null;
        }
    }

    boolean pending() {
        return ready.isFile() && stage.isDirectory();
    }
    /** Marks the staging folder as in use by live runs; left behind only when the app was killed mid-run. */
    File inUse() { return new File(home, "staging"); }
    /** A run was cut off by an app restart while working here: its staging folder still holds that work. */
    boolean interrupted() { return inUse().isFile() && stage.isDirectory() && !pending(); }
    void prepare() throws IOException {
        if (pending())
            throw new IOException("Review changes first");
        Files.deleteIfExists(ready.toPath());
        erase(stage);
        mkdir(stage);
        Set<String> paths = new TreeSet<>(), links = new TreeSet<>();
        long[] bytes = {0};
        try {
            scan(files, "", paths, links, bytes);
            room(stage, bytes[0]);
            for (String path : paths) {
                File dest = child(stage, path);
                mkdir(dest.getParentFile());
                // attributes too: the mtime lets differences() skip re-reading untouched dependency files
                Files.copy(child(files, path).toPath(), dest.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
            }
            for (String link : links) copyLink(files, stage, link);
        } catch (IOException e) {
            try {
                erase(stage); // never leave a half copy that would read as deleted files
            } catch (IOException ignored) {
            }
            throw storage(e);
        }
    }
    List<String> differences() throws IOException {
        Set<String> paths = list(files);
        paths.addAll(list(stage));
        ArrayList<String> changed = new ArrayList<>();
        for (String path : paths) {
            File a = child(files, path), b = child(stage, path);
            if (!a.isFile() || !b.isFile() || a.length() != b.length())
                changed.add(path);
            else if (bulky(path) && a.lastModified() == b.lastModified())
                continue; // dependency/VCS file copied in and not rewritten since
            else if (!equal(a, b))
                changed.add(path);
        }
        return changed;
    }
    /** Links added, removed or retargeted in the proposal (not listed for review; they are kept with it). */
    boolean linksChanged() throws IOException {
        Set<String> a = new TreeSet<>(), b = new TreeSet<>();
        scan(files, "", new HashSet<String>(), a, null);
        scan(stage, "", new HashSet<String>(), b, null);
        if (!a.equals(b))
            return true;
        for (String l : a)
            if (!Objects.equals(linkTarget(files, l), linkTarget(stage, l)))
                return true;
        return false;
    }
    static boolean equal(File a, File b) throws IOException {
        try (InputStream x = new BufferedInputStream(new FileInputStream(a), 65536);
                InputStream y = new BufferedInputStream(new FileInputStream(b), 65536)) {
            byte[] p = new byte[32768], q = new byte[p.length];
            while (true) {
                int n = fill(x, p), m = fill(y, q);
                if (n != m)
                    return false;
                if (n == 0)
                    return true;
                for (int i = 0; i < n; i++)
                    if (p[i] != q[i])
                        return false;
            }
        }
    }
    private static int fill(InputStream in, byte[] buf) throws IOException {
        int t = 0;
        for (int n; t < buf.length && (n = in.read(buf, t, buf.length - t)) != -1;) t += n;
        return t;
    }
    List<String> finish() throws IOException {
        Files.deleteIfExists(inUse().toPath());
        List<String> changes = differences();
        if (changes.isEmpty() && !linksChanged())
            discard();
        else
            write(ready, "review");
        return changes;
    }
    void accept() throws IOException {
        if (!pending())
            throw new IOException("No changes to apply");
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
