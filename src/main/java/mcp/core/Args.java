package mcp.core;

import arc.util.serialization.JsonValue;
import mindustry.world.Tile;

import java.util.HashSet;
import java.util.Set;

import static mindustry.Vars.world;

/** [Validation] 统一解析与校验 MCP 工具入参，拒绝隐式类型转换和重复键。 */
public final class Args {
    private Args() {}

    // JsonValue.getInt 会把布尔值、小数、数字字符串转换成整数，并截断过大的 long。
    public static boolean isInt(JsonValue value) {
        return value != null && value.isLong() && value.asLong() == value.asInt();
    }

    public static JsonValue requireObject(JsonValue args) {
        if (args == null || !args.isObject()) throw new IllegalArgumentException("expected arguments");
        return args;
    }

    public static void checkFields(JsonValue args, Set<String> allowed) {
        requireObject(args);
        Set<String> seen = new HashSet<>();
        for (JsonValue field : args) {
            if (field.name == null || !allowed.contains(field.name) || !seen.add(field.name)) {
                throw new IllegalArgumentException("unexpected or duplicate field");
            }
        }
    }

    public static int reqInt(JsonValue args, String key) {
        requireObject(args);
        JsonValue value = args.get(key);
        if (!isInt(value)) throw new IllegalArgumentException("expected integer " + key);
        return value.asInt();
    }

    public static int optInt(JsonValue args, String key, int fallback) {
        if (args == null || !args.has(key)) return fallback;
        JsonValue value = args.get(key);
        if (!isInt(value)) throw new IllegalArgumentException("expected integer " + key);
        return value.asInt();
    }

    public static int optInt(JsonValue args, String key, int fallback, int min, int max) {
        int value = optInt(args, key, fallback);
        if (value < min || value > max) {
            throw new IllegalArgumentException(key + " must be " + min + ".." + max);
        }
        return value;
    }

    public static boolean optBool(JsonValue args, String key, boolean fallback) {
        if (args == null || !args.has(key)) return fallback;
        JsonValue value = args.get(key);
        if (!value.isBoolean()) throw new IllegalArgumentException("expected boolean " + key);
        return value.asBoolean();
    }

    public static String reqString(JsonValue args, String key) {
        requireObject(args);
        JsonValue value = args.get(key);
        if (value == null || !value.isString()) throw new IllegalArgumentException("expected string " + key);
        return value.asString();
    }

    public static String optString(JsonValue args, String key, String fallback) {
        if (args == null || !args.has(key)) return fallback;
        JsonValue value = args.get(key);
        if (!value.isString()) throw new IllegalArgumentException("expected string " + key);
        return value.asString();
    }

    public static Tile reqTile(JsonValue x, JsonValue y) {
        if (!isInt(x) || !isInt(y) || world == null || world.tile(x.asInt(), y.asInt()) == null) {
            throw new IllegalArgumentException("expected integer coordinates inside map");
        }
        return world.tile(x.asInt(), y.asInt());
    }

    public static Tile optTilePair(JsonValue args, String prefix) {
        requireObject(args);
        JsonValue x = args.get(prefix + "x");
        JsonValue y = args.get(prefix + "y");
        if (x == null && y == null) return null;
        if (!isInt(x) || !isInt(y) || world == null || world.tile(x.asInt(), y.asInt()) == null) {
            throw new IllegalArgumentException("invalid " + prefix + " coordinates");
        }
        return world.tile(x.asInt(), y.asInt());
    }
}
