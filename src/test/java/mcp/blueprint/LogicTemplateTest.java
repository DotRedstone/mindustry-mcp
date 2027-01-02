package mcp.blueprint;

import arc.util.Time;
import arc.util.serialization.JsonReader;
import arc.util.serialization.Jval;
import mcp.construction.BlockConfigTools;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mindustry.ai.types.CommandAI;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.Planets;
import mindustry.content.UnitTypes;
import mindustry.core.GameState;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;
import mindustry.world.blocks.logic.LogicBlock.LogicBuild;

import static mindustry.Vars.*;

/** [Test] 校验受控预制 mlog 处理器模板（禁自由代码、施工配置链与 60 FPS 无头仿真）。 */
public final class LogicTemplateTest {
    private static final JsonReader JSON = new JsonReader();

    private LogicTemplateTest() {}

    public static void run() {
        var oldPlanet = state.rules.planet;
        boolean oldInf = state.rules.infiniteResources;
        try {
            state.rules.planet = Planets.serpulo;
            state.rules.infiniteResources = false;
            testRejectFreeformAndInvalid();
            testEndToEndValidationAndConfigure();
            testAirSupplySimulation();
            testRetreatRepairSimulation();
            testRetreatRepairUnpoweredOrDestroyed();
        } finally {
            ConstructionTask.reset();
            Groups.unit.clear();
            state.rules.planet = oldPlanet;
            state.rules.infiniteResources = oldInf;
        }
        System.out.println("LogicTemplateTest OK");
    }

    private static void setupMap() {
        if (!player.dead()) player.unit().remove();
        Groups.unit.clear();
        player.team().cores().clear();
        world.loadGenerator(48, 48, tiles -> {
            tiles.fill();
            for (var t : tiles) t.setFloor(Blocks.stone.asFloor());
        });
        state.set(GameState.State.playing);
        state.rules.infiniteResources = false;
        state.rules.fog = false;
        state.rules.limitMapArea = false;
        state.rules.unitCap = 100;
        world.tile(4, 4).setBlock(Blocks.coreShard, player.team(), 0);
        for (var item : content.items()) player.bestCore().items.set(item, 2000);
        player.unit(UnitTypes.alpha.create(player.team()));
        player.unit().add();
    }

    private static void step(int ticks) {
        state.teams.updateTeamStats();
        Time.delta = 1f;
        for (int t = 0; t < ticks; t++) {
            Time.time += 1f;
            state.tick += 1;
            Groups.powerGraph.update();
            Groups.build.update();
            Groups.unit.update();
        }
    }

    private static Jval bp(String json) {
        return Jval.read(BlueprintTools.handle(JSON.parse(json)));
    }

    private static void testRejectFreeformAndInvalid() {
        setupMap();
        Jval list = bp("{\"action\":\"list\"}");
        check(list.get("logic_templates").asArray().size == 2, "expected 2 logic templates: " + list);

        check(!bp("{\"action\":\"logic_template\",\"template\":\"air_supply\",\"x\":10,\"y\":10,\"item\":\"graphite\",\"target_x\":20,\"target_y\":20,\"code\":\"end\"}")
            .getBool("ok", false), "free-form code field must be rejected");
        check(!bp("{\"action\":\"logic_template\",\"template\":\"unknown\",\"x\":10,\"y\":10}")
            .getBool("ok", false), "unknown template must fail");
        check(!bp("{\"action\":\"logic_template\",\"template\":\"air_supply\",\"processor\":\"world-processor\",\"x\":10,\"y\":10,\"item\":\"graphite\",\"target_x\":20,\"target_y\":20}")
            .getBool("ok", false), "world-processor must be rejected");
        check(!bp("{\"action\":\"logic_template\",\"template\":\"air_supply\",\"x\":10,\"y\":10,\"unit\":\"dagger\",\"item\":\"graphite\",\"target_x\":20,\"target_y\":20}")
            .getBool("ok", false), "ground unit for air_supply must fail");
        check(!bp("{\"action\":\"logic_template\",\"template\":\"air_supply\",\"x\":10,\"y\":10,\"unit\":\"horizon\",\"item\":\"graphite\",\"target_x\":20,\"target_y\":20}")
            .getBool("ok", false), "zero-cargo horizon for air_supply must fail");
        check(!bp("{\"action\":\"logic_template\",\"template\":\"retreat_repair\",\"x\":10,\"y\":10,\"unit\":\"flare\",\"retreat_pct\":60,\"resume_pct\":50}")
            .getBool("ok", false), "resume_pct <= retreat_pct must fail");
        check(!bp("{\"action\":\"logic_template\",\"template\":\"air_supply\",\"x\":10,\"y\":10,\"item\":\"graphite\",\"target_x\":20,\"target_y\":20,\"retreat_pct\":40}")
            .getBool("ok", false), "cross-template retreat_pct on air_supply must fail");

        Jval badBlock = Jval.read(BuildTools.queueBuild(JSON.parse(
            "{block:sorter,x:10,y:10,config_logic:{template:retreat_repair,unit:flare}}")));
        check(!badBlock.getBool("ok", false), "non-processor config_logic must fail");
    }

