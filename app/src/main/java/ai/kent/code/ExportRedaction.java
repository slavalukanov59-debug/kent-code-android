package ai.kent.code;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Scrub structured values before JSON escaping, including unlabelled values from older records. */
final class ExportRedaction {
    private final String[] credentials;

    ExportRedaction(String... knownValues) {
        credentials = Arrays.stream(knownValues).filter(v -> v != null && !v.isEmpty()).distinct()
                .sorted(Comparator.comparingInt(String::length).reversed()).toArray(String[]::new);
    }

    String text(String value) {
        for (String credential : credentials) value = value.replace(credential, "[секрет скрыт]");
        return SensitiveData.redact(value);
    }

    Object json(Object value) throws JSONException { return clean(value, false); }

    private Object clean(Object value, boolean redactNames) throws JSONException {
        if (value instanceof String) return text((String) value);
        if (value instanceof JSONArray) {
            JSONArray source = (JSONArray) value, result = new JSONArray();
            for (int i = 0; i < source.length(); i++) result.put(clean(source.get(i), false));
            return result;
        }
        if (value instanceof JSONObject) {
            JSONObject source = (JSONObject) value, result = new JSONObject();
            Iterator<String> fields = source.keys();
            while (fields.hasNext()) {
                String key = fields.next();
                result.put(redactNames ? text(key) : key,
                        clean(source.get(key), "errorCounts".equals(key) || "repeatedReads".equals(key)));
            }
            return result;
        }
        return value;
    }
}
