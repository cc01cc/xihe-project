---
title: DEV-004 - 日志系统设计
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 4
created: 2026-06-03
status: active
updated: 2026-10-15
---

# DEV-004: 日志系统设计

> 面向排障：先看 §1 表格定位文件，再按 §6 查脱敏与扫描门禁。PLAN-230 事件名以 §6.3 为准。

## 1. 架构概览

xihe 采用**分层统一**的日志系统：

```
XIHE_LOG_LEVEL (全局默认)
  ├── XIHE_LOG_LEVEL_UI       → Vite logLevel + 浏览器 logger (console/IndexedDB 与本地 CP telemetry sink 有效；中央 TLM 中继默认关闭，见 §4)
  ├── XIHE_LOG_LEVEL_CP        → Logback (logback-spring.xml)
  ├── XIHE_LOG_LEVEL_AGENT     → loguru (Python)
  └── XIHE_LOG_LEVEL_RUNTIME   → tracing EnvFilter
        └── XIHE_RUNTIME_LOG_FILTER (优先级更高，完整 EnvFilter 语法)
```

每模块输出独立的 JSONL 日志文件，日志格式统一为 JSON Lines（一行一条 JSON 记录）。

### 1.1 文件日志概览

| 模块 | 框架 | 文件 | 轮转 | 保留 | 格式 |
|------|------|------|------|------|------|
| Control Plane | Logback + LogstashEncoder | `{XIHE_LOG_DIR}/cp.log` | 日轮转 `%d{yyyy-MM-dd}.%i.gz` | 7d / 1GB / 100MB | JSONL |
| Agent | loguru | `{XIHE_LOG_DIR}/agent.log` | 100MB | 7 备份 | JSONL |
| Runtime | tracing + tracing-appender | `{XIHE_LOG_DIR}/runtime.log`（host） | 日轮转 | 依赖外部 logrotate（未入仓） | JSONL |
| UI (IndexedDB) | Dexie | 浏览器 IndexedDB | 10k 条上限自动清理 | — | JSON |
| UI (telemetry) | CP TelemetryController | `{XIHE_LOG_DIR}/telemetry.log` | 日轮转 `%d{yyyy-MM-dd}.%i.gz` | 7d / 500MB / 100MB | JSONL |

### 1.2 日志级别

| 级别 | 含义 | 用途 |
|------|------|------|
| `trace` | 细粒度调试 | Runtime 内部细节 |
| `debug` | 调试信息 | 预期内的失败（用户取消、JSON 解析回退） |
| `info`  | 正常信息 | 启动、连接、业务关键事件 |
| `warn`  | 警告 | 可恢复异常、认证失败、配置降级 |
| `error` | 错误 | 不可恢复异常、catch 块 |

## 2. 配置方式

### 2.1. 环境变量

| 变量 | 作用范围 | 默认值 | 示例 |
|------|---------|--------|------|
| `XIHE_LOG_DIR` | 日志文件目录 | `logs` | `logs` |
| `XIHE_LOG_LEVEL` | 所有模块回退 | `info` | `debug` |
| `XIHE_LOG_LEVEL_UI` | UI Vite logLevel + 浏览器日志 | `info` | `info` |
| `XIHE_LOG_LEVEL_CP` | CP Logback package level | `INFO` | `DEBUG` |
| `XIHE_LOG_LEVEL_AGENT` | Agent loguru level | `info` | `debug` |
| `XIHE_LOG_LEVEL_RUNTIME` | Runtime tracing filter | `info` | `debug` |
| `XIHE_RUNTIME_LOG_FILTER` | Runtime 完整 EnvFilter 语法 | — | `xihe_runtime=debug,rmcp=trace` |

层次回退链：`XIHE_LOG_LEVEL_<MODULE>` → `XIHE_LOG_LEVEL` → 模块默认值。

### 2.2. ConfigService 动态级别

