package mcp;

/** 自主行为绑定当前实例的驱动器。具体启用条件由各行为模块校验。 */
final class AutonomyTools {
    private AutonomyTools() {}

    static void register(ToolRegistry.Builder tools, BotDriver driver) {
        tools.add("control_autonomy", driver::controlAutonomy,
            "Query, pause, resume or stop autonomous modes. Manual movement and construction are preserved.",
            """
            { "action": { "type": "string", "enum": [ "status", "pause", "resume", "stop" ] } }
            """);
        tools.add("set_guard", driver.duty::guard,
            "Hold a tile and return on respawn. Requires x,y when enabled. Replaces patrol. Configure targeting and firing separately.",
            """
            { "enabled": { "type": "boolean" },
             "x": { "type": "integer" },
             "y": { "type": "integer" },
             "radius": { "type": "integer", "minimum": 1, "maximum": 64, "default": 12 } }
            """, "enabled");
        tools.add("set_patrol", driver.duty::patrol,
            "Cycle between 2-16 tile pairs. Replaces guard. Does not enable firing.",
            """
            { "enabled": { "type": "boolean" },
             "points": { "type": "array", "minItems": 2, "maxItems": 16,
                        "items": { "type": "array", "items": { "type": "integer" }, "minItems": 2, "maxItems": 2 } },
             "radius": { "type": "integer", "minimum": 1, "maximum": 64, "default": 12 },
             "dwell_ticks": { "type": "integer", "minimum": 0, "maximum": 2147483647, "default": 0 } }
            """, "enabled");
        tools.add("set_auto_target", driver.combat::configure,
            "Aim locally, optionally fire or chase. For continuous defense set enabled:true, intercept:true, fire:true once. "
            + "Intercept tracks visible units around all friendly cores or tile x,y within protect_radius, flies in from anywhere, "
            + "overrides guard and chase bounds, pauses construction and resumes when clear. Only fire:true authorizes shooting.",
            """
            { "enabled": { "type": "boolean" },
             "fire": { "type": "boolean" },
             "intercept": { "type": "boolean", "default": false },
             "x": { "type": "integer", "description": "Optional protected tile with y, instead of cores." },
             "y": { "type": "integer" },
             "protect_radius": { "type": "number", "minimum": 1, "maximum": 128, "default": 32 },
             "chase": { "type": "boolean" },
             "chase_radius": { "type": "number", "minimum": 1, "maximum": 128, "default": 32 },
             "standoff": { "type": "number", "minimum": 0.25, "maximum": 0.95, "default": 0.8,
                           "description": "Desired distance as a fraction of weapon range." } }
            """, "enabled");
        tools.add("set_auto_retreat", driver.retreat::configure,
            "Withdraw a damaged flyer to a repair site, core or specified tile pair. Resume above the higher threshold.",
            """
            { "enabled": { "type": "boolean" },
             "retreat_pct": { "type": "number", "minimum": 0, "maximum": 100, "default": 30 },
             "resume_pct": { "type": "number", "minimum": 0, "maximum": 100, "default": 80 },
             "x": { "type": "integer" },
             "y": { "type": "integer" } }
            """, "enabled");
        tools.add("set_auto_mine", driver.miner::configure,
            "Mine as a flyer. Specify one item, stock targets, or neither for automatic selection.",
            """
            { "enabled": { "type": "boolean" },
             "item": { "type": "string" },
             "targets": { "type": "object", "minProperties": 1,
             "additionalProperties": { "type": "integer", "minimum": 1, "maximum": 2147483647 } } }
            """, "enabled");
        tools.add("rearm_turrets", driver.rearm::command,
            "EMERGENCY FALLBACK ONLY — never enable on core-area derelict turrets; locks builder unit out of building and mining. Prefer belt-fed turrets via plan_belted_defense. Preview or start recurring ammo runs. Provide x,y and exactly one item or an ordered items list. Prioritizes empty allied item turrets. Status and stop take only action. Requires a free airborne carrier.",
            """
            {"action":{"type":"string","enum":["preview","start","status","stop"],"default":"preview"},
             "x":{"type":"integer"},"y":{"type":"integer"},
             "radius":{"type":"integer","minimum":0,"maximum":128,"default":16},
             "item":{"type":"string"},"items":{"type":"array","minItems":1,"maxItems":16,"uniqueItems":true,"items":{"type":"string"}},
             "reserve":{"type":"integer","minimum":0,"maximum":2147483647,"default":0}}
            """);
        tools.add("supply_items", args -> driver.rearm.supplyCommand(driver.supply, args),
            "EMERGENCY FALLBACK ONLY — never enable on core-area derelict turrets; locks builder unit out of building and mining. Prefer conveyor belts via plan_belted_defense / route_conveyor. Preview or start a finite core delivery. Automatically caps amount to target remaining capacity and completes cleanly with reason=target_full if filled mid-run. Supply x,y,item,amount and optional reserve. For status or stop send only action.",
            """
            { "action": { "type": "string", "enum": [ "preview", "start", "status", "stop" ] },
             "x": { "type": "integer" },
             "y": { "type": "integer" },
             "item": { "type": "string" },
             "amount": { "type": "integer", "minimum": 1, "maximum": 2147483647 },
             "reserve": { "type": "integer", "minimum": 0, "maximum": 2147483647, "default": 0 } }
            """);
        tools.add("salvage_ruins", driver.salvage::command,
            "Preview neutral low-risk ruins for demolition. Call plan_repairs first to reclaim useful derelict drills/turrets/power nodes at ZERO cost; salvage only blocking or junk debris. Start dismantles one fixed batch. Status reads progress. Stop cancels pending salvage.",
            """
            { "action": { "type": "string", "enum": [ "preview", "start", "status", "stop" ] },
             "x": { "type": "integer" },
             "y": { "type": "integer" },
             "radius": { "type": "integer", "minimum": 0, "maximum": 128, "default": 32 },
             "limit": { "type": "integer", "minimum": 1, "maximum": 64, "default": 20 } }
            """);
    }
}
