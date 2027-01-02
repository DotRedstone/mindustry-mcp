package mcp.construction;

import arc.struct.Seq;
import arc.util.serialization.JsonValue;
import arc.util.serialization.Jval;
import mcp.core.Args;
import mcp.core.GameGuards;
import mindustry.content.Blocks;
import mindustry.type.Item;
import mindustry.type.UnitType;
import mindustry.world.Block;
import mindustry.world.blocks.logic.LogicBlock;

import java.util.*;

import static mindustry.Vars.*;

/** [Logic] 受控预制 mlog 处理器模板编译器。仅支持仿真验证过的参数化模板，禁止自由脚本。 */
public final class LogicTemplateConfig {
    private LogicTemplateConfig() {}

    public static final Set<String> SUPPLY_UNITS = Set.of("flare", "zenith", "poly", "mega", "mono");
    private static final Set<String> AIR_SUPPLY_FIELDS = Set.of("template", "unit", "item", "target_x", "target_y", "flag");
    private static final Set<String> RETREAT_REPAIR_FIELDS = Set.of(
        "template", "unit", "retreat_pct", "resume_pct", "repair_x", "repair_y", "flag"
    );

    public record Compiled(
        String template,
        String processor,
        int flag,
        String unit,
        String item,
        Integer targetX,
        Integer targetY,
        Integer retreatPct,
        Integer resumePct,
        Integer repairX,
        Integer repairY,
        int instructionCount,
        byte[] configBytes,
        Jval descriptor
    ) {}

    public static boolean isAllowedProcessor(Block block) {
        return block == Blocks.microProcessor || block == Blocks.logicProcessor;
    }

    public static Jval catalogJval() {
        Jval arr = Jval.newArray();
        arr.add(Jval.newObject()
            .put("template", "air_supply")
            .put("description", "Claim one free flying carrier with isolated @flag, haul item from core to target tile, clear wrong cargo, and release flag if target is lost.")
            .put("required", Jval.newArray().add("item").add("target_x").add("target_y"))
            .put("optional", Jval.newArray().add("unit").add("flag"))
            .put("default_unit", "flare"));
        arr.add(Jval.newObject()
            .put("template", "retreat_repair")
            .put("description", "Bind damaged free units below retreat_pct with isolated @flag, route to repair-point until resume_pct, then clear flag back to CommandAI.")
            .put("required", Jval.newArray().add("unit"))
            .put("optional", Jval.newArray().add("retreat_pct").add("resume_pct").add("repair_x").add("repair_y").add("flag"))
            .put("default_retreat_pct", 40)
            .put("default_resume_pct", 90));
        return arr;
    }

    public static Compiled compile(JsonValue spec, Block processor, int procX, int procY) {
        return compile(spec, processor, procX, procY, Set.of());
    }

    public static Compiled compile(JsonValue spec, Block processor, int procX, int procY, Set<String> ignoredFields) {
        if (!GameGuards.inGame()) throw new IllegalArgumentException("not in game");
        if (!isAllowedProcessor(processor)) {
            throw new IllegalArgumentException("config_logic requires micro-processor or logic-processor");
        }
        Args.requireObject(spec);
        if (spec.has("code")) throw new IllegalArgumentException("free-form mlog code is forbidden; use template");
        String template = Args.reqString(spec, "template").trim().toLowerCase(Locale.ROOT);
        Set<String> ignored = ignoredFields == null ? Set.of() : ignoredFields;
        return switch (template) {
            case "air_supply" -> compileAirSupply(spec, processor, procX, procY, ignored);
            case "retreat_repair" -> compileRetreatRepair(spec, processor, procX, procY, ignored);
            default -> throw new IllegalArgumentException("unknown logic template: " + template);
        };
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        if (b.isEmpty()) return a;
        Set<String> merged = new HashSet<>(a);
        merged.addAll(b);
        return merged;
    }

