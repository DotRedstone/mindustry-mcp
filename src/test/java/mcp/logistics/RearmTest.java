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
import mindustry.world.blocks.defense.turrets.ItemTurret;
import mindustry.world.blocks.defense.turrets.ItemTurret.ItemTurretBuild;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;

import static mindustry.Vars.*;

/** 原版固定地图与弹仓。仅替换网络请求与时钟，反馈由测试显式推进。 */
public final class RearmTest implements AutoSupply.Requests {
    private static final String AREA = "x:21,y:21,radius:6,items:[copper,lead],reserve:10";
    private static final String SINGLE = "x:19,y:21,radius:0,item:copper,reserve:10";
    private static final String MANUAL = "action:start,x:24,y:21,item:copper,amount:1";
    private final JsonReader reader = new JsonReader();
    private final AutoRearm rearm = new AutoRearm(this);
    private final AutoSupply manual = new AutoSupply(this);
    private final Unit unit = player.unit();
    private CoreBuild core;
    private ItemTurretBuild first, second, scatter;
    private long time;
    private boolean online = true;
    private int takes, deposits, count;
    private Item item;
    private Building receiver;

    public boolean connected() { return online; }
    public long now() { return time; }
    public void take(Building source, Item kind, int amount) {
        check(source == core && amount > 0 && amount <= unit.maxAccepted(kind), "invalid request");
        takes++;
        count = amount;
        item = kind;
    }
    public void deposit(Building target) {
        deposits++;
        receiver = target;
    }

    public static void run() {
        var test = new RearmTest();
        test.setup();
        test.validation();
        test.cycle();
        test.reserve();
        test.preemption();
        test.failures();
        System.out.println("RearmTest OK");
    }

    public AutoRearm driverFixture() {
        setup();
        command("action:start," + AREA, true);
        return rearm;
    }

    public int withdrawals() {
        return takes;
    }

    private void setup() {
        world.tile(3, 3).setBlock(Blocks.coreShard, unit.team, 0);
        core = (CoreBuild)world.build(3, 3);
        core.items.set(Items.copper, 500);
        core.items.set(Items.lead, 500);
        world.tile(19, 21).setBlock(Blocks.duo, unit.team, 0);
        world.tile(24, 21).setBlock(Blocks.duo, unit.team, 0);
        world.tile(21, 25).setBlock(Blocks.scatter, unit.team, 0);
        world.tile(21, 16).setBlock(Blocks.duo, Team.crux, 0);
        world.tile(15, 15).setBlock(Blocks.duo, unit.team, 0);
        world.tile(20, 17).setBlock(Blocks.lancer, unit.team, 0);
        first = (ItemTurretBuild)world.build(19, 21);
        second = (ItemTurretBuild)world.build(24, 21);
        scatter = (ItemTurretBuild)world.build(21, 25);
        first.handleItem(null, Items.copper);
        at(core);
    }

    private void at(Building b) {
        unit.set(b.x, b.y);
        player.set(unit.x, unit.y);
    }

    private void check(boolean value, String why) {
        if (!value) throw new AssertionError(why + " " + rearm.status());
    }

    private JsonValue args(String fields) { return reader.parse("{" + fields + "}"); }

    private JsonValue command(String fields, boolean ok) {
        var result = reader.parse(rearm.command(args(fields)));
        check(result.getBoolean("ok") == ok, fields + " " + result);
        return result;
    }

    private JsonValue status() { return reader.parse(rearm.status()); }

    private void validation() {
        String initial = rearm.status();
        var preview = command(AREA, true).get("scan");
        check(preview.getInt("turrets") == 3 && preview.getInt("empty") == 2 && preview.getInt("available") == 3
            && preview.get("next").getInt("x") == 21, "circle, anchor, team and empty priority");
        check(!reader.parse(new AutoRearm().command(args("action:start," + AREA))).getBoolean("ok"), "offline");
        for (String bad : new String[]{"", "action:stop,x:0", "action:status,item:copper", "action:true", "action:resume",
            AREA + ",reserve:0", AREA + ",unknown:0", AREA + ",item:copper", "x:1,y:1,items:[]",
            "x:1,y:1,items:[copper,copper]", "x:1,y:1,item:unknown", "x:1,y:1,item:sand",
            "x:1,y:1,item:copper,radius:129", "x:32,y:0,item:copper", "x:0.5,y:0,item:copper",
            "x:1,y:1,item:copper,reserve:-1", "x:1,y:1,item:copper,reserve:2147483648"}) command(bad, false);
        command("x:21,y:21,item:copper,radius:128", true);
        unit.addItem(Items.copper, 1);
        command("action:start," + AREA, false);
        check(unit.stack.amount == 1, "existing cargo");
        unit.clearItem();
        first.handleItem(null, Items.graphite);
        var top = first.ammo.peek();
        check(command(SINGLE, true).get("scan").getInt("available") == 0 && first.ammo.peek() == top,
            "do not mix or reorder ammo");
        while (first.ammo.size > 1) first.useAmmo();
        boolean old = state.rules.onlyDepositCore;
        state.rules.onlyDepositCore = true;
        check(command(AREA, true).get("scan").getInt("available") == 0, "deposit rule");
        state.rules.onlyDepositCore = old;
        check(initial.equals(rearm.status()) && rearm.update(unit) == null && takes + deposits == 0, "read only");
    }

