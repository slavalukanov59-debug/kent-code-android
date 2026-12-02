package ai.kent.code;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Bounded, read-only discovery, scoped to a single selected connection. */
final class ModelCatalog {
    private static final int MAX_PAGES = 12, MAX_MODELS = 2500, MAX_BODY = 4 * 1024 * 1024;
    private static final long TTL = TimeUnit.HOURS.toMillis(24);
    private final SecureKeyStore keys;
    ModelCatalog() { this(null); }
    ModelCatalog(SecureKeyStore keys) { this.keys = keys; }
    private volatile HttpURLConnection pending;
    void cancel() { HttpURLConnection c = pending; if (c != null) c.disconnect(); }

    static final class Entry {
        final String id, name, author, semantics, source;
        final long context, input, output, runtimeContext;
        final BigDecimal inputPrice, outputPrice, requestPrice;
        final JSONArray parameters, inputs, outputs, endpoints, upstreams;
        final JSONObject caps;
        final boolean retired;

        Entry(JSONObject json) throws JSONException {
            id = ConnectionProfile.cleanText(json.getString("id"), 256, "model ID");
            name = json.optString("name", id);
            author = json.optString("author", "");
            semantics = json.optString("semantics", "unknown");
            source = json.optString("source", "catalog");
            context = positive(json, "context"); input = positive(json, "input");
            output = positive(json, "output"); runtimeContext = positive(json, "runtimeContext");
            inputPrice = price(json.opt("inputPrice")); outputPrice = price(json.opt("outputPrice"));
            requestPrice = price(json.opt("requestPrice"));
            parameters = json.optJSONArray("parameters"); inputs = json.optJSONArray("inputs"); outputs = json.optJSONArray("outputs");
            caps = json.optJSONObject("caps") == null ? new JSONObject() : json.optJSONObject("caps");
            endpoints = json.optJSONArray("endpoints"); upstreams = json.optJSONArray("upstreams");
            boolean expired = false;
            String expiry = json.optString("expirationDate", "");
            if (!expiry.isEmpty()) {
                try {expired = !java.time.LocalDate.parse(expiry).isAfter(java.time.LocalDate.now(java.time.ZoneOffset.UTC));}
                catch (java.time.format.DateTimeParseException ignored) { }
            }
            retired = expired || json.optBoolean("retired");
        }
        @Override public String toString() { return name.equals(id) ? id : name + "\n" + id; }
    }

    static final class Result {
        final long updatedAt;
        final boolean partial;
        final JSONArray rows;
        final ArrayList<Entry> entries = new ArrayList<>();
        Result(JSONArray rows, boolean partial, long updatedAt) throws JSONException {
            this.rows = rows; this.partial = partial; this.updatedAt = updatedAt;
            for (int i = 0; i < rows.length(); i++) entries.add(new Entry(rows.getJSONObject(i)));
        }
        Entry find(String model) {
            for (Entry e : entries) if (e.id.equals(model)) return e;
            return null;
        }
        boolean stale() { return updatedAt < System.currentTimeMillis() - TTL || updatedAt > System.currentTimeMillis(); }
        String status() {
            if (updatedAt == 0) return "Каталог ещё не загружен";
            return (partial ? "Часть каталога" : entries.isEmpty() ? "Пустой каталог" : "Каталог получен")
                    + " · " + entries.size() + " · " + java.text.DateFormat.getDateTimeInstance().format(updatedAt)
                    + (stale() ? " · устарел" : "");
        }
        void save(SecureKeyStore keys, String id) throws JSONException {
            SecureKeyStore.checked(keys.prefs.edit().putString("catalog." + id, new JSONObject().put("rows", rows)
                    .put("partial", partial).put("time", updatedAt).toString()));
        }
    }

    static Result cached(SecureKeyStore keys, String id) {
        try {
            JSONObject json = new JSONObject(keys.prefs.getString("catalog." + id, "{}"));
            JSONArray rows = json.optJSONArray("rows");
            return new Result(rows == null ? new JSONArray() : rows, json.optBoolean("partial"), json.optLong("time"));
        } catch (Exception e) { throw new IllegalStateException("Кеш каталога повреждён. Обновите каталог.", e); }
    }

