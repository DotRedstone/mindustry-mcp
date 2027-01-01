package mcp;

import arc.*;
import arc.math.*;
import arc.math.geom.*;
import arc.util.*;
import mindustry.*;
import mindustry.entities.units.*;
import mindustry.gen.*;

/**
 * Main-thread unit driver that keeps Core.camera synced to the bot unit
 * and smoothly flies the unit toward active BuildPlans or explicit waypoints
 * while respecting unit.speed() so NetServer anti-cheat never flags movement.
 */
public class BotDriver implements ApplicationListener {
    final AutoSalvage salvage = new AutoSalvage();
    final AutoMiner miner = new AutoMiner();
    final CombatTools combat = new CombatTools();
    public volatile float targetWorldX = Float.NaN;
    public volatile float targetWorldY = Float.NaN;
    public volatile String lastAction = "idle";

    public void setMoveTargetTile(int tileX, int tileY) {
        this.targetWorldX = tileX * Vars.tilesize;
        this.targetWorldY = tileY * Vars.tilesize;
        this.lastAction = "moving_to(" + tileX + "," + tileY + ")";
    }

    void reset() {
        ConstructionTask.reset();
        ProductionSampler.reset();
        combat.reset();
        miner.reset();
        salvage.stop();
        clearMoveTarget();
        lastAction = "idle";
    }

    public void clearMoveTarget() {
        this.targetWorldX = Float.NaN;
        this.targetWorldY = Float.NaN;
    }

    @Override
    public void update() {
        if (!Vars.state.isGame() || Vars.player == null) {
            reset();
            return;
        }

        ProductionSampler.tick();
        if (Vars.player.dead()) {
            combat.release();
            miner.pause("respawning");
            clearMoveTarget();
            lastAction = "respawning";
            return;
        }

        Unit unit = Vars.player.unit();

        // Keep virtual camera locked onto our unit so NetServer syncs nearby entities
        Core.camera.position.set(unit.x, unit.y);
        Vars.player.set(unit.x, unit.y);

        // Determine movement target: active BuildPlan takes priority if outside build range
        float destX = Float.NaN;
        float destY = Float.NaN;
        float stopDist = 8f;

        BuildPlan plan = unit.buildPlan();
        boolean manual = plan != null || !Float.isNaN(targetWorldX);
        if (manual) miner.pause("manual");
        combat.update(unit, manual, miner);
        boolean automaticMove = false;
        if (plan != null && unit.canBuild()) {
            float px = plan.drawx();
            float py = plan.drawy();
            float buildRange = Vars.state.rules.infiniteResources ? Float.MAX_VALUE : unit.type.buildRange;
            if (!unit.within(px, py, buildRange * 0.72f)) {
                destX = px;
                destY = py;
                stopDist = buildRange * 0.65f;
                lastAction = "approaching_build(" + plan.x + "," + plan.y + ")";
            } else {
                lastAction = "building(" + plan.x + "," + plan.y + ")";
            }
        } else if (!Float.isNaN(targetWorldX) && !Float.isNaN(targetWorldY)) {
            destX = targetWorldX;
            destY = targetWorldY;
            stopDist = 8f;
            lastAction = "moving";
        } else if (combat.tracking()) {
            lastAction = Vars.player.shooting ? "firing" : "tracking";
        } else if (salvage.active()) {
            miner.pause("salvage");
            Building ruin = salvage.approach(unit);
            lastAction = "salvage";
            if (ruin != null) {
                automaticMove = true;
                destX = ruin.x;
                destY = ruin.y;
                stopDist = 0f;
            }
        } else {
            Position goal = miner.update(unit);
            lastAction = "idle";
            if (goal != null) {
                automaticMove = true;
                destX = goal.getX();
                destY = goal.getY();
                stopDist = 0f;
                lastAction = "auto_mine_travel";
            } else if (unit.mineTile != null) {
                lastAction = "mining";
            }
        }

        if (!Float.isNaN(destX) && !Float.isNaN(destY)) {
            float dx = destX - unit.x;
            float dy = destY - unit.y;
            float dist = Mathf.len(dx, dy);
            if (dist <= stopDist) {
                unit.vel.setZero();
                if (plan == null && !automaticMove) {
                    clearMoveTarget();
                    lastAction = "arrived";
                }
            } else {
                // Smooth velocity capped at 90% of unit.speed() to stay well within NetServer maxMove
                float speed = unit.speed() * 0.90f;
                float vx = (dx / dist) * speed;
                float vy = (dy / dist) * speed;
                unit.vel.set(vx, vy);
                unit.moveAt(Tmp.v1.set(vx, vy));
                unit.lookAt(destX, destY);
                unit.aim(destX, destY);
            }
        } else {
            unit.vel.scl(0.8f);
        }
    }
}
