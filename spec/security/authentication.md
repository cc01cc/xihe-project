# XH 身份认证

> 契约状态：`proposed`；实现状态：`partial`；Profile：`security`；Owner：Security/CP；来源：PLAN-0386、PLAN-0526、PLAN-0537、task-2281；更新：2026-12-11。
> 消费者：CP API、UI 登录客户端、Agent/Runtime 内部服务客户端

## 1. 当前实现

- 用户注册、登录和 refresh 由 `AuthService` 实现。
- 公开 API 使用 Bearer JWT；当前 JWT 携带用户 id、邮箱、平台角色和 Workspace id。
- 公开 `/api/v1/**` 接受 `USER`/`ADMIN`；内部 `/internal/v1/**` 使用 `INTERNAL_SERVICE` 服务认证。
- OAuth Authorization Code + PKCE 和 provider access token 与 XH 平台 JWT 分开。
- 内部服务凭据按方向拆分：`XIHE_RUNTIME_INBOUND_TOKEN`（CP→Runtime）、
  `XIHE_RUNTIME_SERVICE_TOKEN`（Runtime→CP）、`XIHE_AGENT_API_TOKEN`（CP↔Agent）。
  每个模块只读取自己方向的键，`XIHE_CP_API_TOKEN` 已退役且不得回退。
- credential rotation 使用独立 `XIHE_OPERATOR_TOKEN` 或管理员 JWT；
  operator 凭据只在 `/internal/v1/credentials/rotation/**` 生效，服务凭据不得执行密钥轮换。
  链路与密钥矩阵以本文件、`spec/config-env-target.md` 与 `DEV-024` 为准。
- MCP 逻辑入口无协议会话：CP **MUST NOT** 签发或回传 `mcp-session-id`，入站携带该头 **MUST** 返回 403 `MCP_SESSION_INVALID`（PLAN-0537）。

## 2. 规则

- Authentication **MUST** 在授权或 Workspace 访问前确认 principal 身份。
- 用户 JWT、内部服务 token 和 provider access token **MUST NOT** 互换使用。
- access/refresh token 内容、Cookie、Authorization header 和 provider secret **MUST NOT** 进入普通日志或审计 payload。
- 无效或过期凭证 **MUST** fail-closed，并返回稳定的 Problem Details code 和 requestId。
- OAuth requested scope 与 provider 返回的 scope **MUST** 做相等或明确允许的收窄校验；不一致时必须重新认证。

## 3. 目标差距

DEV-032 提出 `human/agent/service/system` 四类 principal，以及独立的 Agent 身份。
当前 CP 表结构和 `AuthService` 仍以 user 为中心。
该目标目前仅为 proposed；在独立身份 PLAN 冻结 schema 和 delegation 语义前，不启用 Agent principal，也不执行迁移。

## 4. 单机本地模式例外（PLAN-0526，**已移除**）

> **PLAN-0758 已移除本地模式**：`XIHE_LOCAL_MODE`、`LocalModeService`、`/auth/local-login`、
> `/auth/local-password-reset` 与 register 的省密分支全部删除；`bootstrap-status` 只回 `{initialized}`。
> 本节保留为历史口径快照，**不再是目标契约**；当前注册策略无本地模式例外（`closed` 一律 403 `REGISTRATION_CLOSED`）。
> 设计存档见 `internal/A03-xihe/docs/archive/deprecated/localmode-enablement.md`（`status: deprecated`）。

## 5 登录暴力破解防护（PLAN-0558）

- `POST /api/v1/auth/login` **MUST** 在凭证校验前按「规范化账号（trim + lowercase）」与
  「解析后的客户端 IP」双维度做失败计数；达到阈值 **MUST** 返回 429 `AUTH_RATE_LIMITED`
  与整数 `Retry-After`，并 **MUST NOT** 执行密码哈希。
- 未知账号 **MUST** 与存在账号使用同一计数、同一 429/401 形态和同一 detail；未知账号 **MUST** 执行一次 dummy BCrypt，避免时序枚举。
- 默认阈值：账号 5 次失败 / 900 秒窗口 / 900 秒锁定；IP 20 次 / 900 秒 / 900 秒；全局 BCrypt 并发默认 4。全部由 `cp.auth.login.*` 部署 env 覆盖；0 表示关闭对应维度。
- 计数状态 **MUST** 为 CP 进程内有界表；表满 **MUST NOT** 淘汰锁定或失败中的记录。v1 为单实例语义：多 CP 实例各自计数，重启清空计数与锁定。
- `X-Forwarded-For` **MUST** 默认忽略；仅当 socket `remoteAddr` 命中
  `cp.auth.login.trusted-proxies`（IP/CIDR）时，按右向左取第一个非可信 IP；IPv6 默认按 /64 聚合。
  反代 **MUST** 覆盖而非追加客户端提供的 XFF。
