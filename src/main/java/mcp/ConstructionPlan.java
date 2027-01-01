package mcp;

import arc.util.serialization.JsonValue;
import arc.util.serialization.JsonWriter;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;

import java.util.ArrayList;
import java.util.List;

import static mcp.JsonText.quote;
import static mindustry.Vars.*;

/** 目标和实际入队对象分开保存，避免将原版更新或移除计划视为完工。 */
final class ConstructionPlan {
    private record Site(Tile tile, Block block, Building building, int id, Team team, int rotation) {
        Site(Tile t) {
            this(t, t.block(), t.build, t.build == null ? -1 : t.build.id, t.team(), direction(t));
        }

        boolean unchanged() {
            return tile.block() == block && tile.build == building && (building == null || building.id == id)
                && tile.team() == team && direction(tile) == rotation;
        }
    }

    final int index;
    final String json;
    final BuildPlan goal;
    final Tile tile;
    final Team team;
    private final List<Site> footprint = new ArrayList<>();
    BuildPlan queued;
    boolean verified;
    int retries;
    float progress;
    long missingSince = -1;

    ConstructionPlan(int index, JsonValue input) {
        this.index = index;
        if (!input.isObject()) throw new IllegalArgumentException("expected plan object");
        int x = integer(input.get("x")), y = integer(input.get("y"));
        tile = world.tile(x, y);
        if (tile == null) throw new IllegalArgumentException("outside map");
        String name = input.getString("block", "");
        Block block = content.blocks().find(b -> b.name.equalsIgnoreCase(name));
        if (block == null) throw new IllegalArgumentException("unknown block");
        if (input.has("rot")) integer(input.get("rot"));
        if (input.has("rotation")) integer(input.get("rotation"));
        int rotation = BuildSafety.rotation(input);
        if (rotation < 0) throw new IllegalArgumentException("invalid or conflicting rotation");
        if (input.has("bridge_to")) {
            JsonValue bridge = input.get("bridge_to");
            if (!bridge.isArray() || bridge.size != 2) throw new IllegalArgumentException("invalid bridge_to");
            integer(bridge.get(0));
            integer(bridge.get(1));
        }
        if (input.has("config_item") && !input.get("config_item").isString()) {
            throw new IllegalArgumentException("invalid config_item");
        }
        team = player.team();
        goal = new BuildPlan(x, y, rotation, block);
        json = input.toJson(JsonWriter.OutputType.json);
        tile.getLinkedTilesAs(block, t -> footprint.add(new Site(t)));
        verified = built();
    }

    static int integer(JsonValue value) {
        if (value == null || !value.isNumber() || value.asDouble() != value.asInt()) {
            throw new IllegalArgumentException("expected integer");
        }
        return value.asInt();
    }

    private static int direction(Tile t) {
        return t.build == null ? -1 : t.build.rotation;
    }

    private boolean aligned() {
        return tile.team() == team && tile.build != null && tile.build.tile == tile
            && (!goal.block.rotate || direction(tile) == goal.rotation);
    }

    boolean built() {
        return tile.block() == goal.block && aligned();
    }

    String conflict() {
        if (built()) return null;
        if (verified) return "previously verified building changed";
        if (tile.build instanceof ConstructBuild c) {
            if (!aligned() || c.current != goal.block || !c.wasConstructing || c.activeDeconstruct) {
                return "conflicting construction";
            }
            return null;
        }
        // 起初允许升级或旋转的旧建筑也可能被换成另一个可替换建筑。
        for (Site site : footprint) {
            if (!site.unchanged()) return tile.block() == goal.block ? "wrong team, anchor or rotation" : "site changed";
        }
        return null;
    }

    String describe(boolean inQueue) {
        return "{\"index\":" + index + ",\"x\":" + goal.x + ",\"y\":" + goal.y
            + ",\"block\":" + quote(goal.block.name) + ",\"rotation\":" + goal.rotation
            + ",\"actual_block\":" + quote(tile.block().name) + ",\"actual_rotation\":" + direction(tile)
            + ",\"actual_team\":" + quote(tile.team().name) + ",\"built\":" + built()
            + ",\"queued\":" + inQueue + ",\"stuck\":" + (inQueue && queued.stuck)
            + ",\"retries\":" + retries + ",\"conflict\":" + quote(conflict()) + "}";
    }
}