    private void withdraw() {
        int before = takes;
        time += 3000;
        at(core);
        rearm.poll(unit);
        check(rearm.active() && takes == before, "poll only");
        rearm.update(unit);
        check(takes == before + 1, "one request");
    }

    private void confirmTake() {
        InputHandler.takeItems(core, item, count, unit);
        rearm.pause();
        check(status().getBoolean("paused") && unit.stack.amount == count, "observe pending while paused");
    }

    private void deliver(ItemTurretBuild target, Item kind) {
        int room = target.acceptStack(kind, unit.maxAccepted(kind), unit);
        withdraw();
        check(item == kind && count == room, "real capacity and ammo");
        confirmTake();
        time += 3000;
        at(target);
        int before = deposits;
        rearm.update(unit);
        check(deposits == before + 1 && receiver == target, "expected receiver");
        InputHandler.transferItemTo(unit, item, count, unit.x, unit.y, receiver);
        rearm.update(unit);
        check(unit.stack.amount == 0 && !rearm.active() && rearm.enabled(), "verified delivery releases unit");
    }

    private void cycle() {
        command("action:start," + AREA, true);
        String before = rearm.status();
        command("action:start," + SINGLE, false);
        command(AREA, true);
        command("action:stop,x:0", false);
        check(before.equals(rearm.status()) && takes == 0, "atomic commands");
        deliver(scatter, Items.lead);
        deliver(second, Items.copper);
        deliver(first, Items.copper);
        time += 3000;
        rearm.poll(unit);
        check(!rearm.active() && rearm.enabled() && takes == 3 && "no_demand".equals(status().getString("reason")),
            "no work");
        int full = second.totalAmmo, shots = 0;
        first.useAmmo();
        while (second.totalAmmo > 0) {
            second.useAmmo();
            shots++;
        }
        check(shots > 0 && first.totalAmmo > 0, "original ammo consumption");
        deliver(second, Items.copper);
        check(second.totalAmmo == full, "empty first after consumption");
        int multiplier = (int)((ItemTurret)first.block).ammoTypes.get(Items.copper).ammoMultiplier;
        for (int i = 1; i < multiplier; i++) first.useAmmo();
        deliver(first, Items.copper);
        long delivered = 1000 - core.items.get(Items.copper) - core.items.get(Items.lead);
        check(count == 1 && takes == 5 && deposits == 5 && status().getLong("completed") == 5
            && status().getLong("delivered") == delivered, "cumulative receipts");
        System.out.println("rearm turrets=3 orders=5 delivered=" + delivered + " shots=" + (shots + multiplier));
        command("action:stop", true);
        check(!rearm.enabled(), "stop watching");
        while (first.totalAmmo > 0) first.useAmmo();
        while (second.totalAmmo > 0) second.useAmmo();
    }

    private void reserve() {
        core.items.set(Items.copper, 10);
        command("action:start," + SINGLE, true);
        rearm.poll(unit);
        check(!rearm.active() && rearm.enabled() && status().getString("reason").equals("insufficient_stock"), "reserve");
        core.items.set(Items.copper, 100);
        time += 3000;
        unit.addItem(Items.lead, 1);
        rearm.update(unit);
        check(!rearm.active() && rearm.enabled() && unit.stack.amount == 1, "leave miner cargo alone");
        unit.clearItem();
        rearm.poll(unit);
        core.items.set(Items.copper, 12);
        withdraw();
        check(count == 2, "reserve rechecked immediately before take");
        confirmTake();
        check(core.items.get(item) == 10, "reserve retained");
        rearm.stop();
        check(rearm.reservesCargo(unit) && unit.stack.amount == 2, "protect cargo on stop");
        unit.clearItem();
        time += 9000;
        check(!rearm.reservesCargo(unit), "cargo cleared");
        core.items.set(Items.copper, 500);
    }

