#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

mkdir -p libs build/classes

JAR="libs/server-release.jar"
URL="https://github.com/Anuken/Mindustry/releases/download/v160.9/server-release.jar"

if [ ! -f "$JAR" ]; then
  echo "[setup] Downloading Mindustry v160.9 server-release.jar..."
  curl -fL -o "$JAR" "$URL"
fi

echo "[setup] Compiling sources with JDK 17..."
javac -cp "$JAR" -d build/classes src/main/java/mcp/*.java
echo "[setup] Done! Run ./scripts/run.sh to start the MCP server."
