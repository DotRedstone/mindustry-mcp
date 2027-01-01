package mcp;

import arc.util.serialization.JsonWriter;
import java.util.List;
import java.util.StringJoiner;

public final class JsonText {
    private JsonText() {}

    public static String quote(String text) {
        return text == null ? "null" : JsonWriter.OutputType.json.quoteValue(text);
    }

    public static String strArray(List<String> values) {
        StringJoiner result = new StringJoiner(",", "[", "]");
        for (String value : values) result.add(quote(value));
        return result.toString();
    }
}
