package mcp.logistics;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Unit;
import mindustry.input.InputHandler;
import mindustry.type.Item;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import static mindustry.Vars.*;

/** 固定地图使用原版建筑与堆叠逻辑。请求只记录，服务器反馈由测试单独注入。 */
public final class SupplyTest implements AutoSupply.Requests {
    private static final String PLAN = "x:29,y:29,item:coal,amount:5,reserve:10";
    private final JsonReader reader = new JsonReader();
    private final AutoSupply supply = new AutoSupply(this);
    private final Unit unit = player.unit();
    private CoreBuild core;
    private Building press;
    private boolean online = true;
    private long time;
    private int takes, deposits, quantity;
    private Building receiver;
    private Item kind;

    public boolean connected() { return online; }
    public long now() { return time; }
    public void take(Building source, Item item, int count) {
        check(source == core && count > 0 && count <= unit.maxAccepted(item), "withdraw");
        takes++;
        quantity = count;
        kind = item;
    }
    public void deposit(Building target) {
        deposits++;
        receiver = target;
    }

    public static void run() {
        SupplyTest test = new SupplyTest();
        test.setup();
        test.validation();
        test.delivery();
        test.interruptions();
        test.turret();
        test.pending();
        test.capacityCap();
        System.out.println("SupplyTest OK");
    }

    private void setup() {
        world.tile(3, 3).setBlock(Blocks.coreShard, unit.team, 0);
        core = (CoreBuild)world.build(3, 3);
        core.items.set(Items.coal, 15);
        world.tile(28, 28).setBlock(Blocks.graphitePress, unit.team, 0);
        press = world.build(28, 28);
        world.tile(20, 20).setBlock(Blocks.duo, unit.team, 0);
        world.tile(15, 15).setBlock(Blocks.graphitePress, Team.crux, 0);
        world.tile(10, 10).setBlock(Blocks.router, unit.team, 0);
        at(core);
    }

    private void at(Building b) {
        unit.set(b.x, b.y);
        player.set(unit.x, unit.y);
    }

    private JsonValue command(String fields, boolean ok) {
        var result = reader.parse(supply.command(reader.parse("{" + fields + "}")));
        check(result.getBoolean("ok") == ok, fields + " " + result);
        return result;
    }

    private void phase(String expected) {
        check(reader.parse(supply.status()).getString("phase").equals(expected), expected);
    }