    private static void testEndToEndValidationAndConfigure() {
        setupMap();
        Jval res = bp("{\"action\":\"logic_template\",\"template\":\"air_supply\",\"x\":8,\"y\":8,\"item\":\"graphite\",\"target_x\":34,\"target_y\":34,\"flag\":12056}");
        check(res.getBool("ok", false) && res.getBool("dry_run", false)
            && res.getInt("queued", -1) == 0 && res.getBool("batch_ready", false), "template preview failed: " + res);

        String plansJson = res.get("plans").toString();
        Jval taskVal = Jval.read(ConstructionTask.validate(JSON.parse("{plans:" + plansJson + "}")));
        check(taskVal.getBool("ok", false), "ConstructionTask.validate failed: " + taskVal);

        Jval batchDry = Jval.read(BuildTools.batchBuild(JSON.parse("{dry_run:true,plans:" + plansJson + "}")));
        check(batchDry.getBool("ok", false) && batchDry.getInt("queued", -1) == 0, "batchBuild dry_run failed: " + batchDry);

        world.tile(10, 10).setBlock(Blocks.microProcessor, player.team(), 0);
        Jval cfg = Jval.read(BlockConfigTools.configure(JSON.parse(
            "{\"action\":\"set_logic_template\",\"x\":10,\"y\":10,\"logic_template\":{\"template\":\"retreat_repair\",\"unit\":\"flare\",\"retreat_pct\":40,\"resume_pct\":90,\"flag\":22056}}")));
        check(cfg.getBool("ok", false) && cfg.getBool("applied", false), "configure set_logic_template failed: " + cfg);
        LogicBuild lb = (LogicBuild) world.build(10, 10);
        check(lb.executor.instructions.length > 10, "processor instructions not loaded");

        Jval insp = Jval.read(BlockConfigTools.configure(JSON.parse("{\"x\":10,\"y\":10}")));
        check(insp.getInt("logic_instructions", 0) == lb.executor.instructions.length, "inspect logic mismatch: " + insp);

        // 对已配置的处理器再用相同 config_logic 做 validate，确认 ConstructionPlan.built() 与 LogicBuild.config() 字节一致。
        Jval already = Jval.read(ConstructionTask.validate(JSON.parse(
            "{\"plans\":[{\"x\":10,\"y\":10,\"block\":\"micro-processor\",\"rotation\":0,"
            + "\"config_logic\":{\"template\":\"retreat_repair\",\"unit\":\"flare\",\"retreat_pct\":40,\"resume_pct\":90,\"flag\":22056}}]}")));
        check(already.getBool("ok", false) && already.getInt("completed", -1) == 1,
            "configured processor should validate as completed: " + already);
    }

    private static void testAirSupplySimulation() {
        setupMap();
        world.tile(34, 34).setBlock(Blocks.hail, player.team(), 0);
        world.tile(8, 8).setBlock(Blocks.microProcessor, player.team(), 0);
        Jval cfg = Jval.read(BlockConfigTools.configure(JSON.parse(
            "{\"action\":\"set_logic_template\",\"x\":8,\"y\":8,\"logic_template\":{\"template\":\"air_supply\",\"unit\":\"flare\",\"item\":\"graphite\",\"target_x\":34,\"target_y\":34,\"flag\":12056}}")));
        check(cfg.getBool("ok", false), "air_supply config failed: " + cfg);

        Unit mate = UnitTypes.flare.create(player.team());
        mate.set(10 * tilesize, 10 * tilesize);
        mate.flag(9999);
        mate.add();

        Unit free = UnitTypes.flare.create(player.team());
        free.set(12 * tilesize, 12 * tilesize);
        free.add();

        step(2400);
        ItemTurretBuild hail = (ItemTurretBuild) world.build(34, 34);
        check(hail.totalAmmo == 30, "air_supply did not fill hail: ammo=" + hail.totalAmmo);
        check(Math.round(free.flag) == 12056, "free flare missing isolated flag: " + free.flag);
        check(Math.round(mate.flag) == 9999 && mate.tileX() == 10 && mate.tileY() == 10,
            "teammate unit stolen or moved: flag=" + mate.flag);

        // 塞入错误货物并清空炮弹，确认自动清货并补满石墨。
        free.clearItem();
        free.addItem(Items.copper, 5);
        hail.ammo.clear();
        hail.totalAmmo = 0;
        step(2400);
        check(hail.totalAmmo == 30, "air_supply failed after wrong cargo cleanup: ammo=" + hail.totalAmmo);

        // 目标被毁后自动清除 @flag 交还 CommandAI，并冷却 20s 避免重复抢占。
        world.tile(34, 34).setAir();
        step(600);
        check(Math.round(free.flag) == 0 && free.controller() instanceof CommandAI,
            "flare did not release after target destroyed: flag=" + free.flag + " ctrl=" + free.controller());

        // 目标重建后冷却结束自动恢复补弹。
        world.tile(34, 34).setBlock(Blocks.hail, player.team(), 0);
        step(3000);
        ItemTurretBuild rebuilt = (ItemTurretBuild) world.build(34, 34);
        check(rebuilt.totalAmmo == 30, "air_supply did not resume after rebuild: ammo=" + rebuilt.totalAmmo);
    }

