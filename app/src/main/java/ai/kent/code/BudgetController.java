package ai.kent.code;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Persists one reservation before each billable request. Only final provider usage settles it. */
final class BudgetController {
    static final class Limit extends IOException { Limit(String message) { super(message); } }

    static synchronized Reservation reserve(SecureKeyStore keys, String task, String id, String model,
                                           JSONArray messages, JSONArray tools, int maxOutput) throws Exception {
        String ledger = "task." + task;
        JSONArray history;
        try {
            history = new JSONArray(keys.ledger.getString(ledger, "[]"));
            for (int i=0;i<history.length();i++) history.getJSONObject(i);
        } catch (JSONException | ClassCastException damaged) {
            throw new Limit("Журнал расходов этой задачи повреждён. Сохраните локальные данные и начните отдельную задачу.");
        }
        if (history.length() >= keys.maxCalls(id)) throw new Limit("Достигнут предел вызовов задачи. Измените бюджет в настройках подключения.");
        String kind = keys.profile(id).kind;
        BigDecimal cap = keys.maxUsd(id);
        BigDecimal estimate = null;
        BigDecimal inPrice = null, outPrice = null;
        long tariffTime = 0;
        if ("openrouter".equals(kind)) {
            ModelCatalog.Result catalog = ModelCatalog.cached(keys, id);
            ModelCatalog.Entry e = catalog.find(model);
            if (e != null && !catalog.stale() && e.inputPrice != null && e.outputPrice != null && e.context > 0) {
                tariffTime = catalog.updatedAt;
                inPrice = e.inputPrice; outPrice = e.outputPrice;
                // Bound text input by the model's declared context, not a character/token guess.
                estimate = inPrice.multiply(BigDecimal.valueOf(e.context))
                        .add(outPrice.multiply(BigDecimal.valueOf(maxOutput)))
                        .add(e.requestPrice == null ? BigDecimal.ZERO : e.requestPrice);
            }
        }
        if (cap != null) {
            if (estimate == null) throw new Limit("Для денежного предела нужен действующий тариф модели. Обновите каталог или используйте предел вызовов.");
            BigDecimal used = BigDecimal.ZERO;
            for (int i = 0; i < history.length(); i++) {
                JSONObject row = history.getJSONObject(i);
                if (row.optBoolean("duplicate")) continue;
                BigDecimal value = ModelCatalog.price(row.opt(row.optString("state").equals("pending") ? "reservedUsd" : "billedUsd"));
                if (value == null) throw new Limit("У предыдущей попытки неизвестны расходы. Сверьте списания в кабинете.");
                used = used.add(value);
            }
            if (used.add(estimate).compareTo(cap) > 0) throw new Limit("Следующий запрос превышает расчётный бюджет задачи.");
        }
        String attempt = UUID.randomUUID().toString();
        JSONObject row = new JSONObject().put("attempt", attempt).put("time", System.currentTimeMillis())
                .put("connection", id).put("kind", kind).put("model", model).put("state", "pending")
                .put("reservedUsd", estimate == null ? null : estimate.toPlainString()).put("tariffTime", tariffTime);
        if (inPrice != null) row.put("usdPerInputToken", inPrice.toPlainString()).put("usdPerOutputToken", outPrice.toPlainString());
        history.put(row);
        SecureKeyStore.checked(keys.ledger.edit().putString(ledger, history.toString()));
        return new Reservation(keys, ledger, attempt);
    }

    static final class Reservation implements AutoCloseable {
        private final SecureKeyStore keys;
        private final String ledger, attempt;
        private boolean done;
        Reservation(SecureKeyStore keys, String ledger, String attempt) {
            this.keys = keys; this.ledger = ledger; this.attempt = attempt;
        }
        void complete(JSONObject answer) throws JSONException { update(answer); }
        private void update(JSONObject answer) throws JSONException {
            synchronized (BudgetController.class) {
                if (done) return;
                JSONArray history = new JSONArray(keys.ledger.getString(ledger, "[]"));
                JSONObject row = null;
                for (int i = history.length() - 1; i >= 0; i--) {
                    JSONObject test = history.getJSONObject(i);
                    if (test.optString("attempt").equals(attempt)) { row = test; break; }
                }
                if (row == null) throw new IllegalStateException("Запись расхода недоступна.");
                row.put("state", answer == null ? "unknown" : "completed");
                if (answer != null) {
                    ProviderUsage usage = new ProviderUsage(row.getString("kind"), answer);
                    String requestId = safeId(answer, "id");
                    if (!requestId.isEmpty()) {
                        row.put("requestId", requestId);
                        for (int i = 0; i < history.length(); i++) {
                            JSONObject prev = history.getJSONObject(i);
                            if (prev != row && prev.optString("connection").equals(row.optString("connection"))
                                    && requestId.equals(prev.optString("requestId")) && !prev.optBoolean("duplicate")) {
                                if (prev.has("billedUsd") || usage.cost == null) row.put("duplicate", true);
                                else prev.put("duplicate", true);
                                break;
                            }
                        }
                    }
                    row.put("servedBy", safeId(answer,"provider")).put("reportedModel", usage.model);
                    if (usage.cost != null) row.put("billedUsd",usage.cost.toPlainString());
                    if (usage.input >= 0) row.put("input", usage.input);
                    if (usage.output >= 0) row.put("output", usage.output);
                    if (usage.total >= 0) row.put("total", usage.total);
                    BigDecimal inputPrice = ModelCatalog.price(row.opt("usdPerInputToken"));
                    BigDecimal outputPrice = ModelCatalog.price(row.opt("usdPerOutputToken"));
                    if (usage.input >= 0 && usage.output >= 0 && inputPrice != null && outputPrice != null)
                        row.put("estimatedTokenUsd", inputPrice.multiply(BigDecimal.valueOf(usage.input))
                                .add(outputPrice.multiply(BigDecimal.valueOf(usage.output))).toPlainString());

                    JSONObject reported = answer.optJSONObject("usage");
                    if (reported != null) {
                        copyCount(reported.optJSONObject("completion_tokens_details"),"reasoning_tokens",row,"reasoning");
                        copyCount(reported.optJSONObject("prompt_tokens_details"),"cached_tokens",row,"cacheRead");
                        copyCount(reported,"cache_read_input_tokens",row,"cacheRead");
                        copyCount(reported,"cache_creation_input_tokens",row,"cacheCreated");
                    }
                }
                SecureKeyStore.checked(keys.ledger.edit().putString(ledger, history.toString()));
                done = true;
            }
        }
        @Override public void close() {
            try { update(null); }
            catch (JSONException e) { throw new IllegalStateException("Не удалось обновить журнал расходов.",e); }
        }
    }

