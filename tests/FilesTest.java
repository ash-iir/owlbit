package dev.pocketcode.studio;

import java.io.*;
import java.util.*;
import java.util.zip.*;
import java.nio.file.*;

public final class FilesTest {
    interface Attempt {
        void run() throws Exception;
    }
    static void denied(Attempt attempt) throws Exception {
        try {
            attempt.run();
            throw new AssertionError("Unexpected success");
        } catch (IOException expected) {
        }
    }
    static byte[] archive(String... entries) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(data)) {
            for (String e : entries) {
                zip.putNextEntry(new ZipEntry(e));
                zip.write("example\n".getBytes("UTF-8"));
                zip.closeEntry();
            }
        }
        return data.toByteArray();
    }
    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("pocket").toFile();
        try {
            Project p = new Project(root, "Example");
            File original = Project.child(p.files, "app/test.js");
            Project.write(original, "one");
            p.prepare();
            assert p.finish().isEmpty();
            p.prepare();
            Project.write(Project.child(p.stage, "app/test.js"), "two");
            Project.write(Project.child(p.stage, "package.json"), "{}");
            assert p.finish().equals(Arrays.asList("app/test.js", "package.json"));
            assert Project.read(original).equals("one");
            denied(p::prepare);
            p.discard();
            assert Project.read(original).equals("one");
            p.prepare();
            Project.write(Project.child(p.stage, "app/test.js"), "two");
            p.finish();
            Project reloaded = new Project(root, "Example");
            assert reloaded.pending();
            reloaded.accept();
            assert Project.read(original).equals("two");
            p.prepare();
            Project.erase(Project.child(p.stage, "app/test.js"));
            assert p.finish().size() == 1;
            Project.move(p.files, p.backup);
            Project recovered = new Project(root, "Example");
            assert recovered.pending() && Project.read(original).equals("two");
            recovered.discard();
            for (String path : Arrays.asList("..", "/a", "../secret", "a/../../../b", "a//b", "a\\b"))
                denied(() -> Project.child(p.files, path));
            Files.createSymbolicLink(new File(p.files, "symlink").toPath(), root.toPath());
            denied(() -> Project.child(p.files, "symlink/test"));
            denied(() -> Project.list(p.files));
            Files.delete(new File(p.files, "symlink").toPath());
            Project q = new Project(root, "Imported");
            denied(() -> q.importZip(new ByteArrayInputStream(archive("../escape"))));
            q.importZip(new ByteArrayInputStream(
                    archive("file", "src/index.js", ".env", "node_modules/demo", ".git/config")));
            assert Project.list(q.files).equals(new TreeSet<>(Arrays.asList("file", "src/index.js")));
            ByteArrayOutputStream zip = new ByteArrayOutputStream();
            q.exportZip(zip);
            Project r = new Project(root, "Copy");
            r.importZip(new ByteArrayInputStream(zip.toByteArray()));
            assert Project.list(r.files).equals(Project.list(q.files));
            assert Project.read(Project.child(r.files, "src/index.js")).equals("example\n");
            System.out.println("Workspace copy, accept, undo, interruption recovery, traversal, links and "
                               + "ZIP round-trip passed.");
        } finally {
            Project.erase(root);
        }
    }
}
