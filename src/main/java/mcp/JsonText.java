package mcp;

import arc.util.serialization.JsonWriter;
import java.util.List;
import java.util.StringJoiner;

final class JsonText {
    static String quote(String text) {
        return text == null ? "null" : JsonWriter.OutputType.json.quoteValue(text);
    }

    static String strArray(List<String> values) {
        StringJoiner result = new StringJoiner(",", "[", "]");
        for (String value : values) result.add(quote(value));
        return result.toString();
    }
}
