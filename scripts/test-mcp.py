#!/usr/bin/env python3
"""在临时目录编译并测试独立的待命 MCP 实例，不连接游戏服。"""

from contextlib import closing
import http.client
from itertools import count
import json
import math
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
HOST = "127.0.0.1"


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def verify(port, token):
    ids = count(1)

    def rpc(method, params):
        request = {"jsonrpc": "2.0", "id": next(ids), "method": method, "params": params}
        with closing(http.client.HTTPConnection(HOST, port, timeout=12)) as conn:
            conn.request("POST", "/mcp", json.dumps(request), {
                "Content-Type": "application/json", "Authorization": "Bearer " + token,
            })
            response = conn.getresponse()
            check(response.status == 200, f"{method} HTTP {response.status}")
            body = json.loads(response.read())
        check(body.get("jsonrpc") == "2.0" and body.get("id") == request["id"] and "error" not in body, body)
        return body["result"]

    def call(name, arguments):
        result = rpc("tools/call", {"name": name, "arguments": arguments})
        content = result["content"][0]
        check(content["type"] == "text", result)
        return json.loads(content["text"])

    def analyze(arguments):
        return call("analyze_capacity", arguments)

    with closing(http.client.HTTPConnection(HOST, port, timeout=12)) as conn:
        conn.request("GET", "/health")
        response = conn.getresponse()
        check(response.status == 200, "health")
        health = json.loads(response.read())
    server = rpc("initialize", {"protocolVersion": "2025-03-26", "capabilities": {},
                                "clientInfo": {"name": "offline-test", "version": "1"}})["serverInfo"]
    check(health["ok"] and health["version"] and health["version"] == server["version"], (health, server))
    print("MCP version", server["version"])
    tools = rpc("tools/list", {})["tools"]
    schemas = {}
    for tool in tools:
        name, schema = tool["name"], tool["inputSchema"]
        check(isinstance(name, str) and name.strip() and name not in schemas, f"工具名无效或重复 {name!r}")
        required = schema.get("required", [])
        check(isinstance(required, list) and len(required) == len(set(required))
              and set(required) <= schema.get("properties", {}).keys(), tool)
        schemas[name] = schema
    for name in ("validate_plan", "execute_plan", "batch_build"):
        schema = schemas[name]
        check(schema["required"] == ["plans"], name)
        fields = schema["properties"]["plans"]["items"]["properties"]
        check({"bridge_to", "config_item", "config_unit", "config_logic"} <= fields.keys(), name)
    cfg_schema = schemas["configure_block"]
    check(set(cfg_schema["required"]) == {"x", "y"}, cfg_schema)
    check({"inspect", "set_item", "set_liquid", "set_unit", "set_unit_command",
           "power_link", "power_unlink", "bridge_link", "set_switch", "set_logic_template", "clear"}
          <= set(cfg_schema["properties"]["action"]["enum"]), cfg_schema)
    check("logic_template" in cfg_schema["properties"], cfg_schema)
    check(call("configure_block", {"x": 1, "y": 1})["ok"] is False, "configure_block requires game")
    check("allow_bridges" in schemas["route_conveyor"]["properties"], "allow_bridges")
    for name in ("set_guard", "set_patrol", "set_auto_target", "set_auto_retreat", "set_auto_mine"):
        check(schemas[name]["required"] == ["enabled"], name)
        check(call(name, {"enabled": False}).get("ok"), name)
        check(call(name, {"enabled": True}).get("ok") is False, name)
    check("targets" in schemas["set_auto_mine"]["properties"], "mining targets")
    check({"chase", "intercept", "fire", "x", "y", "protect_radius"}
          <= schemas["set_auto_target"]["properties"].keys(), "targeting")
    check(call("set_auto_target", {"enabled": True, "intercept": True, "fire": True}).get("ok") is False,
          "intercept requires a live unit")
    for name in ("supply_items", "salvage_ruins", "rearm_turrets"):
        check("status" in schemas[name]["properties"]["action"]["enum"], name)
        check(call(name, {"action": "status"})["ok"], name)
    check(call("control_autonomy", {"action": "stop"})["autonomy"]["stop_pending"] is False, "stop")
    status = call("get_status", {})
    check(status["game_over"] is False and status["result"] == "unknown"
          and status["winner_team"] is None and status["core_count"] is None, "standby outcome")
    check(not status["rearm"]["enabled"] and not status["rearm"]["active"], status["rearm"])
    check(not call("rearm_turrets", {"action": "start", "x": 1, "y": 1, "items": ["copper"]})["ok"], "no carrier")
    repair = schemas["plan_repairs"]["properties"]
    check(repair["plans"]["maxItems"] == 1024 and repair["limit"]["default"] == 20, repair)
    check(repair["include_derelict"]["type"] == "boolean" and repair["include_derelict"]["default"] is True, repair)
    check(repair["include_team"]["type"] == "boolean" and repair["include_team"]["default"] is True, repair)
    check(schemas["rearm_turrets"]["properties"]["radius"]["maximum"] == 128, schemas["rearm_turrets"])
    survey = schemas["survey_map"]
    check(not survey.get("required") and {"include_ascii", "ore_limit", "verify_seals"} <= survey["properties"].keys(), survey)
    s_off = call("survey_map", {})
    check(not s_off["ok"] and s_off["dry_run"] is True, s_off)
    belted = schemas["plan_belted_defense"]
    check(set(belted["required"]) == {"mode"}
          and belted["properties"]["mode"]["enum"] == ["front_line", "belt_aa", "seal_wall"]
          and belted["properties"]["auto_supply_ammo"]["default"] is True
          and {"segments", "snap_to_barrier", "block"} <= belted["properties"].keys(), belted)
    b_off = call("plan_belted_defense", {"mode": "front_line", "x": 10, "y": 10, "facing": 0})
    check(not b_off["ok"] and b_off["dry_run"] is True and b_off["queued"] == 0, b_off)
    b_aa_off = call("plan_belted_defense", {"mode": "belt_aa"})
    check(not b_aa_off["ok"] and b_aa_off["dry_run"] is True and b_aa_off["queued"] == 0, b_aa_off)
    b_seal_off = call("plan_belted_defense", {"mode": "seal_wall", "segments": [{"x1": 1, "y1": 1, "x2": 3, "y2": 1}]})
    check(not b_seal_off["ok"] and b_seal_off["dry_run"] is True and b_seal_off["queued"] == 0, b_seal_off)
    offline = call("plan_repairs", {"dry_run": False})
    check(not offline["ok"] and offline["dry_run"] and offline["queued"] == 0 and not offline["plans"], offline)
    check({"autonomy", "duty", "auto_retreat", "supply", "auto_mine", "auto_target", "salvage"} <= status.keys(), "modes")
    check(not status["connected"] and not status["duty"]["enabled"], "standby")
    check(not schemas["get_enemies"].get("required"), "enemy forecast needs no arguments")
    check("attack_recon" in schemas["get_enemies"]["properties"], "attack_recon schema")
    check(not call("get_enemies", {})["ok"], "enemy query without game")
    list_u = schemas["list_units"]
    check(not list_u.get("required") and {"unit_type", "include_factories"} <= list_u["properties"].keys(), list_u)
    check(not call("list_units", {})["ok"], "list_units without game")
    cmd_u = schemas["command_units"]
    check(cmd_u["required"] == ["action"]
          and cmd_u["properties"]["action"]["enum"] == ["move", "attack", "set_command", "set_stance", "set_rally"], cmd_u)
    check(not call("command_units", {"action": "move", "target_x": 1, "target_y": 1})["ok"], "command_units without game")
    audit = schemas["audit_power"]
    check(not audit.get("required") and set(audit["properties"]) == {"limit", "load_limit"}, audit)
    for key, maximum, default in (("limit", 32, 12), ("load_limit", 8, 4)):
        prop = audit["properties"][key]
        check(prop["minimum"] == 1 and prop["maximum"] == maximum and prop["default"] == default, prop)
    check(not call("audit_power", {})["ok"], "power audit without game")
    check(status["power"] == {"grids": 0, "produced_per_sec": 0, "needed_per_sec": 0}, status["power"])
    check(status["power_alert"] == {"deficit_grids": 0, "unpowered_loads": 0, "critical_affected": 0}, status["power_alert"])
    check(status["construction_task"]["state"] == "idle" and status["construction_task"]["task_id"] is None, status["construction_task"])
    blueprint = schemas["blueprint"]
    bp_props = blueprint["properties"]
    check(not blueprint.get("required")
          and bp_props["action"]["enum"] == ["list", "preview", "find_site", "logic_template"], blueprint)
    check(bp_props["template"]["enum"] == ["air_supply", "retreat_repair"], bp_props["template"])
    check(bp_props["rotation"]["minimum"] == 0 and bp_props["rotation"]["maximum"] == 3, bp_props["rotation"])
    check(bp_props["radius"]["minimum"] == 1 and bp_props["radius"]["maximum"] == 40
          and bp_props["radius"]["default"] == 24, bp_props["radius"])
    check(bp_props["category"]["enum"] == ["production", "power", "unit", "defense"], bp_props["category"])
    listed = call("blueprint", {"action": "list"})
    check(listed["ok"] is True and listed["in_game"] is False and listed["count"] == 21
          and len(listed["blueprints"]) == 21
          and len(listed["logic_templates"]) == 2, listed)
    no_ti = call("blueprint", {"action": "list", "no_titanium": True})
    check(no_ti["ok"] is True and no_ti["count"] == 14
          and all(not b["requires_titanium"] for b in no_ti["blueprints"]), no_ti)
    for bp_args in (
        {"action": "preview", "id": "silicon_4", "x": 10, "y": 10},
        {"action": "find_site", "id": "silicon_4", "x": 10, "y": 10},
    ):
        bp_off = call("blueprint", bp_args)
        check(not bp_off["ok"] and bp_off["dry_run"] and bp_off["queued"] == 0, bp_off)
    power = schemas["plan_power_link"]
    coords = {"from_x": 2, "from_y": 5, "x": 20, "y": 28}
    check(set(power["required"]) == {"x", "y"}, power)
    check(set(power["properties"]) == coords.keys() | {"redundant", "targets", "execute"}, power)
    check(all(power["properties"][k]["type"] == "integer" for k in coords), power)
    check(power["properties"]["redundant"]["type"] == "boolean"
          and power["properties"]["targets"]["type"] == "array", power)
    offline = call("plan_power_link", {"x": 20, "y": 28})
    check(not offline["ok"] and offline["dry_run"] and not offline["batch_ready"]
          and offline["queued"] == 0 and not offline["plans"] and not offline["steps"], offline)
    conduit = schemas["route_conduit"]
    check(set(conduit["required"]) == {"from_x", "from_y", "to_x", "to_y"}, conduit)
    check(conduit["properties"]["conduit"]["enum"] == ["conduit", "pulse-conduit"], conduit)
    check(conduit["properties"]["dry_run"]["default"] is True, conduit)
    c_off = call("route_conduit", {"from_x": 2, "from_y": 5, "to_x": 10, "to_y": 5})
    check(not c_off["ok"] and c_off["dry_run"] and c_off["queued"] == 0, c_off)
    check(call("inspect_task", {})["state"] == "idle", "inspect_task")
    resume = schemas["resume_task"]
    check(resume["required"] == ["task_id"] and resume["properties"] ==
          {"task_id": {"type": "integer", "minimum": 1}}, resume)
    check(not call("resume_task", {"task_id": 1})["ok"], "cannot resume without a task")
    check(call("inspect_task", {})["state"] == "idle", "failed resume left a task")
    check(call("sample_production", {})["status"] == "idle", "sample_production")
    for name in ("validate_plan", "execute_plan", "cancel_task", "plan_production",
                 "analyze_logistics", "trace_item_flow"):
        result = call(name, {})
        check(result.get("ok") is False and result.get("queued", 0) == 0, (name, result))
    funnel = schemas["plan_ground_funnel"]
    check(set(funnel["required"]) == {"gate_x", "gate_y", "axis", "segments"}, funnel)
    props = funnel["properties"]
    check(props["axis"]["enum"] == ["x", "y"] and props["width"]["default"] == 3, funnel)
    check(props["segments"]["maxItems"] == 6 and props["max_walls"]["maximum"] == 64, funnel)
    extra = props["other_gates"]
    check(extra["maxItems"] == 3 and set(extra["items"]["required"]) == {"gate_x", "gate_y", "axis"}, extra)
    offline = call("plan_ground_funnel", {"gate_x": 32, "gate_y": 23, "axis": "x", "dry_run": False,
                                         "other_gates": [{"gate_x": 32, "gate_y": 38, "axis": "x"}],
                                         "segments": [{"x1": 32, "y1": 11, "x2": 32, "y2": 13}]})
    check(not offline["ok"] and offline["dry_run"] and offline["queued"] == 0 and not offline["plans"], offline)
    air = schemas["plan_air_defense"]
    endpoints = {"from_x": 1, "from_y": 2, "to_x": 18, "to_y": 4}
    check(not air.get("required") and endpoints.keys() <= air["properties"].keys(), air)
    props = air["properties"]
    check(props["action"]["enum"] == ["plan", "audit"] and props["inner_radius"]["default"] == 40, air)
    points = props["inner_points"]
    check(points["maxItems"] == 32 and points["items"]["minItems"] == points["items"]["maxItems"] == 2, air)
    offline = call("plan_air_defense", {"action": "audit"})
    check(not offline["ok"] and offline["error"] == "not in game" and offline["dry_run"] and offline["queued"] == 0, offline)
    offline = call("plan_air_defense", dict(endpoints, dry_run=False, inner_points=[[2, 4]]))
    check(not offline["ok"] and offline["dry_run"] and not offline["batch_ready"]
          and offline["queued"] == 0 and not offline["plans"] and not offline["supply_items"], offline)
    coast = schemas["plan_coastal_defense"]
    check(set(coast["required"]) == {"x", "y"} and coast["properties"]["max_turrets"]["maximum"] == 12, coast)
    check(coast["properties"]["action"]["enum"] == ["plan", "audit"], coast)
    check(coast["properties"]["use_routes"]["default"] is True, coast)
    ground = schemas["plan_ground_defense"]
    for defense in (ground, coast):
        forward = defense["properties"]["forward"]
        check(forward["type"] == "boolean" and forward["default"] is True
              and "forward" not in defense.get("required", []), defense)
    props = ground["properties"]
    check(props["blackout"]["type"] == "boolean" and props["blackout"]["default"] is False, props)
    check(not ground.get("required") and {"x", "y"} <= props.keys(), ground)
    check(props["action"]["enum"] == ["plan", "audit"] and props["radius"]["default"] == 32, ground)
    check(props["max_turrets"]["maximum"] == 12 and props["dry_run"]["default"] is True, ground)
    for args in ({"action": "audit"}, {"dry_run": False}, {"blackout": True}):
        offline = call("plan_ground_defense", args)
        check(not offline["ok"] and offline["error"] == "not in game" and offline["dry_run"]
              and offline["queued"] == 0 and offline["plans"] == [] and offline["supply_items"] == [], offline)
    routes = schemas["predict_enemy_routes"]["properties"]
    check(routes["domain"]["enum"] == ["naval", "ground"] and "from_x" in routes and "to_y" in routes, routes)
    check(not call("predict_enemy_routes", {})["ok"], "route query without game")
    offline = call("plan_coastal_defense", {"x": 10, "y": 10})
    check(not offline["ok"] and offline["dry_run"] and offline["queued"] == 0 and offline["plans"] == [], offline)
    array = schemas["plan_factory_array"]
    crafters = call("get_recipes", {"filter": "crafters"})["blocks"]
    check(any(b["name"] == "silicon-smelter" for b in crafters)
          and all(b["kind"] == "crafter" for b in crafters), "crafter filter")
    for name, cost in (("duo", {"copper": 35}), ("hail", {"copper": 40, "graphite": 17}),
                       ("separator", {"copper": 30, "titanium": 25})):
        blocks = call("get_recipes", {"filter": name})["blocks"]
        check(any(b["name"] == name and b["kind"] == "cost_only" and b["cost"] == cost
                  for b in blocks), blocks)
    props = array["properties"]
    check(set(array["required"]) == {"x", "y", "product", "count"}, array)
    check(set(props["product"]["enum"]) == {"silicon", "graphite", "metaglass"}
          and props["count"]["maximum"] == 32 and props["rotation"]["maximum"] == 3
          and props["belt"]["enum"] == ["conveyor", "titanium-conveyor"], array)
    offline = call("plan_factory_array", {"x": 8, "y": 8, "product": "silicon", "count": 3, "dry_run": False})
    check(not offline["ok"] and offline["dry_run"] and not offline["executable"]
          and offline["queued"] == 0 and offline["plans"] == [], offline)
    field = schemas["plan_production"]
    check(set(field["required"]) == {"product"}, field)
    check("coal" in field["properties"]["product"]["enum"] and field["properties"]["max_drills"]["default"] == 24, field)
    packing = schemas["pack_drills"]["properties"]
    check("dry_run" in packing and packing["require_exit"]["default"] is True
          and packing["auto_build"]["default"] is False, "packing preview")
    check(not call("pack_drills", {"auto_build": True, "dry_run": True})["ok"], "packing while disconnected")
    check(call("audit_production", {})["ore_patches"] == [], "no ore patches in standby")
    capacity = schemas["analyze_capacity"]
    check(set(capacity["required"]) == {"product", "target_per_sec"}, capacity)
    check(capacity["properties"]["product"]["type"] == "string"
          and capacity["properties"]["target_per_sec"]["type"] == "number", capacity)

    target = {"product": "silicon", "target_per_sec": 1.5}
    result = analyze({**target, "supply": {"coal": 1.2, "sand": 3}})
    check(result["ok"] is True and result["bottlenecks"] == ["coal"], result)
    check(math.isclose(result["sustainable_per_sec"], 1.2)
          and math.isclose(result["efficiency_pct"], 80)
          and math.isclose(result["backlog_per_sec"]["sand"], 0.6), result)
    for invalid in ({"product": "silicon"}, {"target_per_sec": 1.5},
                    {"product": "silicon", "target_per_sec": 0}, {**target, "supply": {"coal": -1}}):
        error = analyze(invalid)
        check(error["ok"] is False and error.get("error"), (invalid, error))
    def rpc_raw(payload):
        with closing(http.client.HTTPConnection(HOST, port, timeout=12)) as conn:
            conn.request("POST", "/mcp", payload, {
                "Content-Type": "application/json", "Authorization": "Bearer " + token,
            })
            response = conn.getresponse()
            return response.status, json.loads(response.read())

    status_code, body = rpc_raw("null")
    check(status_code == 400 and body["error"]["code"] == -32600, body)
    status_code, body = rpc_raw("[1]")
    check(status_code == 400 and body["error"]["code"] == -32600, body)
    status_code, body = rpc_raw(json.dumps({"jsonrpc": "2.0", "id": 990, "method": 'bad"method'}))
    check(status_code == 200 and body["error"]["code"] == -32601 and 'bad"method' in body["error"]["message"], body)
    status_code, body = rpc_raw(json.dumps({"jsonrpc": "2.0", "id": 991, "method": "tools/call"}))
    check(status_code == 200 and body["error"]["code"] == -32602, body)
    status_code, body = rpc_raw(json.dumps({"jsonrpc": "2.0", "id": 992, "method": "tools/call",
                                            "params": {"name": "get_status", "arguments": [1, 2]}}))
    check(status_code == 200 and body["error"]["code"] == -32602, body)
    for bad_name, bad_args in (
        ("inspect_region", {}),
        ("queue_deconstruct", {}),
        ("move_to", {"x": 1.5, "y": 2}),
        ("route_conveyor", {"from_x": 1, "from_y": 1, "to_x": 2, "to_y": 2, "dry_run": "no"}),
        ("send_chat", {"message": 123}),
    ):
        err_resp = call(bad_name, bad_args)
        check(err_resp.get("ok") is False and err_resp.get("error"), (bad_name, err_resp))

    print(f"tools/list OK ({len(tools)})  tools/call analyze_capacity OK")


