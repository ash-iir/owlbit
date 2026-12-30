package dev.pocketcode.studio;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.Editable;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Voice in the message box, all on the phone with TinyASR.
 * Call: the message box turns into a call bar; end of your turn sends the words, the reply is spoken (barge-in stops it).
 * Dictation: the mic writes what you say into the message box live; tap ✓ (or send) to stop.
 * Every installed language pack is used: tinylid picks the spoken language at the start of each turn.
 */
final class VoiceCall {
    static VoiceCall active;
    /** Loaded packs, most recently used last (at most 3 kept in memory). */
    static final LinkedHashMap<String, Long> loaded = new LinkedHashMap<>();
    static long lid;

    final MainActivity a;
    final boolean dictate;
    volatile boolean open = true, muted = false;
    volatile int mode = 0; // 0 listening, 1 thinking, 2 speaking
    volatile float level = 0;
    String statusText = "Starting…", heardText = "", replyText = "", liveHeard = "";
    TextView status, heard;
    View wave, muteB;
    TextToSpeech tts;
    boolean ttsReady;
    volatile SuperTts neural; // Supertonic 3 when downloaded (Settings › Voice), else Android TTS
    SuperTts.Speaker speaker;
    // echo guard: the reply's own words heard back through the mic are not you talking
    volatile java.util.Set<String> echo = new java.util.HashSet<>();
    volatile long echoUntil;
    volatile boolean resetAsr;
    android.media.AudioManager am;
    int prevAudioMode = -1;
    Thread loop;
    final StringBuilder committed = new StringBuilder();
    String partial = "";
    String base = ""; // dictation: what was in the message box before
    String usedLang = "";

    VoiceCall(MainActivity a, boolean dictate) {
        this.a = a;
        this.dictate = dictate;
    }

    static void start(MainActivity a) { start(a, false); }

