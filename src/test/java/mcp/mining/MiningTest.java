package mcp.mining;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.world.Tile;
import mindustry.world.blocks.storage.CoreBlock;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import java.util.ArrayList;

import static mindustry.Vars.*;
import static mindustry.content.Items.*;

/** 原版地图、单位和核心，时钟与卸货请求由测试控制。 */
public final class MiningTest {
    private final JsonReader reader = new JsonReader();
    private final ArrayList<CoreBuild> requests = new ArrayList<>();
    private long now = 1000;
    private final AutoMiner miner = new AutoMiner(() -> now, requests::add);
    private final Tile copperOre = world.tile(12, 10), leadOre = world.tile(10, 12);
    private final CoreBuild core;

    public static void run() {
        var test = new MiningTest();
        test.demand();
        test.delivery();
        test.recovery();
        System.out.println("MiningTest OK");
    }

    private MiningTest() {
        var unit = player.unit();
        unit.set(10 * tilesize, 10 * tilesize);
        player.set(unit.x, unit.y);
        world.tile(4, 4).setBlock(Blocks.coreShard, unit.team, 0);
        core = (CoreBuild)world.tile(4, 4).build;
        core.storageCapacity = 100;
        core.items.clear();
        copperOre.setOverlay(Blocks.oreCopper);
        leadOre.setOverlay(Blocks.oreLead);
        indexer.addIndex(copperOre);
        indexer.addIndex(leadOre);
    }

