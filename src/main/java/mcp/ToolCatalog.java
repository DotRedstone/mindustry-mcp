package mcp;

import mcp.blueprint.BlueprintTools;
import mcp.combat.CombatTools;
import mcp.construction.BlockConfigTools;
import mcp.construction.BuildTools;
import mcp.construction.ConstructionTask;
import mcp.construction.RepairPlanner;
import mcp.defense.AirDefense;
import mcp.defense.BeltedDefense;
import mcp.defense.CoastalDefense;
import mcp.defense.EnemyRoutes;
import mcp.defense.GroundDefense;
import mcp.defense.GroundFunnel;
import mcp.defense.MapSurvey;
import mcp.logistics.ConduitRouter;
import mcp.logistics.ConveyorRouter;
import mcp.logistics.FlowAnalysis;
import mcp.mining.DrillPacking;
import mcp.power.PowerAudit;
import mcp.power.PowerLink;
import mcp.squad.SquadCommands;
import mcp.squad.SquadQuery;
import mcp.production.CapacityAnalysis;
import mcp.production.FactoryArray;
import mcp.production.ProductionPlanner;
import mcp.production.ProductionSampler;
import mcp.production.ProductionTools;
import mcp.world.WorldTools;

/** 按原有 tools/list 顺序注册。每个名称、处理方法和参数声明在同一处维护。 */
final class ToolCatalog {
    private ToolCatalog() {}

    static ToolRegistry create(MindustryMcpServer server, BotDriver driver) {
        var tools = new ToolRegistry.Builder();
        runtime(tools, server);
        combat(tools);
        squad(tools);
        AutonomyTools.register(tools, driver);
        world(tools);
        defense(tools);
        logistics(tools);
        production(tools);
        mining(tools);
        construction(tools);
        power(tools);
        blueprint(tools);
        interaction(tools, server);
        return tools.build();
    }

    private static void runtime(ToolRegistry.Builder tools, MindustryMcpServer server) {
        tools.add("connect", server::toolConnect,
            "Connect headless bot to a Mindustry v160.9 server (supports optional client mod strings like ['zoom+:1.0'])",
            "{\"host\":{\"type\":\"string\"},\"port\":{\"type\":\"integer\"},\"bot_name\":{\"type\":\"string\"},\"mods\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}}");
        tools.add("disconnect", args -> server.toolDisconnect(),
            "Disconnect from the current Mindustry server", "{}");
        tools.add("get_status", args -> server.toolGetStatus(),
            "Get connection, wave, map, bot and player coordinates/cursor, core_count, core items, power, queue size and game_over. Result is ongoing, victory, defeat or unknown. Pause and missing cores alone do not prove defeat.", "{}");
    }

