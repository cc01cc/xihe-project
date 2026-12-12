# official.kv-selftest

**TEST-ONLY fixture — 不作发布物。** 它给 `plugin_kv` 数据面留一条真 MCP 链路的复验入口：
CP 代理 → 本 fixture → CP 数据面。不进打包产物、不进 allowlist 发布面，也不是可安装给用户的功能。

## 1. 包里有什么

| 文件 | 角色 |
|---|---|
| `manifest.json` | 合法 v1 manifest（`source=builtin`、`runtime.kind=mcp-http`、`storage.kv` 四个声明值） |
| `server.py` | fixture 级 MCP server：`POST /mcp` 提供 `initialize` / `tools/list` / `tools/call` |
| `client.json` | 声明式 client：每步的方法、路径、头、体与期望，与 `server.py` 的步骤一一对应 |
| 本文件 | 说明边界；不是用户文档 |

`manifest.json` 的 `digest` 是按 manifest 规范化规则算出的真值，`PluginManifestValidator` 会复算并比对。
工具 `kv_selftest` 跑 CAS 契约自检；`GET /healthz` 给 runner 探就绪。

## 2. 三条硬约束

1. **不碰数据库**：唯一外部依赖是 CP 的 KV HTTP 端点，没有 SQL、没有 JDBC、没有 psycopg。
   插件不得直连 PostgreSQL。
2. **不存凭据**：binding scoped token 从环境变量进来（TTL 300 秒），不打日志、不回显、不落盘。
3. **只用标准库、单文件、无安装步骤**：需要预置依赖的 fixture 会静默腐烂。

## 3. 怎么跑

CP 侧先备好一个 `state=enabled` 的 binding，并由 CP 签发该 binding 的 300 秒 token：

```text
XIHE_PLUGIN_KV_BASE=http://127.0.0.1:8080
XIHE_PLUGIN_KV_BINDING=<binding-uuid>
XIHE_PLUGIN_KV_TOKEN=<jwt>
python server.py --port 7331
```

`--port` 默认 7331，与 `manifest.json` 的 `runtime.endpoint` 同值；`XIHE_KV_SELFTEST_PORT` 可覆盖。

`XIHE_PLUGIN_KV_BASE`、`XIHE_PLUGIN_KV_BINDING`、`XIHE_PLUGIN_KV_TOKEN` 缺失时工具报错并说明缺哪个，
不会静默通过 —— fixture 假装成功比 fixture 报错更贵。

## 4. 自检覆盖的契约

端点前缀 `PUT|GET|DELETE /internal/v1/plugin-bindings/{bindingId}/kv/{namespace}[/{key}]`，
契约在 `spec/protocol/http/src/paths/service-misc.yaml`。失败第一步即停，返回 `isError: true`
与该步实测状态。

| 步 | 期望 |
|---|---|
| 无前置条件 PUT | 412 `PLUGIN_PRECONDITION_REQUIRED` |
| `If-Match: *` PUT | 200，version 1 |
| GET | 200，值等于写入值 |
| 用过期 version PUT | 412 `PLUGIN_PRECONDITION_FAILED` |
| 用过期的 version PUT 后再 GET | 值未被改写 |
| 用当前 version PUT | 200，version 2 |
| 用当前 version DELETE | 204 |
| DELETE 后 GET | 404 `PLUGIN_NOT_FOUND` |

## 5. 配额面

配额由 `PluginKvQuotaTest` 直接打 CP 端点验证，不经过本 fixture：那几条要求精确控制并发与行数，
绕一层 MCP 只会变慢、不会更真。

边界值：值 65536 B 通过、65537 B 返 413；10000 个键已存时第 10001 个返 429；
TTL 2592000 秒通过、2592001 秒返 429；单窗口第 21 个请求返 429 并带 `Retry-After`。

## 6. 与其他文档的关系

`client.json` 的格式没有 spec 冻结（manifest 有 schema，wire 契约在 OpenAPI）。
因此它是 fixture 私有格式，写在这里仅为人读与将来 runner 复用，不要当成对外契约。

`manifest.json` 的任何字段改动都必须重算 `digest`，否则 `PluginManifestValidator` 会以
422 `PLUGIN_MANIFEST_INVALID` 拒绝安装。
