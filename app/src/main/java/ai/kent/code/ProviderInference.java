package ai.kent.code;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.json.JSONArray;
import org.json.JSONObject;

/** One inference connection per instance, shared by explicit probes and the mission runner. */
final class ProviderInference {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();

    private static ScheduledThreadPoolExecutor deadlines() {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, job -> {
            Thread thread = new Thread(job, "kent-inference-deadline");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    private volatile HttpURLConnection flight;
    private final SecureKeyStore keys;

    ProviderInference() { this(null); }
    ProviderInference(SecureKeyStore keys) { this.keys = keys; }

    void cancel() {
        HttpURLConnection conn = flight;
        if (conn != null) conn.disconnect();
    }

    JSONObject exchange(ConnectionProfile profile, String model, String apiKey, JSONArray messages, JSONArray tools,
                        boolean stream, BooleanSupplier cancelled, Consumer<String> delta) throws Exception {
        return exchange(profile, model, apiKey, messages, tools, stream, cancelled, delta, 0);
    }

    JSONObject exchange(ConnectionProfile profile, String model, String apiKey, JSONArray messages, JSONArray tools,
                        boolean stream, BooleanSupplier cancelled, Consumer<String> delta, int maxOutputTokens) throws Exception {
        if (cancelled.getAsBoolean()) throw new InterruptedException();
        String key = apiKey == null ? "" : apiKey;
        if (!key.isEmpty() || !profile.keyOptional()) ApiKeyValidator.check(key);
        ProviderWire wire = new ProviderWire(profile, model);
        JSONObject payload = wire.payload(messages, tools, stream, maxOutputTokens);
        ModelRouting.applyUpstream(profile, payload);
        if (keys != null && keys.unsupportedStreamOptions(profile.id,model)) payload.remove("stream_options");
        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        if (body.length > MAX_BYTES) throw new IOException("Запрос превышает лимит контекста клиента.");
        // Profile URL is immutable and validated at load. Only constant paths or a validated model ID are appended.
        URL target = new URL(profile.baseUrl + wire.path(stream));
        HttpURLConnection conn = (HttpURLConnection) target.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setConnectTimeout(20_000);
        int readSeconds = keys == null ? 90 : keys.readTimeoutSeconds(profile.id);
        int totalSeconds = Math.max(240, readSeconds * 2);
        conn.setReadTimeout(readSeconds * 1000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(body.length);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Accept", !stream ? "application/json" :
                "ollama".equals(wire.dialect) ? "application/x-ndjson, application/json" : "text/event-stream, application/json");
        if ("anthropic".equals(wire.dialect)) conn.setRequestProperty("anthropic-version", "2023-06-01");
        if (!key.isEmpty()) {
            switch (wire.dialect) {
                case "anthropic": conn.setRequestProperty("x-api-key", key); break;
                case "gemini": conn.setRequestProperty("x-goog-api-key", key); break;
                default: conn.setRequestProperty("Authorization", "Bearer " + key);
            }
        }
        if (keys != null) keys.applyHeaders(profile, conn);
        flight = conn;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(totalSeconds);
        AtomicBoolean expired = new AtomicBoolean();
        ScheduledFuture<?> timer = DEADLINES.schedule(() -> {
            expired.set(true);
            conn.disconnect();
        }, totalSeconds, TimeUnit.SECONDS);
        try {
            if (cancelled.getAsBoolean()) throw new InterruptedException();
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
            int code = conn.getResponseCode();
            if (code != 200) {
                JSONObject error = null;
                try (InputStream err = conn.getErrorStream()) {
                    if (err != null) {
                        JSONObject msg = ProviderJson.object(readAll(new Bounded(err, 65536, cancelled, deadline)));
                        error = msg.optJSONObject("error");
                    }
                } catch (org.json.JSONException | IOException ignored) { /* HTTP status remains authoritative. */ }
                throw httpError(code,error,diagnosticId(conn,key),conn);
            }
            String type = conn.getContentType();
            String mime = type == null ? "" : type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            boolean sse = mime.equals("text/event-stream");
            boolean ndjson = mime.equals("application/x-ndjson") || mime.equals("application/ndjson");
            JSONObject response;
            try (InputStream in = new Bounded(conn.getInputStream(), MAX_BYTES, cancelled, deadline)) {
                if (sse || ndjson) {
                    if (!stream) throw new IOException("Сервер прислал незапрошенный поток.");
                    response = new ProviderStream(wire.dialect, delta).read(in, ndjson, cancelled);
                } else {
                    if (!mime.isEmpty() && !mime.equals("application/json") && !mime.endsWith("+json"))
                        throw new IOException("Сервер вернул неподдерживаемый тип данных.");
                    response = ProviderJson.object(readAll(in));
                    if (response.has("error")) throw httpError(200,response.optJSONObject("error"),diagnosticId(conn,key),conn);
                }
            }
            if (cancelled.getAsBoolean()) throw new InterruptedException();
            JSONObject complete = wire.normalize(response);
            JSONObject message = complete.getJSONArray("choices").getJSONObject(0).getJSONObject("message");
            if (message.has(ProviderWire.NATIVE)) {
                String nativeData = message.getJSONObject(ProviderWire.NATIVE).toString();
                if (!nativeData.equals(SensitiveData.redact(nativeData, key)))
                    throw new IOException("Вызов инструмента содержит закрытые данные и остановлен до выполнения.");
            }
            // Probes record a streaming capability only when this MIME and a terminal frame were actually received.
            ProviderCircuit.SHARED.observed(profile,model,code,false);
            return complete.put("_kentStreamed", sse || ndjson);
        } catch (HttpError error) {
            ProviderCircuit.SHARED.observed(profile,model,error.status,error.retryable);
            if (keys != null && payload.has(error.parameter) && (error.status == 400 || error.status == 422)
                    && "unsupported_parameter".equals(error.providerCode))
                keys.noteUnsupportedParameter(profile.id,model,error.parameter);
            throw error;
        } catch (IOException e) {
            if (expired.get()) throw new SocketTimeoutException();
            throw e;
        } finally {
            timer.cancel(false);
            flight = null;
            conn.disconnect();
        }
    }

    private static String readAll(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = input.read(buf)) >= 0) bytes.write(buf, 0, n);
        return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString();
    }

