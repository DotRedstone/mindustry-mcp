package mcp;

import arc.util.serialization.JsonValue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.function.Function;

import mcp.core.JsonText;
import static mcp.core.JsonText.quote;

/** 启动时一次性生成工具清单和分派表。HTTP 线程只读清单，调用由游戏主线程执行。 */
final class ToolRegistry {
    private final String definitions;
    private final Map<String, Function<JsonValue, String>> handlers;

    private ToolRegistry(Builder builder) {
        definitions = builder.definitions.toString();
        handlers = Map.copyOf(builder.handlers);
    }

    String definitions() {
        return definitions;
    }

    String call(String name, JsonValue args) {
        var handler = handlers.get(name);
        return handler == null ? "{\"error\":\"unknown tool\"}" : handler.apply(args);
    }

    static final class Builder {
        private final StringJoiner definitions = new StringJoiner(",", "[", "]");
        private final Map<String, Function<JsonValue, String>> handlers = new HashMap<>();

        void add(String name, Function<JsonValue, String> handler, String description, String properties, String... required) {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("empty tool name");
            Objects.requireNonNull(handler, "missing handler for " + name);
            String definition = "{\"name\":" + quote(name) + ",\"description\":" + quote(description)
                + ",\"inputSchema\":{\"type\":\"object\",\"properties\":" + properties
                + (required.length == 0 ? "" : ",\"required\":" + JsonText.strArray(List.of(required))) + "}}";
            if (handlers.putIfAbsent(name, handler) != null) throw new IllegalArgumentException("duplicate tool: " + name);
            definitions.add(definition);
        }

        ToolRegistry build() {
            return new ToolRegistry(this);
        }
    }
}