    Result fetch(ConnectionProfile p, String key, BooleanSupplier cancel) throws Exception {
        if (!key.isEmpty()) ApiKeyValidator.check(key);
        String collection = p.baseUrl + (p.dialect.equals("ollama") ? "/api/tags" : "/models");
        LinkedHashMap<String, JSONObject> items = new LinkedHashMap<>();
        Set<String> cursors = new HashSet<>();
        long started = System.nanoTime();
        boolean lmNative = p.kind.equals("lmstudio") && p.baseUrl.endsWith("/v1");
        if (lmNative) collection = p.baseUrl.substring(0,p.baseUrl.length()-3) + "/api/v1/models";
        String cursor = "";
        boolean partial = false;
        int remaining = MAX_BODY;
        for (int page = 0; page < MAX_PAGES; page++) {
            if (cancel.getAsBoolean()) throw new InterruptedException();
            String query = "";
            if (p.dialect.equals("anthropic")) query = "?limit=100";
            if (p.dialect.equals("gemini")) query = "?pageSize=100";
            if (!cursor.isEmpty()) query += (p.dialect.equals("gemini") ? "&pageToken=" : "&after_id=") + URLEncoder.encode(cursor, "UTF-8");
            byte[] body;
            try {
                try {
                    body = get(collection + query, p, key, remaining, cancel);
                } catch (Status http) {
                    if (!lmNative || http.code != 404) throw http;
                    lmNative = false;
                    body = get(p.baseUrl + "/models",p,key,remaining,cancel);
                }
            } catch (IOException e) {
                if (page == 0 || cancel.getAsBoolean()) throw e;
                partial = true; break;
            }
            remaining -= body.length;
            JSONObject data;
            JSONArray models;
            try {
                data = ProviderJson.object(new String(body, StandardCharsets.UTF_8));
                models = data.getJSONArray(lmNative || p.dialect.equals("gemini") || p.dialect.equals("ollama") ? "models" : "data");
            } catch (JSONException | IOException invalid) {
                if (page == 0) throw new IOException("Сервер не вернул каталог моделей. Введите model ID вручную.");
                partial = true; break;
            }
            for (int i = 0; i < models.length(); i++) {
                if (cancel.getAsBoolean()) throw new InterruptedException();
                JSONObject raw = models.optJSONObject(i);
                if (raw == null) { partial = true; continue; }
                JSONObject entry = lmNative ? lmEntry(raw) : parse(p, raw);
                if (entry != null) items.put(entry.getString("id"), entry);
                if (items.size() >= MAX_MODELS) { partial = true; break; }
            }
            cursor = p.dialect.equals("gemini") ? str(data,"nextPageToken", 1024) :
                    p.dialect.equals("anthropic") && data.optBoolean("has_more") ? str(data, "last_id", 256) : "";
            if (cursor.isEmpty()) {
                if (data.optBoolean("has_more")) partial = true;
                break;
            }
            if (!cursors.add(cursor) || remaining < 2 || page == MAX_PAGES - 1 || items.size() >= MAX_MODELS
                    || System.nanoTime() - started > TimeUnit.SECONDS.toNanos(45)) { partial = true; break; }
        }
        return new Result(new JSONArray(items.values()), partial, System.currentTimeMillis());
    }

    private static final class Status extends IOException {
        final int code;
        Status(int code) { super(ApiRetryPolicy.description(code, "")); this.code = code; }
    }

    private byte[] get(String address, ConnectionProfile profile, String key, int limit, BooleanSupplier cancel) throws Exception {
        return request(address,profile,key,limit,cancel,null);
    }