    static final class Summary {
        private int attempts, costed, estimated;
        private BigDecimal tokenEstimate = BigDecimal.ZERO;
        private BigDecimal billed = BigDecimal.ZERO;
        private void add(JSONObject row) {
            if (row.optBoolean("duplicate")) return;
            attempts++;
            BigDecimal usd = ModelCatalog.price(row.opt("billedUsd"));
            if (usd != null) { costed++; billed = billed.add(usd); }
            else {
                BigDecimal approx = ModelCatalog.price(row.opt("estimatedTokenUsd"));
                if (approx != null) {estimated++; tokenEstimate = tokenEstimate.add(approx);}
            }
        }
        String label() {
            if (attempts == 0) return "нет записей";
            if (costed == 0 && estimated > 0) return "оценка токенов " + tokenEstimate.stripTrailingZeros().toPlainString()
                    + " USD (" + estimated + " из " + attempts + " зап.)";
            if (costed == 0) return "неизвестно (" + attempts + " зап.)";
            return billed.stripTrailingZeros().toPlainString() + " USD" +
                    (attempts == costed ? " · по данным API" : " · учтено " + costed + " из " + attempts);
        }
    }

    static Summary taskUsage(SecureKeyStore keys, String task) {
        Summary result = new Summary();
        try {
            JSONArray rows = new JSONArray(keys.ledger.getString("task." + task, "[]"));
            for (int i = 0; i < rows.length(); i++) result.add(rows.getJSONObject(i));
        } catch (JSONException invalid) { throw new IllegalStateException("Журнал расходов недоступен.", invalid); }
        return result;
    }

    static Summary periodUsage(SecureKeyStore keys, String profileId, long since) {
        Summary result = new Summary();
        try {
            for (java.util.Map.Entry<String,?> entry : keys.ledger.getAll().entrySet()) {
                if (!entry.getKey().startsWith("task.")) continue;
                JSONArray rows = new JSONArray((String)entry.getValue());
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    if (row.optLong("time") >= since && row.optString("connection").equals(profileId)) result.add(row);
                }
            }
        } catch (JSONException invalid) { throw new IllegalStateException("Журнал расходов недоступен.",invalid); }
        return result;
    }

    // Only on application startup, before any runtime or probe can start a request.
    static synchronized void recoverInterrupted(SecureKeyStore keys) {
        android.content.SharedPreferences.Editor edit = keys.ledger.edit();
        boolean dirty = false;
        for (java.util.Map.Entry<String,?> entry : keys.ledger.getAll().entrySet()) {
            if (!entry.getKey().startsWith("task.")) continue;
            try {
                JSONArray rows = new JSONArray((String)entry.getValue());
                boolean changed = false;
                for (int i=0;i<rows.length();i++) {
                    JSONObject row = rows.getJSONObject(i);
                    if ("pending".equals(row.optString("state"))) {row.put("state","unknown"); changed=true;}
                }
                if (changed) {edit.putString(entry.getKey(),rows.toString()); dirty=true;}
            } catch (JSONException | ClassCastException invalid) {
                // Preserve the damaged task unchanged. reserve() refuses only this task until the ledger is restored.
            }
        }
        if (dirty) SecureKeyStore.checked(edit);
    }

    private static String safeId(JSONObject o, String k) {
        Object v = o.opt(k);
        return v instanceof String && ((String)v).length() <= 256 && !((String)v).chars().anyMatch(Character::isISOControl) ? (String)v : "";
    }
    private static void copyCount(JSONObject src, String k, JSONObject target, String dest) throws JSONException {
        if (src == null) return;
        BigDecimal v = ProviderUsage.amount(src.opt(k));
        if (v == null || v.signum() < 0) return;
        try {target.put(dest,v.longValueExact());} catch (ArithmeticException ignored) { }
    }
}
