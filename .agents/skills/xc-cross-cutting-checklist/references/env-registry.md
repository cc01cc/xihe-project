# XH `XIHE_*` 环境变量登记表

## env 变量登记（task-131）

新增/修改 `packages/*/src/**/resources/*.properties` 里的 `${XIHE_*}` 变量，必须在此登记。

本表与 `packages/control-plane/src/main/resources/application.properties` 的全部 `${XIHE_*}` 引用已对账（2026-12-14）；未出现在 properties 占位符里的登记项见文末「未出现占位符的登记项」。

内建白名单（基础设施变量，免登记）：`XIHE_CP_PORT` `XIHE_PG_PORT` `XIHE_LOG_LEVEL` `XIHE_LOG_LEVEL_CP` `XIHE_LOG_DIR` `XIHE_ENV`。

### datasource
- `XIHE_CP_DATASOURCE_URL` | JDBC URL，可嵌套 `${XIHE_PG_PORT}` | `jdbc:postgresql://localhost:12634/xihe`
- `XIHE_CP_DATASOURCE_DRIVER` / `XIHE_CP_DATASOURCE_USERNAME` / `XIHE_CP_DATASOURCE_PASSWORD` | 库 driver/账号/密码 | `org.postgresql.Driver` / `xihe` / 空
- `XIHE_CP_DATASOURCE_PASSWORD_ALLOW_BLANK` | dev 栈 PG 免密时的显式豁免；空白口令即危险默认，`XIHE_ENV=prod` 下开关被忽略（task-98 / DSD-1491 ②） | `true`（`.env.dev` 内置）

### jpa / lock
- `XIHE_CP_JPA_DIALECT` | hibernate dialect | `org.hibernate.PostgreSQLDialect`
- `XIHE_CP_LOCK_TIMEOUT_MS` | PLAN-0346 事务行锁上限（超时 503 可重试） | `5000`
- `XIHE_CP_H2_CONSOLE` | dev H2 console | `true`

### jwt
- `XIHE_CP_JWT_SECRET` | JWT 签名密钥（prod 必改） | dev 固定串
- `XIHE_CP_JWT_ACCESS_VALIDITY` / `XIHE_CP_JWT_REFRESH_VALIDITY` | access/refresh TTL（秒） | `900` / `604800`

### service credentials（方向性服务凭据；一把钥匙一个方向）
- `XIHE_RUNTIME_INBOUND_TOKEN` | 方向 CP→Runtime 入站 |
  载体 `X-Runtime-Inbound-Token` 头（不认 `Authorization: Bearer`） |
  读取点 `packages/runtime/src/runtime_auth.rs:104-116`（CP 侧发出 `cp.runtime-inbound-token`，`application.properties:139`） |
  缺失或空白即 fail-closed：`runtime_auth.rs:22-31` 判 required，`runtime/src/http/errors.rs:116-132` 直接拒请求
- `XIHE_RUNTIME_SERVICE_TOKEN` | 方向 Runtime→CP 基础设施（oauth broker、heartbeat、channel 升级等） |
  载体 `Authorization: Bearer` |
  读取点 `packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/config/InternalTokenFilter.java:33`
  + 端点白名单 `RuntimeInfraEndpointMatcher.java:17-24` |
  不匹配即 fail-closed：未带凭据 401，命中但越界 403 `RUNTIME_SCOPE_DENIED`
- `XIHE_OPERATOR_TOKEN` | 方向 operator→CP 密钥轮换面 | 载体 `Authorization: Bearer` |
  读取点 `application.properties:143`（`cp.operator-token`）+ `SecurityConfig.java:101-105`
  （只命中 `/internal/v1/credentials/rotation/**`） | 未设且无管理员 JWT ⇒ 401/403
- 三个方向键与 `XIHE_AGENT_API_TOKEN` 每环境必填且互不相同（`SecurityDefaultsValidator.java:92-114`）；公开占位值 `dev-token-not-secure` 一律拒（`runtime_auth.rs:76-79`、`service_token.py:28-29`）。

### auth-login（PLAN-0558 暴力破解防护；计数进程内；某维 max=0 即关该维）
- `XIHE_CP_AUTH_LOGIN_ACCOUNT_MAX_FAILURES` / `XIHE_CP_AUTH_LOGIN_ACCOUNT_WINDOW_SECONDS` / `XIHE_CP_AUTH_LOGIN_ACCOUNT_LOCK_SECONDS` / `XIHE_CP_AUTH_LOGIN_ACCOUNT_MAX_CONCURRENT` |
  账号维阈值 | `5` / `900` / `900` / `2`
