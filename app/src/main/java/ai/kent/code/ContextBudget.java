package ai.kent.code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import org.json.JSONArray;

/** A client estimate for request sizing, never a provider usage measurement. */
final class ContextBudget {
    private static final int CHECKPOINT_BYTES = 192 * 1024;
    final int maxOutput;
    final long inputLimit;
    final boolean clientDefault;

    ContextBudget(ModelCatalog.Entry entry, int configuredOutput, int fallbackWindow) throws IOException {
        boolean separate = entry != null && entry.input > 0;
        long combined = entry == null ? 0 : entry.context;
        if (entry != null && entry.runtimeContext > 0)
            combined = combined > 0 ? Math.min(combined, entry.runtimeContext) : entry.runtimeContext;
        clientDefault = !separate && combined <= 0;
        if (clientDefault) combined = fallbackWindow;
        maxOutput = (int) (entry != null && entry.output > 0
                ? Math.min(configuredOutput, entry.output) : configuredOutput);
        long limit = combined > 0 ? combined - maxOutput : Long.MAX_VALUE;
        if (separate) limit = Math.min(limit, entry.input);
        if (limit < 64) throw new IOException("Резерв ответа занимает всё рабочее окно. Уменьшите предел ответа в настройках.");
        inputLimit = limit;
    }

    interface Size { long estimate(JSONArray messages) throws Exception; }

    /** Prior groups may be retired. The most recent completed exchange must fit or the caller pauses. */
    JSONArray fit(JSONArray required, ArrayDeque<JSONArray> groups, Size size) throws Exception {
        while (true) {
            JSONArray messages = new JSONArray();
            for (int i = 0; i < required.length(); i++) messages.put(required.get(i));
            for (JSONArray group : groups)
                for (int i = 0; i < group.length(); i++) messages.put(group.get(i));
            if (size.estimate(messages) <= inputLimit) return messages;
            if (groups.size() <= 1) throw new IOException("Цель, схемы инструментов и последний обмен не помещаются "
                    + (clientDefault ? "в настроенное рабочее окно" : "в опубликованный предел модели")
                    + " с резервом на ответ. Сократите запрос или уменьшите резерв.");
            groups.removeFirst();
        }
    }

    // Count serialized UTF-8 bytes as token slots, including schema/argument escaping, plus framing overhead.
    // Conservative for byte-level BPE. Other tokenizers can still reject the provider-side request.
    static long estimate(String wireBody, int turns, int tools) {
        return wireBody.getBytes(StandardCharsets.UTF_8).length + 64L + 16L * (turns + tools);
    }

    /** Memory/disk guard independent of model-specific input constraints. Never split the newest group. */
    static boolean trimStorage(ArrayDeque<JSONArray> groups) {
        long bytes = 0;
        for (JSONArray group : groups) bytes += group.toString().getBytes(StandardCharsets.UTF_8).length;
        boolean trimmed = false;
        while (bytes > CHECKPOINT_BYTES && groups.size() > 1) {
            bytes -= groups.removeFirst().toString().getBytes(StandardCharsets.UTF_8).length;
            trimmed = true;
        }
        return trimmed;
    }
}
