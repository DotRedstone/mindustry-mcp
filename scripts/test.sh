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
sources=()
while IFS= read -r -d '' file; do
    sources+=("$file")
done < <(find src/main/java src/test/java -type f -name '*.java' -print0)
src="$PWD/src/main/java"
javac --release 17 -cp "$jar" -d "$tmp/classes" "${sources[@]}"
(cd "$tmp" && java -Dmcp.src="$src" -cp "classes:$jar" mcp.RegressionSuite "$@")
