#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

if [ ! -f libs/server-release.jar ] || [ ! -d build/classes ]; then
  echo "[run] Build artifacts missing, running setup.sh first..."
  ./scripts/setup.sh
fi

exec java -Xmx1g -cp build/classes:libs/server-release.jar mcp.MindustryMcpServer "$@"
