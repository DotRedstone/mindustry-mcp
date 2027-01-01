package mcp;

import arc.util.serialization.JsonReader;

/** 排序与参数转发由同一份注册记录决定。重复注册必须在启动阶段失败。 */
final class ToolRegistryTest {
    static void run() {
        var builder = new ToolRegistry.Builder();
        builder.add("second", args -> args.getString("key"), "read \"key\"", "{\"key\":{\"type\":\"string\"}}", "key");
        builder.add("first", args -> "ok", "constant", "{}");
        try {
            builder.add("second", args -> "replaced", "duplicate", "{}");
            throw new AssertionError("duplicate tool accepted");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().contains("second"), expected.getMessage());
        }

        var registry = builder.build();
        builder.add("later", args -> "late", "late registration", "{}");
        var reader = new JsonReader();
        var list = reader.parse(registry.definitions());
        check(list.size == 2 && list.get(0).getString("name").equals("second")
            && list.get(1).getString("name").equals("first"), registry.definitions());
        check(list.get(0).getString("description").equals("read \"key\"")
            && list.get(0).get("inputSchema").get("required").getString(0).equals("key")
            && !list.get(1).get("inputSchema").has("required"), registry.definitions());
        check(registry.call("second", reader.parse("{key:value}")).equals("value"), "dispatch");
        check(registry.call("first", null).equals("ok"), "no arguments");
        check(registry.call("later", null).equals("{\"error\":\"unknown tool\"}"), "snapshot");
        System.out.println("ToolRegistryTest OK");
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