- `XIHE_CP_AUTH_LOGIN_IP_MAX_FAILURES` / `XIHE_CP_AUTH_LOGIN_IP_WINDOW_SECONDS` / `XIHE_CP_AUTH_LOGIN_IP_LOCK_SECONDS` | IP 维阈值 | `20` / `900` / `900`
- `XIHE_CP_AUTH_LOGIN_GLOBAL_MAX_CONCURRENT` / `XIHE_CP_AUTH_LOGIN_MAX_TRACKED_KEYS` / `XIHE_CP_AUTH_LOGIN_CLEANUP_INTERVAL_MS` | 全局并发/计数上限/清理间隔 | `4` / `10000` / `60000`
- `XIHE_CP_AUTH_TRUSTED_PROXIES` | 可信代理（逗号分隔 IP/CIDR；空=不信 X-Forwarded-For） | 空
- `XIHE_CP_AUTH_LOGIN_IPV6_PREFIX_LENGTH` | IPv6 归一段长 | `64`
- `XIHE_CP_AUTH_LOGIN_REGISTER_MAX_ATTEMPTS` / `XIHE_CP_AUTH_LOGIN_REGISTER_WINDOW_SECONDS` / `XIHE_CP_AUTH_LOGIN_REGISTER_LOCK_SECONDS` / `XIHE_CP_AUTH_LOGIN_REGISTER_EXEMPT_LOOPBACK` |
  注册维阈值 | `30` / `3600` / `1800` / `true`

### runtime / mcp
- `XIHE_RUNTIME_URL` | runtime 服务基地址（PLAN-0627 起 env 解析，供多栈/e2e 车道） | `http://127.0.0.1:${XIHE_RUNTIME_PORT}`
- `XIHE_RUNTIME_PORT` | runtime 端口（可被嵌套引用） | `12633`
- `XIHE_CP_MCP_TOOLMAP_TTL_SECONDS` | PLAN-0583 工具名→serverId 映射 TTL | `300`

### agent
- `XIHE_AGENT_URL` | agent chat 完整端点 | `http://localhost:${XIHE_AGENT_PORT}/internal/v1/agent/chat`
- `XIHE_AGENT_PORT` | agent 端口 | `12632`
- `XIHE_AGENT_BASE_URL` | agent 基地址 | `http://localhost:${XIHE_AGENT_PORT}`
- `XIHE_AGENT_API_TOKEN` | CP↔Agent 内部 API 的方向性凭据；Agent 侧只认这一个键，缺失/空白即抛 `ServiceTokenMissingError`，**不回落**任何其它服务 token（旧共享 token 已退役，不再被任何模块读取） | 不设默认值，由栈生成 `secrets.env`；`dev-token-not-secure` 这类公开占位值会被拒

### attachments
- `XIHE_ATTACHMENTS_ALLOWED_EXTENSIONS` | 允许扩展名（逗号分隔） | 常见办公/图片清单
- `XIHE_ATTACHMENTS_ORPHAN_RETENTION_HOURS` / `XIHE_ATTACHMENTS_ORPHAN_CLEANUP_INTERVAL_MS` | 孤儿附件保留时长/清理间隔 | `24` / `3600000`

### memory（记忆检索与衰减策略；执行期常量，不是租户业务配置，打分与衰减在 `MemoryRetrievalService`）
- `XIHE_CP_MEMORY_RETRIEVAL_RELEVANCE_WEIGHT` / `XIHE_CP_MEMORY_RETRIEVAL_IMPORTANCE_WEIGHT` /
  `XIHE_CP_MEMORY_RETRIEVAL_RECENCY_WEIGHT` / `XIHE_CP_MEMORY_RETRIEVAL_CONFIDENCE_WEIGHT` |
  四路打分权重（0..1，须自洽） | `0.35` / `0.30` / `0.20` / `0.15`