    private byte[] request(String address, ConnectionProfile profile, String key, int limit, BooleanSupplier cancel,
                           JSONObject body) throws Exception {
        String dialect = profile.dialect;
        HttpURLConnection conn = (HttpURLConnection) new URL(address).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(8000); conn.setReadTimeout(10000); conn.setUseCaches(false);
        conn.setRequestProperty("Accept", "application/json");
        if (dialect.equals("anthropic")) conn.setRequestProperty("anthropic-version", "2023-06-01");
        if (!key.isEmpty()) {
            if (dialect.equals("anthropic")) conn.setRequestProperty("x-api-key", key);
            else if (dialect.equals("gemini")) conn.setRequestProperty("x-goog-api-key", key);
            else conn.setRequestProperty("Authorization", "Bearer " + key);
        }
        if (keys != null) keys.applyHeaders(profile,conn);
        pending = conn;
        try {
            if (cancel.getAsBoolean()) throw new InterruptedException();
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                conn.setRequestMethod("POST"); conn.setDoOutput(true); conn.setFixedLengthStreamingMode(bytes.length);
                conn.setRequestProperty("Content-Type","application/json");
                try (java.io.OutputStream out = conn.getOutputStream()) {out.write(bytes);}
            }
            int http = conn.getResponseCode();
            if (http != 200) throw new Status(http);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (InputStream stream = conn.getInputStream()) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = stream.read(buffer)) != -1) {
                    if (cancel.getAsBoolean()) throw new InterruptedException();
                    if (output.size() + n > limit) throw new IOException("Каталог превышает 4 МиБ.");
                    output.write(buffer, 0, n);
                }
            }
            return output.toByteArray();
        } finally { pending = null; conn.disconnect(); }
    }

    /** Fetches extra metadata only for the model explicitly selected in the UI. */
    Result modelDetails(ConnectionProfile p, String model, String key, Result cached, BooleanSupplier cancel) throws Exception {
        if (!key.isEmpty()) ApiKeyValidator.check(key);
        JSONObject details = new JSONObject().put("id",model);
        for (int i = 0; i < cached.rows.length(); i++) {
            JSONObject row = cached.rows.getJSONObject(i);
            if (model.equals(row.getString("id"))) details = new JSONObject(row.toString());
        }
        if (p.kind.equals("ollama")) {
            JSONObject show = ProviderJson.object(new String(request(p.baseUrl + "/api/show",p,key,MAX_BODY,cancel,
                    new JSONObject().put("model",model)), StandardCharsets.UTF_8));
            JSONObject info = show.optJSONObject("model_info");
            if (info != null) {
                String architecture = str(info,"general.architecture",80);
                long maximum = positive(info, architecture + ".context_length");
                if (maximum > 0) details.put("context",maximum).put("semantics","combined");
            }
            JSONArray capabilities = strings(show.optJSONArray("capabilities"));
            if (capabilities != null) {
                details.put("caps", new JSONObject().put("tools",has(capabilities,"tools")).put("reasoning",has(capabilities,"thinking")));
                if (has(capabilities,"vision")) details.put("inputs",new JSONArray().put("text").put("image"));
            }
            details.put("source","Ollama /api/show");
            details.remove("runtimeContext");
            try {
                byte[] ps = get(p.baseUrl + "/api/ps",p,key,1024 * 1024,cancel);
                JSONArray loaded = ProviderJson.object(new String(ps,StandardCharsets.UTF_8)).optJSONArray("models");
                if (loaded != null) for (int i = 0; i < loaded.length(); i++) {
                    JSONObject running = loaded.optJSONObject(i);
                    if (running != null && model.equals(running.optString("name")) && positive(running,"context_length") > 0)
                        details.put("runtimeContext",positive(running,"context_length"));
                }
            } catch (Status status) { if (status.code != 404) throw status; }
        } else if (p.kind.equals("openrouter")) {
            if (!model.matches("[a-zA-Z0-9._:-]+/[a-zA-Z0-9._:-]+") || model.contains(".."))
                throw new IllegalArgumentException("Для этого ID нет документированного пути списка upstream.");
            byte[] body = get(p.baseUrl + "/models/" + model + "/endpoints",p,key,1024 * 1024,cancel);
            JSONArray endpoints = ProviderJson.object(new String(body,StandardCharsets.UTF_8)).getJSONObject("data").getJSONArray("endpoints");
            java.util.LinkedHashSet<String> upstreams = new java.util.LinkedHashSet<>();
            for (int i = 0; i < Math.min(256,endpoints.length()); i++) {
                JSONObject endpoint = endpoints.optJSONObject(i);
                if (endpoint != null) {
                    String upstream = str(endpoint,"provider_name",128);
                    if (!upstream.isEmpty()) upstreams.add(upstream);
                }
            }
            details.put("upstreams",new JSONArray(upstreams));
        } else throw new IllegalArgumentException("Для этого подключения используйте общий каталог.");
        details.put("detailsAt",System.currentTimeMillis());
        JSONArray updated = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < cached.rows.length(); i++) {
            JSONObject row = cached.rows.getJSONObject(i);
            if (row.getString("id").equals(model)) {updated.put(details);replaced=true;}
            else updated.put(row);
        }
        if (!replaced) updated.put(details);
        return new Result(updated,cached.partial || !replaced,cached.updatedAt == 0 ? System.currentTimeMillis() : cached.updatedAt);
    }

    static JSONObject lmEntry(JSONObject raw) throws JSONException {
        if (raw.has("type") && !"llm".equals(raw.optString("type"))) return null;
        String id = str(raw,"key",256);
        if (id.isEmpty()) return null;
        JSONObject row = new JSONObject().put("id",id).put("source","LM Studio /api/v1/models");
        String label = str(raw,"display_name",256), author = str(raw,"publisher",128);
        if (!label.isEmpty()) row.put("name",label);
        if (!author.isEmpty()) row.put("author",author);
        long max = positive(raw,"max_context_length");
        if (max > 0) row.put("context",max).put("semantics","combined");
        JSONArray loaded = raw.optJSONArray("loaded_instances");
        if (loaded != null && loaded.length() == 1) {
            JSONObject instance = loaded.optJSONObject(0);
            JSONObject cfg = instance == null ? null : instance.optJSONObject("config");
            if (cfg != null && positive(cfg,"context_length")>0) row.put("runtimeContext",positive(cfg,"context_length"));
        }
        JSONObject info = raw.optJSONObject("capabilities");
        if (info != null && info.opt("trained_for_tool_use") instanceof Boolean)
            row.put("caps",new JSONObject().put("tools",info.optBoolean("trained_for_tool_use")));
        return row;
    }

    static JSONObject parse(ConnectionProfile p, JSONObject raw) throws JSONException {
        boolean gemini = p.dialect.equals("gemini"), ollama = p.dialect.equals("ollama");
        String id = str(raw, gemini || ollama ? "name" : "id", 256);
        if (gemini && id.startsWith("models/")) id = id.substring(7);
        if (id.isEmpty()) return null;
        JSONArray methods = raw.optJSONArray("supportedGenerationMethods");
        if (gemini && methods != null && !has(methods, "generateContent")) return null;
        JSONObject entry = new JSONObject().put("id", id).put("source", p.kind + " catalog");
        String name = str(raw, gemini ? "displayName" : p.dialect.equals("anthropic") ? "display_name" : "name", 256);
        if (!name.isEmpty()) entry.put("name", name);
        String author = str(raw, "owned_by", 128);
        if (!author.isEmpty()) entry.put("author", author);
        JSONObject capabilities = new JSONObject();
        if (p.kind.equals("openrouter")) {
            long ctx = positive(raw, "context_length");
            if (ctx > 0) entry.put("context", ctx).put("semantics", "combined");
            String expiry = str(raw, "expiration_date", 10);
            if (!expiry.isEmpty()) entry.put("expirationDate", expiry);
            entry.put("endpoints", strings(raw.optJSONArray("endpoints")));
            JSONObject top = raw.optJSONObject("top_provider");
            if (top != null && positive(top, "max_completion_tokens") > 0) entry.put("output", positive(top, "max_completion_tokens"));
            JSONObject prices = raw.optJSONObject("pricing");
            if (prices != null) {
                BigDecimal in = price(prices.opt("prompt")), out = price(prices.opt("completion")), req = price(prices.opt("request"));
                if (in != null) entry.put("inputPrice", in.toPlainString());
                if (out != null) entry.put("outputPrice", out.toPlainString());
                if (req != null) entry.put("requestPrice", req.toPlainString());
            }
            JSONArray params = strings(raw.optJSONArray("supported_parameters"));
            if (params != null) {
                entry.put("parameters", params);
                for (String cap : new String[]{"tools","structured_outputs","reasoning","parallel_tool_calls"})
                    capabilities.put(cap, has(params, cap));
            }
            JSONObject arch = raw.optJSONObject("architecture");
            if (arch != null) {
                entry.put("inputs", strings(arch.optJSONArray("input_modalities")));
                entry.put("outputs", strings(arch.optJSONArray("output_modalities")));
            }
        } else if (gemini || p.dialect.equals("anthropic")) {
            long input = positive(raw, gemini ? "inputTokenLimit" : "max_input_tokens");
            long output = positive(raw, gemini ? "outputTokenLimit" : "max_tokens");
            if (input > 0) entry.put("input", input).put("semantics", "separate");
            if (output > 0) entry.put("output", output);
        }
        return entry.put("caps", capabilities);
    }

    private static boolean has(JSONArray list, String value) {
        for (int i=0; i<list.length(); i++) if (value.equals(list.opt(i))) return true;
        return false;
    }
    private static JSONArray strings(JSONArray values) {
        if (values == null) return null;
        JSONArray clean = new JSONArray();
        for (int i = 0; i < Math.min(64, values.length()); i++) {
            Object value = values.opt(i);
            if (value instanceof String && ((String)value).length() <= 80) clean.put(value);
        }
        return clean;
    }
    private static String str(JSONObject obj, String key, int limit) {
        Object value = obj.opt(key);
        if (!(value instanceof String)) return "";
        String s = ((String)value).trim();
        return s.length() > limit || s.chars().anyMatch(Character::isISOControl) ? "" : s;
    }
    static long positive(JSONObject o, String k) {
        BigDecimal v = ProviderUsage.amount(o.opt(k));
        if (v == null || v.signum() <= 0) return -1;
        try { return v.longValueExact(); } catch (ArithmeticException e) { return -1; }
    }
    static BigDecimal price(Object number) {
        if (number == null || number.toString().length() > 40) return null;
        try {
            BigDecimal v = new BigDecimal(number.toString());
            return v.signum() >= 0 && Math.abs(v.scale()) <= 24 && v.precision() <= 24 ? v : null;
        } catch (NumberFormatException e) { return null; }
    }
}
