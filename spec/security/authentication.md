# XH 身份认证

> 契约状态：`proposed`；实现状态：`partial`；Profile：`security`；Owner：Security/CP  
> 消费者：CP API、UI 登录客户端、Agent/Runtime 内部服务客户端  
> 更新：2026-12-11

## 1. 当前实现

认证面按调用方分三类：用户面、内部服务面、第三方 provider。三类凭据互不通用。

### 1.1 用户面

- 注册、登录与 refresh 由 `AuthService` 实现。
- 公开 API 使用 Bearer JWT，claim 携带用户 id、邮箱、平台角色与 Workspace id。
- 公开 `/api/v1/**` 接受 `USER` / `ADMIN`。
- OAuth Authorization Code + PKCE 与 provider access token 独立于平台 JWT，二者不互相替代。

### 1.2 内部服务面

内部 `/internal/v1/**` 使用 `INTERNAL_SERVICE` 服务认证。

内部服务凭据按方向拆分，一个方向一把钥匙：

- `XIHE_RUNTIME_INBOUND_TOKEN`：CP → Runtime。
- `XIHE_RUNTIME_SERVICE_TOKEN`：Runtime → CP。
- `XIHE_AGENT_API_TOKEN`：CP ↔ Agent。

每个模块只读取自己方向的键。共享的 `XIHE_CP_API_TOKEN` 不得重新引入，也不得作为回退。

credential rotation 使用独立 `XIHE_OPERATOR_TOKEN` 或管理员 JWT。
operator 凭据只在 `/internal/v1/credentials/rotation/**` 生效；服务凭据不得执行密钥轮换。
链路与密钥矩阵以本文件、`spec/config-env-target.md` 与 `DEV-024` 为准。

### 1.3 MCP 入口

MCP 逻辑入口无协议会话：CP **MUST NOT** 签发或回传 `mcp-session-id`。
入站携带该头 **MUST** 返回 403 `MCP_SESSION_INVALID`。

## 2. 规则

- Authentication **MUST** 在授权或 Workspace 访问前确认 principal 身份。
- 用户 JWT、内部服务 token 和 provider access token **MUST NOT** 互换使用。
- access/refresh token 内容、Cookie、Authorization header 和 provider secret **MUST NOT** 进入普通日志或审计 payload。
- 无效或过期凭据 **MUST** fail-closed，并返回稳定的 Problem Details code 和 requestId。
- OAuth requested scope 与 provider 返回的 scope **MUST** 做相等或明确允许的收窄校验；不一致时 **MUST** 重新认证。

## 3. 目标差距

目标态（DEV-032）把 principal 分为 `human` / `agent` / `service` / `system` 四类，并给 Agent 独立身份。
当前 CP 表结构与 `AuthService` 仍以 user 为中心。

该目标仅为 proposed：在独立身份设计冻结 schema 与 delegation 语义之前，
不启用 Agent principal，也不改动现有 schema。

## 4. 登录暴力破解防护

### 4.1 失败计数与阈值

`POST /api/v1/auth/login` **MUST** 在凭据校验前按两个维度做失败计数：
规范化账号（trim + lowercase）与解析后的客户端 IP。

达到阈值 **MUST** 返回 429 `AUTH_RATE_LIMITED` 与整数 `Retry-After`，
并 **MUST NOT** 执行密码哈希。

未知账号 **MUST** 与存在账号使用同一计数、同一 429/401 形态和同一 detail。
未知账号 **MUST** 执行一次 dummy BCrypt，避免时序枚举。

| 维度 | 默认阈值 |
|---|---|
| 账号 | 5 次失败 / 900 秒窗口 / 900 秒锁定 |
| IP | 20 次失败 / 900 秒窗口 / 900 秒锁定 |
| 全局 BCrypt 并发 | 4 |

阈值由 `cp.auth.login.*` 部署 env 覆盖；0 表示关闭对应维度。

### 4.2 计数状态

计数状态 **MUST** 是 CP 进程内有界表；表满时 **MUST NOT** 淘汰锁定中或失败中的记录。

v1 为单实例语义：多 CP 实例各自计数，重启清空计数与锁定。

### 4.3 客户端 IP 解析

`X-Forwarded-For` **MUST** 默认忽略。

仅当 socket `remoteAddr` 命中 `cp.auth.login.trusted-proxies`（IP/CIDR）时，
按右向左取第一个非可信 IP；IPv6 默认按 /64 聚合。

反代 **MUST** 覆盖而非追加客户端提供的 XFF。

### 4.4 锁定边界、注册限流与审计