运行期日志级别的权威是 DB `logging` 域（**instance 层唯一**，仅 ADMIN 可写，决策 #23；域键：`logLevel`/`levelAgent`/`levelCp`/`levelRuntime`/`levelUi`）。env 仅承担启动早期引导（DB 未就绪时）：

- **CP**: `LoggingConfigInitializer` 启动时从 ConfigService `logging` 域读取 `levelCp`/`logLevel`，调用 `LoggingSystem.setLogLevel()`；写入/删除该域时发布 `LoggingConfigChangedEvent` 热更 logback
- **Agent**: 启动时拉取 `logging.levelAgent`（`_apply_cp_log_level`）；运行中由 `_poll_runtime_config` 后台轮询任务周期调用 `_apply_cp_log_level()`，通过 `logger.remove()` + `logger.add()` 实时切换
- **Runtime**: `levelRuntime` 由 env 承担（`XIHE_LOG_LEVEL_RUNTIME → XIHE_LOG_LEVEL → RUST_LOG`，决策 #29）——Runtime 无 config 拉取通道；DB 键位保留供未来 channel push 接线
- **UI**: `levelUi` 为前端过滤等级

ConfigService `logging` 域字段见 `config-schemas/logging.json`；三层/域集与写权限见 DEV-003 §1。

## 3. 模块实现

### 3.1. Agent (Python) — loguru

使用 loguru 替代 Python stdlib logging：

```python
from loguru import logger

# 可恢复异常
except Exception as e:
    logger.warning("Context: {}", str(e))

# 不可恢复异常（含 stacktrace）
except Exception as e:
    logger.error("Failed: {}", str(e))
```

日志初始化（`main.py`）：

```python
logger.remove(0)
logger.add(sys.stderr, level=AGENT_LOG_LEVEL.upper())
logger.add("agent.log", rotation="100 MB", retention=7, level=AGENT_LOG_LEVEL.upper(), serialize=True)
```

第三方库的 stdlib 日志通过 `InterceptHandler` 路由至 loguru。LiteLLM 的库日志在导入后固定为 WARNING：其 `token_counter` DEBUG 记录会整包格式化 `messages`/`text` 载荷，可能包含 ask_user 问答正文；loguru 边界另对 `token_counter` 载荷和 `content` 值做兜底脱敏。

### 3.2. Control Plane (Java) — Logback + JSONL

使用 SLF4J + Logback（`logback-spring.xml`），LogstashEncoder 输出 JSONL：

```java
private static final Logger logger = LoggerFactory.getLogger(XXX.class);

// 可恢复异常
catch (Exception e) {
    logger.warn("Failed to X: {}", e.getMessage());
}

// 不可恢复异常（含 stacktrace）
catch (Exception e) {
    logger.error("Failed to X: {}", e.getMessage(), e);
}
```

日志配置详见 `src/main/resources/logback-spring.xml`（RollingFileAppender + LogstashEncoder）。

### 3.3. Runtime (Rust) — tracing + JSONL

使用 `tracing` + `tracing-subscriber` + `tracing-appender`：

```rust
// 可恢复异常
tracing::warn!("Failed to X: {}", e);

// 不可恢复异常
tracing::error!("Failed to X: {e:?}");
```

文件输出为 JSONL（`fmt().json()`），无 ANSI 颜色码（`.with_ansi(false)`）。

子二进制（`xihe-container-runtime`）使用同一 `XIHE_*` 环境变量体系，不依赖 `RUST_LOG`；`xihe-mcp-bridge` 已随 PLAN-0347 退役，容器内不再有 HTTP bridge 与发布端口（见 DEV-016 §5）。

Workspace 执行事件（`info` 级，全经 `RedactingWriter`；三后端 docker / windows-mxc / windows-host 共用同一执行分派，但下列两条来自 docker collect 通道）：