    private static Compiled compileAirSupply(JsonValue spec, Block processor, int procX, int procY, Set<String> ignoredFields) {
        Args.checkFields(spec, union(AIR_SUPPLY_FIELDS, ignoredFields));
        String unitName = Args.optString(spec, "unit", "flare").trim().toLowerCase(Locale.ROOT);
        if (!SUPPLY_UNITS.contains(unitName)) {
            throw new IllegalArgumentException("unsupported air_supply unit: " + unitName);
        }
        UnitType unitType = findAllowedUnit(unitName);
        if (!unitType.flying || unitType.itemCapacity <= 0) {
            throw new IllegalArgumentException("unit cannot fly with cargo: " + unitType.name);
        }
        String itemName = Args.reqString(spec, "item").trim();
        Item item = content.items().find(i -> i.name.equalsIgnoreCase(itemName));
        if (item == null) throw new IllegalArgumentException("unknown item: " + itemName);
        if (!item.unlockedNow() || !item.isOnPlanet(state.getPlanet()) || item.isHidden()) {
            throw new IllegalArgumentException("item unavailable: " + item.name);
        }
        int tx = Args.reqInt(spec, "target_x");
        int ty = Args.reqInt(spec, "target_y");
        if (world.tile(tx, ty) == null) throw new IllegalArgumentException("target coordinates out of bounds");
        int defaultFlag = 10000 + Math.abs(procX) * 256 + Math.abs(procY);
        int flag = Args.optInt(spec, "flag", defaultFlag, 1, 99_999_999);

        String src = """
            set tx %d
            set ty %d
            set myFlag %d
            loop:
            ubind @%s
            jump loop equal @unit null
            sensor ctrl @unit @controlled
            jump loop equal ctrl @ctrlPlayer
            sensor uflag @unit @flag
            jump owned equal uflag myFlag
            jump loop notEqual uflag 0
            jump claim equal cur null
            sensor cdead cur @dead
            jump claim notEqual cdead 0
            sensor cflag cur @flag
            jump loop equal cflag myFlag
            claim:
            ucontrol flag myFlag 0 0 0 0
            set cur @unit
            owned:
            set cur @unit
            sensor items @unit @totalItems
            sensor first @unit @firstItem
            jump deliver greaterThan items 0
            ulocate building core false @copper cx cy cfound core
            jump loop equal cfound 0
            ucontrol approach cx cy 5 0 0
            ucontrol within cx cy 6 nearCore 0
            jump loop equal nearCore 0
            sensor cap @unit @itemCapacity
            ucontrol itemTake core @%s cap 0 0
            jump loop always 0 0
            deliver:
            jump goTarget equal first @%s
            ulocate building core false @copper cx cy cfound core
            jump loop equal cfound 0
            ucontrol approach cx cy 5 0 0
            ucontrol within cx cy 6 nearCore 0
            jump loop equal nearCore 0
            ucontrol itemDrop core 999 0 0 0
            jump loop always 0 0
            goTarget:
            ucontrol approach tx ty 4 0 0
            ucontrol within tx ty 6 nearTgt 0
            jump loop equal nearTgt 0
            ucontrol getBlock tx ty btype bldg 0
            jump release equal bldg null
            sensor bteam bldg @team
            sensor myTeam @this @team
            jump release notEqual bteam myTeam
            ucontrol itemDrop bldg 999 0 0 0
            jump loop always 0 0
            release:
            ucontrol flag 0 0 0 0 0
            ucontrol unbind 0 0 0 0 0
            set cur null
            wait 20
            jump loop always 0 0
            """.formatted(tx, ty, flag, unitType.name, item.name, item.name);

        Assembled assembled = assembleLabels(src);
        byte[] bytes = LogicBlock.compress(assembled.code, new Seq<>());
        Jval descriptor = Jval.newObject()
            .put("template", "air_supply")
            .put("unit", unitType.name)
            .put("item", item.name)
            .put("target_x", tx)
            .put("target_y", ty)
            .put("flag", flag);
        return new Compiled(
            "air_supply", processor.name, flag, unitType.name, item.name,
            tx, ty, null, null, null, null, assembled.count, bytes, descriptor
        );
    }

