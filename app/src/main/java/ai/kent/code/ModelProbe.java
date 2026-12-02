package ai.kent.code;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** One opt-in bounded probe. No workspace or external tools can execute. */
final class ModelProbe {
    private final SecureKeyStore keys;
    private final ProviderInference probe;
    ModelProbe(SecureKeyStore keys) { this.keys = keys; this.probe = new ProviderInference(keys); }
    void cancel() { probe.cancel(); }
    String test(ConnectionProfile p,String model,BooleanSupplier cancel) throws Exception {
        p = keys.profile(p.id);
        String key = keys.loadProviderKey(p.id), epoch = keys.epoch(p.id);
        if (!p.keyOptional() || !key.isEmpty()) ApiKeyValidator.check(key);
        String task = "probe-" + UUID.randomUUID();
        JSONArray basic = new JSONArray().put(message("user","Reply with OK."));
        JSONObject first = ask(p, model,key, basic,new JSONArray(),false,cancel,task,null);
        if (assistant(first).optString("content","").trim().isEmpty()) throw new IllegalStateException("Нет текстового ответа.");
        checked(p,model,epoch,"text",cancel);
        String streamStatus;
        try {
            AtomicBoolean sawText = new AtomicBoolean(false);
            JSONObject streamed = ask(p,model,key,basic,new JSONArray(),true,cancel,task,t -> { if (!t.isEmpty()) sawText.set(true); });
            if (streamed.optBoolean("_kentStreamed") && sawText.get() && !assistant(streamed).optString("content","").isEmpty()) {
                checked(p,model,epoch,"stream",cancel); streamStatus = "поток подтверждён";
            } else streamStatus = "поток не подтверждён";
        }
        catch (ProviderInference.HttpError error) {
            if (cancel.getAsBoolean() || !(error.status == 400 || error.status == 415 || error.status == 422)) throw error;
            streamStatus = "поток не подтверждён";
        }
        JSONArray schema = new JSONArray().put(new JSONObject().put("type","function").put("function",
                new JSONObject().put("name","echo").put("description","Return a one-time verification code.")
                        .put("parameters",new JSONObject().put("type","object").put("properties",new JSONObject()))));
        JSONArray history = new JSONArray().put(message("user","Call echo once with {}. Then reply with exactly the returned verification code."));
        JSONObject call = assistant(ask(p,model,key,history,schema,false,cancel,task,null));
        JSONArray calls = call.optJSONArray("tool_calls");
        if (calls == null || calls.length() != 1) return "Текст получен, " + streamStatus + ". Модель не вызвала echo.";
        JSONObject tool = calls.getJSONObject(0), fn = tool.getJSONObject("function");
        if (!"echo".equals(fn.optString("name")) || tool.optString("id").isEmpty()
                || new JSONObject(fn.getString("arguments")).length() != 0) return "Ответ модели не содержит корректного вызова echo.";
        String nonce = "KENT-" + UUID.randomUUID();
        history.put(call).put(message("tool", nonce).put("tool_call_id",tool.getString("id")));
        JSONObject answer = assistant(ask(p,model,key,history,schema,false,cancel,task,null));
        if (!confirmsEcho(answer, nonce)) return "Модель не подтвердила результат инструмента.";
        checked(p,model,epoch,"tools",cancel);
        return "Текст получен, " + streamStatus + ". Вызов инструмента и продолжение подтверждены.";
    }
    private static final java.util.regex.Pattern ECHO_CODE = java.util.regex.Pattern.compile(
            "(?<![\\p{L}\\p{N}_-])KENT-[0-9a-fA-F-]+(?![\\p{L}\\p{N}_-])");

    static boolean confirmsEcho(JSONObject answer, String nonce) {
        JSONArray calls = answer.optJSONArray("tool_calls");
        if (calls != null && calls.length() > 0) return false;
        java.util.regex.Matcher match = ECHO_CODE.matcher(answer.optString("content", ""));
        boolean seen = false;
        while (match.find()) {
            if (!nonce.equals(match.group())) return false;
            seen = true;
        }
        return seen;
    }

    private JSONObject ask(ConnectionProfile p,String model,String key,JSONArray messages,JSONArray tools,boolean stream,
                           BooleanSupplier cancel,String task,java.util.function.Consumer<String> delta) throws Exception {
        int max = Math.min(128,keys.maxOutput(p.id));
        ProviderCircuit.SHARED.before(p,model);
        try (BudgetController.Reservation charge = BudgetController.reserve(keys,task,p.id,model,messages,tools,max)) {
            JSONObject answer = probe.exchange(p,model,key,messages,tools,stream,cancel,delta == null ? t -> {} : delta,max);
            charge.complete(answer); return answer;
        }
    }
    private void checked(ConnectionProfile p,String model,String epoch,String cap,BooleanSupplier cancel) throws InterruptedException {
        if (cancel.getAsBoolean() || !epoch.equals(keys.epoch(p.id)) || !p.upstreams.equals(keys.profile(p.id).upstreams)) throw new InterruptedException();
        keys.markVerified(p.id, model, cap);
    }
    private static JSONObject message(String role,String content) throws Exception {return new JSONObject().put("role",role).put("content",content);}
    private static JSONObject assistant(JSONObject r) throws Exception {return r.getJSONArray("choices").getJSONObject(0).getJSONObject("message");}
}