| 事件 | 结构化字段 |
|------|-----------|
| `tool exec wait`（`target: "timeout"`） | `operation`、`workspace_id`、生效超时签名；关联键 `toolCallId` / `runId` / `requestId` / `invocationId` / `jobId`（PLAN-0308 M1，随请求头透传） |
| `tool exec abort`（`target: "timeout"`，`warn`） | 同上 + `reason`（`cancel` / `timeout`） |
| 执行模式切换终止 | `workspace_id`、`previous_mode`、`current_mode`、`jobs`、`inflight`（PLAN-0379 T3.5：跨模式残留执行必须终止） |
| job cleanup | `workspace_id`、`cleaned`（周期清理回收的过期 Job 数） |

`command`/`args`/`stdout` 与 `/tmp/xihe-jobs` 输出内容永不进入明文日志，由**打印方脱敏纪律**（`RedactingWriter` / `RedactingLogstashEncoder` / `log_redact`）保证。`scan-log-secrets` 门禁（task-174 起）**只扫 git 跟踪的 log 类文件**（仓库卫生面），不再扫 gitignored 运行时日志——运行时日志若混入 secret 是打印方的缺陷，不是靠扫日志文件来补（见 §6.4）。

### 3.4. UI (TypeScript/Vue) — 输出通道

浏览器端 `logger`（`lib/logger.ts`）输出通道（telemetry batch 发送至本机 CP 本地 sink；中央 TLM 中继默认关闭，见 §4）：

```typescript
import { logger } from '../lib/logger'

// 所有 catch 块使用 logger
catch (e) {
    logger.warn(`Operation failed: ${e}`)
}
```

| 输出路 | 目标 | 说明 |
|--------|------|------|
| Console | `console.log/debug/warn/error` | 开发调试 |
| IndexedDB | Dexie (`XiheLogDB.logs`) | 本地持久化，10k 条上限，自动清理 |
| Telemetry batch | POST `/api/v1/telemetry/logs` | 5s 间隔，≤50 条/批，UTF-8 64KiB 上限；批次发往本机 CP 本地 sink（JSONL）；单批在途、失败即丢弃（中央副本 best-effort） |

支持 `logger.exportLogs()` / `logger.download()` 导出和下载日志。

## 4. Telemetry

CP `TelemetryController` 接收前端遥测日志：

| 端点 | 认证 | 限流 | 说明 |
|------|------|------|------|
| `POST /api/v1/telemetry/logs` | JWT (`@PreAuthorize`) | 无 | 已登录用户遥测 |

> 旧 `POST /api/v1/telemetry/anonymous` 已移除（PLAN-245）：该路径实际被 `/api/v1/**` 角色门槛拦截、从未可用，且无消费者；遥测统一走 JWT 端点。

写入 `{XIHE_LOG_DIR}/telemetry.log`（日轮转，7d / 500MB / 100MB，JSONL；经 `RedactingLogstashEncoder` 脱敏）。

**中央 TLM 中继（PLAN-0522 / PLAN-0527）**：当 instance 域 `logging.centralTelemetryEnabled` = `"true"`（ADMIN 写、默认 false）且部署侧 `XIHE_TLM_URL` / `XIHE_TLM_INGEST_TOKEN` 均已配置时，CP 把携带显式 `eventId`/`eventType` 的结构化条目按 A11/TLM 冻结契约批量转发（server-to-server Bearer）；仅发 `level`/`errorCode`/`serviceVersion`/`releaseChannel`/`osFamily`/`browserFamily`/`lang`/`screenBucket`/`anonSessionId` 及 CP 注入的实例级 `deploymentId` 等 allowlist 元数据（`appVersion` 已退役），`message`/`data` 只留本地 sink。转发为 best-effort：5s 超时、有界队列（256）、队列满丢弃中央副本，失败不阻塞本地 sink 或业务请求；缺失 URL/token 时 fail-closed 仅关闭中央副本。`200 {"status":"ok"}` 只确认本地 sink 接收。

## 5. 审计日志

CP 的 `AuditLogger` 记录所有 MCP 工具调用和策略决策：

