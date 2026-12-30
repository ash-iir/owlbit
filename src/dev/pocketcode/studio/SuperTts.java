package dev.pocketcode.studio;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import java.io.File;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.LinkedBlockingQueue;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Supertonic 3 (Supertone, OpenRAIL-M): on-device neural text-to-speech in 31 languages, run with ONNX Runtime.
 * Pipeline from supertone-inc/supertonic java/Helper.java: duration predictor → text encoder → flow-matching vector
 * estimator (N steps) → vocoder. Speaks sentence by sentence: the next one is synthesized while the current one plays.
 */
final class SuperTts {
    static final String BASE = "https://huggingface.co/Supertone/supertonic-3/resolve/main/";
    static final String[] FILES = {"onnx/duration_predictor.onnx", "onnx/text_encoder.onnx", "onnx/vector_estimator.onnx",
            "onnx/vocoder.onnx", "onnx/tts.json", "onnx/unicode_indexer.json"};
    static final String[] VOICES = {"M1", "M2", "M3", "M4", "M5", "F1", "F2", "F3", "F4", "F5"};
    static final long SIZE = 398_000_000L;
    static final List<String> LANGS = Arrays.asList("en", "ko", "ja", "ar", "bg", "cs", "da", "de", "el", "es", "et", "fi",
            "fr", "hi", "hr", "hu", "id", "it", "lt", "lv", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "tr", "uk", "vi", "na");

    static SuperTts loaded;

    static File dir(File filesDir) { return new File(filesDir, "tts"); }
    static boolean installed(File filesDir) {
        File d = dir(filesDir);
        for (String f : FILES) if (!new File(d, f).isFile()) return false;
        return new File(d, "voice_styles/M1.json").isFile();
    }

    final OrtEnvironment env;
    final OrtSession dp, enc, vec, voc;
    final long[] indexer;
    final int sampleRate, baseChunk, compress, ldim;
    OnnxTensor styleTtl, styleDp;
    String voice = "";
    final File root;