    private static Compiled compileRetreatRepair(JsonValue spec, Block processor, int procX, int procY, Set<String> ignoredFields) {
        Args.checkFields(spec, union(RETREAT_REPAIR_FIELDS, ignoredFields));
        String unitName = Args.reqString(spec, "unit").trim().toLowerCase(Locale.ROOT);
        UnitType unitType = findAllowedUnit(unitName);
        int retreatPct = Args.optInt(spec, "retreat_pct", 40, 10, 80);
        int resumePct = Args.optInt(spec, "resume_pct", 90, 20, 100);
        if (resumePct < retreatPct + 10) {
            throw new IllegalArgumentException("resume_pct must be at least retreat_pct + 10");
        }
        boolean hasRx = spec.has("repair_x");
        boolean hasRy = spec.has("repair_y");
        if (hasRx != hasRy) throw new IllegalArgumentException("supply both repair_x and repair_y");
        Integer rx = null, ry = null;
        String locateBlock;
        if (hasRx) {
            rx = Args.reqInt(spec, "repair_x");
            ry = Args.reqInt(spec, "repair_y");
            if (world.tile(rx, ry) == null) throw new IllegalArgumentException("repair coordinates out of bounds");
            locateBlock = "set rx " + rx + "\nset ry " + ry + "\nset rfound 1";
        } else {
            locateBlock = "ulocate building repair false @copper rx ry rfound _";
        }
        int defaultFlag = 20000 + Math.abs(procX) * 256 + Math.abs(procY);
        int flag = Args.optInt(spec, "flag", defaultFlag, 1, 99_999_999);

        String src = """
            set lowPct %d
            set highPct %d
            set myFlag %d
            loop:
            ubind @%s
            jump loop equal @unit null
            sensor ctrl @unit @controlled
            jump loop equal ctrl @ctrlPlayer
            sensor uflag @unit @flag
            sensor hp @unit @health
            sensor maxHp @unit @maxHealth
            op div ratio hp maxHp
            op mul pct ratio 100
            jump healing equal uflag myFlag
            jump loop notEqual uflag 0
            jump loop greaterThanEq pct lowPct
            %s
            jump loop equal rfound 0
            ucontrol flag myFlag 0 0 0 0
            ucontrol approach rx ry 4 0 0
            jump loop always 0 0
            healing:
            jump release greaterThanEq pct highPct
            %s
            jump releaseCool equal rfound 0
            ucontrol approach rx ry 4 0 0
            ucontrol within rx ry 6 nearRep 0
            jump loop equal nearRep 0
            ucontrol getBlock rx ry btype rbldg 0
            jump releaseCool equal rbldg null
            sensor rteam rbldg @team
            sensor myTeam @this @team
            jump releaseCool notEqual rteam myTeam
            sensor ren rbldg @enabled
            jump releaseCool equal ren 0
            sensor pIn rbldg @powerNetIn
            sensor pSt rbldg @powerNetStored
            sensor eff rbldg @efficiency
            op add pSum pIn pSt
            op add pSum pSum eff
            jump releaseCool lessThanEq pSum 0
            jump loop always 0 0
            release:
            ucontrol flag 0 0 0 0 0
            ucontrol unbind 0 0 0 0 0
            jump loop always 0 0
            releaseCool:
            ucontrol flag 0 0 0 0 0
            ucontrol unbind 0 0 0 0 0
            wait 20
            jump loop always 0 0
            """.formatted(retreatPct, resumePct, flag, unitType.name, locateBlock, locateBlock);

        Assembled assembled = assembleLabels(src);
        byte[] bytes = LogicBlock.compress(assembled.code, new Seq<>());
        Jval descriptor = Jval.newObject()
            .put("template", "retreat_repair")
            .put("unit", unitType.name)
            .put("retreat_pct", retreatPct)
            .put("resume_pct", resumePct)
            .put("flag", flag);
        if (rx != null) descriptor.put("repair_x", rx).put("repair_y", ry);
        return new Compiled(
            "retreat_repair", processor.name, flag, unitType.name, null,
            null, null, retreatPct, resumePct, rx, ry, assembled.count, bytes, descriptor
        );
    }

    private static UnitType findAllowedUnit(String name) {
        UnitType type = content.units().find(u -> u.name.equalsIgnoreCase(name));
        if (type == null) throw new IllegalArgumentException("unknown unit type: " + name);
        if (!type.logicControllable) throw new IllegalArgumentException("unit is not logic-controllable: " + type.name);
        if (state.rules.isBanned(type)) throw new IllegalArgumentException("unit is banned: " + type.name);
        return type;
    }

    private record Assembled(String code, int count) {}

    private static Assembled assembleLabels(String src) {
        List<String> lines = new ArrayList<>();
        Map<String, Integer> labels = new HashMap<>();
        for (String raw : src.split("\n")) {
            String t = raw.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.endsWith(":")) {
                labels.put(t.substring(0, t.length() - 1).trim(), lines.size());
            } else {
                lines.add(t);
            }
        }
        StringBuilder out = new StringBuilder();
        for (String line : lines) {
            if (line.startsWith("jump ")) {
                String[] parts = line.split("\\s+");
                Integer idx = labels.get(parts[1]);
                if (idx == null) throw new IllegalStateException("unresolved logic label: " + parts[1]);
                parts[1] = String.valueOf(idx);
                out.append(String.join(" ", parts)).append('\n');
            } else {
                out.append(line).append('\n');
            }
        }
        return new Assembled(out.toString(), lines.size());
    }
}
