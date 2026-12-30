package dev.pocketcode.studio;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.text.*;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;
import java.io.*;
import java.util.*;

abstract class Workspace extends Ui {
    static final int AGENT = 0, FILES = 1, CHANGES = 2, TERMINAL = 3, FOLDER = 11, ZIP = 12, EXPORT = 13;
    final ExecutorService worker = Executors.newSingleThreadExecutor();
    SharedPreferences prefs;
    Project project;
    Engine engine;
    File projects;
    LinearLayout body;
    int tab = AGENT;
    List<String> changed = new ArrayList<>();
    boolean busy, working, online;
    String folder = "", opened = "", review = "", importName = "";
    Code editor;
    final StringBuilder output = new StringBuilder();
    TextView log;
    ScrollView logScroll;
    EditText command;
    abstract void render();
    abstract void projectOpened();
    abstract void onRejected();
    abstract void attach(String file);
    abstract void status(String text, boolean canStop);
    /** Review (ReviewScreen) — replaces the old Changes tab. */
    abstract void openReview();

    interface Job {
        void run() throws Exception;
    }
    /** Actions that came in while a job ran: they run, in order, as soon as it ends (never a "wait" popup). */
    final List<Runnable> afterJob = new ArrayList<>();
    private void drainAfterJob() {
        while (!busy && !afterJob.isEmpty())
            afterJob.remove(0).run();
    }
    void job(String title, boolean cancelable, Job job, Runnable success) {
        if (busy) {
            afterJob.add(() -> job(title, cancelable, job, success));
            return;
        }
        busy = true;
        engine.reset();
        status(title, cancelable);
        worker.execute(() -> {
            String error = null;
            try {
                job.run();
            } catch (Exception e) {
                error = message(e);
            }
            final String result = error;
            runOnUiThread(() -> {
                if (isDestroyed()) {
                    detachedDone();
                    return;
                }
                busy = false;
                status("", false);
                if (result != null)
                    alert(title, result);
                else
                    success.run();
                drainAfterJob();
            });
        });
    }
    final ExecutorService side = Executors.newCachedThreadPool();
    /** Work that has nothing to do with the agent run (model lists, catalog): never blocked by it, never resets it. */
    void sideJob(String title, Job job, Runnable success) {
        {}
        side.execute(() -> {
            String error = null;
            try {
                job.run();
            } catch (Exception e) {
                error = message(e);
            }
            final String result = error;
            runOnUiThread(() -> {
                if (isDestroyed())
                    return;
                if (result != null)
                    alert(title, result);
                else
                    success.run();
            });
        });
    }
    /** A job finished after the activity was destroyed (the foreground service kept it running). */
    void detachedDone() {}
    boolean idle() {
        return !busy;
    }
    /** False while a job runs; {@code again} then runs by itself as soon as it ends. */
    boolean idle(Runnable again) {
        if (!busy)
            return true;
        afterJob.add(again);
        return false;
    }
    /** Agent changes still waiting for review are kept (applied) before the user changes files, like a new message does. */
    boolean keepPending() {
        if (!project.pending())
            return true;
        try {
            project.accept();
            changed = new ArrayList<>();
            return true;
        } catch (IOException e) {
            alert("Couldn't keep the agent's changes", message(e));
            return false;
        }
    }
    boolean writable() {
        return idle() && keepPending();
    }
    void afterEditor(Runnable fn) {
        if (editor != null && editor.dirty()) {
            dialog("Save " + new File(opened).getName() + "?", "You have unsaved changes.", null, "Discard", fn, "Cancel",
                    "Save", false, () -> {
                        if (save())
                            fn.run();
                        return true;
                    });
        } else
            fn.run();
    }
    void pick(int next) {
        afterEditor(() -> {
            hideIme();
            editor = null;
            opened = "";
            review = "";
            if (tab == FILES && next == FILES)
                folder = "";
            tab = next;
            render();
        });
    }
    void load(String name) throws Exception {
        Project next = new Project(projects, name);
        changed = next.pending() ? next.differences() : new ArrayList<>();
        project = next;
        prefs.edit().putString("project", name).apply();
        opened = folder = review = "";
        editor = null;
        output.setLength(0);
        tab = AGENT;
        projectOpened();
    }
    void choose(String name) {
        if (!idle())
            return;
        try {
            load(name);
            render();
        } catch (Exception e) {
            alert("Open project", message(e));
        }
    }
    void projects() {
        if (!idle())
            return;
        LinearLayout c = col();
        Dialog d = sheet("Projects", c);
        c.addView(item("new", "New project", ACCENT, () -> {
            d.dismiss();
            create(0);
        }));
        c.addView(item("folder", "Import folder", ACCENT, () -> {
            d.dismiss();
            create(FOLDER);
        }));
        c.addView(item("file", "Import ZIP", ACCENT, () -> {
            d.dismiss();
            create(ZIP);
        }));
        c.addView(item("export", "Export current ZIP", ACCENT, () -> {
            d.dismiss();
            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                                           .setType("application/zip")
                                           .addCategory(Intent.CATEGORY_OPENABLE)
                                           .putExtra(Intent.EXTRA_TITLE, project.root.getName() + ".zip"),
                    EXPORT);
        }));
        gap(c, 8);
        line(c);
        gap(c, 10);
        TextView note = label(
                "Imports are private copies. Export a ZIP to keep your work outside the app.", 13, MUTED);
        pad(note, 9, 4);
        c.addView(note);
        gap(c, 6);
        try {
            for (File p : Project.children(projects))
                if (p.isDirectory() && Project.valid(p.getName())) {
                    boolean current = p.equals(project.root);
                    LinearLayout row =
                            item(current ? "check" : "folder", p.getName(), current ? ACCENT : MUTED, () -> {
                                d.dismiss();
                                choose(p.getName());
                            });
                    if (current)
                        press(row, LIGHT, 12, 0, d::dismiss);
                    c.addView(row);
                }
        } catch (Exception e) {
            tip(message(e));
        }
        d.show();
    }
    void create(int kind) {
        prompt(kind == 0 ? "New project" : "Name the imported copy", "Project name", "", name -> {
            if (!Project.valid(name)) {
                tip("Use letters, numbers, spaces, dots or dashes");
                return;
            }
            if (new File(projects, name).exists() || name.equals("_scratch")) {
                tip("Name already in use");
                return;
            }
            importName = name;
            if (kind == 0) {
                choose(name);
                return;
            }
            if (kind == FOLDER)
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), FOLDER);
            else
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                               .setType("*/*")
                                               .addCategory(Intent.CATEGORY_OPENABLE),
                        ZIP);
        });
    }
    @Override
    public void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        b.putString("import", importName);
    }
    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null)
            return;
        Uri uri = data.getData();
        if (request == EXPORT) {
            job("Exporting project", false, () -> {
                try (OutputStream o = getContentResolver().openOutputStream(uri, "wt")) {
                    if (o == null)
                        throw new IOException("Unable to open destination");
                    project.exportZip(o);
                }
            }, () -> tip("ZIP saved"));
            return;
        }
        if (request != FOLDER && request != ZIP)
            return;
        String name = importName;
        job("Importing project", false, () -> {
            if (!Project.valid(name) || new File(projects, name).exists())
                throw new IOException("Choose a new project name");
            File tmp = new File(getFilesDir(), "import");
            Project.erase(tmp);
            Project p = new Project(tmp, name);
            try {
                if (request == FOLDER)
                    copyTree(uri, DocumentsContract.getTreeDocumentId(uri), "", p, new Project.Limit());
                else
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        if (in == null)
                            throw new IOException("Unable to read ZIP");
                        p.importZip(in);
                    }
                Project.move(p.root, new File(projects, name));
            } finally {
                Project.erase(tmp);
            }
        }, () -> choose(name));
    }
    void copyTree(Uri tree, String id, String prefix, Project target, Project.Limit limit) throws Exception {
        ContentResolver cr = getContentResolver();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        String[] cols = {
                Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE};
        try (Cursor cursor = cr.query(children, cols, null, null, null)) {
            if (cursor == null)
                throw new IOException("Unable to read folder");
            while (cursor.moveToNext()) {
                String child = cursor.getString(0), name = cursor.getString(1);
                if (name == null || name.contains("/"))
                    throw new IOException("Invalid filename");
                if (Project.ignored(name))
                    continue;
                limit.add(0);
                String path = prefix + name;
                File dest = Project.child(target.files, path);
                if (Document.MIME_TYPE_DIR.equals(cursor.getString(2)))
                    copyTree(tree, child, path + "/", target, limit);
                else
                    try (InputStream in = cr.openInputStream(
                                 DocumentsContract.buildDocumentUriUsingTree(tree, child))) {
                        limit.receive(in, dest);
                    }
            }
        }
    }

    LinearLayout pageHead(String heading) {
        LinearLayout head = row();
        pad(head, 17, 6);
        head.addView(title(heading), weight(0, 44));
        body.addView(head, lp(F, W));
        return head;
    }
    void empty(String kind, String heading, String message) {
        LinearLayout v = col();
        v.setGravity(Gravity.CENTER);
        pad(v, 25, 22);
        v.addView(icon(kind, ACCENT, 30), lp(54, 54));
        gap(v, 8);
        v.addView(strong(heading, 18, TEXT));
        gap(v, 8);
        TextView note = label(message, 14, MUTED);
        note.setGravity(Gravity.CENTER);
        v.addView(note);
        body.addView(v, weight(F, 0));
    }
    LinearLayout fileRow(File f, Runnable open) {
        LinearLayout row = row();
        pad(row, 4, 0);
        row.setMinimumHeight(dp(45));
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (f.isDirectory() || ext.isEmpty() || ext.length() > 4)
            row.addView(icon(f.isDirectory() ? "folder" : "file", f.isDirectory() ? ACCENT : MUTED, 18),
                    lp(26, 39));
        else {
            int tint = ext.matches("js|jsx|json")     ? 0xffe6c172
                    : ext.matches("ts|tsx|py|md")     ? BLUE
                    : ext.matches("java|html|xml|rs") ? 0xffefa78b
                                                      : ACCENT;
            TextView token = mono(ext.toUpperCase(Locale.ROOT), 10, tint);
            token.setGravity(Gravity.CENTER);
            row.addView(token, lp(26, 39));
        }
        gap(row, 9);
        TextView path = label(name, 14, TEXT);
        oneLine(path);
        row.addView(path, weight(0, 43));
        if (f.isDirectory())
            row.addView(icon("right", DIM, 14), lp(19, 40));
        else
            row.addView(mono(android.text.format.Formatter.formatShortFileSize(this, f.length()), 11, DIM));
        press(row, 0, 6, 0, open);
        return row;
    }
    void files() {
        if (!opened.isEmpty()) {
            edit();
            return;
        }
        LinearLayout h = pageHead(folder.isEmpty() ? "Files" : folder);
        h.addView(iconButton("add", "New file", () -> {
            if (!keepPending())
                return;
            prompt("New file", "src/main.js", "", name -> {
                try {
                    String path = folder + name;
                    File f = Project.child(project.files, path);
                    Project.mkdir(f.getParentFile());
                    if (!f.createNewFile())
                        throw new IOException("File already exists");
                    opened = path;
                    render();
                } catch (Exception e) {
                    alert("Create file", message(e));
                }
            });
        }), lp(42, 44));
        try {
            File dir = folder.isEmpty()
                    ? project.files
                    : Project.child(project.files, folder.substring(0, folder.length() - 1));
            File[] items = Project.children(dir);
            if (items.length == 0) {
                empty("folder", "This folder is empty",
                        "Tap + to create a file or ask the agent to build something.");
                return;
            }
            ListView list = new ListView(this);
            list.setDivider(null);
            list.setPadding(dp(9), 0, dp(9), dp(10));
            list.setAdapter(new BaseAdapter() {
                public int getCount() {
                    return items.length;
                }
                public Object getItem(int i) {
                    return items[i];
                }
                public long getItemId(int i) {
                    return i;
                }
                public View getView(int i, View unused, ViewGroup parent) {
                    File f = items[i];
                    boolean dir = f.isDirectory();
                    return fileRow(f, () -> {
                        if (!idle())
                            return;
                        if (java.nio.file.Files.isSymbolicLink(f.toPath())) {
                            tip("Links are unsupported");
                            return;
                        }
                        if (dir)
                            folder += f.getName() + "/";
                        else
                            opened = folder + f.getName();
                        render();
                    });
                }
            });
            body.addView(list, weight(F, 0));
        } catch (Exception e) {
            empty("folder", "Folder unavailable", message(e));
        }
    }
    void parentFolder() {
        folder = folder.substring(0, Math.max(0, folder.lastIndexOf('/', folder.length() - 2) + 1));
        render();
    }
    void leaveFile() {
        afterEditor(() -> {
            hideIme();
            editor = null;
            opened = "";
            render();
        });
    }
    boolean save() {
        try {
            if (busy) {
                afterJob.add(this::save);
                return false;
            }
            if (!keepPending())
                return false;
            String text = editor.getText().toString();
            if (text.getBytes(StandardCharsets.UTF_8).length > Project.MAX_FILE)
                throw new IOException("File exceeds 512 KB");
            Project.write(Project.child(project.files, opened), text);
            new History(project).snapshot("Edited " + opened, "");
            editor.original = text;
            {}
            return true;
        } catch (Exception e) {
            alert("Save file", message(e));
            return false;
        }
    }
    void edit() {
        try {
            String content = Project.read(Project.child(project.files, opened));
            LinearLayout h = row();
            pad(h, 7, 5);
            h.addView(iconButton("back", "Back to files", this::leaveFile), lp(40, 44));
            TextView path = strong(new File(opened).getName(), 15, TEXT);
            oneLine(path);
            h.addView(path, weight(0, 44));
            body.addView(h, lp(F, W));
            editor = new Code(this, content);
            if (!project.pending()) {
                h.addView(iconButton("agent", "Ask about file", () -> {
                    if (!editor.dirty() || save())
                        attach(opened);
                }), lp(40, 44));
                if (opened.matches(".*\\.(js|mjs|cjs|ts|tsx|jsx)"))
                    h.addView(iconButton("play", "Run with Bun", () -> {
                        if (!editor.dirty() || save()) {
                            String script = opened;
                            confirm("Run " + new File(script).getName() + "?",
                                    "Only run code you trust. It can access this app’s files and the "
                                            + "network.",
                                    "Run", () -> {
                                        pick(TERMINAL);
                                        runCommand("bun " + script, script);
                                    });
                        }
                    }), lp(40, 44));
                h.addView(button("Save", false, this::save), lp(W, 39));
            } else {
                editor.setKeyListener(null);
                editor.setTextIsSelectable(true);
                h.addView(button("Review", false, this::openReview));
            }
            line(body);
            body.addView(editor, weight(F, 0));
            if (!project.pending()) {
                LinearLayout keys = row();
                keys.setBackgroundColor(PANEL);
                for (String symbol : new String[] {"⇥", "{", "}", "(", ")", "[", "]", ";", "=", "/"}) {
                    TextView k = mono(symbol, 16, MUTED);
                    k.setGravity(Gravity.CENTER);
                    press(k, 0, 9, 0, () -> {
                        int a = Math.max(0, editor.getSelectionStart()),
                            b = Math.max(0, editor.getSelectionEnd());
                        editor.getText().replace(
                                Math.min(a, b), Math.max(a, b), symbol.equals("⇥") ? "  " : symbol);
                    });
                    keys.addView(k, weight(0, 40));
                }
                body.addView(keys, lp(F, 40));
            }
        } catch (Exception e) {
            opened = "";
            editor = null;
            alert("Open file", message(e));
            body.removeAllViews();
            files();
        }
    }
    void changes() {
        if (!review.isEmpty()) {
            String path = review;
            LinearLayout h = pageHead(new File(path).getName());
            try {
                File a = Project.child(project.files, path), b = Project.child(project.stage, path);
                TextView v = mono("", 13, TEXT);
                v.setGravity(Gravity.TOP | Gravity.START);
                v.setTextIsSelectable(true);
                pad(v, 15, 12);
                v.setText(Code.diff(a.isFile() ? Project.read(a) : "", b.isFile() ? Project.read(b) : ""));
                body.addView(scroll(v), weight(F, 0));
            } catch (Exception e) {
                empty("file", "Preview unavailable", message(e));
            }
            return;
        }
        pageHead("Changes");
        if (changed.isEmpty()) {
            empty("changes", "No pending changes", "The agent’s proposed edits will appear here for review.");
            return;
        }
        LinearLayout c = col();
        pad(c, 11, 4);
        TextView note = label("Tap a file to compare it with your saved version.", 14, MUTED);
        pad(note, 8, 7);
        c.addView(note);
        gap(c, 8);
        for (String path : changed) {
            boolean add = !new File(project.files, path).isFile(),
                    del = !new File(project.stage, path).isFile();
            LinearLayout change = item(add ? "add"
                            : del          ? "close"
                                           : "file",
                    path,
                    add           ? GREEN
                            : del ? RED
                                  : BLUE,
                    () -> {
                        review = path;
                        render();
                    });
            change.addView(strong(add            ? "Added"
                                           : del ? "Deleted"
                                                 : "Edited",
                                   12,
                                   add           ? GREEN
                                           : del ? RED
                                                 : BLUE),
                    2);
            c.addView(change);
        }
        body.addView(scroll(c), weight(F, 0));
        LinearLayout actions = row();
        pad(actions, 16, 14);
        actions.addView(
                button("Discard all", false,
                        ()
                                -> confirm("Discard changes?", "Your saved files will stay as they are.",
                                        "Discard", () -> resolve(false))),
                weight(0, 48));
        gap(actions, 10);
        actions.addView(button("Accept all", true, () -> resolve(true)), weight(0, 48));
        body.addView(actions);
    }
    void resolve(boolean keep) {
        job(keep ? "Applying changes" : "Discarding changes", false,
                ()
                        -> {
                    if (keep)
                        project.accept();
                    else
                        project.discard();
                },
                () -> {
                    changed.clear();
                    folder = "";
                    review = "";
                    if (!keep)
                        onRejected();
                    if (tab == CHANGES)
                        tab = AGENT;
                    render();
                    {}
                });
    }
    void terminal() {
        LinearLayout h = pageHead("Terminal");
        h.addView(button("Clear", false, () -> {
            if (idle()) {
                output.setLength(0);
                render();
            }
        }));
        TextView note =
                label("Android sh  ·  60s per command\nUse bun for JavaScript and rg for search.", 13, MUTED);
        body.addView(note, margin(F, W, 18, 0, 18, 12));
        log = mono(output.toString(), 13, GREEN);
        log.setGravity(Gravity.TOP | Gravity.START);
        log.setHint("Try bun --version or ls");
        log.setHintTextColor(DIM);
        log.setTextIsSelectable(true);
        pad(log, 14, 14);
        logScroll = scroll(log);
        logScroll.setBackground(bg(0xff0c0e0f, 9, LINE));
        LinearLayout.LayoutParams p = weight(F, 0);
        p.setMargins(dp(13), 0, dp(13), 0);
        body.addView(logScroll, p);
        LinearLayout row = row();
        pad(row, 13, 12);
        command = input("Enter a command");
        command.setTypeface(android.graphics.Typeface.MONOSPACE);
        command.setImeOptions(EditorInfo.IME_ACTION_GO);
        Runnable run = () -> {
            String s = command.getText().toString().trim();
            if (s.isEmpty() || !keepPending())
                return;
            Runnable go = () -> {
                command.setText("");
                runCommand(s, null);
            };
            if (prefs.getBoolean("trusted", false))
                go.run();
            else
                confirm("Run a shell command?",
                        "Commands can change the app’s files and use the network. Only run commands you "
                                + "trust.",
                        "Run", () -> {
                            prefs.edit().putBoolean("trusted", true).apply();
                            go.run();
                        });
        };
        command.setOnEditorActionListener((v, a, event) -> {
            if (a == EditorInfo.IME_ACTION_GO) {
                run.run();
                return true;
            }
            return false;
        });
        row.addView(command, weight(0, 48));
        gap(row, 9);
        row.addView(button("Run", true, run), lp(W, 48));
        body.addView(row);
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }
    void runCommand(String cmd, String script) {
        if (!keepPending())
            return;
        hideIme();
        output.append("$ ").append(cmd).append('\n');
        log.setText(output);
        final StringBuilder capture = new StringBuilder();
        job("Running command", true,
                ()
                        -> {
                    new History(project).snapshot("Before running " + (cmd.length() > 30 ? cmd.substring(0, 29) + "…" : cmd), "");
                    String outcome = "Done";
                    final long[] next = {0L};
                    try {
                        engine.command(project, cmd, script, s -> {
                            if (capture.length() >= 60000)
                                return;
                            capture.append(s, 0, Math.min(s.length(), 60000 - capture.length())).append('\n');
                            long now = SystemClock.uptimeMillis();
                            if (now >= next[0]) {
                                next[0] = now + 150;
                                String partial = capture.toString();
                                runOnUiThread(() -> {
                                    if (tab != TERMINAL || isDestroyed())
                                        return;
                                    log.setText(output.toString() + partial);
                                    logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
                                });
                            }
                        });
                    } catch (Exception e) {
                        outcome = message(e);
                    }
                    capture.append("[").append(outcome).append("]\n\n");
                    new History(project).snapshot("Ran " + (cmd.length() > 40 ? cmd.substring(0, 39) + "…" : cmd), "");
                },
                () -> {
                    output.append(capture);
                    if (output.length() > 90000)
                        output.delete(0, output.length() - 90000);
                    if (tab == TERMINAL) {
                        log.setText(output);
                        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
                    }
                });
    }
}
