package mcp.construction;

import arc.math.geom.Point2;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.Args;
import mcp.core.Plans;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.type.Item;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.defense.turrets.BaseTurret;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.distribution.ItemBridge.ItemBridgeBuild;
import mindustry.world.blocks.logic.LogicBlock;
import mindustry.world.blocks.logic.LogicBlock.LogicBuild;
import mindustry.world.blocks.units.UnitFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static mindustry.Vars.*;

/** 目标和实际入队对象分开保存，避免将原版更新或移除计划视为完工。 */
final class ConstructionPlan {
    private record Site(Tile tile, Block block, Building building, int id, Team team, int rotation) {
        Site(Tile t) {
            this(t, t.block(), t.build, t.build == null ? -1 : t.build.id, t.team(), direction(t));
        }

        boolean unchanged() {
            return tile.block() == block && tile.build == building && (building == null || building.id == id)
                && tile.team() == team && (block instanceof BaseTurret || direction(tile) == rotation);
        }
    }

    final int index;
    final BuildPlan goal;
    final Tile tile;
    final Team team;
    final Tile receiver;
    private final List<Site> footprint = new ArrayList<>();
    private Site unfinished;
    BuildPlan queued;
    boolean verified;
    int retries;
    float progress;
    long missingSince = -1;
    long configSince = -1;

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
        int rotation = Plans.rotation(input);
        if (rotation < 0) throw new IllegalArgumentException("invalid or conflicting rotation");
        if (input.has("dry_run")) throw new IllegalArgumentException("dry_run belongs at the top level");
        team = player.team();
        goal = new BuildPlan(x, y, rotation, block);
        String error = BuildConfig.apply(goal, input);
        if (error != null) throw new IllegalArgumentException(error);
        receiver = goal.config instanceof Point2 offset ? world.tile(x + offset.x, y + offset.y) : null;
        tile.getLinkedTilesAs(block, t -> footprint.add(new Site(t)));
        verified = built();
    }

    ConstructionPlan(int index, BuildPlan input) {
        this.index = index;
        if (input == null || input.block == null) throw new IllegalArgumentException("expected plan object");
        tile = world.tile(input.x, input.y);
        if (tile == null) throw new IllegalArgumentException("outside map");
        if (input.rotation < 0 || input.rotation > 3) throw new IllegalArgumentException("invalid or conflicting rotation");
        team = player.team();
        goal = new BuildPlan(input.x, input.y, input.rotation, input.block);
        goal.config = input.config;
        receiver = goal.config instanceof Point2 offset ? world.tile(input.x + offset.x, input.y + offset.y) : null;
        tile.getLinkedTilesAs(goal.block, t -> footprint.add(new Site(t)));
        verified = built();
    }

    Jval toPlanJval() {
        return Plans.toJval(goal);
    }

    static int integer(JsonValue value) {
        if (!Args.isInt(value)) {
            throw new IllegalArgumentException("expected integer");
        }
        return value.asInt();
    }

    private static int direction(Tile t) {
        return t.build == null ? -1 : t.build.rotation;
    }

    private boolean aligned() {
        return tile.team() == team && tile.build != null && tile.build.tile == tile
            && (!goal.block.rotate || goal.block instanceof BaseTurret || direction(tile) == goal.rotation);
    }

    boolean placed() {
        return tile.block() == goal.block && aligned();
    }

    boolean receiverReady() {
        return receiver == null || (receiver.block() == goal.block && receiver.team() == team
            && receiver.build instanceof ItemBridgeBuild target && target.link != tile.pos());
    }

    // 配置只读。桥的建造参数为相对偏移，落成后的 link 为绝对格坐标。
    private String configurationIssue() {
        if (goal.config instanceof Item item && tile.build.config() != item) return "config_item mismatch";
        if (goal.config instanceof Integer idx && goal.block instanceof UnitFactory
            && !Integer.valueOf(idx).equals(tile.build.config())) return "config_unit mismatch";
        if (goal.config instanceof byte[] expected && goal.block instanceof LogicBlock) {
            if (!(tile.build instanceof LogicBuild lb) || !Arrays.equals(expected, lb.config())) {
                return "config_logic mismatch";
            }
        }
        if (receiver != null) {
            if (!(tile.build instanceof ItemBridgeBuild bridge) || bridge.link != receiver.pos()) return "bridge_to mismatch";
            if (!receiverReady() || !((ItemBridge)goal.block).linkValid(tile, receiver)) return "invalid bridge_to receiver";
        }
        return null;
    }

    boolean built() {
        return placed() && configurationIssue() == null;
    }

    // 已验收目标和已观察到的施工现场不能因换机退回到空地重建。
    void checkpoint() {
        if (built()) verified = true;
        else if (unfinished == null && tile.build instanceof ConstructBuild && conflict() == null) {
            unfinished = new Site(tile);
        }
    }

    String conflict() {
        if (placed()) return configurationIssue();
        if (configSince != -1) return "building changed during configuration sync";
        if (verified) return "previously verified building changed";
        if (unfinished != null && !unfinished.unchanged()) return "construction site changed";
        if (tile.build instanceof ConstructBuild c) {
            if (!aligned() || c.current != goal.block || !c.wasConstructing || c.activeDeconstruct
                || c.lastConfig != null && !configEquals(c.lastConfig, goal.config)) {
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
        return Plans.toJson(describeJval(inQueue));
    }

    Jval describeJval(boolean inQueue) {
        Jval out = Jval.newObject()
            .put("index", index).put("x", goal.x).put("y", goal.y)
            .put("block", goal.block.name).put("rotation", goal.rotation)
            .put("actual_block", tile.block().name).put("actual_rotation", direction(tile))
            .put("actual_team", tile.team().name).put("built", built());
        if (goal.config instanceof Item item) {
            Item actual = placed() && tile.build.config() instanceof Item value ? value : null;
            out.put("config_item", item.name);
            Plans.putNullable(out, "actual_config_item", actual == null ? null : actual.name);
        } else if (goal.config instanceof Integer idx && goal.block instanceof UnitFactory uf
            && idx >= 0 && idx < uf.plans.size) {
            out.put("config_unit", uf.plans.get(idx).unit.name);
            String actualUnit = null;
            if (placed() && tile.build.config() instanceof Integer aIdx && aIdx >= 0 && aIdx < uf.plans.size) {
                actualUnit = uf.plans.get(aIdx).unit.name;
            }
            Plans.putNullable(out, "actual_config_unit", actualUnit);
        } else if (goal.config instanceof byte[] expected && goal.block instanceof LogicBlock) {
            out.put("config_logic_bytes", expected.length);
        } else if (receiver != null) {
            int link = placed() && tile.build instanceof ItemBridgeBuild bridge ? bridge.link : -1;
            out.put("bridge_to", Jval.newArray().add(receiver.x).add(receiver.y));
            if (link == -1) out.put("actual_bridge_to", Jval.NULL);
            else out.put("actual_bridge_to", Jval.newArray().add(Point2.x(link)).add(Point2.y(link)));
        }
        out.put("queued", inQueue).put("stuck", inQueue && queued.stuck).put("retries", retries);
        return Plans.putNullable(out, "conflict", conflict());
    }

    private static boolean configEquals(Object a, Object b) {
        if (a instanceof byte[] ba && b instanceof byte[] bb) return Arrays.equals(ba, bb);
        return Objects.equals(a, b);
    }
}
