package dev.pocketcode.studio;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;

/** TinyASR language packs: catalog, parallel segmented downloads (HTTP ranges), unpack, delete. */
final class VoicePacks {
    static final String BASE = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/";
    static final class Pack {
        final String id, label;
        final long size;
        Pack(String id, String label, long size) { this.id = id; this.label = label; this.size = size; }
    }
    static final Pack[] PACKS = {
        new Pack("hi-mr-ur", "Urdu, Hindi, Marathi", 31845582),
        new Pack("en-es-it-pt", "English, Spanish, Italian, Portuguese", 32201841),
        new Pack("en-ru-uk", "English, Russian, Ukrainian", 33400935),
        new Pack("ar", "Arabic", 31288180),
        new Pack("fa", "Persian", 35815690),
        new Pack("en-fa", "English, Persian", 30111631),
        new Pack("bn", "Bengali", 35834382),
        new Pack("gu-bn-pa-si-or-as", "Gujarati, Bengali, Punjabi, Sinhala, Odia, Assamese", 38290793),
        new Pack("ta-te-kn-ml", "Tamil, Telugu, Kannada, Malayalam", 38749394),
        new Pack("tr-az", "Turkish, Azerbaijani", 31313496),
        new Pack("fr-de", "French, German", 32274593),
        new Pack("nl-sv-no-da-is-af", "Dutch, Swedish, Norwegian, Danish, Icelandic, Afrikaans", 38278216),
        new Pack("pl-cs-sk", "Polish, Czech, Slovak", 31813763),
        new Pack("ro-sq", "Romanian, Albanian", 36809390),
        new Pack("hu-fi-et", "Hungarian, Finnish, Estonian", 37774766),
        new Pack("lt-lv", "Lithuanian, Latvian", 36807639),
        new Pack("bg-sr-hr-bs-sl-mk", "Bulgarian, Serbian, Croatian, Bosnian, Slovenian, Macedonian", 36792910),
        new Pack("el", "Greek", 35845004),
        new Pack("he", "Hebrew", 37799563),
        new Pack("be", "Belarusian", 36771925),
        new Pack("ka-hy", "Georgian, Armenian", 36813389),
        new Pack("kk-ky", "Kazakh, Kyrgyz", 37766858),
        new Pack("uz", "Uzbek", 34192838),
        new Pack("tg", "Tajik", 36742394),
        new Pack("tk", "Turkmen", 36778359),
        new Pack("tt-ba", "Tatar, Bashkir", 37754681),
        new Pack("ku", "Kurdish", 36787158),
        new Pack("mn", "Mongolian", 36715471),
        new Pack("id-ms", "Indonesian, Malay", 31307736),
        new Pack("vi", "Vietnamese", 36794068),
        new Pack("th-lo", "Thai, Lao", 36804870),
        new Pack("my", "Burmese", 35838550),
        new Pack("en-km", "English, Khmer", 30127841),
        new Pack("am", "Amharic", 36730123),
        new Pack("zh", "Chinese", 37248428),
        new Pack("yue", "Cantonese", 39728127),
        new Pack("ja", "Japanese", 38764152),
        new Pack("ko", "Korean", 37771646),
    };
    static final String VAD = "silero_vad.onnx", PAR = "tinypar.tpar", LID = "tinylid.bin";

