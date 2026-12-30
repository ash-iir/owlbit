package dev.pocketcode.studio;

import android.util.JsonReader;
import android.util.JsonToken;
import java.io.*;
import java.util.*;
import java.net.*;
import javax.net.ssl.HttpsURLConnection;

/** The native picker and OpenCode read the same provider catalog. */
final class Catalog {
    static final String URL = "https://models.opencode.ai/experimental/v2.0/api.json"
            + "?type=chat,decision,image,video,realtime,embedding,transcription,speech&include=openai-codex,"
            + "openai-chatgpt";
    static class Provider {
        final String id;
        String name, key = "";
        Provider(String id) {
            this.id = id;
            name = id;
        }
    }
    static class Model {
        final Provider provider;
        final String id, full;
        String name, kind = "chat", status = "", query;
        /** Context window in tokens (limit.context), 0 when unknown. */
        long context;
        boolean available;
        /** Reasoning effort levels the model supports (from capabilities.reasoning.effort), e.g. low/high/max. */
        java.util.List<String> efforts = new java.util.ArrayList<>();
        Model(Provider provider, String id) {
            this.provider = provider;
            this.id = id;
            this.name = id;
            full = provider.id + "/" + id;
        }
        boolean chat() {
            return kind.equals("chat");
        }
        boolean retired() {
            return status.equals("deprecated");
        }
        boolean free() {
            return provider.id.equals("opencode") && available
                    && (id.equals("big-pickle") || id.endsWith("-free"));
        }
        String badge() {
            if (retired())
                return "Retired";
            if (!chat())
                return kind;
            if (free())
                return "Free";
            if (available)
                return "Ready";
            if (provider.id.equals("opencode-go"))
                return "Go";
            return provider.key.isEmpty() ? "Setup" : "API key";
        }
        int order() {
            if (retired())
                return 9;
            if (available && chat())
                return 0;
            if (provider.id.equals("opencode"))
                return chat() ? 1 : 4;
            if (provider.id.equals("opencode-go"))
                return chat() ? 2 : 5;
            if (provider.id.equals("subq") && chat())
                return 3;
            return chat() ? 6 : 8;
        }
    }
    final Map<String, Provider> providers = new HashMap<>();
    final Map<String, Model> lookup = new HashMap<>();
    final ArrayList<Model> all = new ArrayList<>();
    Provider provider(String id) {
        Provider p = providers.get(id);
        if (p == null) {
            p = new Provider(id);
            providers.put(id, p);
        }
        return p;
    }
    Model add(String group, String id) {
        Model m = new Model(provider(group), id);
        lookup.put(m.full, m);
        all.add(m);
        return m;
    }
    void read(File file) throws IOException {
        try (JsonReader in = new JsonReader(
                     new BufferedReader(new InputStreamReader(new FileInputStream(file), "UTF-8")))) {
            in.beginObject();
            while (in.hasNext()) {
                Provider p = provider(in.nextName());
                in.beginObject();
                while (in.hasNext()) {
                    String field = in.nextName();
                    if (field.equals("name"))
                        p.name = in.nextString();
                    else if (field.equals("env")) {
                        in.beginArray();
                        while (in.hasNext()) {
                            String variable = in.nextString();
                            // Only permit provider credential names. Never accept arbitrary environment
                            // variables.
                            if (p.key.isEmpty() && variable.matches("[A-Z][A-Z0-9_]*_(API_KEY|TOKEN|KEY)")
                                    && !variable.startsWith("LD_") && !variable.startsWith("BUN_"))
                                p.key = variable;
                        }
                        in.endArray();
                    } else if (field.equals("models")) {
                        in.beginObject();
                        while (in.hasNext()) {
                            Model m = add(p.id, in.nextName());
                            in.beginObject();
                            while (in.hasNext()) {
                                String name = in.nextName();
                                if (in.peek() == JsonToken.NULL) {
                                    in.nextNull();
                                    continue;
                                }
                                switch (name) {
                                    case "name":
                                        m.name = in.nextString();
                                        break;
                                    case "type":
                                        m.kind = in.nextString();
                                        break;
                                    case "status":
                                        m.status = in.nextString();
                                        break;
                                    case "limit":
                                        if (in.peek() != JsonToken.BEGIN_OBJECT) {
                                            in.skipValue();
                                            break;
                                        }
                                        in.beginObject();
                                        while (in.hasNext()) {
                                            if (in.nextName().equals("context") && in.peek() == JsonToken.NUMBER)
                                                m.context = in.nextLong();
                                            else
                                                in.skipValue();
                                        }
                                        in.endObject();
                                        break;
                                    case "capabilities":
                                        in.beginObject();
                                        while (in.hasNext()) {
                                            String cap = in.nextName();
                                            if (cap.equals("reasoning") && in.peek() == JsonToken.BEGIN_OBJECT) {
                                                in.beginObject();
                                                while (in.hasNext()) {
                                                    String rf = in.nextName();
                                                    if (rf.equals("effort") && in.peek() == JsonToken.BEGIN_ARRAY) {
                                                        in.beginArray();
                                                        while (in.hasNext()) {
                                                            if (in.peek() == JsonToken.STRING)
                                                                m.efforts.add(in.nextString());
                                                            else
                                                                in.skipValue();
                                                        }
                                                        in.endArray();
                                                    } else
                                                        in.skipValue();
                                                }
                                                in.endObject();
                                            } else
                                                in.skipValue();
                                        }
                                        in.endObject();
                                        break;
                                    default:
                                        in.skipValue();
                                }
                            }
                            in.endObject();
                        }
                        in.endObject();
                    } else
                        in.skipValue();
                }
                in.endObject();
            }
            in.endObject();
        }
        if (!providers.containsKey("opencode") || all.size() < 10)
            throw new IOException("Invalid OpenCode catalog");
        if (!lookup.containsKey("subq/subq-savant-latest"))
            add("subq", "subq-savant-latest").name = "SubQ Savant Latest";
    }
    /**
     * Writes only what the picker reads (a few hundred KB instead of the 14 MB catalog), in the same layout, so a cold
     * start can fill the picker fast with {@link #read}.
     */
    void writeCompact(File file) throws IOException {
        File tmp = new File(file.getPath() + ".part");
        try (android.util.JsonWriter w = new android.util.JsonWriter(
                     new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8")))) {
            w.beginObject();
            Map<String, List<Model>> by = new LinkedHashMap<>();
            for (Model m : all) by.computeIfAbsent(m.provider.id, k -> new ArrayList<>()).add(m);
            for (Map.Entry<String, List<Model>> e : by.entrySet()) {
                Provider p = provider(e.getKey());
                w.name(p.id).beginObject();
                w.name("name").value(p.name);
                w.name("env").beginArray();
                if (!p.key.isEmpty()) w.value(p.key);
                w.endArray();
                w.name("models").beginObject();
                for (Model m : e.getValue()) {
                    w.name(m.id).beginObject();
                    w.name("name").value(m.name);
                    w.name("type").value(m.kind);
                    if (!m.status.isEmpty()) w.name("status").value(m.status);
                    if (m.context > 0) w.name("limit").beginObject().name("context").value(m.context).endObject();
                    if (!m.efforts.isEmpty()) {
                        w.name("capabilities").beginObject().name("reasoning").beginObject().name("effort").beginArray();
                        for (String x : m.efforts) w.value(x);
                        w.endArray().endObject().endObject();
                    }
                    w.endObject();
                }
                w.endObject();
                w.endObject();
            }
            w.endObject();
        }
        if (!tmp.renameTo(file)) throw new IOException("couldn't save the compact catalog");
    }
    void finish(List<String> available) {
        for (String path : available) {
            Model m = lookup.get(path);
            int slash = path.indexOf('/');
            if (m == null && slash > 0)
                m = add(path.substring(0, slash), path.substring(slash + 1));
            if (m != null)
                m.available = true;
        }
        for (Model m : all)
            m.query = (m.full + " " + m.name + " " + m.provider.name + " " + m.kind).toLowerCase(Locale.ROOT);
        all.sort(Comparator.comparingInt(Model::order)
                        .thenComparing(m -> m.provider.name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(m -> m.name, String.CASE_INSENSITIVE_ORDER));
    }
    static void download(File file) throws IOException {
        HttpsURLConnection c = (HttpsURLConnection) new URL(URL).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(false);
        try {
            if (c.getResponseCode() != 200)
                throw new IOException("Catalog request returned HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream();
                    OutputStream out = new BufferedOutputStream(new FileOutputStream(file))) {
                byte[] buf = new byte[32768];
                int total = 0;
                for (int n; (n = in.read(buf)) != -1;) {
                    if ((total += n) > 40 * 1024 * 1024)
                        throw new IOException("Catalog exceeds 40 MB");
                    out.write(buf, 0, n);
                }
            }
        } finally {
            c.disconnect();
        }
    }
}
