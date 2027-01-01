#!/usr/bin/env python3
"""编译并运行只监听回环地址的开发实例，或向该实例调用 MCP 工具。"""

import http.client
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
DEV = ROOT / "build" / "dev"
TOKEN = DEV / ".token"
HOST = "127.0.0.1"
PORT = int(os.environ.get("DEV_MCP_PORT", "8767"))


def run():
    jar = Path(os.environ.get("MINDUSTRY_JAR", ROOT / "libs/server-release.jar")).resolve()
    if not jar.is_file():
        sys.exit("请先运行 ./scripts/setup.sh，或设置 MINDUSTRY_JAR 指向 v160.9 依赖。")
    os.umask(0o077)
    DEV.mkdir(parents=True, exist_ok=True)
    if not TOKEN.exists():
        with TOKEN.open("x") as f:
            f.write(secrets.token_hex(32))
    token = TOKEN.read_text().strip()
    if not token:
        sys.exit("开发实例的令牌文件为空。")
    classes = DEV / "classes"
    classes.mkdir(exist_ok=True)
    sources = sorted((ROOT / "src/main/java").rglob("*.java"))
    subprocess.run(["javac", "--release", "17", "-cp", jar, "-d", classes, *sources], check=True)
    env = dict(os.environ, MCP_HOST=HOST, MCP_PORT=str(PORT), MCP_TOKEN=token,
               BOT_NAME=os.environ.get("DEV_BOT_NAME", "DevBot"),
               AUTO_CONNECT_HOST=HOST, AUTO_CONNECT_PORT=os.environ.get("DEV_GAME_PORT", "6567"),
               EXTRA_MODS=os.environ.get("DEV_MODS", ""))
    os.chdir(DEV)
    os.execvpe("java", ["java", "-Xmx768m", "-cp", os.pathsep.join(map(str, (classes, jar))),
                         "mcp.MindustryMcpServer"], env)


def call(name, arguments):
    conn = http.client.HTTPConnection(HOST, PORT, timeout=15)
    data = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
            "params": {"name": name, "arguments": json.loads(arguments)}}
    conn.request("POST", "/mcp", json.dumps(data), {
        "Content-Type": "application/json",
        "Authorization": "Bearer " + TOKEN.read_text().strip(),
    })
    response = conn.getresponse()
    body = json.loads(response.read())
    if response.status != 200 or "error" in body:
        sys.exit(str(body.get("error", response.status)))
    result = json.loads(body["result"]["content"][0]["text"])
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if result.get("ok") is False or "error" in result:
        sys.exit(1)


if __name__ == "__main__":
    if sys.argv[1:] == ["run"]:
        run()
    elif len(sys.argv) in (3, 4) and sys.argv[1] == "call":
        call(sys.argv[2], sys.argv[3] if len(sys.argv) == 4 else "{}")
    else:
        sys.exit("用法：scripts/dev.py run | scripts/dev.py call TOOL [JSON]")
