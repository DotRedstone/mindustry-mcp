package mcp.logistics;

import mindustry.type.Item;
import java.util.*;

import static mcp.logistics.FlowLayout.Cell;
import static mcp.core.JsonText.quote;

/** 各类结果分别截断，避免长路径挤掉诊断和端点。 */
final class FlowReport {
    private final int limit;
    private final Map<String, Set<String>> rows = new LinkedHashMap<>();
    boolean truncated;

    FlowReport(int limit) {
        this.limit = limit;
        for (String name : List.of("nodes", "edges", "sources", "exits", "issues")) rows.put(name, new LinkedHashSet<>());
    }

    private void add(String section, String row) {
        Set<String> values = rows.get(section);
        if (values.size() < limit) values.add(row);
        else if (!values.contains(row)) truncated = true;
    }

    static String pos(Cell c) {
        return "[" + c.x() + "," + c.y() + "]";
    }

    private static String location(Cell c) {
        return "\"x\":" + c.x() + ",\"y\":" + c.y() + ",\"block\":" + quote(c.block().name)
            + ",\"planned\":" + (c.live() == null);
    }

    private static String evidence(String type, String confidence, Item item) {
        return "\"type\":" + quote(type) + ",\"confidence\":" + quote(confidence)
            + ",\"item\":" + quote(item == null ? null : item.name);
    }

    void node(Cell c, int in, Item item) {
        add("nodes", "{" + location(c) + ",\"in\":" + in + ",\"item\":" + quote(item == null ? null : item.name) + "}");
    }

    void edge(Cell from, Cell to, int in, int dir, Item item, String type, String confidence) {
        add("edges", "{\"from\":" + pos(from) + ",\"to\":" + pos(to) + ",\"in\":" + in + ",\"dir\":" + dir
            + "," + evidence(type, confidence, item) + "}");
    }

    void event(String section, Cell c, String type, String confidence, Item item, String detail) {
        add(section, "{" + location(c) + "," + evidence(type, confidence, item) + detail + "}");
    }

    String json(int visited, boolean trace, boolean preview) {
        StringBuilder result = new StringBuilder("{\"ok\":true,\"mode\":").append(quote(trace ? "trace" : "area"))
            .append(",\"preview\":").append(preview).append(",\"visited\":").append(visited)
            .append(",\"truncated\":").append(truncated);
        rows.forEach((key, values) -> result.append(",\"").append(key).append("\":[").append(String.join(",", values)).append(']'));
        return result.append('}').toString();
    }
}