    private void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message + " " + supply.status());
    }

    private void validation() {
        var action = reader.parse("{action:start," + PLAN + "}");
        check(!reader.parse(new AutoSupply().command(action)).getBoolean("ok"), "offline client");
        phase("idle");
        var preview = command(PLAN, true);
        check(preview.getInt("first_batch") == 5 && !supply.active() && supply.update(unit) == null, "preview");
        for (String bad : new String[]{"x:15,y:15,item:coal", "x:10,y:10,item:coal", "x:3,y:3,item:coal",
            "x:28,y:28,item:copper", "x:28,y:28,item:unknown", "x:-1,y:28,item:coal"}) {
            command(bad + ",amount:1", false);
        }
        command(PLAN.replace("10", "15"), false);
        boolean onlyCore = state.rules.onlyDepositCore;
        state.rules.onlyDepositCore = true;
        command(PLAN, false);
        state.rules.onlyDepositCore = onlyCore;
        press.items.set(Items.coal, press.getMaximumAccepted(Items.coal));
        command(PLAN, false);
        press.items.clear();
        unit.addItem(Items.copper, unit.itemCapacity());
        command("action:start," + PLAN, false);
        check(unit.stack.amount == unit.itemCapacity() && unit.stack.item == Items.copper, "foreign load");
        unit.clearItem();
        unit.addItem(Items.coal, 1);
        command("action:start," + PLAN, false);
        unit.clearItem();
        command("action:start," + PLAN, true);
        String before = supply.status();
        command("action:stop,amount:0", false);
        command("action:start," + PLAN, false);
        command("action:replace", false);
        command(PLAN.replace("5,", "1.5,"), false);
        command(PLAN.replace("10", "-1"), false);
        command(PLAN + ",reserve:0", false);
        command(PLAN, true);
        check(before.equals(supply.status()) && takes + deposits == 0 && unit.plans.isEmpty(), "atomic validation");
    }

    private void delivery() {
        at(press);
        check(supply.update(unit) == core && takes == 0, "approach core");
        at(core);
        core.items.set(Items.coal, 12);
        supply.update(unit);
        check(takes == 1 && quantity == 2 && kind == Items.coal && unit.stack.amount == 0
            && core.items.get(kind) == 12, "reserve recheck");
        time += 2500;
        supply.update(unit);
        check(takes == 1 && deposits == 0, "no duplicate");
        InputHandler.takeItems(core, kind, quantity, unit);
        supply.pause();
        time += 9000;
        supply.pause();
        phase("to_target");
        check(supply.update(unit) == press && core.items.get(kind) == 10, "world position");
        at(press);
        supply.pause();
        supply.pause();
        check(command("action:status", true).getBoolean("paused") && deposits == 0, "pause");
        unit.addBuild(new BuildPlan(9, 9, 0, Blocks.conveyor));
        supply.update(unit);
        check(unit.plans.size == 1 && deposits == 0 && unit.stack.amount == 2, "manual");
        unit.plans.clear();
        player.shooting = true;
        supply.update(unit);
        check(player.shooting && deposits == 0 && unit.stack.amount == 2, "combat");
        player.shooting = false;
        supply.update(unit);
        check(receiver == press && deposits == 1 && unit.stack.amount == 2 && press.items.get(kind) == 0, "deposit");
        unit.clearItem();
        supply.update(unit);
        check(command("action:status", true).getInt("delivered") == 0, "no destination evidence");
        press.handleStack(kind, 2, unit);
        supply.update(unit);
        check(command("action:status", true).getInt("delivered") == 2, "first trip");
        at(core);
        core.items.set(kind, 100);
        supply.update(unit);
        check(takes == 1, "cooldown");
        time += 3000;
        supply.update(unit);
        check(takes == 2 && quantity == 3, "remaining limit");
        InputHandler.takeItems(core, kind, quantity, unit);
        supply.update(unit);
        at(press);
        time += 3000;
        supply.update(unit);
        check(deposits == 2, "second deposit");
        InputHandler.transferItemTo(unit, kind, quantity, unit.x, unit.y, receiver);
        supply.update(unit);
        phase("completed");
        check(!supply.active() && press.items.get(kind) == 5 && unit.stack.amount == 0, "completed");
    }

    private void start() {
        supply.reset();
        at(core);
        command("action:start," + PLAN, true);
    }

    private void interruptions() {
        start();
        int before = takes;
        core.items.set(Items.coal, 10);
        for (int i = 0; i < 5; i++) {
            supply.update(unit);
            time += 1200;
        }
        check(!supply.active() && takes == before, "bounded stock waits");
        core.items.set(Items.coal, 100);
        start();
        supply.update(unit);
        time += 9000;
        supply.update(unit);
        check(!supply.active() && takes == before + 1, "missing feedback");
        start();
        supply.update(unit);
        InputHandler.takeItems(core, kind, quantity, unit);
        supply.update(unit);
        at(press);
        press.items.set(kind, press.getMaximumAccepted(kind));
        for (int i = 0; i < 6; i++) {
            time += 2000;
            supply.update(unit);
        }
        check(!supply.active() && unit.stack.amount == 5 && deposits == 2, "target filled");
        check(supply.reservesCargo(unit), "protect cargo from resumed mining");
        unit.clearItem();
        press.items.clear();
        start();
        supply.update(unit);
        unit.addItem(Items.copper, 1);
        supply.update(unit);
        check(!supply.active() && unit.stack.item == Items.copper && deposits == 2, "foreign feedback");
        unit.clearItem();
        start();
        supply.update(UnitTypes.alpha.create(unit.team));
        phase("failed");
        start();
        online = false;
        supply.pause();
        phase("failed");
        online = true;
        start();
        time += 121_000;
        supply.update(unit);
        phase("failed");
        start();
        supply.update(unit);
        InputHandler.takeItems(core, kind, quantity, unit);
        supply.update(unit);
        at(press);
        world.tile(28, 28).setBlock(Blocks.graphitePress, unit.team, 0);
        time += 3000;
        supply.update(unit);
        check(!supply.active() && deposits == 2 && unit.stack.amount == quantity, "same-block replacement");
        unit.clearItem();
        start();
        command("action:stop", true);
        phase("stopped");
        supply.reset();
        phase("idle");
    }

    private void turret() {
        Building duo = world.build(20, 20);
        core.items.set(Items.copper, 500);
        int capacity = duo.acceptStack(Items.copper, 500, unit);
        command("action:start,x:20,y:20,item:copper,amount:" + capacity, true);
        supply.update(unit);
        check(quantity == capacity && kind == Items.copper, "ammo limit");
        InputHandler.takeItems(core, kind, quantity, unit);
        supply.update(unit);
        at(duo);
        time += 3000;
        supply.update(unit);
        check(receiver == duo, "turret receiver");
        InputHandler.transferItemTo(unit, kind, quantity, unit.x, unit.y, receiver);
        supply.update(unit);
        phase("completed");
        command("x:20,y:20,item:copper,amount:1", false);
    }

    private void pending() {
        int before = deposits;
        start();
        supply.update(unit);
        unit.addItem(kind, quantity);
        time += 3000;
        at(world.build(28, 28));
        supply.update(unit);
        phase("withdrawing");
        time += 6000;
        supply.update(unit);
        check(!supply.active() && deposits == before && unit.stack.amount == quantity, "unverified source");
        unit.clearItem();

        start();
        supply.update(unit);
        InputHandler.takeItems(core, kind, quantity, unit);
        supply.update(unit);
        time += 3000;
        at(world.build(28, 28));
        supply.update(unit);
        InputHandler.transferItemTo(unit, kind, 2, unit.x, unit.y, receiver);
        supply.pause();
        check(command("action:status", true).getInt("delivered") == 2 && unit.stack.amount == 3, "partial receipt");
        command("action:stop", true);
        time += 3000;
        supply.update(unit);
        check(unit.stack.amount == 3 && deposits == before + 1, "stop retains load");
        unit.clearItem();

        start();
        int id = unit.id;
        unit.id++;
        supply.pause();
        unit.id = id;
        phase("failed");
        start();
        world.tile(3, 3).setBlock(Blocks.coreShard, unit.team, 0);
        supply.update(unit);
        phase("failed");
    }

    private void capacityCap() {
        core = (CoreBuild)world.build(3, 3);
        press = world.build(28, 28);
        supply.reset();
        at(core);
        core.items.set(Items.coal, 50);
        press.items.set(Items.coal, 6);
        var preview = command("x:28,y:28,item:coal,amount:20", true);
        check(preview.getInt("requested_amount") == 20 && preview.getInt("amount") == 4
            && preview.getBoolean("capped_to_capacity") && preview.getInt("first_batch") == 4, "cap preview");
        command("action:start,x:28,y:28,item:coal,amount:20", true);
        supply.update(unit);
        InputHandler.takeItems(core, kind, quantity, unit);
        supply.update(unit);
        at(press);
        time += 3000;
        supply.update(unit);
        InputHandler.transferItemTo(unit, kind, quantity, unit.x, unit.y, receiver);
        supply.update(unit);
        phase("completed");
        check(press.items.get(Items.coal) == 10, "capped delivery count");

        supply.reset();
        at(core);
        press.items.clear();
        core.items.set(Items.coal, 14);
        command("action:start,x:28,y:28,item:coal,amount:8,reserve:10", true);
        supply.update(unit);
        InputHandler.takeItems(core, kind, quantity, unit);
        supply.update(unit);
        at(press);
        time += 3000;
        supply.update(unit);
        InputHandler.transferItemTo(unit, kind, quantity, unit.x, unit.y, receiver);
        supply.update(unit);
        at(core);
        core.items.set(Items.coal, 20);
        press.items.set(Items.coal, press.getMaximumAccepted(Items.coal));
        time += 3000;
        supply.update(unit);
        var done = command("action:status", true);
        check(done.getString("phase").equals("completed")
            && "target_full".equals(done.getString("reason"))
            && done.getInt("delivered") == 4, "mid-run target_full: " + done);
    }
}