    final File dir;
    final ExecutorService pool = Executors.newFixedThreadPool(8);
    final Map<String, AtomicLong> done = new ConcurrentHashMap<>();
    final Map<String, Long> total = new ConcurrentHashMap<>();
    final Map<String, String> state = new ConcurrentHashMap<>(); // id -> "downloading" | "unpacking" | error text
    VoicePacks(File filesDir) {
        dir = new File(filesDir, "asr");
        dir.mkdirs();
    }
    File tzf(String id) { return new File(dir, id + ".tzf"); }
    File vad() { return new File(dir, VAD); }
    File par() { return new File(dir, PAR); }
    File lid() { return new File(dir, LID); }
    /** Speech detector + language identifier (shared by all packs); blocking, call off the UI thread. */
    void ensureBase() throws Exception {
        if (!vad().isFile()) fetch(VAD, VAD + ".gz", vad(), () -> {});
        if (!lid().isFile()) fetch(LID, LID + ".gz", lid(), () -> {});
    }
    // ---- reply voice (Supertonic 3) ----
    final AtomicLong ttsDone = new AtomicLong();
    volatile String ttsState = ""; // "" | "downloading" | error text
    float ttsProgress() { return Math.min(1f, ttsDone.get() / (float) SuperTts.SIZE); }
    void downloadTts(File filesDir, Runnable onChange) {
        if ("downloading".equals(ttsState)) return;
        ttsState = "downloading";
        ttsDone.set(0);
        new Thread(() -> {
            try {
                File d = SuperTts.dir(filesDir);
                List<String> files = new ArrayList<>(java.util.Arrays.asList(SuperTts.FILES));
                for (String v : SuperTts.VOICES) files.add("voice_styles/" + v + ".json");
                ExecutorService two = Executors.newFixedThreadPool(2);
                List<Future<?>> fs = new ArrayList<>();
                final long[] base = {0};
                for (String f : files) {
                    File out = new File(d, f);
                    if (out.isFile()) continue;
                    fs.add(two.submit(() -> {
                        fetchUrl("tts:" + f, SuperTts.BASE + f, out, false, () -> {
                            long sum = 0;
                            for (Map.Entry<String, AtomicLong> e : done.entrySet())
                                if (e.getKey().startsWith("tts:")) sum += e.getValue().get();
                            ttsDone.set(sum);
                            onChange.run();
                        });
                        return null;
                    }));
                }
                for (Future<?> f : fs) f.get();
                two.shutdown();
                ttsState = "";
            } catch (Exception e) {
                ttsState = "Failed: " + e.getMessage();
            }
            onChange.run();
        }, "tts-download").start();
    }
    void deleteTts(File filesDir) {
        SuperTts.loaded = null;
        deleteTree(SuperTts.dir(filesDir));
    }
    static void deleteTree(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File c : k) deleteTree(c);
        f.delete();
    }
    /** Language codes of a pack, from its id ("hi-mr-ur" -> hi, mr, ur). */
    static String[] langsOf(String id) { return id.split("-"); }
    boolean installed(String id) { return tzf(id).isFile() && vad().isFile(); }
    boolean busy(String id) { String s = state.get(id); return "downloading".equals(s) || "unpacking".equals(s); }
    List<String> installedIds() {
        List<String> out = new ArrayList<>();
        for (Pack p : PACKS) if (installed(p.id)) out.add(p.id);
        return out;
    }
    float progress(String id) {
        Long t = total.get(id); AtomicLong d = done.get(id);
        return t == null || t == 0 || d == null ? 0 : Math.min(1f, d.get() / (float) t);
    }
    void delete(String id) {
        tzf(id).delete();
        new File(dir, id + ".tzf.gz").delete();
        state.remove(id);
    }
    /** Starts downloads (each file in 4 parallel ranges; up to 8 connections in all). onChange runs on a pool thread. */
    void download(List<String> ids, Runnable onChange) {
        List<String> need = new ArrayList<>();
        for (String id : ids) if (!installed(id) && !busy(id)) { need.add(id); state.put(id, "downloading"); }
        if (need.isEmpty()) return;
        new Thread(() -> {
            try {
                if (!vad().isFile()) fetch(VAD, VAD + ".gz", vad(), onChange);
                if (!lid().isFile()) fetch(LID, LID + ".gz", lid(), onChange);
                if (!par().isFile()) try { fetch(PAR, PAR + ".gz", par(), onChange); } catch (Exception ignored) {}
            } catch (Exception e) {
                for (String id : need) state.put(id, "Couldn't download the speech detector: " + e.getMessage());
                onChange.run();
                return;
            }
            ExecutorService files = Executors.newFixedThreadPool(2);
            List<Future<?>> fs = new ArrayList<>();
            for (String id : need)
                fs.add(files.submit(() -> {
                    try {
                        fetch(id, id + ".tzf.gz", tzf(id), onChange);
                        state.remove(id);
                    } catch (Exception e) {
                        state.put(id, "Failed: " + e.getMessage());
                    }
                    onChange.run();
                }));
            for (Future<?> f : fs) try { f.get(); } catch (Exception ignored) {}
            files.shutdown();
        }, "voice-packs").start();
    }
    private void fetch(String key, String remote, File out, Runnable onChange) throws Exception {
        fetchUrl(key, BASE + remote, out, true, onChange);
    }
    void fetchUrl(String key, String url, File out, boolean gzipped, Runnable onChange) throws Exception {
        String remote = url.substring(url.lastIndexOf('/') + 1);
        out.getParentFile().mkdirs();
        File gz = new File(out.getParentFile(), remote + ".part");
        long size = contentLength(url);
        total.put(key, size);
        AtomicLong got = new AtomicLong();
        done.put(key, got);
        try (RandomAccessFile raf = new RandomAccessFile(gz, "rw")) { raf.setLength(size); }
        int parts = size > 4_000_000 ? 4 : 1;
        long chunk = (size + parts - 1) / parts;
        List<Future<?>> fs = new ArrayList<>();
        final long[] lastTick = {0};
        for (int i = 0; i < parts; i++) {
            long from = i * chunk, to = Math.min(size, from + chunk) - 1;
            fs.add(pool.submit(() -> {
                Exception last = null;
                for (int attempt = 0; attempt < 4; attempt++) {
                    try {
                        range(url, gz, from, to, got, () -> {
                            long now = System.currentTimeMillis();
                            if (now - lastTick[0] > 250) { lastTick[0] = now; onChange.run(); }
                        });
                        return null;
                    } catch (Exception e) { last = e; Thread.sleep(800L * (attempt + 1)); }
                }
                throw last;
            }));
        }
        for (Future<?> f : fs) f.get();
        if (!gzipped) {
            if (!gz.renameTo(out)) throw new Exception("Couldn't save " + out.getName());
            return;
        }
        if (remote.endsWith(".tzf.gz")) state.put(key, "unpacking");
        onChange.run();
        File tmp = new File(out.getPath() + ".tmp");
        try (InputStream in = new GZIPInputStream(new FileInputStream(gz), 1 << 16);
             OutputStream o = new FileOutputStream(tmp)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0;) o.write(buf, 0, n);
        }
        if (!tmp.renameTo(out)) throw new Exception("Couldn't save " + out.getName());
        gz.delete();
    }
    private void range(String url, File f, long from, long to, AtomicLong got, Runnable tick) throws Exception {
        if (from > to) return;
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Range", "bytes=" + from + "-" + to);
        int code = c.getResponseCode();
        if (code != 206 && !(code == 200 && from == 0)) throw new Exception("HTTP " + code);
        long wrote = 0;
        try (InputStream in = c.getInputStream(); RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            raf.seek(from);
            byte[] buf = new byte[1 << 16];
            long pos = from;
            for (int n; (n = in.read(buf)) > 0;) {
                raf.write(buf, 0, n);
                pos += n;
                wrote += n;
                got.addAndGet(n);
                tick.run();
            }
            if (pos != to + 1) throw new Exception("Connection closed early");
        } catch (Exception e) {
            got.addAndGet(-wrote); // the retry writes this segment again from its start
            throw e;
        } finally {
            c.disconnect();
        }
    }
    private static long contentLength(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("Range", "bytes=0-0");
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        try {
            int code = c.getResponseCode();
            String cr = c.getHeaderField("Content-Range");
            if (code == 206 && cr != null && cr.contains("/")) return Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1).trim());
            long l = c.getContentLengthLong();
            if (l > 0) return l;
            throw new Exception("HTTP " + code);
        } finally {
            c.disconnect();
        }
    }
}