- 字段: `sessionId | toolName | action | detail | timestamp`
- 控制台输出通过 `XIHE_CP_AUDIT_LOG_TO_CONSOLE` 控制
- **持久化**：通过 logback `AUDIT` logger 写入 `{XIHE_LOG_DIR}/audit.log`（日轮转，30d / 1GB / 100MB，JSONL，经脱敏 encoder），重启后可复盘
- 内存 `recentRecords` 仅保留最近 1000 条作为查询视图
- PLAN-0558 认证审计：`login_failed` 写 AUDIT JSONL；`login_locked`/`login_unlocked` 另写 durable `audit_logs`。字段仅掩码邮箱、IP、reason 与 requestId，不含密码、哈希或 token。

### 5.1 策略拒绝流（PLAN-0651 T1.5 提案 B）

CP 权限面的 action-atom 拒绝决策有一条 **WARN 单行流**，与 AUDIT/`audit_logs` 通道分开：`RequesterAuthority.logActionAtomDenied` 以 `[POLICY]` 前缀输出 `event=action_atom_denied`，每个被拒原子一行，**不写 audit_logs**。

| 字段 | 取值 | 约束 |
|------|------|------|
| `event` | `action_atom_denied` | 固定 |
| `atom` | `PermissionAtomCatalog` 枚举名 | 仅目录枚举值；非目录决策记 `-` |
| `subject` | 主体 uuid | 缺失或非 uuid 记 `-` |
| `workspaceId` | 工作区 uuid | 缺失记 `-`（实例作用域拒绝点恒为 `-`） |
| `source` | `role` / `spawn` / `template` / `credential_binding` / `agent_default`，多个用 `,` 连接；无任何来源命中记 `none` | 仅 `GrantSources.EVALUATION_SOURCES` 值域 |

红线（B4）：只记 uuid 与枚举，**不记用户名/邮箱/内容/resource 原文**；一行一拒绝、WARN 级。覆盖面（B2）：成员面（`WorkspaceMemberService.authorize`）、参与者面（`SessionParticipantService.requireManage`）、Agent 主体面（`AgentPrincipalService.requireDisableAuthority`）、spawn 面（`AgentSpawnAuthorizationService.gate`）与授予越权（`RequesterAuthority.requireMayGrant`，替代该处旧 `binding_write_denied reason=privilege_escalation` 行；`requireWorkspaceBindingAuthority` 的 `binding_write_denied` 保留不变）。

## 6. 日志安全（脱敏 / 关联 ID / 泄露扫描）

### 6.1 序列化层统一脱敏

各模块在日志序列化边界统一 redact，不依赖调用点自觉处理（PLAN-196）：

| 模块 | 脱敏位置 | 实现 |
|------|---------|------|
| CP | Logback encoder | `RedactingLogstashEncoder` / `RedactingPatternLayoutEncoder`（`LogRedactor`） |
| Runtime | tracing writer | `log_redact::RedactingWriter` / `RedactingMakeWriter` 包装 stdout 与文件层 |
| Agent | loguru patcher | `log_redact.patch_record`（`logger.configure(patcher=...)`） |
| UI | logger emit | `sanitizeData` / `redactDeep`（`lib/logger.ts`） |

统一规则：

| 目标 | 处理 |
|------|------|
| 敏感 key（`token`、`secret`、`password`、`authorization`、`cookie`、`accessToken`、`refreshToken`、`apiKey`、`serviceToken`、`clientSecret`、`pkce`、`verifier` 等，大小写不敏感） | 值替换为 `***redacted***` |
| Bearer token、JWT（`eyJ...`）、PEM 私钥模式 | 在任意字符串中也被替换 |

### 6.2 关联 ID 贯通