    private void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message + " " + miner.status());
    }

    private void configure(String args) {
        String result = miner.configure(reader.parse(args));
        check(reader.parse(result).getBoolean("ok"), result);
    }

    private JsonValue status() {
        return reader.parse(miner.status());
    }

    private void demand() {
        var u = player.unit();
        check(!miner.enabled() && miner.update(u) == null && u.mineTile == null, "default off");
        core.items.set(copper, 30);
        configure("{enabled:true}");
        miner.update(u);
        check(u.mineTile == leadOre, "least stocked native ore");
        configure("{enabled:true,targets:{copper:80,lead:40}}");
        miner.update(u);
        check(u.mineTile == copperOre && status().get("deficits").getInt("copper") == 50, "largest gap");
        var plan = new BuildPlan(18, 18, 0, Blocks.conveyor);
        u.addBuild(plan);
        String before = miner.status();
        for (String invalid : new String[]{
            "{enabled:true,item:lead,targets:{lead:2}}", "{enabled:false,targets:{lead:-1}}",
            "{enabled:true,item:42}", "{enabled:true,targets:{}}", "{enabled:true,targets:[]}",
            "{enabled:true,targets:{unknown:4}}", "{enabled:true,targets:{lead:2,copper:1.5}}",
            "{enabled:true,targets:{lead:2147483648}}", "{enabled:true,targets:{lead:0}}",
            "{enabled:true,targets:{lead:\"4\"}}", "{enabled:true,targets:{lead:1,LEAD:2}}"
        }) {
            check(!reader.parse(miner.configure(reader.parse(invalid))).getBoolean("ok")
                && miner.status().equals(before) && u.mineTile == copperOre
                && u.plans.size == 1 && u.plans.first() == plan, invalid);
        }
        miner.update(u);
        check(u.mineTile == null && status().getString("reason").equals("manual"), "build override");
        u.plans.remove(plan, true);
        miner.update(u);
        check(u.mineTile == copperOre, "resume after build");
        miner.pause("manual");
        u.mineTile = leadOre;
        miner.update(u);
        check(u.mineTile == leadOre, "respect manual mining");
        u.mineTile = null;
        core.items.set(copper, 41);
        now += 1600;
        miner.update(u);
        check(u.mineTile == copperOre, "ignore small fluctuation");
        core.items.set(copper, 79);
        now += 1600;
        miner.update(u);
        check(u.mineTile == leadOre, "switch for larger deficit");
        u.addItem(lead, 2);
        core.items.set(copper, 0);
        now += 1600;
        miner.update(u);
        check(u.mineTile == leadOre && u.stack.item == lead && u.stack.amount == 2, "finish current load");
        u.clearItem();
        core.items.set(copper, 80);
        core.items.set(lead, 40);
        miner.update(u);
        check(u.mineTile == null && status().getString("phase").equals("targets_met"), "rest when met");
        now += 1600;
        core.items.set(lead, 39);
        miner.update(u);
        check(u.mineTile == leadOre, "resume when consumed");
        u.addItem(lead);
        miner.update(u);
        check(u.mineTile == null && requests.size() == 1 && requests.get(0) == core, "last item covers deficit");
        u.clearItem();
        core.items.set(lead, 40);
    }

    private void delivery() {
        var u = player.unit();
        boolean old = state.rules.coreIncinerates;
        CoreBlock block = (CoreBlock)core.block;
        boolean oldBurn = block.incinerateNonBuildable;
        state.rules.coreIncinerates = true;
        try {
            configure("{enabled:true,item:copper}");
            core.items.set(copper, 100);
            miner.update(u);
            check(u.mineTile == null && status().getString("phase").equals("waiting_for_storage"), "incinerator full");
            core.items.set(copper, 96);
            now += 60000;
            miner.update(u);
            check(u.mineTile == copperOre, "space restored");
            block.incinerateNonBuildable = true;
            u.addItem(sand, 5);
            miner.update(u);
            check(requests.size() == 1 && u.stack.amount == 5 && u.mineTile == null
                && status().getString("reason").equals("would_incinerate"), "protect non-buildable cargo");
            u.clearItem();
            u.addItem(lead, 5);
            core.items.set(lead, 96);
            miner.update(u);
            check(requests.size() == 1 && u.stack.amount == 5 && u.mineTile == null
                && status().getString("reason").equals("insufficient_space"), "no partial or overflow deposit");
            core.items.set(lead, 95);
            u.set(31 * tilesize, 31 * tilesize);
            check(miner.update(u) == core && requests.size() == 1, "return with other item");
            u.set(10 * tilesize, 10 * tilesize);
            Team own = core.team;
            core.team = Team.crux;
            miner.update(u);
            check(requests.size() == 1 && status().getString("reason").equals("no_friendly_core"), "foreign core");
            core.team = own;
            now += 60000;
            miner.update(u);
            check(requests.size() == 2 && requests.get(1) == core && u.stack.amount == 5, "request only");
            long cooldown = status().getLong("deposit_cooldown_ms");
            check(cooldown >= 1000 && cooldown >= state.rules.itemDepositCooldown * 1000, "rule cooldown");
            configure("{enabled:false}");
            configure("{enabled:true,item:lead}");
            miner.respawn();
            for (int i = 0; i < 30; i++) miner.update(u);
            now += cooldown - 1;
            miner.update(u);
            check(requests.size() == 2 && u.stack.amount == 5 && u.mineTile == null, "no duplicate request");
            now++;
            miner.update(u);
            check(requests.size() == 3, "retry after cooldown");
            u.clearItem();
            miner.update(u);
            check(requests.size() == 3 && u.mineTile == leadOre, "resume after sync");
        } finally {
            state.rules.coreIncinerates = old;
            block.incinerateNonBuildable = oldBurn;
        }
    }

    private void recovery() {
        var old = player.unit();
        miner.respawn();
        check(old.mineTile == null && miner.enabled(), "keep configuration through death");
        miner.update(old);
        check(old.mineTile == leadOre, "resume after respawn");
        var u = UnitTypes.alpha.create(old.team);
        u.set(old.x, old.y);
        player.unit(u);
        u.add();
        miner.update(u);
        check(old.mineTile == null && u.mineTile == leadOre, "unit replaced without death tick");
        old.remove();
        leadOre.setBlock(Blocks.copperWall, u.team, 0);
        miner.update(u);
        check(u.mineTile == null && status().getString("reason").equals("no_usable_ore"), "ore occupied");
        leadOre.setBlock(Blocks.air);
        leadOre.setOverlay(Blocks.air);
        now += 1600;
        check(miner.update(u) == null && u.mineTile == null, "ore removed");
        u.set(31 * tilesize, 31 * tilesize);
        var far = copperOre;
        configure("{enabled:true,item:copper}");
        var goal = miner.update(u);
        check(goal != null && goal.getX() == far.worldx() && goal.getY() == far.worldy(), "world coordinates");
        now += 5100;
        check(miner.update(u) == null && status().getString("reason").equals("ore_unreachable"), "stalled");
        check(miner.update(u) == null && u.mineTile == null, "do not immediately retry");
        now += 16000;
        check(miner.update(u) == far, "retry after backoff");
        miner.reset();
        check(!miner.enabled() && miner.update(u) == null && u.mineTile == null, "reset");
    }
}