    private void preemption() {
        command("action:start," + SINGLE, true);
        at(second);
        check(rearm.update(unit) == core, "approach");
        String before = rearm.status();
        rearm.supplyCommand(manual, args(MANUAL.replace("amount:1", "amount:0")));
        rearm.supplyCommand(manual, args(MANUAL.replace("start", "preview")));
        check(before.equals(rearm.status()) && !manual.active(), "failed or preview manual order");
        rearm.supplyCommand(manual, args(MANUAL));
        check(manual.active() && !rearm.active() && rearm.enabled(), "manual takeover before request");
        at(core);
        time += 3000;
        int beforeTake = takes;
        rearm.update(unit);
        check(!rearm.active() && takes == beforeTake, "manual owns unit");
        rearm.pause();
        manual.stop();
        withdraw();
        check(!reader.parse(rearm.supplyCommand(manual, args(MANUAL))).getBoolean("ok")
            && !manual.active(), "manual cannot race pending take");
        confirmTake();
        at(first);
        int beforeDeposit = deposits;
        time += 3000;
        rearm.pause();
        unit.addBuild(new BuildPlan(9, 9, 0, Blocks.conveyor));
        rearm.update(unit);
        check(unit.plans.size == 1 && deposits == beforeDeposit && status().getBoolean("paused"), "guard and build pause");
        unit.plans.clear();
        player.shooting = true;
        rearm.update(unit);
        player.shooting = false;
        check(deposits == beforeDeposit && unit.stack.amount == count, "combat pause");
        rearm.update(unit);
        check(deposits == beforeDeposit + 1, "resume");
        unit.clearItem();
        time += 9000;
        rearm.pause();
        check(!rearm.enabled() && "feedback_timeout".equals(status().getString("reason")), "no destination evidence");

        start();
        rearm.supplyCommand(manual, args(MANUAL));
        manual.update(unit);
        time += 9000;
        manual.update(unit);
        beforeTake = takes;
        rearm.update(unit);
        check(!rearm.enabled() && takes == beforeTake && "supply_feedback_timeout".equals(status().getString("reason")),
            "never repeat an unconfirmed manual request");
    }

    private void start() {
        rearm.reset();
        unit.clearItem();
        at(core);
        command("action:start," + SINGLE, true);
    }

    private void failures() {
        start();
        withdraw();
        int before = takes;
        for (int i = 0; i < 10; i++) {
            time += 3000;
            rearm.update(unit);
        }
        check(!rearm.enabled() && takes == before && status().getString("reason").equals("feedback_timeout"),
            "no duplicate or automatic restart");
        start();
        withdraw();
        command("action:stop", true);
        command("action:start," + SINGLE, false);
        rearm.supplyCommand(manual, args(MANUAL));
        check(!manual.active() && rearm.reservesCargo(unit), "pending protection across stop");
        InputHandler.takeItems(core, item, count, unit);
        time += 9000;
        check(rearm.reservesCargo(unit) && unit.stack.amount == count, "late receipt protected");
        unit.clearItem();
        check(!rearm.reservesCargo(unit), "pending expired");
        start();
        withdraw();
        unit.addItem(Items.lead, 1);
        rearm.update(unit);
        check(!rearm.enabled() && rearm.reservesCargo(unit) && unit.stack.item == Items.lead, "foreign cargo");
        start();
        withdraw();
        confirmTake();
        at(first);
        int beforeDeposit = deposits;
        first.team = Team.crux;
        time += 3000;
        rearm.update(unit);
        first.team = unit.team;
        check(!rearm.enabled() && deposits == beforeDeposit && rearm.reservesCargo(unit), "target ownership changed");
        start();
        withdraw();
        confirmTake();
        at(first);
        first.handleItem(null, Items.graphite);
        time += 3000;
        rearm.update(unit);
        check(!rearm.enabled() && deposits == beforeDeposit && rearm.reservesCargo(unit), "ammo type changed");
        while (first.totalAmmo > 0) first.useAmmo();
        start();
        withdraw();
        confirmTake();
        at(first);
        first.handleItem(null, Items.copper);
        for (int i = 0; i < 5; i++) {
            time += 3000;
            rearm.update(unit);
        }
        check(!rearm.enabled() && deposits == beforeDeposit && rearm.reservesCargo(unit), "batch no longer fits");
        while (first.totalAmmo > 0) first.useAmmo();
        start();
        withdraw();
        confirmTake();
        world.tile(19, 21).setBlock(Blocks.duo, unit.team, 0);
        rearm.pause();
        check(!rearm.enabled() && rearm.reservesCargo(unit), "target replaced");
        start();
        rearm.poll(unit);
        core.team = Team.crux;
        rearm.pause();
        core.team = unit.team;
        check(!rearm.enabled() && status().getString("reason").equals("core_changed"), "core ownership changed");
        start();
        rearm.update(UnitTypes.alpha.create(unit.team));
        check(!rearm.enabled(), "respawn");
        start();
        unit.id++;
        rearm.pause();
        unit.id--;
        check(!rearm.enabled(), "unit id");
        start();
        withdraw();
        online = false;
        rearm.pause();
        check(!rearm.enabled() && !rearm.active(), "disconnected");
        rearm.reset();
        check(!rearm.reservesCargo(unit) && status().getString("phase").equals("idle")
            && !status().has("scan"), "reset");
    }
}