- CP 入口 `RequestIdFilter` 生成或透传 `X-Request-Id`（超长/缺失时重新生成 UUID），写入 MDC `requestId` 并回写响应头；共享 `RestTemplate` 拦截器自动向下游透传。
- Runtime axum `request_id_middleware` 读取/生成 `X-Request-Id`，注入 `tracing` span（`request_id` 字段）并回写响应头。
- Agent FastAPI middleware 读取/生成 `X-Request-Id`，通过 `logger.contextualize(request_id=...)` 写入结构化日志并回写响应头。
- `workspaceId` 预留 MDC 键位（`RequestIdFilter.MDC_WORKSPACE`），由控制器在解析 workspace 后写入。

### 6.3 Chat SSE 可观测性（PLAN-230）

Chat SSE 与 Agent 流式的结构化日志遵循 PLAN-197 附录 C 的 canonical 字段，追加以下组件字段：

| 字段 | 必填位置 | 说明 |
|------|----------|------|
| `requestId` | CP 入口生成，经 `X-Request-Id` 显式透传至 `execAsync` 与 Agent | 来自 `RequestIdFilter`；异步线程禁止依赖 `MDC`/`ThreadLocal` |
| `runId` | 每次 `POST /api/v1/chat` 的 run | CP 生成 `UUID`，经 `X-Chat-Run-Id` 与 body `runId` 透传；Agent `chat_stream_*` 均携带 |
| `sessionId` | 全部 Chat/SSE 事件 | 组件级追加字段 |
| `connectionGeneration` | `chat_sse_registered` / `replaced` / `stale_cleanup_ignored` / `client_closed` | `SseEmitterManager` 原子递增的连接代数，用于区分新旧 emitter |
| `eventIndex` / `tokenChars` | `chat_stream_chunk` / `chat_stream_event_received` | 单 token 事件序号与长度，仅记长度不记内容 |
| `errorCode` | 失败事件 | `SSE_SUBSCRIPTION_REQUIRED` / `CHAT_IN_PROGRESS` / `AGENT_TIMEOUT` 等稳定码 |
| `outcome` / `durationMs` | `chat_run_failed` / `chat_run_forwarded` 等 | 耗时与结果 |

**CP 稳定事件**：

| 事件 | 备注 |
|------|------|
| `chat_sse_registered`、`chat_sse_replaced`、`chat_sse_stale_cleanup_ignored`、`chat_sse_client_closed`、`chat_sse_send_failed` | 连接生命周期 |
| `chat_run_started`、`chat_run_forwarded`、`chat_run_finished`、`chat_run_failed`、`chat_sse_rejected` | run 生命周期（`finished` 含 `tokenCount`/`assistantChars`） |
| `heartbeat` | 仅含 `connectionGeneration`，永不进入消息持久层 |

**Agent 稳定事件**：

| 事件 | 字段 |
|------|------|
| `chat_stream_started` | — |
| `chat_stream_chunk` | `eventIndex` + `tokenChars`（不记 `content` 明文） |
| `chat_stream_finished` | `tokenCount` + `assistantChars` |
| `chat_stream_failed` | `errorCode` + `stacktrace` |

provider 日志仅 `provider`/`model`/`status`/`durationMs`/`errorCode`。

**日志安全**（四条硬规则）：

1. `main.py` 设置 `litellm.suppress_debug_info=True`，`log_redact` 掩码 `Authorization:` 明文。
2. `application.properties` 占位 `spring.security.user.*`，抑制 `Using generated security password`。
3. `RequestIdFilter` 不跨 `new Thread()` 隐式继承。
4. UI `logger` 的 IndexedDB/telemetry 失败路径显式落错误日志，且不携带消息正文。

### 6.4 泄露扫描门禁

```bash
node scripts/scan-log-secrets.mjs [path ...]   # 默认 roots=logs/，但只扫其中 git 跟踪的文件
node scripts/scan-log-secrets.mjs --selftest   # 内置夹具 6 例（含反向对照）
```

扫描模式：`Bearer` / JWT / PEM / `Authorization:` / JSON 敏感字段。

