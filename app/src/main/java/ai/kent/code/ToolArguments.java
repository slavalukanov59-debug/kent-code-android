package ai.kent.code;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/** Checks the actual schema exposed in this turn, including nested file changes and argv arrays. */
final class ToolArguments {
    private final Map<String, JSONObject> schemas = new HashMap<>();

    ToolArguments(JSONArray tools) throws JSONException {
        for (int i = 0; i < tools.length(); i++) {
            JSONObject function = tools.getJSONObject(i).getJSONObject("function");
            schemas.put(function.getString("name"), function.getJSONObject("parameters"));
        }
    }

    boolean accepts(String name, JSONObject args) throws JSONException {
        JSONObject schema = schemas.get(name);
        return schema != null && matches(args, schema);
    }

    private static boolean matches(Object value, JSONObject s) throws JSONException {
        JSONArray choices = s.optJSONArray("enum");
        if (choices != null) {
            boolean found = false;
            for (int i = 0; i < choices.length(); i++) if (choices.get(i).equals(value)) { found = true; break; }
            if (!found) return false;
        }
        switch (s.getString("type")) {
            case "string": return value instanceof String;
            case "integer":
                if (!(value instanceof Number)) return false;
                try { new java.math.BigDecimal(value.toString()).longValueExact(); return true; }
                catch (ArithmeticException | NumberFormatException bad) { return false; }
            case "boolean": return value instanceof Boolean;
            case "array":
                if (!(value instanceof JSONArray)) return false;
                JSONObject itemSpec = s.optJSONObject("items");
                JSONArray array = (JSONArray) value;
                if (itemSpec == null) return false;
                for (int i = 0; i < array.length(); i++) if (!matches(array.get(i), itemSpec)) return false;
                return true;
            case "object":
                if (!(value instanceof JSONObject)) return false;
                JSONObject object = (JSONObject) value;
                JSONObject props = s.optJSONObject("properties");
                JSONArray required = s.optJSONArray("required");
                for (int i = 0; required != null && i < required.length(); i++)
                    if (object.isNull(required.getString(i))) return false;
                for (Iterator<String> it = object.keys(); it.hasNext();) {
                    String key = it.next();
                    JSONObject property = props == null ? null : props.optJSONObject(key);
                    if (property == null ? !s.optBoolean("additionalProperties", true) : !matches(object.get(key), property))
                        return false;
                }
                return true;
            default: return false;
        }
    }
}