    private SuperTts(File root) throws Exception {
        this.root = root;
        env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions o = new OrtSession.SessionOptions();
        o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        int cores = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() - 2));
        o.setIntraOpNumThreads(cores);
        File d = new File(root, "onnx");
        dp = env.createSession(new File(d, "duration_predictor.onnx").getPath(), o);
        enc = env.createSession(new File(d, "text_encoder.onnx").getPath(), o);
        vec = env.createSession(new File(d, "vector_estimator.onnx").getPath(), o);
        voc = env.createSession(new File(d, "vocoder.onnx").getPath(), o);
        JSONObject cfg = new JSONObject(read(new File(d, "tts.json")));
        sampleRate = cfg.getJSONObject("ae").getInt("sample_rate");
        baseChunk = cfg.getJSONObject("ae").getInt("base_chunk_size");
        compress = cfg.getJSONObject("ttl").getInt("chunk_compress_factor");
        ldim = cfg.getJSONObject("ttl").getInt("latent_dim");
        JSONArray idx = new JSONArray(read(new File(d, "unicode_indexer.json")));
        indexer = new long[idx.length()];
        for (int i = 0; i < indexer.length; i++) indexer[i] = idx.getLong(i);
    }
    static synchronized SuperTts get(File filesDir) throws Exception {
        if (loaded == null) loaded = new SuperTts(dir(filesDir));
        return loaded;
    }
    static String read(File f) throws Exception { return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8); }

    synchronized void useVoice(String name) throws Exception {
        if (name.equals(voice) && styleTtl != null) return;
        File f = new File(root, "voice_styles/" + name + ".json");
        if (!f.isFile()) f = new File(root, "voice_styles/M1.json");
        JSONObject j = new JSONObject(read(f));
        if (styleTtl != null) styleTtl.close();
        if (styleDp != null) styleDp.close();
        styleTtl = style(j.getJSONObject("style_ttl"));
        styleDp = style(j.getJSONObject("style_dp"));
        voice = name;
    }
    OnnxTensor style(JSONObject s) throws Exception {
        JSONArray dims = s.getJSONArray("dims");
        long[] shape = {1, dims.getLong(1), dims.getLong(2)};
        float[] flat = new float[(int) (shape[1] * shape[2])];
        JSONArray data = s.getJSONArray("data");
        int k = 0;
        for (int b = 0; b < data.length(); b++) {
            JSONArray rows = data.getJSONArray(b);
            for (int r = 0; r < rows.length(); r++) {
                JSONArray row = rows.getJSONArray(r);
                for (int c = 0; c < row.length() && k < flat.length; c++) flat[k++] = (float) row.getDouble(c);
            }
        }
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(flat), shape);
    }

    /** One tiny synthesis so the first real sentence doesn't pay for graph warm-up. */
    void warm() {
        try { synth("Hi.", "en", 2, 1f); } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------ text

    static String prep(String text, String lang) {
        String t = Normalizer.normalize(text, Normalizer.Form.NFKD);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < t.length(); ) {
            int cp = t.codePointAt(i);
            i += Character.charCount(cp);
            boolean emoji = (cp >= 0x1F300 && cp <= 0x1FAFF) || (cp >= 0x2600 && cp <= 0x27BF) || (cp >= 0x1F1E6 && cp <= 0x1F1FF);
            if (!emoji) b.appendCodePoint(cp);
        }
        t = b.toString().replace("–", "-").replace("—", "-").replace("‑", "-").replace("_", " ")
                .replace("\u201C", "\"").replace("\u201D", "\"").replace("\u2018", "'").replace("\u2019", "'")
                .replace("´", "'").replace("`", "'").replace("[", " ").replace("]", " ").replace("|", " ")
                .replace("/", " ").replace("#", " ").replace("→", " ").replace("←", " ").replace("@", " at ")
                .replaceAll("[♥☆♡©\\\\*]", "");
        t = t.replaceAll(" ([,.!?;:'])", "$1").replaceAll("\\s+", " ").trim();
        if (!t.matches("(?s).*[.!?;:,'\")\\]}…。」』】〉》›»۔؟]$")) t += ".";
        if (!LANGS.contains(lang)) lang = "na";
        return "<" + lang + ">" + t + "</" + lang + ">";
    }

    // ------------------------------------------------------------------ synthesis

    /** One sentence → mono float PCM at sampleRate. */
    synchronized float[] synth(String text, String lang, int steps, float speed) throws Exception {
        String p = prep(text, lang);
        int[] cps = p.codePoints().toArray();
        int n = cps.length;
        long[] ids = new long[n];
        for (int i = 0; i < n; i++) ids[i] = cps[i] < indexer.length ? indexer[cps[i]] : 0;
        float[] tmask = new float[n];
        Arrays.fill(tmask, 1f);
        try (OnnxTensor idsT = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), new long[] {1, n});
             OnnxTensor maskT = OnnxTensor.createTensor(env, FloatBuffer.wrap(tmask), new long[] {1, 1, n})) {
            Map<String, OnnxTensor> in = new HashMap<>();
            in.put("text_ids", idsT);
            in.put("style_dp", styleDp);
            in.put("text_mask", maskT);
            float dur;
            try (OrtSession.Result r = dp.run(in)) {
                Object v = r.get(0).getValue();
                dur = v instanceof float[][] ? ((float[][]) v)[0][0] : ((float[]) v)[0];
            }
            dur /= speed;
            in.clear();
            in.put("text_ids", idsT);
            in.put("style_ttl", styleTtl);
            in.put("text_mask", maskT);
            try (OrtSession.Result er = enc.run(in)) {
                OnnxTensor emb = (OnnxTensor) er.get(0);
                long wavLen = (long) (dur * sampleRate);
                int chunk = baseChunk * compress;
                int L = (int) ((wavLen + chunk - 1) / chunk);
                int D = ldim * compress;
                float[] xt = new float[D * L];
                Random rng = new Random();
                for (int i = 0; i < xt.length; i++) xt[i] = (float) rng.nextGaussian();
                float[] lmask = new float[L];
                Arrays.fill(lmask, 1f);
                try (OnnxTensor lmT = OnnxTensor.createTensor(env, FloatBuffer.wrap(lmask), new long[] {1, 1, L});
                     OnnxTensor totT = OnnxTensor.createTensor(env, new float[] {steps})) {
                    for (int s = 0; s < steps; s++) {
                        try (OnnxTensor curT = OnnxTensor.createTensor(env, new float[] {s});
                             OnnxTensor xT = OnnxTensor.createTensor(env, FloatBuffer.wrap(xt), new long[] {1, D, L})) {
                            Map<String, OnnxTensor> vi = new HashMap<>();
                            vi.put("noisy_latent", xT);
                            vi.put("text_emb", emb);
                            vi.put("style_ttl", styleTtl);
                            vi.put("latent_mask", lmT);
                            vi.put("text_mask", maskT);
                            vi.put("current_step", curT);
                            vi.put("total_step", totT);
                            try (OrtSession.Result vr = vec.run(vi)) {
                                FloatBuffer fb = ((OnnxTensor) vr.get(0)).getFloatBuffer();
                                fb.get(xt, 0, Math.min(xt.length, fb.remaining()));
                            }
                        }
                    }
                }
                try (OnnxTensor xT = OnnxTensor.createTensor(env, FloatBuffer.wrap(xt), new long[] {1, D, L});
                     OrtSession.Result wr = voc.run(java.util.Collections.singletonMap("latent", xT))) {
                    FloatBuffer fb = ((OnnxTensor) wr.get(0)).getFloatBuffer();
                    int len = (int) Math.min(fb.remaining(), wavLen);
                    float[] wav = new float[len];
                    fb.get(wav, 0, len);
                    return wav;
                }
            }
        }
    }

    /** Splits a reply into sentences of at most ~280 characters. */
    static List<String> sentences(String text, String lang) {
        int max = lang.equals("ko") || lang.equals("ja") ? 110 : 280;
        List<String> out = new ArrayList<>();
        for (String s : text.split("(?<=[.!?۔؟。！？])\\s+|\\n+")) {
            s = s.trim();
            if (s.isEmpty()) continue;
            while (s.length() > max) {
                int cut = s.lastIndexOf(',', max);
                if (cut < max / 3) cut = s.lastIndexOf(' ', max);
                if (cut < max / 3) cut = max;
                out.add(s.substring(0, cut + (cut < s.length() && s.charAt(cut) == ',' ? 1 : 0)).trim());
                s = s.substring(Math.min(s.length(), cut + 1)).trim();
            }
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    // ------------------------------------------------------------------ playback

    /** Speaks text; synthesis of the next sentence overlaps playback of the current one. Stoppable. */
    static final class Speaker {
        final SuperTts tts;
        volatile boolean stopped;
        AudioTrack track;
        final boolean call; // in a call: play as voice communication so echo cancellation hears it
        Speaker(SuperTts tts) { this(tts, false); }
        Speaker(SuperTts tts, boolean call) { this.tts = tts; this.call = call; }

        void speak(String text, String lang, float speed, Runnable done) {
            begin(speed, done);
            add(text, lang);
            end();
        }

        // streaming: begin(), add() each piece of the reply as it arrives, end() when the reply is complete
        final LinkedBlockingQueue<String[]> in = new LinkedBlockingQueue<>();
        static final String[] CLOSE = new String[0];
        volatile boolean started;
        void add(String text, String lang) {
            for (String part : sentences(text, lang)) in.add(new String[] {part, lang});
        }
        void end() { in.add(CLOSE); }
        void begin(float speed, Runnable done) {
            if (started) return;
            started = true;
            final LinkedBlockingQueue<float[]> q = new LinkedBlockingQueue<>(3);
            final float[] END = new float[0];
            Thread gen = new Thread(() -> {
                try {
                    while (!stopped) {
                        String[] item = in.take();
                        if (item == CLOSE) break;
                        float[] w = tts.synth(item[0], item[1], 5, speed);
                        if (stopped) break;
                        q.put(w);
                    }
                } catch (Throwable ignored) {
                } finally {
                    try { q.put(END); } catch (InterruptedException ignored) {}
                }
            }, "tts-gen");
            Thread play = new Thread(() -> {
                try {
                    int min = AudioTrack.getMinBufferSize(tts.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT);
                    track = new AudioTrack.Builder()
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(call ? AudioAttributes.USAGE_VOICE_COMMUNICATION : AudioAttributes.USAGE_ASSISTANT)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                                    .setSampleRate(tts.sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                            .setBufferSizeInBytes(Math.max(min, tts.sampleRate * 4 / 2))
                            .setTransferMode(AudioTrack.MODE_STREAM).build();
                    track.play();
                    float[] gap = new float[tts.sampleRate / 6];
                    while (!stopped) {
                        float[] w = q.take();
                        if (w == END) break;
                        for (int o = 0; o < w.length && !stopped; ) {
                            int n = track.write(w, o, Math.min(4096, w.length - o), AudioTrack.WRITE_BLOCKING);
                            if (n <= 0) break;
                            o += n;
                        }
                        if (!stopped) track.write(gap, 0, gap.length, AudioTrack.WRITE_BLOCKING);
                    }
                    if (!stopped) {
                        long until = System.currentTimeMillis() + 600;
                        while (!stopped && System.currentTimeMillis() < until) Thread.sleep(40);
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (track != null) { try { track.stop(); } catch (Throwable ignored) {} track.release(); track = null; }
                    if (!stopped && done != null) done.run();
                }
            }, "tts-play");
            gen.start();
            play.start();
        }
        void stop() {
            stopped = true;
            in.add(CLOSE);
            AudioTrack t = track;
            if (t != null) try { t.pause(); t.flush(); } catch (Throwable ignored) {}
        }
    }
}