def wait_for_server(process, log, port):
    # 端口从预选到绑定之间可能被占用，只有本次子进程确认监听且待命后才发送请求。
    deadline = time.monotonic() + 30
    while process.poll() is None and time.monotonic() < deadline:
        output = log.read_text(encoding="utf-8", errors="replace")
        if f"http://{HOST}:{port}/mcp (auth=Bearer)" in output and "[Bot] Standby mode" in output:
            return
        time.sleep(0.1)
    raise RuntimeError("MCP 启动失败或超时\n" + log.read_text(encoding="utf-8", errors="replace")[-2000:])


def run(tmp):
    jar = Path(os.environ.get("MINDUSTRY_JAR", ROOT / "libs/server-release.jar")).resolve()
    if not jar.is_file():
        raise SystemExit("请设置 MINDUSTRY_JAR 指向 v160.9 依赖，或先运行 ./scripts/setup.sh。")
    # 仅保留工具搜索路径，避免继承自动连接、认证、模组和 JVM 注入参数。
    env = {"PATH": os.environ["PATH"], "HOME": str(tmp), "TMPDIR": str(tmp), "LANG": "C.UTF-8"}
    classes = tmp / "classes"
    sources = sorted((ROOT / "src/main/java").rglob("*.java"))
    subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "-cp", jar, "-d", classes,
                    *sources], cwd=tmp, env=env, check=True, timeout=60)
    with socket.socket() as sock:
        sock.bind((HOST, 0))
        port = sock.getsockname()[1]
    token = secrets.token_hex(32)
    env.update(MCP_HOST=HOST, MCP_PORT=str(port), MCP_TOKEN=token, BOT_NAME="TestBot")
    cmd = ["java", "-Xmx768m", f"-Duser.home={tmp}", f"-Djava.io.tmpdir={tmp}",
           "-cp", os.pathsep.join(map(str, (classes, jar))), "mcp.MindustryMcpServer"]
    log = tmp / "server.log"
    with log.open("wb") as stream:
        process = subprocess.Popen(cmd, cwd=tmp, env=env, stdout=stream, stderr=subprocess.STDOUT)
        try:
            wait_for_server(process, log, port)
            verify(port, token)
        finally:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def interrupted(signum, frame):
    raise SystemExit(128 + signum)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, interrupted)
    with tempfile.TemporaryDirectory(prefix="mindustry-mcp-") as directory:
        run(Path(directory))
