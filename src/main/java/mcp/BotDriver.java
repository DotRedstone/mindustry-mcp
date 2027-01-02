package mcp;

import mcp.autonomy.AutoRetreat;
import mcp.autonomy.AutonomyControl;
import mcp.autonomy.FlightControl;
import mcp.autonomy.GuardPatrol;
import mcp.combat.CombatTools;
import mcp.construction.AutoSalvage;
import mcp.construction.ConstructionTask;
import mcp.logistics.AutoRearm;
import mcp.logistics.AutoSupply;
import mcp.mining.AutoMiner;
import mcp.production.ProductionSampler;
import mcp.production.ProductionTools;

import arc.ApplicationListener;
import arc.Core;
import arc.math.geom.Position;
import arc.util.serialization.JsonValue;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Unit;

import static mindustry.Vars.*;

/** 统一处理手动指令、重生与自主任务，只有当前选中的模式能驱动单位移动。 */
public class BotDriver implements ApplicationListener {
    final AutoSalvage salvage = new AutoSalvage();
    final AutoMiner miner = new AutoMiner();
    final CombatTools combat = new CombatTools();
    final AutonomyControl autonomy = new AutonomyControl();
    final GuardPatrol duty = new GuardPatrol();
    final AutoRetreat retreat = new AutoRetreat();
    final AutoSupply supply = new AutoSupply();
    final AutoRearm rearm;

    public BotDriver() { this(new AutoRearm()); }

    BotDriver(AutoRearm rearm) { this.rearm = rearm; }

    private Unit owner;
    private int ownerId;
    private Team team;
    private boolean online;
    public volatile float targetWorldX = Float.NaN;
    public volatile float targetWorldY = Float.NaN;
    public volatile String lastAction = "idle";

    public void setMoveTargetTile(int tileX, int tileY) {
        suspend("manual");
        targetWorldX = tileX * tilesize;
        targetWorldY = tileY * tilesize;
        lastAction = "moving_to(" + tileX + "," + tileY + ")";
    }

    public void clearMoveTarget() {
        targetWorldX = targetWorldY = Float.NaN;
    }

    private void suspend(String reason) {
        combat.release();
        pauseLogistics(reason);
    }

    private void pauseLogistics(String reason) {
        miner.pause(reason);
        supply.pause();
        salvage.pause();
    }

    private void stopAutomatic() {
        combat.reset();
        duty.reset();
        retreat.reset();
        miner.reset();
        supply.stop();
        rearm.stop();
        salvage.stop();
    }

    String controlAutonomy(JsonValue args) {
        boolean wasPaused = autonomy.paused();
        String result = autonomy.command(args);
        if (autonomy.consumeStop()) {
            stopAutomatic();
            result = "{\"ok\":true,\"autonomy\":" + autonomy.status() + "}";
        } else if (!wasPaused && autonomy.paused()) {
            suspend("paused");
        }
        return result;
    }

    void reset() {
        ConstructionTask.reset();
        ProductionSampler.reset();
        ProductionTools.reset();
        stopAutomatic();
        supply.reset();
        rearm.reset();
        salvage.reset();
        autonomy.reset();
        owner = null;
        team = null;
        online = false;
        clearMoveTarget();
        lastAction = "idle";
    }

    private void loseUnit() {
        combat.release();
        miner.respawn();
        retreat.respawn();
        duty.respawn();
        supply.pause();
        rearm.pause();
        salvage.stop();
        owner = null;
        clearMoveTarget();
    }

    // 拆除计划只有坐标，必须在原版 Logic 消费队列之前处理抢占和身份变化。
    void beforeLogic() {
        if (team != null && (!state.isGame() || player == null || player.team() != team || online && !net.client())) {
            reset();
            return;
        }
        combat.beforeLogic();
        checkSalvage();
        ConstructionTask.tick();
    }

    private void checkSalvage() {
        salvage.validate();
        if (!salvage.active()) return;
        var plans = player.unit().plans;
        boolean manual = plans.size > 1 || (!plans.isEmpty() && !salvage.owns(plans.first()));
        if (manual || autonomy.paused() || !Float.isNaN(targetWorldX) || duty.active() || supply.active() || rearm.active()) salvage.pause();
    }