    private static void combat(ToolRegistry.Builder tools) {
        tools.add("get_enemies", CombatTools::enemies,
            "List visible enemies near the bot or tile (x,y), with domain, range, targets and coordinates. Optional radius in tiles. Separately check next_wave for the global timer, estimated ground/naval/air totals and entry points. Set attack_recon=true on attack maps to inspect enemy cores, power nodes, factories and turret gap bearings.",
            "{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"},\"radius\":{\"type\":\"integer\",\"minimum\":0},\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":100},\"include_buildings\":{\"type\":\"boolean\"},\"attack_recon\":{\"type\":\"boolean\",\"default\":false}}");
    }

    private static void squad(ToolRegistry.Builder tools) {
        tools.add("list_units", SquadQuery::listUnits,
            "Read-only. Summarize friendly units by type (commandable, player/logic controlled, damaged HP), list matching units with command/stances/flag, and list friendly unit factories/reconstructors with rally points.",
            """
            {"unit_type":{"type":"string"},
             "x":{"type":"integer"},"y":{"type":"integer"},
             "radius":{"type":"integer","minimum":1,"maximum":256,"default":256},
             "limit":{"type":"integer","minimum":1,"maximum":100,"default":40},
             "include_factories":{"type":"boolean","default":true}}
            """);
        tools.add("command_units", SquadCommands::command,
            "Command friendly units via vanilla v8 RTS protocol (Call.commandUnits / setUnitCommand / setUnitStance / commandBuilding). Excludes player units and LogicAI-controlled units by default. Use set_command repair/rebuild for poly/mega, mine for mono, set_rally for factories.",
            """
            {"action":{"type":"string","enum":["move","attack","set_command","set_stance","set_rally"]},
             "unit_ids":{"type":"array","minItems":1,"maxItems":128,"items":{"type":"integer"}},
             "unit_type":{"type":"string"},
             "x":{"type":"integer"},"y":{"type":"integer"},
             "radius":{"type":"integer","minimum":1,"maximum":256,"default":48},
             "limit":{"type":"integer","minimum":1,"maximum":128,"default":64},
             "include_logic_controlled":{"type":"boolean","default":false},
             "target_x":{"type":"integer"},"target_y":{"type":"integer"},
             "target_unit_id":{"type":"integer"},
             "queue":{"type":"boolean","default":false},
             "command":{"type":"string"},
             "stance":{"type":"string"},
             "enabled":{"type":"boolean","default":true},
             "factory_x":{"type":"integer"},"factory_y":{"type":"integer"},
             "dry_run":{"type":"boolean","default":false}}
            """, "action");
    }

    private static void power(ToolRegistry.Builder tools) {
        tools.add("audit_power", PowerAudit::audit,
            "Read-only. Audit friendly grids, production and demand per game second, storage and affected loads. Inspect critical_affected, requesting and truncated. Verify routes with plan_power_link.",
            """
            {"limit":{"type":"integer","minimum":1,"maximum":32,"default":12},
             "load_limit":{"type":"integer","minimum":1,"maximum":8,"default":4}}
            """);
        tools.add("plan_power_link", PowerLink::plan,
            "Read-only by default. Plan neat orthogonal straight power spines (with minimal L-bends) and multi-target trunk reuse from a friendly online generator, battery or power node (omit from_x,from_y to auto-pick the nearest online source) to consumer (x,y) or multiple targets. Set redundant=true to plan disjoint backup relays or detect/bypass single points of failure. Pass execute=true to start or FIFO-queue construction directly without copying plans. Check connected and target.delivery.",
            """
            {"from_x":{"type":"integer"},"from_y":{"type":"integer"},"x":{"type":"integer"},"y":{"type":"integer"},
             "redundant":{"type":"boolean","default":false},
             "targets":{"type":"array","minItems":1,"maxItems":8,"items":{"type":"object","required":["x","y"],"properties":{"x":{"type":"integer"},"y":{"type":"integer"}}}},
             "execute":{"type":"boolean","default":false,"description":"Directly start or FIFO-queue the validated construction task (no need to copy plans into execute_plan)."}}
            """, "x", "y");
    }

    private static void blueprint(ToolRegistry.Builder tools) {
        tools.add("blueprint", BlueprintTools::handle,
            "Read-only by default Serpulo schematic library (21 simulation-verified production, power, unit-factory and blackout-proof defense blueprints), custom Base64 import, and controlled mlog logic processor templates (air_supply, retreat_repair; free-form mlog code is forbidden). For steam_coal_2/steam_coal_4 on find_site, omit x,y to auto-select the best safe shallow-water shore near coal and auto-attach coal drills + isolated belt (auto_supply defaults to true). For category=defense, find_site requires explicit front-line x,y and rotation (never place next to core); immediately connect all returned input ports. Pass execute=true on preview/find_site to start or FIFO-queue construction directly without copying plans into execute_plan.",
            """
            {"action":{"type":"string","enum":["list","preview","find_site","logic_template"],"default":"list"},
             "id":{"type":"string","description":"Built-in blueprint id (mutually exclusive with schematic)."},
             "schematic":{"type":"string","description":"Native Mindustry Base64 schematic string (bXNja...)."},
             "category":{"type":"string","enum":["production","power","unit","defense"]},
             "product":{"type":"string"},
             "no_titanium":{"type":"boolean"},
             "x":{"type":"integer"},"y":{"type":"integer"},
             "rotation":{"type":"integer","minimum":0,"maximum":3},
             "radius":{"type":"integer","minimum":1,"maximum":40,"default":24},
             "allow_merge":{"type":"boolean","default":false},
             "auto_supply":{"type":"boolean","description":"Auto-attach local coal drills and isolated belt on find_site (defaults to true for steam_coal_*)."},
             "template":{"type":"string","enum":["air_supply","retreat_repair"]},
             "processor":{"type":"string","enum":["micro-processor","logic-processor"],"default":"micro-processor"},
             "unit":{"type":"string"},"item":{"type":"string"},
             "target_x":{"type":"integer"},"target_y":{"type":"integer"},
             "retreat_pct":{"type":"integer","minimum":10,"maximum":80,"default":40},
             "resume_pct":{"type":"integer","minimum":20,"maximum":100,"default":90},
             "repair_x":{"type":"integer"},"repair_y":{"type":"integer"},
             "flag":{"type":"integer","minimum":1,"maximum":99999999},
             "dry_run":{"type":"boolean","default":true,"description":"Always previews unless execute=true."},
             "execute":{"type":"boolean","default":false,"description":"Directly start or FIFO-queue the validated construction task (no need to copy plans into execute_plan)."}}
            """);
    }

    private static void world(ToolRegistry.Builder tools) {
        tools.add("find_ores", WorldTools::findOres,
            "Find ore clusters on the map (copper, lead, coal, titanium, thorium, scrap, sand), sorted by distance to (x,y) or Core",
            "{\"item\":{\"type\":\"string\"},\"limit\":{\"type\":\"integer\"},\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"}}");
        tools.add("inspect_region", WorldTools::inspectRegion,
            "Inspect ASCII grid and terrain including shallow and deep water, logistics symbols, bridge endpoints and item filters",
            "{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"},\"radius\":{\"type\":\"integer\"},\"include_items\":{\"type\":\"boolean\"}}");
    }

    private static final String GATE_FIELDS = """
        "gate_x":{"type":"integer"},"gate_y":{"type":"integer"},
        "axis":{"type":"string","enum":["x","y"],"description":"Direction of travel through the gate."},
        "width":{"type":"integer","minimum":1,"maximum":15,"default":3}
        """;

    private static void defense(ToolRegistry.Builder tools) {
        tools.add("survey_map", MapSurvey::survey,
            "Read-only whole-map survey and seal verification. Without verify_seals returns map_size, core, spawns, drop_zone_radius_tiles, wave schedule (has_naval_waves), enemy ground/naval routes, natural chokepoints (excluding near-core pseudo-chokes, with facing, seal_segment, nearest_copper/coal), global 8-connected Dinic vertex min-cut recommended_fronts (with wing_seals), recommended_seals (strict {x1,y1,x2,y2} segments for seal_wall/verify_seals), recommended_coastal_fronts (shoreline naval defenses near core), recommended_air_fronts (forward perimeter scatter AA set-cover wrapping all safe industry, wall_layers=0), air_perimeter_coverage_pct, forward_seals_verified, recommended_power_sites (safe shallow water near coal), ore clusters (with safe_zone), sand flats, shallow water near coal, derelict ruins and a 60x60 macro ASCII map. Pass verify_seals (1..24 [{x1,y1,x2,y2}]) to run exact BFS leak detection with suggested_snap endpoints.",
            """
            {"include_ascii":{"type":"boolean","default":true},
             "ore_limit":{"type":"integer","minimum":1,"maximum":64,"default":32},
             "verify_seals":{"type":"array","minItems":1,"maxItems":24,"items":{"type":"object","required":["x1","y1","x2","y2"],"properties":{
               "x1":{"type":"integer"},"y1":{"type":"integer"},"x2":{"type":"integer"},"y2":{"type":"integer"}}}}}
            """);
        tools.add("plan_belted_defense", BeltedDefense::plan,
            "Algorithmic defense planner (preview by default; pass execute=true to start or FIFO-queue construction directly without copying plans). Use mode=front_line with x,y,facing (from survey_map.recommended_fronts or recommended_air_fronts with wall_layers=0) to generate walls + menders + zero-backflow underflow-gate zipper turrets; auto_supply_ammo defaults to true and bundles local copper/lead drills (or coal drill + graphite-press for hail) and isolated bridged ammo belts into one task (fails closed with ok=false when no ammo route exists; skips menders cleanly when core lead < 25). Use mode=belt_aa (x,y optional: auto-scans all friendly lead/metaglass/scrap belts; set spread=true to distribute scatter AA across all ammo belts wrapping unprotected factories/generators/core/drills with overflow back to core). Use mode=seal_wall with segments (1..24 {x1,y1,x2,y2}, e.g. survey_map.recommended_seals directly) to snap and rasterize side-passage and wing sealing walls.",
            """
            {"mode":{"type":"string","enum":["front_line","belt_aa","seal_wall"]},
             "x":{"type":"integer"},"y":{"type":"integer"},
             "facing":{"type":"integer","minimum":0,"maximum":3},
             "width":{"type":"integer","minimum":3,"maximum":16,"default":8},
             "turret":{"type":"string","enum":["duo","hail","scatter","arc"],"default":"duo"},
             "wall_layers":{"type":"integer","minimum":0,"maximum":2,"default":1},
             "menders":{"type":"boolean","default":true},
             "auto_supply_ammo":{"type":"boolean","default":true},
             "count":{"type":"integer","minimum":1,"maximum":16,"default":3},
             "side":{"type":"string","enum":["auto","left","right"],"default":"auto"},
             "spread":{"type":"boolean","default":false,"description":"For belt_aa: distribute scatter AA across all friendly lead/metaglass/scrap belts to wrap unprotected assets and flight rays."},
             "segments":{"type":"array","minItems":1,"maxItems":24,"items":{"type":"object","required":["x1","y1","x2","y2"],"properties":{
               "x1":{"type":"integer"},"y1":{"type":"integer"},"x2":{"type":"integer"},"y2":{"type":"integer"}}}},
             "snap_to_barrier":{"type":"boolean","default":true},
             "block":{"type":"string","enum":["copper-wall","copper-wall-large"],"default":"copper-wall"},
             "dry_run":{"type":"boolean","default":true,"description":"Always previews unless execute=true."},
             "execute":{"type":"boolean","default":false,"description":"Directly start or FIFO-queue the validated construction task (no need to copy plans into execute_plan)."}}
            """, "mode");
        tools.add("predict_enemy_routes", EnemyRoutes::predict,
            "Trace static wave-team ground or naval flow from visible units and hypothetical spawn offsets. Optional coordinate pairs override start or destination. No aircraft, crowd avoidance or live damage simulation.",
            """
            {"domain":{"type":"string","enum":["naval","ground"],"default":"naval"},
             "from_x":{"type":"integer"},"from_y":{"type":"integer"},
             "to_x":{"type":"integer"},"to_y":{"type":"integer"}}
            """);
        tools.add("plan_ground_defense", GroundDefense::plan,
            "Audit and emergency fallback tool only — produces bare un-belted turrets requiring manual ammo. For main front-line defenses always use survey_map.recommended_fronts + plan_belted_defense(mode=front_line) first. Always pass explicit front-line x,y (omitting defaults to core with a warning). Compare current with without_power, inspect warnings/ready_turrets/unready_turrets/outside_routes/nearest_core_gap. Use blackout=true to audit/plan backup fire that needs no electricity.",
            """
            {"action":{"type":"string","enum":["plan","audit"],"default":"plan"},
             "x":{"type":"integer"},"y":{"type":"integer"},
             "radius":{"type":"integer","minimum":6,"maximum":40,"default":32},
             "blackout":{"type":"boolean","default":false,"description":"Plan from loaded ground defenses that need no power. Does not change the grid."},
             "forward":{"type":"boolean","default":true,"description":"Favor earlier continuous fire within the selected area. Does not move the search center."},
             "max_turrets":{"type":"integer","minimum":1,"maximum":12,"default":6},
             "dry_run":{"type":"boolean","default":true,"description":"Always previews, even if false."}}
            """);
        tools.add("plan_ground_funnel", GroundFunnel::plan,
            "Preview side walls while keeping one to four ground passages open. Compare before/after for all sampled origins and original targets. Check crossfire_ready separately. Build and load flank guns before confirming walls. Never queues.",
            "{" + GATE_FIELDS + ",\"other_gates\":{\"type\":\"array\",\"maxItems\":3,\"items\":{\"type\":\"object\","
            + "\"required\":[\"gate_x\",\"gate_y\",\"axis\"],\"properties\":{" + GATE_FIELDS + """
            }}},
            "segments":{"type":"array","minItems":1,"maxItems":6,"items":{"type":"object",
            "properties":{"x1":{"type":"integer"},"y1":{"type":"integer"},"x2":{"type":"integer"},"y2":{"type":"integer"}},
            "required":["x1","y1","x2","y2"]}},
            "max_walls":{"type":"integer","minimum":1,"maximum":64,"default":64},
            "from_x":{"type":"integer"},"from_y":{"type":"integer"},"to_x":{"type":"integer"},"to_y":{"type":"integer"},
            "dry_run":{"type":"boolean","default":true,"description":"Always previews, even if false."}}
            """, "gate_x", "gate_y", "axis", "segments");
        tools.add("plan_air_defense", AirDefense::plan,
            "Audit and emergency fallback tool only — produces bare un-belted guns requiring manual lead. For automated anti-air always use survey_map.recommended_air_fronts + plan_belted_defense(mode=front_line/belt_aa, spread=true) first. Call action=audit with no endpoints to audit full-base industry_perimeter interception (core, generators, factories, drills, min_fire_chord_tiles, exposed_total). With endpoints, also checks line continuous, gaps and inner_uncovered.",
            """
            {"action":{"type":"string","enum":["plan","audit"],"default":"plan"},
             "from_x":{"type":"integer"},"from_y":{"type":"integer"},"to_x":{"type":"integer"},"to_y":{"type":"integer"},
             "inner_x":{"type":"integer"},"inner_y":{"type":"integer"},
             "inner_radius":{"type":"integer","minimum":1,"maximum":80,"default":40},
             "inner_points":{"type":"array","maxItems":32,"items":{"type":"array","minItems":2,"maxItems":2,"items":{"type":"integer"}}},
             "max_turrets":{"type":"integer","minimum":1,"maximum":12,"default":6},
             "dry_run":{"type":"boolean","default":true,"description":"Always previews, even if false."}}
            """);
        tools.add("plan_coastal_defense", CoastalDefense::plan,
            "Preview shore guns, walls and ammo. Check ground_current and ground_routes for land flanks before building. Preserve sampled land corridors. Audit naval outside_routes and first_distance_tiles. Air coverage is over water only. Load and audit again.",
            """
            {"action":{"type":"string","enum":["plan","audit"],"default":"plan"},
             "x":{"type":"integer"},"y":{"type":"integer"},
             "radius":{"type":"integer","minimum":6,"maximum":40,"default":24},
             "use_routes":{"type":"boolean","default":true},
             "forward":{"type":"boolean","default":true,"description":"Favor earlier continuous fire along predicted naval routes within the selected area. Requires use_routes."},
             "max_turrets":{"type":"integer","minimum":1,"maximum":12,"default":6}}
            """, "x", "y");
    }

    private static void logistics(ToolRegistry.Builder tools) {
        tools.add("analyze_logistics", FlowAnalysis::analyze,
            "Inspect nearby item flow and possible conflicts. Optional plans overlay only, without queuing.",
            "{" + FLOW_FIELDS + ",\"radius\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":32,\"default\":10}}", "x", "y");
        tools.add("trace_item_flow", FlowAnalysis::trace,
            "Trace possible outputs from a friendly building, optionally for a specific item. Does not measure throughput.",
            "{" + FLOW_FIELDS + ",\"item\":{\"type\":\"string\"}}", "x", "y");
    }

    private static void production(ToolRegistry.Builder tools) {
        tools.add("get_recipes", ProductionTools::getRecipes,
            "Get base rates and costs. Filter by block name substring, crafters (GenericCrafter) or logistics (routing and bridge rules). Exact names also return cost_only for other blocks.",
            "{\"filter\":{\"type\":\"string\"}}");
        tools.add("analyze_capacity", CapacityAnalysis::analyze,
            "Estimate steady-state output, bottlenecks and backlog from total rates per second. Omitted supplies are unknown. Does not measure live production.",
            """
            {"product":{"type":"string","enum":["silicon","graphite","metaglass","copper","lead"]},
             "target_per_sec":{"type":"number","exclusiveMinimum":0},
             "factory_count":{"type":"integer","minimum":1,"maximum":2147483647},
             "supply":{"type":"object","description":"Total raw item rates per second, keyed by recipe input name.",
                       "additionalProperties":{"type":"number","minimum":0}},
             "power_available_per_sec":{"type":"number","minimum":0}}
            """, "product", "target_per_sec");
        tools.add("audit_production", ProductionTools::auditProduction,
            "Check ore_patches for underdeveloped mines even when drills run at 100%. Audit efficiency, power, empty liquid inputs and unavailable filtered fuel on generators, blocked outputs and core leaks.", "{}");
        tools.add("sample_production", ProductionSampler::sample,
            "Observe drills and crafters over game ticks. Start requires x,y. Default status reads the current window. Samples reflect activity and stock, not measured throughput.",
            """
            {"action":{"type":"string","enum":["start","status","stop"]},
             "x":{"type":"integer"},"y":{"type":"integer"},
             "radius":{"type":"integer","minimum":0,"maximum":48,"default":12},
             "window_ticks":{"type":"integer","minimum":60,"maximum":10800,"default":1800},
             "limit":{"type":"integer","minimum":1,"maximum":32,"default":16}}
            """);
        tools.add("plan_factory_array", FactoryArray::plan,
            "Use product (silicon, graphite or metaglass) and count. Preview aligned factory rows with separate ingredient ports and an opposite product belt. x,y is the first outer input, rotation is the flow direction (0 east, 1 north, 2 west, 3 south). Rows extend to the left of flow and split by belt capacity. Connect each group's ports and required power separately. For a routed mine-to-core plan use plan_production.",
            """
            {"x":{"type":"integer"},"y":{"type":"integer"},
             "product":{"type":"string","enum":["silicon","graphite","metaglass"]},
             "count":{"type":"integer","minimum":1,"maximum":32},
             "rotation":{"type":"integer","minimum":0,"maximum":3,"default":0},
             "belt":{"type":"string","enum":["conveyor","titanium-conveyor"],"default":"conveyor"},
             "dry_run":{"type":"boolean","default":true,"description":"Always previews, even if false."}}
            """, "x", "y", "product", "count");
        tools.add("plan_production", ProductionPlanner::plan,
            "Ores never deplete and drills are cheap — start by saturating entire base copper/lead/coal patches (omit target_per_sec) instead of placing 1-2 drills, and keep calling to auto-advance across all safe unsaturated patches (up to 48 clusters, max route length 380 tiles covering far corners of north and south islands). In ore field mode x,y may be omitted to auto-pick the best reachable safe patch (auto-upgrading to pneumatic-drill when graphite >= 120) and wire up existing unconnected drills of the same ore to core/storage. Routes use terrain-aware walk heuristics, cross up to 2 perpendicular existing friendly conveyors via junction, merge onto existing same-item core belts with spare capacity (setting allow_merge=true), and automatically attach core-adjacent container (when titanium available) or distributor/router collectors (zero titanium) when core faces run low. For crafted products (graphite, silicon, metaglass) with target_per_sec, x,y may also be omitted to auto-pick a safe coal/lead+sand cluster and auto-wire drills, factories and output belts back to core. Pass execute=true to directly start or FIFO-queue construction without copying plans into execute_plan. Inspect coverage, lanes, allow_merge, added_collectors, merged_existing_routes and stop_reason, then verify after build with audit_production/analyze_logistics. At 6 silicon/s first try four smelters together between opposing coal and sand deposits with dedicated input belts. Only matching items bound for the same destination may share new belts. Preserve allow_merge when validating plans. Preview by default.",
            """
            {"product":{"type":"string","enum":["silicon","graphite","metaglass","copper","lead","coal","titanium","thorium","scrap","sand"]},
             "target_per_sec":{"type":"number","exclusiveMinimum":0,"maximum":24,"description":"Required for crafted products. Omit to expand ore production."},
             "drill":{"type":"string","enum":["mechanical-drill","pneumatic-drill","laser-drill"],"description":"Ore field only."},
             "max_drills":{"type":"integer","minimum":1,"maximum":24,"default":24,"description":"Ore field only."},
             "x":{"type":"integer"},"y":{"type":"integer"},
             "radius":{"type":"integer","minimum":1,"maximum":40,"default":18},
             "to_x":{"type":"integer"},"to_y":{"type":"integer"},
             "execute":{"type":"boolean","default":false,"description":"Directly start or FIFO-queue the validated construction task (no need to copy plans into execute_plan)."}}
            """, "product");
    }

    private static void mining(ToolRegistry.Builder tools) {
        tools.add("pack_drills", DrillPacking::pack,
            "Drills are cheap and ores never deplete — saturate entire patches. Prefer paired rows of fully productive drills with open exits. Add at most two partial drills, each at least half productive and near an outlet. Check full_drills, partial_drills, efficiency_pct, coverage_pct and stop_reason. Does NOT build belts; prefer plan_production (omit target_per_sec) first for routed extraction + belts back to core.",
            """
            {"item":{"type":"string"},"drill":{"type":"string"},"x":{"type":"integer"},"y":{"type":"integer"},
             "radius":{"type":"integer","minimum":0,"maximum":35,"default":18},
             "max_drills":{"type":"integer","minimum":0,"default":12},"require_exit":{"type":"boolean","default":true},
             "avoid_core":{"type":"boolean"},"auto_build":{"type":"boolean","default":false},"dry_run":{"type":"boolean"}}
            """);
    }

    private static void construction(ToolRegistry.Builder tools) {
        tools.add("plan_repairs", RepairPlanner::plan,
            "Reclaim useful Team.derelict drills/turrets/power nodes at ZERO resource cost first (include_derelict defaults to true) before salvaging junk ruins. Pass include_team=false to reclaim ONLY free 0-cost derelict ruins without touching old team rebuild ghosts. Also previews missing friendly defenses and broken supply lines from visible team rebuild records or supplied plans. Defaults to the unit position. Check skipped[].detail and power_nodes for historical links. Pass execute=true to start or FIFO-queue construction directly without copying plans. Preview by default.",
            """
            {"x":{"type":"integer"},"y":{"type":"integer"},
             "radius":{"type":"integer","minimum":0,"maximum":128,"default":32},
             "limit":{"type":"integer","minimum":1,"maximum":64,"default":20},
             "include_derelict":{"type":"boolean","default":true},
             "include_team":{"type":"boolean","default":true},
             "execute":{"type":"boolean","default":false,"description":"Directly start or FIFO-queue the validated construction task (no need to copy plans into execute_plan)."},
             "plans":{"type":"array","maxItems":1024,"items":
            """ + PLAN_ITEM + "}," + BUILD_FLAGS + "}");
        tools.add("queue_build", BuildTools::queueBuild,
            "Validate and queue one plan. Specify at most one of bridge_to (absolute tile), config_item, config_unit or config_logic when applicable.",
            SINGLE_PROPS, "x", "y", "block");
        tools.add("batch_build", BuildTools::batchBuild,
            "Append to the current unit only. Check unit_id, queue_before, queue_after and queued. Use execute_plan for recoverable construction. Keep inputs off the factory until the final inward step. allow_merge cannot override feedback or mixed outputs. Each plan accepts at most one of bridge_to, config_item, config_unit or config_logic.",
            BATCH_PROPS, "plans");
        tools.add("configure_block", BlockConfigTools::configure,
            "Inspect or configure a completed friendly building via Call.tileConfig. Supports set_item, set_liquid, set_unit, set_unit_command, power_link, power_unlink, bridge_link, set_switch, set_logic_template and clear. Use dry_run=true to preview.",
            """
            {"action":{"type":"string","enum":["inspect","set_item","set_liquid","set_unit","set_unit_command","power_link","power_unlink","bridge_link","set_switch","set_logic_template","clear"],"default":"inspect"},
             "x":{"type":"integer"},"y":{"type":"integer"},
             "item":{"type":"string"},"liquid":{"type":"string"},
             "unit":{"type":"string"},"command":{"type":"string"},
             "target_x":{"type":"integer"},"target_y":{"type":"integer"},
             "enabled":{"type":"boolean"},"logic_template":{"type":"object"},"dry_run":{"type":"boolean","default":false}}
            """, "x", "y");
        tools.add("validate_plan", ConstructionTask::validate,
            "Check placement, costs, producer side dumps and first construction batch without queuing. Skips matching buildings.", TASK_PROPS, "plans");
        tools.add("execute_plan", ConstructionTask::execute,
            "Build and verify in batches. Save task_id. After a unit change check inspect_task, then resume_task or cancel_task before starting another task. dry_run only previews.", TASK_PROPS, "plans");
        tools.add("inspect_task", ConstructionTask::inspect,
            "Check construction progress and conflicts. A paused running task continues automatically. For invalidated tasks check resumable and current_unit_id.", TASK_ID_PROPS);
        tools.add("resume_task", ConstructionTask::resume,
            "Revalidate and continue the interrupted execute_plan task on the current builder in this match. Requires its task_id. Does not replay batch_build.", TASK_ID_PROPS, "task_id");
        tools.add("cancel_task", ConstructionTask::cancel,
            "Cancel a running or interrupted construction task. Built structures remain. Pass task_id to guard against stale requests.", TASK_ID_PROPS);
        tools.add("queue_deconstruct", BuildTools::queueDeconstruct,
            "Queue deconstruction of a tile",
            "{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"}}");
        tools.add("route_conveyor", ConveyorRouter::route,
            "Route from a free pickup tile, an allied drill/single-output producer, or an existing belt (keeps direction), and pass safely alongside same-ore drills. Target a building to feed it, or an empty tile to end there. Avoid mixed side inputs and queued plans. dry_run previews plans. allow_junctions defaults to true for straight crossings. Enable allow_bridges for at most one new pair of item bridges. Set allow_merge=true to intentionally merge onto an existing matching belt.",
            "{\"from_x\":{\"type\":\"integer\"},\"from_y\":{\"type\":\"integer\"},\"to_x\":{\"type\":\"integer\"},\"to_y\":{\"type\":\"integer\"},\"dry_run\":{\"type\":\"boolean\"},\"allow_junctions\":{\"type\":\"boolean\"},\"allow_bridges\":{\"type\":\"boolean\",\"default\":false},\"allow_merge\":{\"type\":\"boolean\",\"default\":false}}");
        tools.add("route_conduit", ConduitRouter::route,
            "Route isolated conduit or pulse-conduit from a pump, crafter, conduit or free tile to a liquid consumer or empty tile. Prevents mixing different liquids. Defaults to dry_run=true. Supports liquid-junction straight crossings and up to one pair of bridge-conduit.",
            """
            {"from_x":{"type":"integer"},"from_y":{"type":"integer"},"to_x":{"type":"integer"},"to_y":{"type":"integer"},
             "conduit":{"type":"string","enum":["conduit","pulse-conduit"],"default":"conduit"},
             "liquid":{"type":"string"},
             "allow_junctions":{"type":"boolean","default":true},
             "allow_bridges":{"type":"boolean","default":false},
             "dry_run":{"type":"boolean","default":true}}
            """, "from_x", "from_y", "to_x", "to_y");
    }

    private static void interaction(ToolRegistry.Builder tools, MindustryMcpServer server) {
        tools.add("move_to", server::toolMoveTo,
            "Fly the bot unit smoothly to a tile coordinate",
            "{\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"}}");
        tools.add("send_chat", server::toolSendChat,
            "Send an in-game chat message",
            "{\"message\":{\"type\":\"string\"}}");
    }

    private static final String TASK_ID_PROPS = "{\"task_id\":{\"type\":\"integer\",\"minimum\":1}}";
    private static final String PLAN_FIELDS = """
        "x":{"type":"integer"},"y":{"type":"integer"},"block":{"type":"string"},
        "rotation":{"type":"integer","minimum":0,"maximum":3},"rot":{"type":"integer","minimum":0,"maximum":3},
        "bridge_to":{"type":"array","items":{"type":"integer"},"minItems":2,"maxItems":2},
        "config_item":{"type":"string"},"config_unit":{"type":"string"},"config_logic":{"type":"object"}
        """;
    private static final String PLAN_ITEM = "{\"type\":\"object\",\"required\":[\"x\",\"y\",\"block\"],\"properties\":{" + PLAN_FIELDS + "}}";
    private static final String FLOW_FIELDS = "\"x\":{\"type\":\"integer\"},\"y\":{\"type\":\"integer\"},"
        + "\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":128,\"default\":96},"
        + "\"max_nodes\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":256,\"default\":256},"
        + "\"plans\":{\"type\":\"array\",\"maxItems\":512,\"items\":" + PLAN_ITEM + "}";
    private static final String BUILD_FLAGS = "\"allow_merge\":{\"type\":\"boolean\"},\"dry_run\":{\"type\":\"boolean\"}";
    private static final String SINGLE_PROPS = "{" + PLAN_FIELDS + "," + BUILD_FLAGS + "}";
    private static final String BATCH_PROPS = "{\"plans\":{\"type\":\"array\",\"items\":" + PLAN_ITEM + "}," + BUILD_FLAGS + "}";
    private static final String TASK_PROPS = "{\"plans\":{\"type\":\"array\",\"minItems\":1,\"maxItems\":1024,\"items\":" + PLAN_ITEM
        + "},\"batch_size\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":64,\"default\":8}," + BUILD_FLAGS + "}";
}