    private static void testRetreatRepairSimulation() {
        setupMap();
        world.tile(10, 10).setBlock(Blocks.repairPoint, player.team(), 0);
        world.tile(10, 12).setBlock(Blocks.powerSource, player.team(), 0);
        var rp = world.build(10, 10);
        var ps = world.build(10, 12);
        ps.power.links.addUnique(rp.pos());
        rp.power.links.addUnique(ps.pos());
        ps.power.graph.addGraph(rp.power.graph);

        world.tile(8, 8).setBlock(Blocks.microProcessor, player.team(), 0);
        Jval cfg = Jval.read(BlockConfigTools.configure(JSON.parse(
            "{\"action\":\"set_logic_template\",\"x\":8,\"y\":8,\"logic_template\":{\"template\":\"retreat_repair\",\"unit\":\"flare\",\"retreat_pct\":40,\"resume_pct\":90,\"flag\":22056}}")));
        check(cfg.getBool("ok", false), "retreat_repair config failed: " + cfg);

        Unit hurt = UnitTypes.flare.create(player.team());
        hurt.set(30 * tilesize, 30 * tilesize);
        hurt.health = hurt.maxHealth * 0.25f;
        hurt.add();

        Unit mateHurt = UnitTypes.flare.create(player.team());
        mateHurt.set(32 * tilesize, 30 * tilesize);
        mateHurt.health = mateHurt.maxHealth * 0.25f;
        mateHurt.flag(8888);
        mateHurt.add();

        step(2100);
        check(hurt.health >= hurt.maxHealth * 0.9f, "hurt flare not repaired: hp=" + hurt.health + "/" + hurt.maxHealth);
        check(Math.round(hurt.flag) == 0 && hurt.controller() instanceof CommandAI,
            "repaired flare not released: flag=" + hurt.flag + " ctrl=" + hurt.controller());
        check(Math.round(mateHurt.flag) == 8888 && mateHurt.tileX() == 32,
            "teammate damaged flare stolen: flag=" + mateHurt.flag);
    }

    private static void testRetreatRepairUnpoweredOrDestroyed() {
        // 指定修理点未通电时，残血单位抵达核验后必须释锁退避，避免永久卡死。
        setupMap();
        world.tile(10, 10).setBlock(Blocks.repairPoint, player.team(), 0);
        world.tile(8, 8).setBlock(Blocks.microProcessor, player.team(), 0);
        Jval cfg = Jval.read(BlockConfigTools.configure(JSON.parse(
            "{\"action\":\"set_logic_template\",\"x\":8,\"y\":8,\"logic_template\":{\"template\":\"retreat_repair\",\"unit\":\"flare\",\"retreat_pct\":40,\"resume_pct\":90,\"repair_x\":10,\"repair_y\":10,\"flag\":23056}}")));
        check(cfg.getBool("ok", false), "retreat_repair manual site config failed: " + cfg);

        Unit hurt = UnitTypes.flare.create(player.team());
        hurt.set(20 * tilesize, 20 * tilesize);
        hurt.health = hurt.maxHealth * 0.25f;
        hurt.add();

        step(600);
        check(Math.round(hurt.flag) == 0 && hurt.controller() instanceof CommandAI,
            "flare locked at unpowered repair-point: flag=" + hurt.flag + " ctrl=" + hurt.controller());

        // 拆除手动指定的修理点后，冷却结束再次核验也应迅速释放。
        setupMap();
        world.tile(8, 8).setBlock(Blocks.microProcessor, player.team(), 0);
        cfg = Jval.read(BlockConfigTools.configure(JSON.parse(
            "{\"action\":\"set_logic_template\",\"x\":8,\"y\":8,\"logic_template\":{\"template\":\"retreat_repair\",\"unit\":\"flare\",\"retreat_pct\":40,\"resume_pct\":90,\"repair_x\":10,\"repair_y\":10,\"flag\":23057}}")));
        check(cfg.getBool("ok", false), "retreat_repair destroyed site config failed: " + cfg);

        Unit hurt2 = UnitTypes.flare.create(player.team());
        hurt2.set(16 * tilesize, 16 * tilesize);
        hurt2.health = hurt2.maxHealth * 0.25f;
        hurt2.add();

        step(600);
        check(Math.round(hurt2.flag) == 0 && hurt2.controller() instanceof CommandAI,
            "flare locked at destroyed repair-point: flag=" + hurt2.flag + " ctrl=" + hurt2.controller());
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