    @Override
    public void update() {
        if (!state.isGame() || player == null || team != null && team != player.team() || online && !net.client()) {
            reset();
            return;
        }
        boolean entering = team == null;
        team = player.team();
        if (entering) ProductionTools.captureBaselineGhosts();
        online = net.client();
        ProductionSampler.tick();
        Unit unit = player.unit();
        if (owner != null && (owner != unit || ownerId != unit.id || player.dead())) loseUnit();
        if (player.dead()) {
            lastAction = "respawning";
            return;
        }
        owner = unit;
        ownerId = unit.id;
        Core.camera.position.set(unit.x, unit.y);
        player.set(unit.x, unit.y);
        if (!state.isPlaying() || state.isEditor() || state.gameOver) {
            suspend("inactive");
            rearm.pause();
            return;
        }

        BuildPlan plan = unit.buildPlan();
        boolean building = plan != null && !salvage.owns(plan);
        boolean moving = !Float.isNaN(targetWorldX);
        Position fallback = null;
        boolean withdrawing = false;
        if (moving || autonomy.paused() || building && !combat.interceptEnabled()) {
            suspend(autonomy.paused() ? "paused" : "manual");
        } else {
            fallback = retreat.update(unit);
            withdrawing = retreat.retreating();
            if (withdrawing) {
                combat.withdraw(unit);
                pauseLogistics("retreat");
            } else {
                combat.update(unit, false, miner, duty.anchor(), duty.radiusWorld());
            }
            // 只在显式回援或相应的低血撤退期间让位，解除时重新读取经复核的队首。
            plan = unit.buildPlan();
            building = !withdrawing && !combat.tracking() && plan != null && !salvage.owns(plan);
            if (building) pauseLogistics("manual");
        }
        boolean held = supply.reservesCargo(unit);
        // 监测空闲时不占用机体。手工订单与回执保护优先于新补弹行程。
        if (building || moving || autonomy.paused() || withdrawing || combat.tracking()
            || duty.active() || supply.active() || held) rearm.pause();
        else rearm.poll(unit);
        held |= rearm.reservesCargo(unit);
        if (held) miner.pause("supply_cargo");
        var mode = autonomy.select(building, moving, withdrawing, combat.tracking(),
            duty.active(), supply.active() || rearm.active(), salvage.active(), miner.enabled() && !held);
        Position goal = null;
        switch (mode) {
            case BUILD -> {
                followBuild(unit, plan);
                return;
            }
            case MOVE -> {
                lastAction = "moving";
                if (FlightControl.move(unit, targetWorldX, targetWorldY, tilesize, false)) {
                    clearMoveTarget();
                    lastAction = "arrived";
                }
                return;
            }
            case PAUSED -> lastAction = "paused";
            case RETREAT -> {
                goal = fallback;
                lastAction = "retreat";
            }
            case COMBAT -> {
                salvage.pause();
                supply.pause();
                goal = combat.movement();
                if (combat.interceptEnabled()) lastAction = player.shooting ? "intercept_firing" : "intercepting";
                else lastAction = player.shooting ? "firing" : "tracking";
            }
            case DUTY -> {
                miner.pause("duty");
                salvage.pause();
                supply.pause();
                goal = duty.update(unit);
                lastAction = "duty";
            }
            case SUPPLY -> {
                miner.pause("supply");
                salvage.pause();
                boolean manual = supply.active();
                goal = manual ? supply.update(unit) : rearm.update(unit);
                lastAction = manual ? "supply" : "rearm";
            }
            case SALVAGE -> {
                miner.pause("salvage");
                goal = salvage.approach(unit);
                lastAction = "salvage";
            }
            case MINE -> {
                goal = miner.update(unit);
                lastAction = goal != null ? "auto_mine_travel" : unit.mineTile != null ? "mining" : "idle";
            }
            case IDLE -> lastAction = "idle";
        }
        if (goal == null) FlightControl.idle(unit);
        else FlightControl.move(unit, goal.getX(), goal.getY(), 0f, mode == AutonomyControl.Mode.COMBAT);
    }

    private void followBuild(Unit unit, BuildPlan plan) {
        float range = state.rules.infiniteResources ? Float.MAX_VALUE : unit.type.buildRange;
        if (!unit.within(plan.drawx(), plan.drawy(), range * 0.72f)) {
            FlightControl.move(unit, plan.drawx(), plan.drawy(), range * 0.65f, false);
            lastAction = "approaching_build(" + plan.x + "," + plan.y + ")";
        } else {
            FlightControl.idle(unit);
            lastAction = "building(" + plan.x + "," + plan.y + ")";
        }
    }
}