- 锁定 **MUST NOT** 撤销既有 access/refresh token；`/refresh` v1 不限流。账号锁定 **MUST** 自动过期。
  - **范围澄清（PLAN-0581，2026-10-31）**：本条的范围 **仅** 约束 0558 的**临时登录锁定**（自动过期）；
    它 **不覆盖** 管理员发起的账号状态变更 —— 后者按 §6 的「双通道撤销」处理，二者语义不同且不得互相援引。
- `/register` **MUST** 按客户端 IP 做请求限流（默认 30 次 / 3600 秒），并默认豁免回环地址（`cp.auth.login.register.exempt-loopback=true`），避免 host E2E 自锁。
- 失败 **MUST** 写 AUDIT JSONL；锁定/解锁 **MUST** 写 durable `audit_logs`，仅含掩码邮箱、IP、reason 与 requestId，**MUST NOT** 含密码、哈希或 token。

- 部署 env：`XIHE_CP_AUTH_LOGIN_ACCOUNT_{MAX_FAILURES,WINDOW_SECONDS,LOCK_SECONDS}`、
  `XIHE_CP_AUTH_LOGIN_ACCOUNT_MAX_CONCURRENT`、
  `XIHE_CP_AUTH_LOGIN_IP_{MAX_FAILURES,WINDOW_SECONDS,LOCK_SECONDS}`、
  `XIHE_CP_AUTH_LOGIN_GLOBAL_MAX_CONCURRENT`、`XIHE_CP_AUTH_LOGIN_MAX_TRACKED_KEYS`、
  `XIHE_CP_AUTH_LOGIN_CLEANUP_INTERVAL_MS`、`XIHE_CP_AUTH_TRUSTED_PROXIES`、
  `XIHE_CP_AUTH_LOGIN_IPV6_PREFIX_LENGTH`、
  `XIHE_CP_AUTH_LOGIN_REGISTER_{MAX_ATTEMPTS,WINDOW_SECONDS,LOCK_SECONDS}`、
  `XIHE_CP_AUTH_LOGIN_REGISTER_EXEMPT_LOOPBACK`。默认值以 `application.properties` 为准。

## 6 账号状态与双通道撤销（PLAN-0581）

- 账号状态由 `users.status`（`ACTIVE`|`DISABLED`）与 `users.deleted_at` 表达；
  `status ≠ ACTIVE` 或 `deleted_at IS NOT NULL` 的账号 **MUST NOT** 登录、**MUST NOT** 刷新、
  且其**既有 access token MUST NOT** 再通过认证。三条判定 **MUST** 同源（同一 DB 行），不允许「登录取库、请求取缓存」。
- 撤销 **MUST** 为双通道，且两通道的载体与判定点固定：
  **access** = `users.token_version`（claim `tv`，判定在 CP 的认证入口，PLAN-0580 已交付）；
  **refresh** = `users.session_version`（claim `sv`，判定在 `AuthService.verifyRefresh`，PLAN-0581 新增）。
  refresh token **MUST** 携带 `sv`；缺失 `sv` 的 token **MUST** 按已撤销处理，不得因「兼容旧 token」放行。
- 管理员发起的禁用、软删、重置密码 **MUST** 在同一事务内同时自增 `token_version` 与 `session_version`
  （双通道立即失效，禁止依赖 access TTL 或 7 天 refresh 窗口）；启用（`DISABLED → ACTIVE`）**MUST NOT** 复活旧凭据。
- 角色变更（PLAN-0580）**MUST** 只自增 access epoch，**MUST NOT** 撤销 refresh —— 降权不应把用户登出，refresh 重新签发时按 DB 当前角色与当前 epoch 取值。
- 非活跃账号的拒绝 **MUST** 复用既有 401 语义（access：`AUTHORIZATION_REQUIRED`；
  refresh/login：既有无效凭证形态），**MUST NOT** 产生 5xx，
  也 **MUST NOT** 通过错误码或 detail 泄露账号是否存在/被停用/被删除。
- 注册策略：`XIHE_AUTH_REGISTRATION_POLICY ∈ {open(默认), closed}`，非法值 **MUST** 启动 fail-fast；
  `closed` 时公开注册 **MUST** 返回 403 `REGISTRATION_CLOSED`，
  判定 **MUST** 在登录/注册限流之后、任何用户行创建之前。

## 7 跨语言样例

- JWT 正例、拒绝与时钟边界见 `../fixtures/auth-policy/jwt-vectors.json`。
- BCrypt 固定向量与 72 字节边界见 `../fixtures/auth-policy/bcrypt-vectors.json`。
- 样例版本、读取约定与已知差集见 `../fixtures/auth-policy/manifest.json`；样例不改变本节契约状态。

## 决策

### local-mode-removed

- 裁定：删除本地模式整套入口与省密分支，注册策略不再有本地模式例外。
- 边界：`bootstrap-status` 只回 `{initialized}`；`closed` 一律 403 `REGISTRATION_CLOSED`。
- 反例：保留 `/auth/local-login` 或 register 的省密分支作为后门。
- 被否掉的替代方案：保留本地模式作为开发便利——它会绕过认证契约，且无法在生产面收口。