- 锁定 **MUST NOT** 撤销既有 access/refresh token；`/refresh` v1 不限流。
- 账号锁定 **MUST** 自动过期。
- 本节的锁定只指临时登录锁定。管理员发起的账号状态变更按 §5 的双通道撤销处理，二者语义不同，不得互相援引。
- `/register` **MUST** 按客户端 IP 限流（默认 30 次 / 3600 秒），默认豁免回环地址（`cp.auth.login.register.exempt-loopback=true`），避免 host E2E 自锁。
- 失败 **MUST** 写 AUDIT JSONL；锁定与解锁 **MUST** 写 durable `audit_logs`，只含掩码邮箱、IP、reason 与 requestId，**MUST NOT** 含密码、哈希或 token。

部署 env（默认值以 `application.properties` 为准）：

- `XIHE_CP_AUTH_LOGIN_ACCOUNT_{MAX_FAILURES,WINDOW_SECONDS,LOCK_SECONDS}`
- `XIHE_CP_AUTH_LOGIN_ACCOUNT_MAX_CONCURRENT`
- `XIHE_CP_AUTH_LOGIN_IP_{MAX_FAILURES,WINDOW_SECONDS,LOCK_SECONDS}`
- `XIHE_CP_AUTH_LOGIN_GLOBAL_MAX_CONCURRENT`
- `XIHE_CP_AUTH_LOGIN_MAX_TRACKED_KEYS`
- `XIHE_CP_AUTH_LOGIN_CLEANUP_INTERVAL_MS`
- `XIHE_CP_AUTH_TRUSTED_PROXIES`
- `XIHE_CP_AUTH_LOGIN_IPV6_PREFIX_LENGTH`
- `XIHE_CP_AUTH_LOGIN_REGISTER_{MAX_ATTEMPTS,WINDOW_SECONDS,LOCK_SECONDS}`
- `XIHE_CP_AUTH_LOGIN_REGISTER_EXEMPT_LOOPBACK`

## 5. 账号状态与双通道撤销

### 5.1 状态判定

账号状态由 `users.status`（`ACTIVE` | `DISABLED`）与 `users.deleted_at` 表达。

`status ≠ ACTIVE` 或 `deleted_at IS NOT NULL` 的账号 **MUST NOT** 登录、**MUST NOT** 刷新，
其既有 access token **MUST NOT** 再通过认证。
三条判定 **MUST** 同源（同一 DB 行）：不允许登录取库、请求取缓存。

### 5.2 双通道撤销

撤销 **MUST** 为双通道，两通道的载体与判定点固定：

- access：`users.token_version`（claim `tv`），判定在 CP 的认证入口。
- refresh：`users.session_version`（claim `sv`），判定在 `AuthService.verifyRefresh`。

refresh token **MUST** 携带 `sv`；缺失 `sv` 的 token **MUST** 按已撤销处理，
**MUST NOT** 以兼容旧 token 为由放行。

### 5.3 触发面

- 管理员发起的禁用、软删、重置密码 **MUST** 在同一事务内同时自增 `token_version` 与 `session_version`。双通道立即失效，不得依赖 access TTL 或 7 天 refresh 窗口。
- 启用（`DISABLED → ACTIVE`）**MUST NOT** 复活旧凭据。
- 角色变更 **MUST** 只自增 access epoch，**MUST NOT** 撤销 refresh。降权不应登出用户；refresh 重新签发时按 DB 当前角色与当前 epoch 取值。

### 5.4 拒绝形态与注册策略

- 非活跃账号的拒绝 **MUST** 复用既有 401 语义：access 用 `AUTHORIZATION_REQUIRED`，refresh/login 用既有无效凭据形态。
- 拒绝 **MUST NOT** 产生 5xx，也 **MUST NOT** 通过错误码或 detail 泄露账号是否存在、被停用或被删除。
- 注册策略 `XIHE_AUTH_REGISTRATION_POLICY ∈ {open(默认), closed}`；非法值 **MUST** 启动 fail-fast。
- `closed` 时公开注册 **MUST** 返回 403 `REGISTRATION_CLOSED`，判定在登录/注册限流之后、任何用户行创建之前。
- `GET /api/v1/auth/bootstrap-status` 只回 `{initialized}`。

## 6. 跨语言样例

- JWT 正例、拒绝与时钟边界见 `../fixtures/auth-policy/jwt-vectors.json`。
- BCrypt 固定向量与 72 字节边界见 `../fixtures/auth-policy/bcrypt-vectors.json`。
- 样例版本、读取约定与已知差集见 `../fixtures/auth-policy/manifest.json`。
- 样例只冻结跨语言结果，不改变本文契约状态。
