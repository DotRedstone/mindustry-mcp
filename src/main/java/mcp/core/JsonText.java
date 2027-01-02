package mcp.core;

import arc.util.serialization.JsonWriter;
import java.util.List;
import java.util.StringJoiner;

/** [JSON] 字符串转义与数组拼接工具。 */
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
