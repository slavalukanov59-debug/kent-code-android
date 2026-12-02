package ai.kent.code;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Translates one endpoint's native conversation into/from the tool loop's envelope. */
final class ProviderWire {
    static final String NATIVE = "_kentNative";
    final ConnectionProfile profile;
    final String model;
    final String dialect;

    ProviderWire(ConnectionProfile profile, String model) throws IOException {
        this.profile = profile;
        this.model = model;
        this.dialect = profile.dialect;
        if (model == null || model.isEmpty() || model.length() > 256)
            throw new IOException("Некорректный ID модели.");
    }

    String path(boolean stream) throws IOException {
        switch (dialect) {
            case "chat": return "/chat/completions";
            case "responses": return "/responses";
            case "anthropic": return "/messages";
            case "gemini":
                String id = model.startsWith("models/") ? model.substring(7) : model;
                if (!id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,192}"))
                    throw new IOException("Неподдерживаемый ID модели GenerateContent.");
                return "/models/" + id + (stream ? ":streamGenerateContent?alt=sse" : ":generateContent");
            case "ollama": return "/api/chat";
            default: throw new IOException("Неподдерживаемый протокол.");
        }
    }

    JSONObject payload(JSONArray history, JSONArray tools, boolean stream, int maxTokens) throws Exception {
        JSONArray messages = new JSONArray();
        JSONArray specs = new JSONArray();
        StringBuilder system = new StringBuilder();
        Map<String, String> callNames = new HashMap<>();
        Map<String, String> nativeIds = new HashMap<>();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject function = tools.getJSONObject(i).getJSONObject("function");
            String name = function.getString("name");
            String desc = function.optString("description", "");
            JSONObject params = function.getJSONObject("parameters");
            switch (dialect) {
                case "responses":
                    specs.put(new JSONObject().put("type", "function").put("name", name)
                            .put("description", desc).put("parameters", params).put("strict", false));
                    break;
                case "anthropic":
                    specs.put(new JSONObject().put("name", name).put("description", desc).put("input_schema", params));
                    break;
                case "gemini":
                    specs.put(new JSONObject().put("name", name).put("description", desc).put("parametersJsonSchema", params));
                    break;
                default: specs.put(tools.get(i));
            }
        }
        for (int i = 0; i < history.length(); i++) {
            JSONObject turn = history.getJSONObject(i);
            String role = turn.getString("role");
            String text = turn.optString("content", "");
            if ("system".equals(role) && !"chat".equals(dialect) && !"ollama".equals(dialect)) {
                if (system.length() > 0) system.append('\n');
                system.append(text);
            } else if ("tool".equals(role)) {
                String id = turn.getString("tool_call_id");
                String name = callNames.remove(id);
                if (name == null) throw new IOException("Потеряна связь результата с вызовом инструмента.");
                switch (dialect) {
                    case "responses":
                        messages.put(new JSONObject().put("type", "function_call_output").put("call_id", id).put("output", text));
                        break;
                    case "anthropic":
                        appendUserPart(messages, "content", new JSONObject().put("type", "tool_result")
                                .put("tool_use_id", id).put("content", text).put("is_error", turn.optBoolean("_kentError")));
                        break;
                    case "gemini":
                        JSONObject fn = new JSONObject().put("name", name)
                                .put("response", new JSONObject().put(turn.optBoolean("_kentError") ? "error" : "output", text));
                        if (nativeIds.containsKey(id)) fn.put("id", nativeIds.get(id));
                        appendUserPart(messages, "parts", new JSONObject().put("functionResponse", fn));
                        break;
                    case "ollama":
                        messages.put(new JSONObject().put("role", "tool").put("content", text).put("tool_name", name));
                        break;
                    default:
                        messages.put(new JSONObject().put("role", "tool").put("tool_call_id", id).put("content", text));
                }
            } else if (turn.has("tool_calls")) {
                if (!callNames.isEmpty()) throw new IOException("Предыдущая группа инструментов не завершена.");
                JSONObject envelope = turn.getJSONObject(NATIVE);
                if (!profile.id.equals(envelope.getString("profile")) || !profile.baseUrl.equals(envelope.getString("base"))
                        || !model.equals(envelope.getString("model")) || !dialect.equals(envelope.getString("dialect")))
                    throw new IOException("Продолжение привязано к исходному подключению и модели.");
                JSONArray calls = turn.getJSONArray("tool_calls");
                for (int j = 0; j < calls.length(); j++) {
                    JSONObject call = calls.getJSONObject(j);
                    callNames.put(call.getString("id"), call.getJSONObject("function").getString("name"));
                }
                JSONObject ids = envelope.optJSONObject("ids");
                if (ids != null) {
                    java.util.Iterator<String> keys = ids.keys();
                    while (keys.hasNext()) { String id = keys.next(); nativeIds.put(id, ids.getString(id)); }
                }
                if ("responses".equals(dialect)) {
                    JSONArray items = envelope.getJSONArray("value");
                    for (int j = 0; j < items.length(); j++) messages.put(items.get(j));
                } else messages.put(envelope.getJSONObject("value"));
            } else {
                if (!callNames.isEmpty()) throw new IOException("Нет всех результатов группы инструментов.");
                if ("gemini".equals(dialect))
                    messages.put(new JSONObject().put("role", "assistant".equals(role) ? "model" : "user")
                            .put("parts", new JSONArray().put(new JSONObject().put("text", text))));
                else messages.put(new JSONObject().put("role", role).put("content", text));
            }
        }
        if (!callNames.isEmpty()) throw new IOException("Нет всех результатов группы инструментов.");
        JSONObject body = new JSONObject();
        switch (dialect) {
            case "gemini":
                body.put("contents", messages);
                if (system.length() > 0) body.put("systemInstruction", new JSONObject().put("parts",
                        new JSONArray().put(new JSONObject().put("text", system.toString()))));
                if (maxTokens > 0) body.put("generationConfig", new JSONObject().put("maxOutputTokens", maxTokens));
                if (specs.length() > 0) body.put("tools", new JSONArray().put(new JSONObject().put("functionDeclarations", specs)));
                return body;
            case "responses":
                body.put("input", messages).put("store", false)
                        .put("include", new JSONArray().put("reasoning.encrypted_content"));
                if (system.length() > 0) body.put("instructions", system.toString());
                if (maxTokens > 0) body.put("max_output_tokens", maxTokens);
                break;
            case "anthropic":
                body.put("messages", messages).put("max_tokens", maxTokens > 0 ? maxTokens : 4096);
                if (system.length() > 0) body.put("system", system.toString());
                break;
            case "ollama":
                body.put("messages", messages);
                if (maxTokens > 0) body.put("options", new JSONObject().put("num_predict", maxTokens));
                break;
            case "chat":
                body.put("messages", messages);
                if (maxTokens > 0) body.put("openai".equals(profile.kind) ? "max_completion_tokens" : "max_tokens", maxTokens);
                if ("openrouter".equals(profile.kind) && specs.length() > 0)
                    body.put("provider", new JSONObject().put("require_parameters", true));
                if (stream && ("openrouter".equals(profile.kind) || "openai".equals(profile.kind)))
                    body.put("stream_options", new JSONObject().put("include_usage", true));
                break;
            default: throw new IOException("Неподдерживаемый протокол.");
        }
        body.put("model", model).put("stream", stream);
        if (specs.length() > 0) body.put("tools", specs);
        return body;
    }

    private static void appendUserPart(JSONArray messages, String field, JSONObject part) throws JSONException {
        JSONObject last = messages.optJSONObject(messages.length() - 1);
        JSONArray parts = last != null && "user".equals(last.optString("role")) ? last.optJSONArray(field) : null;
        if (parts == null) {
            parts = new JSONArray();
            messages.put(new JSONObject().put("role", "user").put(field, parts));
        }
        parts.put(part);
    }

    JSONObject normalize(JSONObject response) throws Exception {
        JSONArray calls = new JSONArray();
        JSONObject ids = new JSONObject();
        Object nativeValue;
        String finish;
        StringBuilder text = new StringBuilder();
        JSONObject usage = response.optJSONObject("usage");
        String actualModel = response.optString("model", "");
        switch (dialect) {
            case "chat": {
                JSONObject choice = response.getJSONArray("choices").getJSONObject(0);
                finish = choice.getString("finish_reason");
                if (!"stop".equals(finish) && !"length".equals(finish) && !"content_filter".equals(finish)
                        && !"tool_calls".equals(finish)) throw incomplete();
                JSONObject msg = choice.getJSONObject("message");
                if (!"assistant".equals(msg.optString("role", "assistant"))) throw incomplete();
                if (!msg.isNull("content")) text.append(msg.getString("content"));
                msg.put("role", "assistant");
                if (msg.has("refusal") && !msg.isNull("refusal")) finish = "content_filter";
                nativeValue = msg;
                if (!msg.isNull("tool_calls")) calls = msg.getJSONArray("tool_calls");
                if ("tool_calls".equals(finish) && calls.length() == 0) throw incomplete();
                break;
            }
            case "responses": {
                String status = response.getString("status");
                if ("incomplete".equals(status)) {
                    String reason = response.getJSONObject("incomplete_details").getString("reason");
                    if (!"max_output_tokens".equals(reason) && !"content_filter".equals(reason)) throw incomplete();
                    finish = "max_output_tokens".equals(reason) ? "length" : "content_filter";
                    nativeValue = new JSONArray();
                    break;
                }
                if (!"completed".equals(status)) throw incomplete();
                JSONArray output = response.getJSONArray("output");
                nativeValue = output;
                finish = "stop";
                for (int i = 0; i < output.length(); i++) {
                    JSONObject item = output.getJSONObject(i);
                    switch (item.getString("type")) {
                        case "function_call":
                            if (!"completed".equals(item.optString("status", "completed"))) throw incomplete();
                            calls.put(functionCall(item.getString("call_id"), item.getString("name"), item.getString("arguments")));
                            break;
                        case "message":
                            if (!"assistant".equals(item.optString("role", "assistant"))) throw incomplete();
                            if (!"completed".equals(item.optString("status", "completed"))) throw incomplete();
                            JSONArray content = item.getJSONArray("content");
                            for (int j = 0; j < content.length(); j++) {
                                JSONObject part = content.getJSONObject(j);
                                if ("output_text".equals(part.getString("type"))) text.append(part.getString("text"));
                                if ("refusal".equals(part.getString("type"))) finish = "content_filter";
                            }
                            break;
                        case "reasoning": break;
                        default: throw new IOException("Неизвестный тип результата Responses.");
                    }
                }
                break;
            }
            case "anthropic": {
                finish = response.getString("stop_reason");
                if ("max_tokens".equals(finish) || "model_context_window_exceeded".equals(finish)) finish = "length";
                else if ("refusal".equals(finish)) finish = "content_filter";
                else if ("end_turn".equals(finish) || "stop_sequence".equals(finish)) finish = "stop";
                else if ("tool_use".equals(finish)) finish = "tool_calls";
                else throw incomplete();
                JSONArray blocks = response.getJSONArray("content");
                nativeValue = new JSONObject().put("role", "assistant").put("content", blocks);
                for (int i = 0; i < blocks.length(); i++) {
                    JSONObject b = blocks.getJSONObject(i);
                    if ("text".equals(b.getString("type"))) text.append(b.getString("text"));
                    if ("tool_use".equals(b.getString("type")))
                        calls.put(functionCall(b.getString("id"), b.getString("name"), b.getJSONObject("input").toString()));
                }
                if ("tool_calls".equals(finish) && calls.length() == 0) throw incomplete();
                break;
            }
            case "gemini": {
                JSONArray candidates = response.optJSONArray("candidates");
                JSONObject candidate;
                if (candidates == null || candidates.length() == 0) {
                    JSONObject feedback = response.optJSONObject("promptFeedback");
                    if (feedback == null || feedback.optString("blockReason", "").isEmpty())
                        throw new IOException("Gemini не вернул кандидата.");
                    candidate = new JSONObject().put("finishReason", "SAFETY");
                } else candidate = candidates.getJSONObject(0);
                finish = candidate.getString("finishReason");
                if ("MAX_TOKENS".equals(finish)) finish = "length";
                else if ("STOP".equals(finish)) finish = "stop";
                else finish = "content_filter";
                JSONObject content = candidate.optJSONObject("content");
                if (content == null) content = new JSONObject().put("role", "model").put("parts", new JSONArray());
                if (!"model".equals(content.optString("role", "model"))) throw incomplete();
                content.put("role", "model");
                nativeValue = content;
                JSONArray parts = content.getJSONArray("parts");
                for (int i = 0; i < parts.length(); i++) {
                    JSONObject part = parts.getJSONObject(i);
                    if (!part.optBoolean("thought") && !part.isNull("text")) text.append(part.getString("text"));
                    JSONObject fn = part.optJSONObject("functionCall");
                    if (fn != null) {
                        String id = fn.optString("id", "");
                        if (id.isEmpty()) id = newId(); else ids.put(id, id);
                        if (!fn.isNull("partialArgs") || fn.optBoolean("willContinue")) throw incomplete();
                        JSONObject args = fn.has("args") ? fn.getJSONObject("args") : new JSONObject();
                        calls.put(functionCall(id, fn.getString("name"), args.toString()));
                    }
                }
                JSONObject metadata = response.optJSONObject("usageMetadata");
                if (metadata != null) {
                    usage = new JSONObject();
                    copyNumber(metadata, "promptTokenCount", usage, "input_tokens");
                    copyNumber(metadata, "candidatesTokenCount", usage, "output_tokens");
                    copyNumber(metadata, "totalTokenCount", usage, "total_tokens");
                }
                actualModel = response.optString("modelVersion", "");
                break;
            }
            case "ollama": {
                if (!response.getBoolean("done")) throw incomplete();
                finish = response.optString("done_reason", "stop");
                if (!"stop".equals(finish) && !"length".equals(finish)) throw incomplete();
                JSONObject msg = response.getJSONObject("message");
                if (!"assistant".equals(msg.optString("role", "assistant"))) throw incomplete();
                msg.put("role", "assistant");
                nativeValue = msg;
                text.append(msg.optString("content", ""));
                JSONArray tools = msg.optJSONArray("tool_calls");
                for (int i = 0; tools != null && i < tools.length(); i++) {
                    JSONObject fn = tools.getJSONObject(i).getJSONObject("function");
                    calls.put(functionCall(newId(), fn.getString("name"), fn.getJSONObject("arguments").toString()));
                }
                usage = new JSONObject();
                copyNumber(response, "prompt_eval_count", usage, "input_tokens");
                copyNumber(response, "eval_count", usage, "output_tokens");
                break;
            }
            default: throw new IOException("Неподдерживаемый протокол.");
        }
        JSONObject msg = new JSONObject().put("role", "assistant").put("content", text.toString());
        if (calls.length() > 0 && !"length".equals(finish) && !"content_filter".equals(finish)) {
            validateCalls(calls);
            msg.put("tool_calls", calls);
            msg.put(NATIVE, new JSONObject().put("profile", profile.id).put("model", model).put("base", profile.baseUrl)
                    .put("dialect", dialect).put("value", nativeValue).put("ids", ids));
            finish = "tool_calls";
        } else if ("stop".equals(finish) && text.toString().trim().isEmpty()) throw incomplete();
        return new JSONObject().put("model", actualModel).put("usage", usage).put("provider", response.opt("provider"))
                .put("id", response.opt("id")).put("choices", new JSONArray().put(new JSONObject()
                        .put("message", msg).put("finish_reason", finish)));
    }

    private static void copyNumber(JSONObject from, String key, JSONObject to, String dest) throws JSONException {
        if (from.opt(key) instanceof Number) to.put(dest, from.get(key));
    }

    private static String newId() { return "call_" + UUID.randomUUID(); }

    private static JSONObject functionCall(String id, String name, String args) throws JSONException {
        return new JSONObject().put("id", id).put("type", "function")
                .put("function", new JSONObject().put("name", name).put("arguments", args));
    }

    private static void validateCalls(JSONArray calls) throws Exception {
        Set<String> ids = new HashSet<>();
        if (calls.length() > 32) throw incomplete();
        for (int i = 0; i < calls.length(); i++) {
            JSONObject c = calls.getJSONObject(i);
            String id = c.getString("id");
            JSONObject f = c.getJSONObject("function");
            if (id.trim().isEmpty() || id.length() > 128 || !ids.add(id) || !"function".equals(c.getString("type"))
                    || !f.getString("name").matches("[a-z_]{1,60}") || !(f.get("arguments") instanceof String))
                throw incomplete();
            ProviderJson.object(f.getString("arguments"));
        }
    }

    static IOException incomplete() { return new IOException("Неполный или некорректный ответ модели. Действия не выполнены."); }
}