- **扫描面（task-174）**：只扫 **git 跟踪**的 `.log/.jsonl/.txt`（`git ls-files` 判定）；未跟踪文件跳过并打印跳过数。此前无条件扫 `logs/` 会命中 gitignored 运行时日志（`logs/cp.out.log:125`）使 `mise run lint` 恒红——常态假信号吃掉真信号（D-1005 同族）。**运行时日志不是凭据泄露面**：secret 打进运行时日志归打印方脱敏纪律管（`RedactingWriter` 等），不靠本门补。
- 跟踪文件里命中即退出码 1；读取失败或权限失败本身也使门禁失败（`throw` 而非静默 `continue`）。
- **git 判不了 ⇒ exit 2**（git 不可用 / cwd 不在仓内）：不能跑的门绝不装绿。
- 反向对照与夹具：`--selftest`（跟踪裸 secret 必被抓 / 未跟踪同内容兄弟被跳过 / 干净文件 exit 0 / 脱敏值不命中 / git 坏 exit 2 / 跳过注记含边界）。
- 该命令是 PLAN-195 M6 与 PLAN-230 M4 的安全门禁。

### 6.5 ChatRun 与 provider 审计（PLAN-247）

- Chat 生命周期日志必须同时携带 `requestId`、`runId`、`sessionId`、`outcome` 和必要的 `errorCode`；异步 CP worker 使用显式参数传递关联 ID。
- provider 日志记录 provider/model/status/duration/errorCode 和 token/字符计数；**不记凭据值**（`Authorization`/Cookie/API key/JWT/PEM/密码）。**prompt 与 response 全文不写进日志流，改为落 durable 审计记录**（§6.5b）。
- Run Trace 只读投影的**日志**不写全文；全文走 §6.5b 的 durable 审计记录，投影只引用记录 id/摘要。
- ConfigAudit 对 provider secret 只记录 `present`/`missing` 与不可逆 fingerprint；ADMIN 配置 GET 的 raw-read 例外仅限配置 API 响应本身，不得进入日志、trace、截图或 evidence。

### 6.5b provider 请求/响应正文的 durable 记录边界（2026-11-19 用户裁定）

**结论：正文逐字原样记录，不脱敏、不审查、不改写。**「不可信请求正文不得记录」这条禁令**已废止**；理由是**请求/响应本身不承载令牌**（凭证在 `Authorization` 头与配置面），把它当禁记对象会让「事后无法复盘一次调用的真实输入输出」，直接导致记账/预算/审计不可复算。

**本层职责边界（用户裁定 2026-11-19）**：**我们的请求/响应记录就是原始记录** —— **脱敏、审查、改写都属上游（网关/代理）职责，不属本层**；**要在本层做脱敏，只能作为额外的网关配置，绝不在请求/响应记录上篡改内容**。**逐字一致是判据**：记录体必须以字节等同原件入存并留 sha256，任何「为了安全而改写」都算缺陷。

- **落点**：durable 审计记录（`chat_run_provider_requests` 及其扩展），**不是日志流**；日志保持轻量、只留 id/摘要/计数。
- **入库不做任何改写**：**逐字原样存**（含 `Authorization` 头等一切字段），**不脱敏、不审查、不替换、不计数裁剪**；完整性只由 **sha256 + 字节数** 保证。**若上游要脱敏，那是网关配置的事**（本层只记录上游给的东西）。
- **体积与保留（用户裁定 2026-11-19）**：**正文始终保存，不设保留期、不做自动清理**；**MVP 阶段不实现水位/归档/过期删除**。保留期、水位、归档到外置存储等**留到 MVP 之后单独配置**（届时按实测体积定，见 `provider-call-audit-gaps-20261119.md`）。**记录是证据，回收策略是后续配置项，不是现在的事。**
- **开关**：`providerAudit = full-redacted`（**默认**）/ `metadata`（只落计数、hash、时延）/ `off`（回滚位，正文列写 `NULL`，**不写 0 也不写空串**）。
- **与「凭证不入日志」的关系**：**日志流**（会被采集/外发）仍不写凭证明文；**durable 审计记录逐字保留**，两者不矛盾 —— **记录是证据，日志是转发**。