- `XIHE_CP_MEMORY_RETRIEVAL_HALF_LIFE_DAYS` | 检索打分的时间半衰期（天） | `30`
- `XIHE_CP_MEMORY_DECAY_SLOW_HALF_LIFE_DAYS` / `XIHE_CP_MEMORY_DECAY_NORMAL_HALF_LIFE_DAYS` / `XIHE_CP_MEMORY_DECAY_FAST_HALF_LIFE_DAYS` | 三档衰减半衰期（`decay_class` 为 none/null 时不衰减） | `180` / `30` / `7`
- `XIHE_CP_MEMORY_DECAY_SWEEP_INTERVAL_MS` / `XIHE_CP_MEMORY_DECAY_SWEEP_INITIAL_DELAY_MS` | 衰减清扫节奏（只影响调度，不改衰减语义） | `3600000` / `60000`

### egress
- `XIHE_CP_EGRESS_WEB_FETCH_ALLOWED_HOSTS` | web_fetch 公网目标允许表（与 provider 出网是两个轴） | 空 ⇒ 不批准任何公网目标，Runtime fail-closed

### oauth（Remote MCP OAuth）
- `XIHE_CP_OAUTH_ENCRYPTION_KEY` | AES-256 加密 key（base64，prod 必给） | 空
- `XIHE_CP_OAUTH_ALLOW_DEV_KEY` | dev key 兜底（prod 须 false） | `true`
- `XIHE_CP_OAUTH_ALLOWED_HOSTS` | 允许 host（精确或 `*.suffix`，逗号分隔） | 空

### credentials（PLAN-0495 凭据域）
- `XIHE_CP_CREDENTIALS_KEY` | 单版 AES-256 key（与 key-ring 二选一） | 空
- `XIHE_CP_CREDENTIALS_KEY_RING` | 多版 key ring（JSON `{version: key}`，须含 current-version） | 空
- `XIHE_CP_CREDENTIALS_CURRENT_VERSION` | ring 当前版本指针 | `v1`
- `XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY` | dev key 兜底 | `true`
- `XIHE_CP_CREDENTIALS_FINGERPRINT_KEY` | PLAN-0576 指纹 HMAC key（独立，禁止复用加密 key；dev 用固定常量并 WARN） | 空

### dev launcher（scripts 侧）

- `XIHE_WAIT_FOR_CP_TIMEOUT` | `dev:host:wait-for-cp` 的**两路径统一**等待覆盖（秒；语义/名字不变） | 不设 ⇒ 按路径取默认
- `XIHE_WAIT_FOR_CP_REBUILD_TIMEOUT` | 仅**重建路径**（stale/missing/dirty ⇒ 本次会 clean compile）的等待覆盖（秒；task-180） | 不设 ⇒ 重建默认 240

### misc
- `XIHE_CHANNEL_ENABLED` / `XIHE_CHANNEL_HEARTBEAT_TIMEOUT_SECONDS` | PLAN-245 WS channel 开关/心跳超时 | `false` / `90`
- `XIHE_CP_PLUGIN_ENABLED` | PLAN-0691 插件面开关（false ⇒ 路由 404 fail-closed） | `false`
- `XIHE_UI_STATIC_ROOT` | PLAN-0632 SPA 同源目录（空=CP 仅 API） | 空
- `XIHE_SPRINGDOC_ENABLED` | springdoc 调试面开关（task-244 / PLAN-0763 D-800） | `false`
- `XIHE_CP_AUDIT_LOG_TO_CONSOLE` | audit 是否输出 console | `true`
- `XIHE_METRICS_ENABLED` | Prometheus 导出开关（关时不建 exporter bean；业务端口仍挂 `/actuator/health`） | `false`
- `XIHE_SEED_ADMIN` | 首次启动播种实例管理员（`cp.bootstrap.seed-admin`） | `false`

### 未出现占位符的登记项（引用点不在 `application.properties`，登记保留）
- `XIHE_CP_DATASOURCE_PASSWORD_ALLOW_BLANK` | 读取点 `SecurityDefaultsValidator.java:47`（校验器直接读 env，不是 properties 占位符）
- `XIHE_ENV` | 内建白名单；dotenv 链选择与各模块 dev 判定读它（`packages/agent/src/xihe_agent/dotenv_loader.py:18`）
- `XIHE_WAIT_FOR_CP_TIMEOUT` / `XIHE_WAIT_FOR_CP_REBUILD_TIMEOUT` | 读取点 `scripts/lib/wait-for-cp-budget.mts:2,4`
- `XIHE_METRICS_PORT` | **不是活键**：只出现在注释里，`application.properties:16` 明示刻意不设该占位符（设了会启独立 management context，探活 404），本表不登记
