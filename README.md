# Mindustry-MCP

纯无头 Mindustry (`v160.9` / v8 Build 160.9) 客户端 + Streamable HTTP MCP 服务端，让 AI 作为工程队友直接通过原版联机协议加入任意标准多人服。

## 环境要求

- Linux / macOS（推荐常驻运行于 Linux 服务器）
- **OpenJDK 17**（`java -version` 为 17）
- `curl`

## 1. 一键拉取依赖并编译

```bash
chmod +x scripts/*.sh
./scripts/setup.sh
```

脚本会自动从 GitHub Releases 下载官方 `v160.9` `server-release.jar`（约 18 MB，包含完整 `core`、`mindustry.gen.*` 与官方 `version.properties`）并完成编译。

## 2. 启动 MCP 服务

```bash
export MCP_HOST=127.0.0.1
export MCP_PORT=8765
export MCP_TOKEN="换成一个强随机密钥"
export BOT_NAME="GeminiBot"

# 可选：启动时自动连入指定游戏服；留空则待命，等待 AI 调用 connect 工具进房
# export AUTO_CONNECT_HOST="127.0.0.1"
# export AUTO_CONNECT_PORT="6567"

./scripts/run.sh
```

健康检查：

```bash
curl http://127.0.0.1:8765/health
```

## 3. 公网 HTTPS 暴露（Caddy 示例）

将 `Caddyfile.example` 复制到你的 Caddy 配置并替换域名，Caddy 会自动申请 TLS 证书并把 `/mcp` 转发到本机 `127.0.0.1:8765`：

```caddy
mcp.yourdomain.com {
    reverse_proxy 127.0.0.1:8765
}
```

## 4. 在 Gemini CLI / MCP 客户端中接入

在你的 MCP 客户端配置文件（例如 `~/.gemini/settings.json`）中添加：

```json
{
  "mcpServers": {
    "mindustry": {
      "httpUrl": "https://mcp.yourdomain.com/mcp",
      "headers": {
        "Authorization": "Bearer 换成一个强随机密钥"
      }
    }
  }
}
```

## 已内置 MCP 工具（14 个）

| 分类 | 工具名 | 作用 |
| :--- | :--- | :--- |
| 联机管理 | `connect` / `disconnect` | 动态连入或退出任意 Mindustry `v160.9` 服务器 |
| 态势感知 | `get_status` / `find_ores` / `inspect_region` | 读取波次、库存、电网、矿脉聚簇与区域 ASCII 地图 |
| 量化工程 | `get_recipes` / `audit_production` / `pack_drills` | 导出精确配方速率、实时体检开工率与漏料、矿脉满铺打包 |
| 建造与移动 | `queue_build` / `batch_build` / `queue_deconstruct` / `route_conveyor` / `move_to` | 单格/批量原子校验建造、拆除、自动寻路拉传送带、平滑飞行 |
| 互动 | `send_chat` | 游戏内公屏发言 |