## 7. 错误日志规范

异常日志约定维护在当前 workspace 的通用 skill 中。

核心原则：
- 每个 catch 必须有日志
- 异常日志必须包含 stacktrace（`exc_info=True` / `e` as parameter / `{e:?}`）
- 禁止 `except: pass` / `catch {}` / `catch (Exception ignored)`

## 8. 日志编写规范（LogRecord v1，PLAN-245）

### 8.1 字段契约

每条跨模块结构化日志（JSONL）至少包含必填字段；场景字段按需携带：

| 字段 | 必填 | 说明 |
|------|------|------|
| `timestamp` | ✅ | RFC 3339 UTC（或 Unix 毫秒） |
| `level` | ✅ | trace/debug/info/warn/error |
| `service` | ✅ | cp / agent / runtime / ui |
| `event` | ✅ | 稳定事件名（snake_case，如 `channel_connected`） |
| `requestId` | 场景 | 请求链路关联（CP 入口生成） |
| `runId` | 场景 | chat run 关联 |
| `sessionId` / `workspaceId` / `deviceId` | 场景 | 租户/设备上下文 |
| `operation` | 场景 | 被执行的操作名 |
| `outcome` | 场景 | ok / failed / cancelled |
| `durationMs` | 场景 | 耗时 |
| `errorCode` | 失败时 | 稳定错误码（大写，如 `AGENT_TIMEOUT`） |

### 8.2 级别使用场景

| 级别 | 场景 |
|------|------|
| `trace` | Runtime 内部细节（帧解析、exec 中间态） |
| `debug` | 解析回退、连接细节、正常取消、高频事件采样 |
| `info` | 启动/就绪、状态变更、操作成功、连接建立/断开 |
| `warn` | 重试、降级、可恢复失败、用户拒绝、心跳超时 |
| `error` | 操作失败、未处理异常、持久化失败 |

### 8.3 异常分类处理

| 异常类别 | 级别 | 要求 |
|---------|------|------|
| 正常取消 / 客户端断开 | info/debug | 记稳定事件 + reason，不带 stacktrace |
| 预期校验失败（4xx 类） | warn | 记稳定 errorCode + 脱敏 detail |
| 可恢复外部调用失败 | warn | 记 attempt/重试上下文；不记原始 body |
| 未预期异常 | error | 必须带 stacktrace |
| 任何异常 | — | 禁止静默吞掉（`catch {}` / `except: pass`） |

### 8.4 禁止清单（红线）

- Token、Cookie、密码、`Authorization` 原文、API key（**仅日志流**；**durable 审记录逐字保存**，见 §6.5b）。
- **（本条已废止，2026-11-19 用户裁定）**原「Prompt / 消息正文 / 工具参数原文 / stdout 内容」禁止项**不再适用于 durable 审计记录**：请求/响应正文、工具参数与结果**允许落库**，见 §6.5b；**仅日志流**仍不写全文。
- 宿主机绝对路径、容器 IP、完整 env。
- 原始 provider error body：**日志只记 status + errorCode**；**完整 error body 允许落 durable 审计记录**（§6.5b），入库前同样过脱敏。

## 9. 日志采集边界（外部采集器，PLAN-245）

### 9.1 架构

```text
各模块 stdout / 本地 JSONL（LogRecord v1 字段）
   → 外部 collector（tail 文件或容器 stdout）
   → 本地磁盘缓冲 / 批量 / 压缩 / 重试
   → HTTPS / OTLP / 云厂商日志服务
```

CP 不做日志中心：不新增 CP 日志汇聚端点；`/api/v1/logs`、`/api/v1/telemetry/logs` 仅是客户端事件入口。采集失败不得阻塞业务请求；投递语义 at-least-once，下游按日志 ID 去重。（PLAN-0522 窄例外：仅对既有客户端遥测入口收到的 UI 结构化事件做实例显式开启的下游中继；仍不新增汇聚端点、不 tail 自身/Agent/Runtime 日志。）

