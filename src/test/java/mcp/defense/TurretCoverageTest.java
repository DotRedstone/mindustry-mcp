package mcp.defense;

import arc.util.serialization.JsonReader;
import arc.util.serialization.JsonValue;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.content.Liquids;
import mindustry.game.Team;
import mindustry.world.Block;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.defense.turrets.Turret.TurretBuild;

import static mindustry.Vars.*;

public final class TurretCoverageTest {
    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }

    private static TurretBuild place(Block block, int x, int y) {
        world.tile(x, y).setBlock(block, player.team(), 0);
        return (TurretBuild) world.build(x, y);
    }

    private static JsonValue find(TurretCoverage snapshot, String name) {
        for (var b : new JsonReader().parse(snapshot.report())) {
            if (b.getString("block").equals(name)) return b;
        }
        throw new AssertionError(snapshot.report());
    }

    public static void run() {
        world.tile(24, 8).setFloor(Blocks.deepwater.asFloor());
        world.tile(24, 9).setBlock(Blocks.duo, Team.crux, 0);
        var duo = place(Blocks.duo, 2, 8);
        var far = place(Blocks.scorch, 2, 27);
        var coast = new TurretCoverage(24, 8, 6);
        var sea = world.tile(24, 8);
        check(new JsonReader().parse(coast.report()).size == 1, coast.report());
        check(coast.potential(sea, false) == 1 && coast.ready(sea, false) == 0, "empty duo");
        check(find(coast, "duo").getString("reason").equals("no_ammo"), coast.report());
        duo.handleItem(null, Items.copper);
        coast = new TurretCoverage(24, 8, 6);
        check(coast.ready(world.tile(22, 8), false) == 1 && coast.ready(sea, false) == 0, "copper range");
        duo.handleItem(null, Items.graphite);
        check(coast.ready(sea, false) == 0, "snapshot mutated");
        coast = new TurretCoverage(24, 8, 6);
        check(coast.ready(sea, false) == 1 && coast.ready(sea, true) == 1, "graphite range");
        check(coast.ready(world.tile(24, 9), false) == 0 && coast.potential(world.tile(17, 8), false) == 0, "query limits");
        check(find(coast, "duo").getFloat("range") == 22, coast.report());
        var top = duo.ammo.peek();
        top.amount = 0;
        int before = duo.totalAmmo;
        coast = new TurretCoverage(24, 8, 6);
        check(coast.ready(sea, false) == 0 && find(coast, "duo").getString("ammo").equals("copper"), coast.report());
        check(duo.ammo.peek() == top && duo.totalAmmo == before, "ammo reordered or spent");
        duo.enabled = false;
        coast = new TurretCoverage(24, 8, 6);
        check(!find(coast, "duo").getBoolean("ready") && coast.ready(world.tile(22, 8), true) == 0, "disabled duo");
        duo.tile.setAir();
        far.tile.setAir();

        var ripple = place(Blocks.ripple, 6, 8);
        ripple.handleItem(null, Items.graphite);
        var scatter = place(Blocks.scatter, 14, 10);
        scatter.handleItem(null, Items.lead);
        var hail = place(Blocks.hail, 28, 22);
        hail.handleItem(null, Items.graphite);
        var lancer = place(Blocks.lancer, 11, 18);
        lancer.power.status = 0;
        var all = new TurretCoverage(16, 16, 16);
        check(find(all, "lancer").getString("reason").equals("no_power"), all.report());
        check(all.potential(sea, false) > all.ready(sea, false), "unpowered coverage");
        lancer.power.status = 0.5f;
        all = new TurretCoverage(16, 16, 16);
        for (int x = 0; x < 32; x++) {
            for (int y = 0; y < 32; y++) {
                var tile = world.tile(x, y);
                int ships = 0, air = 0;
                for (var b : new TurretBuild[]{ripple, scatter, hail, lancer}) {
                    float dist = b.dst(tile.worldx(), tile.worldy());
                    if (dist < b.minRange() || dist > b.range()) continue;
                    if (((Turret)b.block).targetGround) ships++;
                    if (((Turret)b.block).targetAir) air++;
                }
                check(all.ready(tile, false) == ships && all.ready(tile, true) == air
                    && all.potential(tile, false) == ships && all.potential(tile, true) == air, "coverage at " + tile);
            }
        }
        var wave = place(Blocks.wave, 21, 21);
        check(!find(new TurretCoverage(16, 16, 16), "wave").getBoolean("ready"), "dry liquid turret");
        wave.liquids.add(Liquids.water, 5);
        check(find(new TurretCoverage(16, 16, 16), "wave").getBoolean("ready"), "liquid turret");
        var afflict = place(Blocks.afflict, 6, 25);
        afflict.power.status = 1;
        var lustre = place(Blocks.lustre, 18, 25);
        lustre.power.status = 1;
        ripple.ammo.peek().amount = 1;
        all = new TurretCoverage(16, 16, 16);
        check(find(all, "afflict").getString("reason").equals("no_heat"), all.report());
        check(find(all, "lustre").getString("missing_liquid").equals("nitrogen"), all.report());
        check(find(all, "ripple").getString("reason").equals("insufficient_ammo"), all.report());
        afflict.heatReq = 20;
        lustre.liquids.add(Liquids.nitrogen, 5);
        all = new TurretCoverage(16, 16, 16);
        check(find(all, "afflict").getBoolean("ready") && find(all, "lustre").getBoolean("ready"), all.report());
        System.out.println("TurretCoverageTest OK");
    }
}
