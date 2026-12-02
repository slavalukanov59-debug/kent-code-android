package ai.kent.code;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Reads complete protocol frames. Only fully terminated responses leave this decoder. */
final class ProviderStream {
    private static final int MAX_EVENT = 512 * 1024;
    private static final int MAX_EVENTS = 32_768;
    private final String dialect;
    private final Consumer<String> delta;
    private final JSONObject response = new JSONObject();
    private final StringBuilder content = new StringBuilder();
    private final StringBuilder reasoning = new StringBuilder();
    private final StringBuilder reasoningContent = new StringBuilder();
    private final List<CallFragments> calls = new ArrayList<>();
    private final List<ReasoningFragments> reasoningDetails = new ArrayList<>();
    private final JSONArray parts = new JSONArray();
    private final JSONArray ollamaCalls = new JSONArray();
    private final JSONObject usage = new JSONObject();
    private JSONObject activeBlock;
    private StringBuilder blockText;
    private StringBuilder signature;
    private String finish;
    private boolean started;
    private boolean terminal;
    private boolean doneMarker;
    private boolean refused;

    ProviderStream(String dialect, Consumer<String> delta) {
        this.dialect = dialect;
        this.delta = delta;
    }

    JSONObject read(InputStream input, boolean ndjson, BooleanSupplier cancelled) throws Exception {
        if (ndjson != "ollama".equals(dialect)) throw new IOException("Неожиданный формат потока.");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()))) {
            StringBuilder event = new StringBuilder();
            String line;
            int events = 0;
            while ((line = reader.readLine()) != null) {
                if (cancelled.getAsBoolean()) throw new InterruptedException();
                if (line.length() > MAX_EVENT) throw ProviderWire.incomplete();
                if (ndjson) {
                    if (!line.trim().isEmpty()) { accept(ProviderJson.object(line)); events++; }
                } else if (line.isEmpty()) {
                    if (event.length() == 0) continue;
                    String data = event.toString();
                    event.setLength(0);
                    if ("[DONE]".equals(data)) {
                        if (!"chat".equals(dialect) || finish == null) throw ProviderWire.incomplete();
                        doneMarker = true;
                        break;
                    }
                    accept(ProviderJson.object(data));
                    events++;
                } else if (line.startsWith("data:") || line.equals("data")) {
                    int start = Math.min(5, line.length());
                    if (line.length() > start && line.charAt(start) == ' ') start++;
                    if (event.length() + line.length() - start > MAX_EVENT) throw ProviderWire.incomplete();
                    if (event.length() > 0) event.append('\n');
                    event.append(line, start, line.length());
                }
                if (events > MAX_EVENTS) throw ProviderWire.incomplete();
                if (terminal && !"gemini".equals(dialect)) break;
            }
            if (event.length() != 0 || cancelled.getAsBoolean()) {
                if (cancelled.getAsBoolean()) throw new InterruptedException();
                throw ProviderWire.incomplete();
            }
        }
        if ("chat".equals(dialect)) {
            if (!doneMarker) throw ProviderWire.incomplete();
            JSONObject msg = new JSONObject().put("role", "assistant").put("content", content.toString());
            JSONArray joined = new JSONArray();
            for (CallFragments call : calls) joined.put(call.finish());
            if (joined.length() > 0) msg.put("tool_calls", joined);
            if (refused) msg.put("refusal", true);
            if (reasoning.length() > 0) msg.put("reasoning", reasoning.toString());
            if (reasoningContent.length() > 0) msg.put("reasoning_content", reasoningContent.toString());
            if (!reasoningDetails.isEmpty()) {
                JSONArray details = new JSONArray();
                for (ReasoningFragments item : reasoningDetails) details.put(item.finish());
                msg.put("reasoning_details", details);
            }
            response.put("choices", new JSONArray().put(new JSONObject().put("message", msg).put("finish_reason", finish)));
        } else if (!terminal) throw ProviderWire.incomplete();
        return response;
    }

    private void accept(JSONObject e) throws Exception {
        if (e.has("error")) throw new IOException("Провайдер прервал поток с ошибкой. Проверьте расходы перед повтором.");
        switch (dialect) {
            case "chat": chat(e); break;
            case "responses":
                String type = e.getString("type");
                if ("response.output_text.delta".equals(type)) emit(e.getString("delta"));
                else if ("response.completed".equals(type) || "response.incomplete".equals(type)) {
                    copyFields(e.getJSONObject("response"), response);
                    terminal = true;
                } else if ("response.failed".equals(type) || "error".equals(type)) {
                    throw ProviderWire.incomplete();
                }
                break;
            case "anthropic": anthropic(e); break;
            case "gemini": gemini(e); break;
            case "ollama": ollama(e); break;
            default: throw ProviderWire.incomplete();
        }
    }

    private void chat(JSONObject e) throws Exception {
        for (String key : new String[]{"id", "model", "provider", "usage"}) {
            if (!e.isNull(key)) response.put(key, e.get(key));
        }
        JSONArray choices = e.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return;
        JSONObject choice = choices.getJSONObject(0);
        if (choice.optInt("index", 0) != 0 || finish != null) throw ProviderWire.incomplete();
        JSONObject part = choice.getJSONObject("delta");
        if (!part.isNull("content")) { String text = part.getString("content"); content.append(text); emit(text); }
        if (!part.isNull("reasoning")) reasoning.append(part.getString("reasoning"));
        if (!part.isNull("reasoning_content")) reasoningContent.append(part.getString("reasoning_content"));
        if (!part.isNull("refusal")) refused = true;
        JSONArray details = part.optJSONArray("reasoning_details");
        for (int i = 0; details != null && i < details.length(); i++) {
            JSONObject item = details.getJSONObject(i);
            int index = item.optInt("index", i);
            if (index < 0 || index > reasoningDetails.size() || index > 128) throw ProviderWire.incomplete();
            if (index == reasoningDetails.size()) reasoningDetails.add(new ReasoningFragments());
            reasoningDetails.get(index).add(item);
        }
        JSONArray tools = part.optJSONArray("tool_calls");
        for (int i = 0; tools != null && i < tools.length(); i++) {
            JSONObject fragment = tools.getJSONObject(i);
            int index = fragment.getInt("index");
            if (index < 0 || index >= 32) throw ProviderWire.incomplete();
            while (calls.size() <= index) calls.add(new CallFragments());
            calls.get(index).append(fragment);
        }
        if (!choice.isNull("finish_reason")) finish = choice.getString("finish_reason");
    }

    private static final class ReasoningFragments {
        final JSONObject fields = new JSONObject();
        final java.util.Map<String, StringBuilder> strings = new java.util.HashMap<>();
        void add(JSONObject item) throws JSONException {
            java.util.Iterator<String> keys = item.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = item.get(key);
                boolean append = "text".equals(key) || "data".equals(key) || "summary".equals(key) || "signature".equals(key);
                if (append && value instanceof String) {
                    strings.computeIfAbsent(key, k -> new StringBuilder()).append((String) value);
                } else fields.put(key, value);
            }
        }
        JSONObject finish() throws JSONException {
            for (java.util.Map.Entry<String, StringBuilder> entry : strings.entrySet())
                fields.put(entry.getKey(), entry.getValue().toString());
            return fields;
        }
    }

    private static final class CallFragments {
        final StringBuilder id = new StringBuilder(), name = new StringBuilder(), args = new StringBuilder();
        void append(JSONObject part) throws Exception {
            if (!part.isNull("type") && !"function".equals(part.getString("type"))) throw ProviderWire.incomplete();
            if (!part.isNull("id")) id.append(part.getString("id"));
            JSONObject fn = part.optJSONObject("function");
            if (fn != null && !fn.isNull("name")) name.append(fn.getString("name"));
            if (fn != null && !fn.isNull("arguments")) args.append(fn.getString("arguments"));
        }
        JSONObject finish() throws JSONException {
            return new JSONObject().put("id", id.toString()).put("type", "function")
                    .put("function", new JSONObject().put("name", name.toString()).put("arguments", args.toString()));
        }
    }

    private void anthropic(JSONObject e) throws Exception {
        String type = e.getString("type");
        switch (type) {
            case "message_start":
                if (started) throw ProviderWire.incomplete();
                started = true;
                JSONObject message = e.getJSONObject("message");
                copyFields(message, response);
                if (message.has("usage")) copyFields(message.getJSONObject("usage"), usage);
                break;
            case "content_block_start":
                if (!started || activeBlock != null || e.getInt("index") != parts.length() || parts.length() >= 512)
                    throw ProviderWire.incomplete();
                activeBlock = e.getJSONObject("content_block");
                blockText = new StringBuilder();
                signature = new StringBuilder();
                if ("text".equals(activeBlock.optString("type"))) emit(activeBlock.optString("text", ""));
                break;
            case "content_block_delta":
                if (activeBlock == null || e.getInt("index") != parts.length()) throw ProviderWire.incomplete();
                JSONObject d = e.getJSONObject("delta");
                switch (d.getString("type")) {
                    case "text_delta":
                        String text = d.getString("text"); blockText.append(text); emit(text); break;
                    case "input_json_delta": blockText.append(d.getString("partial_json")); break;
                    case "thinking_delta": blockText.append(d.getString("thinking")); break;
                    case "signature_delta": signature.append(d.getString("signature")); break;
                    case "citations_delta":
                        JSONArray cites = activeBlock.optJSONArray("citations");
                        if (cites == null) { cites = new JSONArray(); activeBlock.put("citations", cites); }
                        cites.put(d.get("citation"));
                        break;
                    default: throw new IOException("Тип фрагмента Anthropic требует обновления клиента.");
                }
                break;
            case "content_block_stop":
                if (activeBlock == null || e.getInt("index") != parts.length()) throw ProviderWire.incomplete();
                switch (activeBlock.getString("type")) {
                    case "tool_use":
                        if (blockText.length() > 0) activeBlock.put("input", ProviderJson.object(blockText.toString()));
                        break;
                    case "text": activeBlock.put("text", activeBlock.optString("text", "") + blockText); break;
                    case "thinking": activeBlock.put("thinking", activeBlock.optString("thinking", "") + blockText); break;
                    default: break;
                }
                if (signature.length() > 0) activeBlock.put("signature", signature.toString());
                parts.put(activeBlock);
                activeBlock = null;
                break;
            case "message_delta":
                if (!started || activeBlock != null) throw ProviderWire.incomplete();
                JSONObject stop = e.getJSONObject("delta");
                if (!stop.isNull("stop_reason")) finish = stop.getString("stop_reason");
                if (e.has("usage")) copyFields(e.getJSONObject("usage"), usage);
                break;
            case "message_stop":
                if (!started || activeBlock != null || finish == null) throw ProviderWire.incomplete();
                response.put("content", parts).put("stop_reason", finish).put("usage", usage);
                terminal = true;
                break;
            case "error": throw ProviderWire.incomplete();
            default: break; // ping or a future informational event
        }
    }

    private void gemini(JSONObject e) throws Exception {
        if (e.has("usageMetadata")) response.put("usageMetadata", e.get("usageMetadata"));
        if (e.has("modelVersion")) response.put("modelVersion", e.get("modelVersion"));
        JSONArray candidates = e.optJSONArray("candidates");
        if (candidates == null || candidates.length() == 0) {
            JSONObject feedback = e.optJSONObject("promptFeedback");
            if (feedback != null && !feedback.optString("blockReason", "").isEmpty()) {
                response.put("promptFeedback", feedback);
                terminal = true;
            }
            return;
        }
        if (terminal || candidates.length() > 1) throw ProviderWire.incomplete();
        JSONObject candidate = candidates.getJSONObject(0);
        if (candidate.optInt("index", 0) != 0) throw ProviderWire.incomplete();
        JSONObject message = candidate.optJSONObject("content");
        JSONArray chunk = message == null ? null : message.optJSONArray("parts");
        for (int i = 0; chunk != null && i < chunk.length(); i++) {
            JSONObject part = chunk.getJSONObject(i);
            parts.put(part);
            if (!part.optBoolean("thought") && !part.isNull("text")) emit(part.getString("text"));
        }
        if (!candidate.isNull("finishReason")) {
            terminal = true;
            response.put("candidates", new JSONArray().put(new JSONObject()
                    .put("content", new JSONObject().put("role", "model").put("parts", parts))
                    .put("finishReason", candidate.getString("finishReason"))));
        }
    }

    private void ollama(JSONObject e) throws Exception {
        JSONObject msg = e.getJSONObject("message");
        String text = msg.optString("content", "");
        content.append(text); emit(text);
        if (!msg.isNull("thinking")) reasoning.append(msg.getString("thinking"));
        JSONArray tools = msg.optJSONArray("tool_calls");
        for (int i = 0; tools != null && i < tools.length(); i++) ollamaCalls.put(tools.get(i));
        if (e.getBoolean("done")) {
            copyFields(e, response);
            JSONObject combined = new JSONObject().put("role", "assistant").put("content", content.toString());
            if (reasoning.length() > 0) combined.put("thinking", reasoning.toString());
            if (ollamaCalls.length() > 0) combined.put("tool_calls", ollamaCalls);
            response.put("message", combined);
            terminal = true;
        }
    }

    private void emit(String text) {
        if (!text.isEmpty()) delta.accept(text);
    }

    private static void copyFields(JSONObject from, JSONObject to) throws JSONException {
        java.util.Iterator<String> keys = from.keys();
        while (keys.hasNext()) { String key = keys.next(); to.put(key, from.get(key)); }
    }
}