### 9.2 采集路径

| 模式 | 来源 | 说明 |
|------|------|------|
| `dev:host` | `logs/cp.log`、`logs/agent.log`、`logs/runtime.log.*` | collector tail 文件并维护 offset；日志轮转（Runtime 按日）后续读新文件 |
| Compose | 容器 stdout/stderr 或日志目录只读挂载 | 优先容器 stdout（`XIHE_LOG_DIR=/logs` 已落盘时挂只读卷） |
| 生产 | 平台采集器（DaemonSet/sidecar/主机 agent） | 启用 TLS + 服务认证 + disk buffer；collector 选型按部署环境定（推荐 OTLP 兼容） |

### 9.3 双重脱敏

应用侧脱敏（既有 RedactingWriter / RedactingLogstashEncoder / log_redact patcher）是第一道边界；collector 侧应再配置 drop/rewrite 规则兜底。`node scripts/scan-log-secrets.mjs` 为最终门禁，覆盖 channel/LogRecord JSON 字段。

## 10. 指标暴露面（Prometheus）

日志回答「发生了什么」，指标回答「现在多少」。两者共用同一条原则：**默认不对外**。

### 10.1 端点与绑定

- 端点：`/actuator/prometheus`（Prometheus 文本格式，由 `micrometer-registry-prometheus` 提供，版本由 `spring-boot-dependencies` BOM 管理，不在 `pom.xml` 写死）。
- 绑定：管理面一律 `management.server.address=127.0.0.1`（硬绑回环，**不可用 env 覆盖**）。设置 `XIHE_METRICS_PORT` 时整个管理面（含 `health`）搬到该回环口；不设时管理面留在业务口，因为 launcher / `e2e-host` / `dev-host-watch` / `wait-for-cp` / `service-supervisor` 都在业务口打 `/actuator/health`。
- 业务口防线：`SecurityConfig` 在 `/actuator/health` 的 permit 之后追加 `/actuator/**` 拒绝规则 ⇒ 指标永不在业务口匿名可读（应答 403，而不是泛化 401）。

### 10.2 默认值与开关

出厂默认**关**：`management.prometheus.metrics.export.enabled=${XIHE_METRICS_ENABLED:false}`。关着时 Spring 的 `PrometheusMetricsExportAutoConfiguration`（`@ConditionalOnEnabledMetricsExport("prometheus")`）整类不生效 ⇒ registry 与 scrape 端点 bean 都不创建，既不占内存也不打噪音日志。

打开需要两个 env 一起给：`XIHE_METRICS_ENABLED=true`（建 exporter）+ `XIHE_METRICS_PORT=<端口>`（搬回环）。只给前者时指标仍留在业务口且被 `SecurityConfig` 拒绝——开关与边界互不替代。

### 10.3 隐私边界

- 指标标签**只允许模板与枚举**：`http.server.requests` 的低基数键是 `method` / `status` / `uri` / `outcome` / `exception`，其中 `uri` 必须是映射模板（如 `/api/v1/sessions/{sessionId}`），**禁止** UUID、`sessionId`、`workspaceId`、`userId` 等身份进标签——那既是隐私泄漏也是基数爆炸。
- `management.endpoint.health.show-details=never`：不通过 HTTP 吐出 datasource / 磁盘 / 组件细节。
- 用量、成本、审计的权威源是 PostgreSQL 的事实表（`operation_extensions`、`llm_usage`、`audit_logs` 等），**不得**把业务事实二次落成指标。

### 10.4 判据来源

标签集合与端点行为由 `packages/control-plane/src/test/java/com/cc01cc/p/xihe/cp/config/MetricsEndpointBoundaryTest.java` 断言（真 scrape 输出 + 白名单硬比对 + 身份注入反证）；`mise run test:cp` 会跑它。本节只描述契约，具体端口与默认值以 `application.properties` 的键为准，不在文档里写死数值。