    static void start(MainActivity a, boolean dictate) {
        if (active != null) {
            if (active.dictate && dictate) active.stopDictation();
            return;
        }
        if (!Asr.ok) {
            a.alert(dictate ? "Voice input" : "Voice call", "The speech engine didn't load on this phone.\n\n" + Asr.loadError);
            return;
        }
        if (!VoiceSetup.done() || a.voicePacks().installedIds().isEmpty()) {
            new VoiceSetup(a, dictate).show();
            return;
        }
        if (a.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            a.pendingVoice = dictate ? 2 : 1;
            a.requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO}, 41);
            return;
        }
        active = new VoiceCall(a, dictate);
        active.begin();
    }

    void begin() {
        if (dictate) {
            base = a.composer == null ? a.draft : a.composer.getText().toString();
            statusText = "Listening…";
        } else {
            a.hideIme();
            if (SuperTts.installed(a.getFilesDir()) && !"system".equals(Prefs.str("voice.tts", "")))
                new Thread(() -> {
                    try {
                        SuperTts t = SuperTts.get(a.getFilesDir());
                        t.useVoice(Prefs.str("voice.style", "F1"));
                        t.warm();
                        neural = t;
                    } catch (Throwable e) {
                        a.runOnUiThread(() -> a.tip("Neural voice didn't load: " + e.getMessage()));
                    }
                }, "tts-load").start();
            tts = new TextToSpeech(a, s -> {
                if (s != TextToSpeech.SUCCESS) return;
                ttsReady = true;

                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) {}
                    @Override public void onDone(String id) {
                        if ("last".equals(id) && mode == 2) a.runOnUiThread(() -> listen());
                    }
                    @Override public void onError(String id) {
                        if (mode == 2) a.runOnUiThread(() -> listen());
                    }
                });
            });
        }
        a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        a.render();
        loop = new Thread(this::run, dictate ? "voice-dictation" : "voice-call");
        loop.start();
    }

    // ------------------------------------------------------------------ inline UI

    /** The call bar that replaces the text field and buttons inside the message box. */
    View callBar() {
        LinearLayout box = a.col();
        box.setPadding(a.dp(2), a.dp(10), 0, a.dp(2));
        heard = a.label("", a.ts(14.5f), Ui.TEXT);
        heard.setMaxLines(3);
        heard.setEllipsize(android.text.TextUtils.TruncateAt.START);
        box.addView(heard, a.margin(Ui.F, Ui.W, 0, 0, 4, 8));
        LinearLayout row = a.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        wave = waveView();
        row.addView(wave, a.lp(40, 28));
        a.gap(row, 8);
        row.addView(a.experimental(), a.lp(Ui.W, Ui.W));
        a.gap(row, 8);
        status = a.label("", a.ts(13.5f), a.muted());
        status.setSingleLine(true);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(status, a.weight(0, Ui.W));
        a.gap(row, 8);
        muteB = round("mic", 0xff202025, Ui.TEXT, 34, 18);
        a.press(muteB, 0xff202025, 17, 0, () -> {
            muted = !muted;
            muteB.setAlpha(muted ? .45f : 1f);
            if (mode == 0) setStatus(muted ? "Muted" : "Listening…");
        });
        muteB.setAlpha(muted ? .45f : 1f);
        muteB.setContentDescription("Mute");
        row.addView(muteB, a.lp(34, 34));
        a.gap(row, 8);
        View endB = round("call", 0xffd93025, 0xffffffff, 34, 18);
        ((FrameLayout) endB).getChildAt(0).setRotation(135);
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0xffd93025);
        pill.setCornerRadius(a.dp(17));
        endB.setBackground(pill);
        a.press(endB, 0xffd93025, 17, 0, this::end);
        endB.setContentDescription("End call");
        row.addView(endB, a.lp(52, 34));
        box.addView(row, a.lp(Ui.F, 36));
        applyText();
        return box;
    }

    /** Dictation controls that sit where the mic and call buttons were. */
    View dictationControls() {
        LinearLayout row = a.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        wave = waveView();
        row.addView(wave, a.lp(34, 24));
        a.gap(row, 6);
        View stop = round("check", 0xff2f71e3, 0xffffffff, 30, 17);
        a.press(stop, 0xff2f71e3, 15, 0, this::stopDictation);
        stop.setContentDescription("Stop voice input");
        row.addView(stop, a.lp(30, 30));
        return row;
    }

    View waveView() {
        return new View(a) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            final RectF r = new RectF();
            final long t0 = System.currentTimeMillis();
            @Override protected void onDraw(Canvas c) {
                int n = 5;
                float w = getWidth(), h = getHeight(), bw = a.dp(3), gapW = (w - n * bw) / (n + 1);
                long t = System.currentTimeMillis() - t0;
                int col = muted ? 0xff5f6368 : mode == 0 ? 0xff8ab4f8 : mode == 1 ? 0xfffdd663 : 0xff81c995;
                p.setColor(col);
                for (int i = 0; i < n; i++) {
                    double ph = t / (mode == 1 ? 260.0 : 180.0) + i * 0.9;
                    float amp = mode == 0 ? Math.max(.12f, level) : mode == 1 ? .35f : .55f;
                    float bh = (float) (h * (0.18 + 0.82 * amp * (0.55 + 0.45 * Math.sin(ph))));
                    float x = gapW + i * (bw + gapW);
                    r.set(x, (h - bh) / 2, x + bw, (h + bh) / 2);
                    c.drawRoundRect(r, bw / 2, bw / 2, p);
                }
                if (open) postInvalidateOnAnimation();
            }
        };
    }

    View round(String icon, int bgc, int fg, int side, int iconSide) {
        FrameLayout f = new FrameLayout(a);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(bgc);
        f.setBackground(g);
        f.addView(a.icon(icon, fg, iconSide), new FrameLayout.LayoutParams(a.dp(iconSide), a.dp(iconSide), Gravity.CENTER));
        return f;
    }

    void applyText() {
        if (status != null) status.setText(statusText);
        if (heard != null) {
            // the box only ever holds what you're saying now; sent words and the reply live in the chat
            String t = mode == 0 ? heardText : liveHeard;
            heard.setText(t.isEmpty() ? (mode == 0 ? "Say something…" : "") : t);
            heard.setTextColor(t.isEmpty() ? a.muted() : Ui.TEXT);
        }
    }
    void setStatus(String s) {
        statusText = s;
        a.runOnUiThread(this::applyText);
    }

    // ------------------------------------------------------------------ models

    static String candidates(List<String> packs) {
        List<String> langs = new ArrayList<>();
        for (String id : packs)
            for (String l : VoicePacks.langsOf(id))
                if (!langs.contains(l)) langs.add(l);
        // Hindi and Urdu sound the same; with the Urdu pack the owner wants Urdu script.
        if (langs.contains("ur")) langs.remove("hi");
        StringBuilder b = new StringBuilder();
        for (String l : langs) { if (b.length() > 0) b.append(','); b.append(l); }
        return b.toString();
    }
    static String packFor(List<String> packs, String lang) {
        String base = lang.split("-")[0];
        for (String id : packs)
            for (String l : VoicePacks.langsOf(id))
                if (l.equalsIgnoreCase(lang) || l.equalsIgnoreCase(base)) return id;
        return packs.get(0);
    }
    long models(String pack) {
        synchronized (loaded) {
            Long m = loaded.remove(pack);
            if (m == null || m == 0) {
                VoicePacks vp = a.voicePacks();
                long h = Asr.load(vp.tzf(pack).getPath(), vp.vad().getPath(), null);
                if (h == 0) return 0;
                Asr.pinAndThreads(h);
                m = h;
            }
            loaded.put(pack, m);
            while (loaded.size() > 3) {
                Iterator<Map.Entry<String, Long>> it = loaded.entrySet().iterator();
                Map.Entry<String, Long> old = it.next();
                it.remove();
                Asr.free(old.getValue());
            }
            return m;
        }
    }
    static String lastLang = "";

    // ------------------------------------------------------------------ audio loop

    void run() {
        AudioRecord rec = null;
        AcousticEchoCanceler aec = null;
        NoiseSuppressor ns = null;
        long s = 0;
        try {
            VoicePacks vp = a.voicePacks();
            List<String> packs = vp.installedIds();
            if (!Prefs.bool("voice.auto", false) || !vp.lid().isFile()) {
                // one pack, chosen in Settings › Voice
                String pick = Prefs.str("voice.pack", "");
                if (!packs.contains(pick)) pick = packs.get(0);
                packs = new ArrayList<>();
                packs.add(pick);
            }
            String cands = candidates(packs);
            if (packs.size() == 1 && cands.contains(",")) { // no detector: the pack's main language
                String[] ls = cands.split(",");
                cands = packs.get(0).contains("ur") ? "ur" : ls[0];
            }
            boolean single = !cands.contains(",");
            if (!single) {
                synchronized (loaded) { if (lid == 0) lid = Asr.lidLoad(vp.lid().getPath(), vp.vad().getPath()); }
                if (lid == 0) { // detector didn't load: use the first pack's main language
                    packs = packs.subList(0, 1);
                    String[] ls = candidates(packs).split(",");
                    cands = packs.get(0).contains("ur") ? "ur" : ls[0];
                    single = true;
                }
            }
            setStatus("Loading voice…");
            // Warm the pack used last so the first turn starts quickly.
            String warm = lastLang.isEmpty() ? (Prefs.str("voice.sureLang", "").isEmpty() ? packs.get(0) : packFor(packs, Prefs.str("voice.sureLang", ""))) : packFor(packs, lastLang);
            if (models(warm) == 0) { fail("Couldn't load the language pack: " + Asr.lastError()); return; }

            int rate = 16000;
            int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT);
            // recognition source: clean wideband audio for the language detector and ASR (the voice-call source
            // processes speech so heavily that detection fell apart); the reply's echo is handled in software
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT, Math.max(min, rate * 4 / 5));
            if (!dictate && AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(rec.getAudioSessionId());
                if (aec != null) aec.setEnabled(true);
            }
            if (dictate && NoiseSuppressor.isAvailable()) { // calls: the voice-call source already suppresses noise
                ns = NoiseSuppressor.create(rec.getAudioSessionId());
                if (ns != null) ns.setEnabled(true);
            }
            rec.startRecording();
            a.runOnUiThread(this::listen);

            float[] buf = new float[rate / 50 * 4]; // 80 ms
            // Before a session: audio is kept here until tinylid has heard enough to pick the language.
            float[] pre = new float[rate * 8];
            int preN = 0, speechMs = 0, quietMs = 0, lidAt = 1600;
            float floor = 0.004f, hpPrevIn = 0, hpPrevOut = 0; // background noise level, high-pass state
            int turnSpeechMs = 0, loudMs = 0;
            long lastLog = 0;
            long lastChange = 0, lastVoice = 0;
            String lastShown = "";
            while (open) {
                int n = rec.read(buf, 0, buf.length, AudioRecord.READ_BLOCKING);
                if (n <= 0) continue;
                if (resetAsr) { // the reply finished: forget whatever the mic caught of it
                    resetAsr = false;
                    if (s != 0) { Asr.freeSession(s); s = 0; }
                    committed.setLength(0);
                    partial = "";
                    lastShown = "";
                    preN = 0; speechMs = 0; quietMs = 0; turnSpeechMs = 0; lidAt = 1600;
                }
                // high-pass at ~100 Hz: removes rumble, fan and handling noise
                float peak = 0;
                double sq = 0;
                for (int i = 0; i < n; i++) {
                    float x = buf[i];
                    float y = 0.96f * (hpPrevOut + x - hpPrevIn);
                    hpPrevIn = x;
                    hpPrevOut = y; // filtered copy only decides what is speech; recognition gets the real audio
                    peak = Math.max(peak, Math.abs(y));
                    sq += y * y;
                }
                float rms = (float) Math.sqrt(sq / n);
                level = level * .6f + Math.min(1f, peak * 4) * .4f;
                long now = System.currentTimeMillis();
                // speech must stand well above the room's own noise, which is learned while nobody talks
                boolean voiced = rms > Math.max(0.010f, floor * 3.2f) && peak > 0.03f;
                if (!voiced) floor = floor * 0.95f + Math.min(rms, 0.05f) * 0.05f;
                else floor = floor * 0.999f + Math.min(rms, 0.05f) * 0.001f;
                if (voiced && s != 0) turnSpeechMs += 80;
                if (now - lastLog > 1000) {
                    lastLog = now;
                    android.util.Log.w("OwlVoice", String.format(java.util.Locale.ROOT, "rms=%.4f peak=%.3f floor=%.4f voiced=%b mode=%d s=%d speech=%d pre=%d",
                            rms, peak, floor, voiced, mode, s == 0 ? 0 : 1, speechMs, preN));
                }
                if (voiced) lastVoice = now;
                if (muted) continue;
                // talking over the reply: sustained voice well above the (echo-cancelled) background stops it
                if (mode == 2 && rms > Math.max(0.02f, floor * 5f)) loudMs += 80;
                else loudMs = Math.max(0, loudMs - 80);
                // (no energy barge-in: without hardware echo cancellation the reply itself is loud; words decide)
                if (s == 0) {
                    // collect, keeping ~0.5 s before the first sound
                    if (preN + n > pre.length) { int drop = preN + n - pre.length; System.arraycopy(pre, drop, pre, 0, preN - drop); preN -= drop; }
                    System.arraycopy(buf, 0, pre, preN, n);
                    preN += n;
                    if (voiced) { speechMs += 80; quietMs = 0; }
                    else if (speechMs > 0) quietMs += 80;
                    else if (preN > rate / 2) { System.arraycopy(pre, preN - rate / 2, pre, 0, rate / 2); preN = rate / 2; }
                    boolean ended = speechMs >= 400 && quietMs >= 600;
                    boolean enough = speechMs >= lidAt || ended;
                    if (!enough) {
                        if (speechMs > 0 && quietMs > 1500) { preN = 0; speechMs = 0; quietMs = 0; lidAt = 1600; }
                        continue;
                    }
                    String lang;
                    if (single) lang = cands;
                    else {
                        float[] clip = java.util.Arrays.copyOf(pre, preN);
                        String r = Asr.lidDetect(lid, clip, preN, cands);
                        android.util.Log.w("OwlVoice", "lid " + cands + " -> " + r + " speechMs=" + speechMs);
                        if (r == null || r.isEmpty()) { // noise, not speech
                            if (quietMs >= 600) { preN = 0; speechMs = 0; quietMs = 0; lidAt = 1600; }
                            else lidAt = speechMs + 800; // don't re-run the detector on every frame
                            continue;
                        }
                        lang = r.substring(0, r.indexOf('|'));
                        float conf = 0;
                        try { conf = Float.parseFloat(r.substring(r.indexOf('|') + 1)); } catch (Exception ignored) {}
                        // unsure: listen longer (up to ~3.2 s of speech) and ask the detector again
                        if (conf < 0.5f && !ended && speechMs < 3200) { lidAt = 3200; continue; }
                        String sure = Prefs.str("voice.sureLang", "");
                        boolean known = java.util.Arrays.asList(cands.split(",")).contains(sure);
                        if (conf >= 0.5f) { // only a confident detection is remembered, across calls too
                            if (!lang.equals(sure)) Prefs.put("voice.sureLang", lang);
                        } else if (known) lang = sure; // still unsure: the user's last confidently detected language
                        android.util.Log.w("OwlVoice", "lang " + lang + " conf=" + conf + " sure=" + sure);
                    }
                    lidAt = 1600;
                    String pack = packFor(packs, lang);
                    long m = models(pack);
                    s = m == 0 ? 0 : Asr.session(m, lang);
                    if (s == 0) { fail("Couldn't start recognition (" + lang + "): " + Asr.lastError()); return; }
                    usedLang = lang;
                    lastLang = lang;
                    if (!dictate) setStatus("Listening… · " + lang.toUpperCase(Locale.ROOT));
                    lastChange = now;
                    String ev = Asr.push(s, java.util.Arrays.copyOf(pre, preN), preN);
                    turnSpeechMs = speechMs;
                    preN = 0; speechMs = 0; quietMs = 0;
                    if (ev != null && ev.length() > 2) handle(ev);
                    continue;
                }
                String ev = Asr.push(s, buf, n);
                boolean eou = ev != null && ev.length() > 2 && handle(ev);
                String shown = currentText();
                if (!shown.equals(lastShown)) { lastShown = shown; lastChange = now; }
                if (dictate) continue;
                boolean said = !shown.isEmpty();
                boolean silent = now - lastVoice > 1100 && now - lastChange > 1300;
                if (said && (eou || silent)) {
                    String fin = Asr.finish(s);
                    if (fin != null && fin.length() > 2) handle(fin);
                    String text = committed.toString().trim();
                    if (text.isEmpty()) text = shown;
                    committed.setLength(0);
                    partial = "";
                    lastShown = "";
                    Asr.freeSession(s);
                    s = 0;
                    final String t = text.trim();
                    boolean real = turnSpeechMs >= 400 && !noise(t) && !isEcho(t);
                    android.util.Log.w("OwlVoice", "turn '" + t + "' speechMs=" + turnSpeechMs + " real=" + real);
                    turnSpeechMs = 0;
                    if (real) a.runOnUiThread(() -> sendTurn(t));
                    else a.runOnUiThread(this::listen);
                } else if (!said && now - lastChange > 8000) {
                    android.util.Log.w("OwlVoice", "no words in 8s lang=" + usedLang + " err=" + Asr.lastError());
                    // nothing recognized for a while: drop the session, detect the language afresh next time
                    Asr.freeSession(s);
                    s = 0;
                    turnSpeechMs = 0;
                    a.runOnUiThread(this::listen);
                }
            }
            if (dictate) {
                if (s != 0) {
                    String fin = Asr.finish(s);
                    if (fin != null && fin.length() > 2) handle(fin);
                }
                final String text = currentText();
                a.runOnUiThread(() -> writeDictation(text, true));
            }
        } catch (Throwable e) {
            fail((dictate ? "Voice input" : "Voice call") + " stopped: " + e.getMessage());
        } finally {
            if (rec != null) { try { rec.stop(); } catch (Throwable ignored) {} rec.release(); }
            if (aec != null) aec.release();
            if (ns != null) ns.release();
            if (s != 0) Asr.freeSession(s);
        }
    }
    String currentText() { return (committed + " " + partial).replaceAll("\\s+", " ").trim(); }

    /** Applies one batch of events; true when the end-of-turn head says the sentence ended. */
    boolean handle(String json) {
        boolean eou = false;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject e = arr.getJSONObject(i);
                String type = e.optString("type");
                if (type.equals("commit")) {
                    committed.append(words(e.optJSONArray("words")));
                    partial = "";
                } else if (type.equals("replace")) {
                    committed.setLength(0);
                    committed.append(words(e.optJSONArray("words")));
                } else if (type.equals("partial")) {
                    partial = words(e.optJSONArray("open")) + words(e.optJSONArray("tail"));
                } else if (type.equals("eou")) {
                    if (e.optDouble("p", 0) > 0.5) eou = true;
                }
            }
            final String show = currentText();
            if (dictate) {
                a.runOnUiThread(() -> writeDictation(show, false));
            } else {
                // two or more words over the reply = you are talking (one word is often the echo)
                if (mode == 2 && show.trim().split("\\s+").length >= 2 && !isEcho(show)) a.runOnUiThread(this::bargeIn);
                if (mode == 0) heardText = show;
                else liveHeard = show;
                a.runOnUiThread(this::applyText);
            }
        } catch (Exception ignored) {
        }
        return eou;
    }
    static String words(JSONArray w) {
        if (w == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < w.length(); i++) {
            JSONObject o = w.optJSONObject(i);
            if (o == null) continue;
            String t = o.optString("text");
            if (t.startsWith("\n")) { b.append(' '); continue; }
            if (o.optBoolean("join", false)) b.append(t);
            else b.append(' ').append(t);
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ call turns

    void listen() {
        if (mode == 2) { resetAsr = true; echoUntil = System.currentTimeMillis() + 1500; }
        mode = 0;
        liveHeard = "";
        heardText = "";
        replyText = "";
        statusText = muted ? "Muted" : "Listening…";
        applyText();
    }
    void bargeIn() {
        interrupted = true;
        live = null;
        spokeLive = false;
        if (tts != null) tts.stop();
        if (speaker != null) { speaker.stop(); speaker = null; }
        mode = 0;
        replyText = "";
        statusText = "Listening…";
        applyText();
    }
    void sendTurn(String text) {
        if (mode != 0) { // said while the agent was busy: it joins the running task
            liveHeard = "";
            applyText();
            a.voiceSend(text);
            return;
        }
        mode = 1;
        live = null;
        spokeLive = false;
        held.setLength(0);
        interrupted = false;
        echo = new java.util.HashSet<>();
        heardText = text;
        statusText = "Thinking…";
        applyText();
        a.voiceSend(text);
    }
    // reply parts spoken while the agent is still working
    SuperTts.Speaker live;
    final StringBuilder held = new StringBuilder(); // parts in a language the voice lacks, waiting for <speak>
    boolean spokeLive, interrupted;
    /** One finished text part of the reply: start speaking it right away (neural voice). */
    void onText(String part) {
        if (dictate || neural == null || part == null || mode == 0) return;
        java.util.regex.Matcher sm = java.util.regex.Pattern.compile("(?s)<speak(?:\\s+lang=\"?([a-zA-Z-]+)\"?)?\\s*>(.*?)(</speak>|$)").matcher(part);
        String say, lang;
        if (sm.find()) {
            String l = sm.group(1) == null ? "" : sm.group(1).toLowerCase(Locale.ROOT).split("-")[0];
            say = speakable(sm.group(2));
            lang = SuperTts.LANGS.contains(l) ? l : neuralLang(say);
            held.setLength(0);
        } else {
            say = speakable(part.replaceAll("(?s)\\s*<speak[^>]*>.*$", ""));
            lang = neuralLang(say);
            String spoken = usedLang.split("-")[0];
            if (!SuperTts.LANGS.contains(spoken) && !"en".equals(lang) && "na".equals(lang)) {
                held.append(say).append(' '); // wait: the reply may end with a <speak> line for this language
                return;
            }
        }
        if (say.isEmpty()) return;
        if (live == null) {
            mode = 2;
            statusText = "Speaking… · talk to interrupt";
            SuperTts.Speaker sp = new SuperTts.Speaker(neural, false);
            android.util.Log.w("OwlVoice", "speak live start");
            live = sp;
            speaker = sp;
            sp.begin(1.05f, () -> a.runOnUiThread(() -> {
                if (speaker == sp && mode == 2) { speaker = null; live = null; listen(); }
            }));
        }
        java.util.Set<String> ew = new java.util.HashSet<>(echo);
        ew.addAll(tokens(say));
        echo = ew;
        echoUntil = Long.MAX_VALUE;
        replyText = say.length() > 300 ? say.substring(0, 300) + "…" : say;
        applyText();
        live.add(say, lang);
        spokeLive = true;
    }
    /** The agent's reply for this turn arrived: speak it, then listen again. */
    void onReply(String text) {
        if (dictate) return;
        if (interrupted) { interrupted = false; spokeLive = false; live = null; held.setLength(0); return; } // you talked over it
        android.util.Log.w("OwlVoice", "reply done spokeLive=" + spokeLive + " live=" + (live != null) + " held=" + held.length() + " interrupted=" + interrupted);
        if (spokeLive && live != null) { // already speaking it part by part
            if (held.length() > 0) live.add(held.toString(), neuralLang(held.toString()));
            held.setLength(0);
            live.end();
            spokeLive = false;
            return;
        }
        spokeLive = false;
        live = null;
        held.setLength(0);
        String spoken = null, spokenLang = null;
        java.util.regex.Matcher sm = java.util.regex.Pattern.compile("(?s)<speak(?:\\s+lang=\"?([a-zA-Z-]+)\"?)?\\s*>(.*?)(</speak>|$)")
                .matcher(text == null ? "" : text);
        if (sm.find()) { spokenLang = sm.group(1); spoken = sm.group(2).trim(); }
        if (text != null) text = text.replaceAll("(?s)\\s*<speak[^>]*>.*?(</speak>|$)", "").trim();
        String say = speakable(spoken != null && !spoken.isEmpty() ? spoken : text);
        String shown = speakable(text);
        java.util.Set<String> ew = new java.util.HashSet<>(tokens(say));
        ew.addAll(tokens(shown));
        echo = ew;
        echoUntil = Long.MAX_VALUE;
        if ((!ttsReady && neural == null) || say.isEmpty()) { listen(); return; }
        mode = 2;
        replyText = shown.length() > 300 ? shown.substring(0, 300) + "…" : shown;
        statusText = "Speaking… · talk to interrupt";
        applyText();
        if (neural != null) {
            if (speaker != null) speaker.stop();
            android.util.Log.w("OwlVoice", "speak full reply");
            SuperTts.Speaker sp = new SuperTts.Speaker(neural, false);
            speaker = sp;
            String nl = spokenLang != null && SuperTts.LANGS.contains(spokenLang.toLowerCase(Locale.ROOT).split("-")[0])
                    ? spokenLang.toLowerCase(Locale.ROOT).split("-")[0] : neuralLang(say);
            sp.speak(say, nl, 1.05f, () -> a.runOnUiThread(() -> {
                if (speaker == sp && mode == 2) { speaker = null; listen(); }
            }));
            return;
        }
        Locale loc = guessLocale(say);
        int r = tts.setLanguage(loc);
        if (r < 0) tts.setLanguage(Locale.ENGLISH);
        String[] parts = say.split("(?<=[.!?۔؟])\\s+");
        for (int i = 0; i < parts.length; i++)
            tts.speak(parts[i], i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, new Bundle(),
                    i == parts.length - 1 ? "last" : "p" + i);
    }
    /** Supertonic language for a reply: by its script, else the language you spoke when Supertonic has it. */
    String neuralLang(String s) {
        int arabic = 0, deva = 0, latin = 0, other = 0;
        for (int i = 0; i < Math.min(s.length(), 400); i++) {
            char c = s.charAt(i);
            if (c >= 0x0600 && c <= 0x06FF) arabic++;
            else if (c >= 0x0900 && c <= 0x097F) deva++;
            else if (c < 0x250 && Character.isLetter(c)) latin++;
            else if (Character.isLetter(c)) other++;
        }
        String l = usedLang.split("-")[0];
        if (deva > latin) return "hi";
        if (arabic > latin) return "ar".equals(l) ? "ar" : "na";
        if (other > latin) return SuperTts.LANGS.contains(l) ? l : "na";
        return SuperTts.LANGS.contains(l) && !l.isEmpty() ? l : "na"; // a language the voice lacks: language-neutral
    }
    /** Arabic-script reply → Urdu voice; Devanagari → Hindi; otherwise the spoken language (Roman Urdu reads as English). */
    Locale guessLocale(String s) {
        int arabic = 0, deva = 0, latin = 0;
        for (int i = 0; i < Math.min(s.length(), 400); i++) {
            char c = s.charAt(i);
            if (c >= 0x0600 && c <= 0x06FF) arabic++;
            else if (c >= 0x0900 && c <= 0x097F) deva++;
            else if (Character.isLetter(c)) latin++;
        }
        if (arabic > latin && arabic >= deva) return "ar".equals(usedLang) ? new Locale("ar") : "fa".equals(usedLang) ? new Locale("fa") : new Locale("ur", "PK");
        if (deva > latin) return new Locale("hi", "IN");
        String l = usedLang.split("-")[0];
        if (l.isEmpty() || l.equals("ur") || l.equals("hi")) return Locale.ENGLISH;
        return new Locale(l);
    }
    void onProgress(String line) {
        if (mode == 1 && line != null && !line.isEmpty()) setStatus(line);
    }
    /** Transcripts with no words at all (only punctuation or symbols). */
    static boolean noise(String t) {
        String w = t.replaceAll("[\\p{P}\\p{S}\\s]+", " ").trim().toLowerCase(Locale.ROOT);
        return w.isEmpty(); // short answers like "ok" or "no" are real; coughs are caught by the speech-length check
    }
    static java.util.List<String> tokens(String t) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (t == null) return out;
        for (String w : t.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) if (!w.isEmpty()) out.add(w);
        return out;
    }
    /** Mostly the reply's own words, heard while (or just after) it was spoken. */
    boolean isEcho(String t) {
        if (mode != 2 && System.currentTimeMillis() > echoUntil) return false;
        java.util.List<String> w = tokens(t);
        if (w.isEmpty()) return false;
        int hit = 0;
        for (String x : w) if (echo.contains(x)) hit++;
        return hit >= Math.max(1, Math.round(w.size() * 0.6f));
    }
    /** Call audio: communication mode (hardware echo cancellation) on the loudspeaker or a connected headset. */
    void callAudio(boolean on) {
        try {
            if (am == null) am = (android.media.AudioManager) a.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (on) {
                prevAudioMode = am.getMode();
                am.setMode(android.media.AudioManager.MODE_IN_COMMUNICATION);
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    android.media.AudioDeviceInfo pick = null;
                    for (android.media.AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                        int ty = d.getType();
                        boolean head = ty == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || ty == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
                                || ty == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET || ty == android.media.AudioDeviceInfo.TYPE_USB_HEADSET;
                        if (head) { pick = d; break; }
                        if (ty == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && pick == null) pick = d;
                    }
                    if (pick != null) am.setCommunicationDevice(pick);
                } else am.setSpeakerphoneOn(true);
            } else if (prevAudioMode >= 0) {
                if (android.os.Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice();
                else am.setSpeakerphoneOn(false);
                am.setMode(prevAudioMode);
                prevAudioMode = -1;
            }
        } catch (Throwable ignored) {
        }
    }
    static String speakable(String md) {
        if (md == null) return "";
        String s = md.replaceAll("(?s)```.*?```", " (code) ")
                .replaceAll("`([^`]*)`", "$1")
                .replaceAll("!?\\[([^\\]]*)\\]\\([^)]*\\)", "$1")
                .replaceAll("(?m)^\\s*[#>*\\-|]+\\s*", "")
                .replaceAll("[*_~]+", "")
                .replaceAll("\\s+", " ").trim();
        return s.length() > 1500 ? s.substring(0, 1500) : s;
    }

    // ------------------------------------------------------------------ dictation

    volatile boolean quiet; // stopped by Send: the message box is already handled
    /** Stops dictation at once, keeping the words already written (used when the message is sent). */
    void stopQuiet() {
        quiet = true;
        open = false;
        if (active == this) active = null;
        a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    void writeDictation(String said, boolean done) {
        if (quiet) return;
        String t = base;
        if (!said.isEmpty()) t = t.isEmpty() || Character.isWhitespace(t.charAt(t.length() - 1)) ? t + said : t + " " + said;
        a.draft = t;
        if (a.composer != null) {
            Editable e = a.composer.getText();
            if (!e.toString().equals(t)) {
                e.replace(0, e.length(), t);
                a.composer.setSelection(e.length());
            }
        }
        if (done) finishUi();
    }
    void stopDictation() {
        if (!open) return;
        open = false; // the loop finishes the session and writes the last words
        if (loop == null || !loop.isAlive()) finishUi();
    }
    void finishUi() {
        if (quiet) return;
        if (active == this) active = null;
        a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        a.render();
        if (a.composer != null) a.focus(a.composer);
    }

    void fail(String msg) {
        a.runOnUiThread(() -> {
            open = false;
            if (speaker != null) { speaker.stop(); speaker = null; }
            if (tts != null) { tts.stop(); tts.shutdown(); }
            if (!dictate) callAudio(false);
            if (active == this) active = null;
            a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            a.render();
            a.alert(dictate ? "Voice input" : "Voice call", msg);
        });
    }
    void end() {
        if (dictate) { stopDictation(); return; }
        open = false;
        if (speaker != null) { speaker.stop(); speaker = null; }
        if (tts != null) { tts.stop(); tts.shutdown(); }
        callAudio(false);
        if (active == this) active = null;
        a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        a.render();
    }
}
