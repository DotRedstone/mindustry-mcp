#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
jar="${MINDUSTRY_JAR:-libs/server-release.jar}"
if [[ ! -f "$jar" ]]; then
    echo '请先运行 ./scripts/setup.sh，或通过 MINDUSTRY_JAR 指定 v160.9 依赖。' >&2
    exit 1
fi
[[ "$jar" == /* ]] || jar="$PWD/$jar"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
javac --release 17 -cp "$jar" -d "$tmp/classes" src/main/java/mcp/*.java src/test/java/mcp/*.java
(cd "$tmp" && java -cp "classes:$jar" mcp.ConveyorRouterTest)
