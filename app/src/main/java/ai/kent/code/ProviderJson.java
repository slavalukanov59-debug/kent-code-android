package ai.kent.code;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.util.HashSet;
import org.json.JSONObject;

/** Android's org.json accepts non-JSON inputs. Check syntax, duplicate names and nesting first. */
final class ProviderJson {
    static JSONObject object(String input) throws Exception {
        try (JsonReader reader = new JsonReader(new StringReader(input))) {
            reader.setStrictness(Strictness.STRICT);
            if (reader.peek() != JsonToken.BEGIN_OBJECT) throw ProviderWire.incomplete();
            value(reader, 0);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw ProviderWire.incomplete();
        } catch (IOException | IllegalStateException e) {
            // Gson diagnostics include JSON paths, which can contain provider-controlled data.
            throw ProviderWire.incomplete();
        }
        return new JSONObject(input);
    }

    private static void value(JsonReader reader, int depth) throws IOException {
        if (depth > 64) throw ProviderWire.incomplete();
        switch (reader.peek()) {
            case BEGIN_OBJECT:
                reader.beginObject();
                HashSet<String> keys = new HashSet<>();
                while (reader.hasNext()) {
                    if (!keys.add(reader.nextName())) throw ProviderWire.incomplete();
                    value(reader, depth + 1);
                }
                reader.endObject();
                break;
            case BEGIN_ARRAY:
                reader.beginArray();
                while (reader.hasNext()) value(reader, depth + 1);
                reader.endArray();
                break;
            case STRING: case NUMBER: case NULL: case BOOLEAN: reader.skipValue(); break;
            default: throw ProviderWire.incomplete();
        }
    }
}