    private static final class Bounded extends FilterInputStream {
        private int remaining;
        private final long deadline;
        private final BooleanSupplier cancelled;
        Bounded(InputStream in, int limit, BooleanSupplier cancelled, long deadline) {
            super(in); remaining = limit; this.cancelled = cancelled; this.deadline = deadline;
        }
        private void check(int n) throws IOException {
            if (cancelled.getAsBoolean()) throw new IOException("Запрос остановлен.");
            if (System.nanoTime() >= deadline) throw new SocketTimeoutException();
            if (n > remaining) throw new IOException("Ответ превышает лимит размера.");
            if (n > 0) remaining -= n;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            check(0); int n = in.read(b, off, Math.min(len, remaining + 1)); check(n); return n;
        }
        @Override public int read() throws IOException {
            check(0); int b = in.read(); check(b < 0 ? 0 : 1); return b;
        }
    }

    /** Correlation IDs of unknown shapes are represented by a digest, never an arbitrary header value. */
    private String diagnosticId(HttpURLConnection conn,String key) {
        for (String name : new String[]{"x-request-id","request-id","x-goog-request-id","x-openai-request-id"}) {
            String raw = conn.getHeaderField(name);
            String id = safeRequestId(raw,key);
            if (id.isEmpty()) continue;
            if (keys != null) {
                try {
                    for (String secret : keys.exportSecrets()) {
                        if (secret != null && !secret.isEmpty() && raw.contains(secret)) return "";
                    }
                } catch (IllegalStateException unavailable) {return "";}
            }
            return id;
        }
        return "";
    }

    static String safeRequestId(String raw,String key) {
        if (raw == null || raw.isEmpty() || raw.length() > 160 || !raw.matches("[A-Za-z0-9._:-]+")
                || !raw.equals(SensitiveData.redact(raw,key))) return "";
        if (raw.matches("req_[0-9a-fA-F]{16,64}|req_01[A-Za-z0-9]{20,30}|"
                + "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) return raw;
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.US_ASCII));
            StringBuilder result = new StringBuilder("sha256-");
            for (int i=0;i<8;i++) result.append(String.format(Locale.ROOT,"%02x",digest[i] & 255));
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException unavailable) {return "";}
    }

    private static HttpError httpError(int status, JSONObject e, String requestId, HttpURLConnection conn) {
        String code = "", param = "";
        if (e != null) {
            // Different dialects wrap code in code/type/status. A numeric HTTP code is less specific.
            for (String field : new String[]{"code","type","status"}) {
                Object value = e.opt(field);
                if (value instanceof String && !((String)value).isEmpty()) {code = ((String)value).toLowerCase(Locale.ROOT);break;}
            }
            param = e.optString("param","");
            String hint = e.optString("message","").toLowerCase(Locale.ROOT);
            if (status == 404 && ("model".equals(param) || hint.startsWith("model: ") || hint.startsWith("models/")))
                code = "model_not_found";
        }
        return new HttpError(status,code,param,requestId,ApiRetryPolicy.retryAfterMillis(conn.getHeaderField("Retry-After"),
                System.currentTimeMillis()));
    }

    static final class HttpError extends IOException {
        final int status;
        final boolean retryable;
        final long retryAfterMillis;
        final String providerCode, parameter, requestId;
        HttpError(int status,String rawCode,String rawParameter,String requestId,long retryAfterMillis) {
            super(describe(status,rawCode,rawParameter,requestId));
            this.status = status;
            this.providerCode = safeCode(rawCode);
            this.parameter = safeParameter(rawParameter);
            this.requestId = requestId;
            this.retryable = ApiRetryPolicy.shouldRetry(status,rawCode);
            this.retryAfterMillis = retryAfterMillis;
        }

        private static String safeCode(String s) {
            if (s == null) return "";
            switch (s) {
                case "invalid_api_key": case "authentication_error": case "permission_denied": case "permission_error":
                case "model_not_found": case "model_not_available": case "not_found_error":
                case "context_length_exceeded": case "context_window_exceeded": case "request_too_large":
                case "unsupported_parameter": case "unsupported_value": case "invalid_request_error":
                case "insufficient_quota": case "insufficient_credits": case "payment_required":
                case "overloaded_error": case "server_error": case "rate_limit_error":
                case "rate_limit_exceeded": case "resource_exhausted": return s;
                default: return "";
            }
        }

        private static String safeParameter(String s) {
            if (s == null) return "";
            switch (s) {
                case "model": case "tools": case "tool_choice": case "stream": case "stream_options":
                case "temperature": case "top_p": case "max_tokens": case "max_output_tokens":
                case "max_completion_tokens": case "response_format": case "reasoning_effort": return s;
                default: return "";
            }
        }

        private static String describe(int status,String code,String param,String requestId) {
            String description = ApiRetryPolicy.description(status,code);
            if (!safeCode(code).isEmpty()) description += " Код: " + safeCode(code) + ".";
            if (!safeParameter(param).isEmpty()) description += " Параметр: " + safeParameter(param) + ".";
            if (!requestId.isEmpty()) description += " ID запроса: " + requestId + ".";
            return description;
        }
    }
}
