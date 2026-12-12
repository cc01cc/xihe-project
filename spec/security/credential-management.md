# XH 凭据管理

> 契约状态：`proposed`；实现状态：`partial`；Profile：`security`；Owner：Security（授权/审计）+ CP ConfigService（存储/密钥）
>
> 来源：凭据域设计（AAD v2、HMAC 指纹、密钥环轮换）
>
> 消费者：CP 凭据域、授权接入与管理 API、交付通道、UI、运维轮换
>
> 更新：2026-12-01

实现进度：

- 已实现并验证：存储、生命周期与轮换、授权接入与管理 API、交付通道（租约、工具获取、reveal、事件读面）。
- 已实现并测试：凭据表 schema 变更、AAD v2、HMAC 指纹与存量重加密作业；AAD 只读 v2，新建库不含 v1 行。
- 未实现：UI（登记 / 列表 / 绑定 / reveal 视图）。本文件所有 `MUST` 都是目标契约，未落地部分不得当作运行事实。

## 1. 范围与边界

凭据管理域（credential manager）承载 owner 级的独立凭据对象：登记、加密存储、生命周期与密钥轮换。
管理 API 挂 `/api/v1/credentials`。

与 provider connections 的边界：

- `provider_connections` 只存 owner-neutral 的 `credential_id` 引用，不存 `credential_ciphertext`。
- provider 的 lease / verify / export 经本域解密；link 与 use 分别受 `credential_use` 与 `credential_manage` 约束。
- MCP OAuth 独立于本域，不并入。
- provider 与 OAuth 两域仍是单 key，本域的轮换能力不自动扩展过去。
- 连接侧边界见 `spec/protocol/provider-api-types.md` 的 Credential Boundary。

owner 两级：`WORKSPACE > USER`，`owner_type` 取值 `USER` / `WORKSPACE`，不含 `SYSTEM`。

v1 形态固定：

- `kind` 仅 `token` 与 `key_pair`。
- `delivery_tier` 仅 `lease` 与 `reveal`，单通道语义。
- `broker` 是预留枚举值，**MUST** 在写入层被拒绝。

## 2. 对象与不变式

### 2.1 行结构

`credentials` 的关键列：

- 标识：`id`、`owner_type` / `owner_id`、`label`、`created_by`。
- 形态：`kind`、`delivery_tier`、`status`（`active` / `disabled`）。
- 版本：`revision` 单调，replace 递增；rotate 不改内容、不 bump。
- 密文：`secret_ciphertext` 是整体加密的单字段 JSON 载荷（token，或 access / secret 对）。
- 密钥元数据：`key_version`、`aad_version`（`2`）、`fingerprint_version`（`sha256` / `hmac-sha256-v1`）。
- 指纹与时间：`fingerprint`、`replaced_at` / `rotated_at`、创建与更新时间戳、软删位。

删除只写软删位，不做物理删除。

`credential_events` 是域审计存储，字段为 event_type / actor / owner / 时间，永不落值。

### 2.2 不变式

- I1：密文行与元数据 **MUST** 同事务写入；加密域不可用时登记失败。
- I2：AAD 只接受 v2。
- I3：轮换 **MUST NOT** 改变 credential id；replace 保 id 且 `revision` +1。
- I4：删除前 **MUST** 能产出引用报告；反查 grants 由授权域提供查询，作业编排归本域。
- I5：明文只存在于解密调用栈内，**MUST NOT** 写入任何持久面（日志、审计、DB 非密文列、响应）。
- I6：加解密 **MUST** 经 `CredentialEnvelope` 单一入口，禁止在调用点散落 AAD 拼装。

AAD 串为 `v2|credentialId|ownerType|ownerId|kind|revision|keyVersion`。
`aad_version` 默认 2 且仅允许 2，其他值显式失败。
create 用 `revision=1`；replace 用 `revision+1`，并先取 `keyVersion=current`。

### 2.3 指纹

`fingerprint` 是不可逆的展示与去重辅助，不含明文与后缀，展示截断归 UI。

- 新写 **MUST** 为 `HMAC-SHA256(cp.credentials.fingerprint-key, canonical)` 的 64-hex。
- 同时写 `fingerprint_version='hmac-sha256-v1'`。
- canonical 只由 `CredentialSecretCodec` 实现：token 原值，或 `accessKey + "\n" + secretKey`。
- 存量行 `fingerprint_version='sha256'` 仍可读、可审计，在 §5 重加密时改写为 HMAC。

### 2.4 威胁模型

AAD v2 只阻止“仅改 `secret_ciphertext` 列”的拼接与回滚：旧 revision、另一 kind、另一 keyVersion、另一 owner。
能同时改元数据列的对手需要整行签名，不在本契约范围。

## 3. 密钥与配置

### 3.1 加密层

- 单层 AES-256-GCM，实现为 `EnvelopeEncryptionService`，密文格式 `version:nonce:ciphertext`。
- 不引入 KEK / DEK；云 KMS、多租户或合规要求出现时再评估升级。
- 主密钥 `cp.credentials.encryption-key`。
- 密钥环 `cp.credentials.key-ring`，JSON 形态 `{version: base64 key}`；当前版本由 `cp.credentials.current-version` 指定。
- 环 **MUST** 包含 current 版本，缺则启动失败。

### 3.2 指纹密钥

- 独立密钥 `cp.credentials.fingerprint-key`，base64 编码 32 bytes，用于 HMAC-SHA256 指纹。
- 该密钥 **MUST NOT** 复用加密 key 或密钥环，避免跨协议 key reuse。
- prod 缺 `XIHE_CP_CREDENTIALS_FINGERPRINT_KEY` 时 fail-fast，由 `SecurityDefaultsValidator` 执行。
- dev 未配置时用固定公开常量派生并 WARN，不得用于真实凭据。
- 指纹 key 轮换不在本契约内，版本值已预留 `hmac-sha256-v2`。

### 3.3 启动校验

- dev 派生 key **MUST** 由 `cp.credentials.allow-dev-key` 显式允许。
- prod 未配置 key 或密钥环，或 `allow-dev-key=true`，一律 fail-fast 拒绝启动。

### 3.4 部署与回滚

本契约的 schema 变更不向后兼容：

- 变更应用后旧 CP 因缺少对应 migration 被 Flyway validate 拒绝，且旧代码无法解密 v2 行。
- 停写窗口从正式备份开始，到 schema 变更与新 CP 启动结束；之后可在线上分批重加密。
- 回滚唯一路径是恢复“变更前 + 停写后”的备份；备份之后的新写入会丢失。
- 反向降级 v2→v1 不在契约内。

## 4. 生命周期

- create：校验 owner / kind / tier / secret → 生成 id → 按 AAD 加密 → 同事务写行、`created` 事件与 AuditLogger。
- replaceSecret：保 id，重加密并重算 fingerprint，`revision` +1，写 `replaced_at`，记 `replaced` 事件。
- delete：软删并记 `deleted` 事件；引用报告由授权域反查 grants（I4）。

悬空校验供授权域消费，签名冻结：

- 入口是 `existsForOwner(ownerType, ownerId, credentialId)`，纯查询布尔。
- malformed、不存在、他人 owner、软删一律返回 `false`。
- 调用方把 `false` 映射为自身校验错误。

## 5. 轮换与密文升级

轮换作业同时做两件事：把行升到 current 密钥版本，并把 AAD 与指纹升到 v2 与 HMAC。

### 5.1 待处理行

- 待处理条件是 `key_version != current` 或 `fingerprint_version != 'hmac-sha256-v1'`。
- 待处理行的 AAD **MUST** 为 v2。

### 5.2 扫描与单行步骤

- 扫描 **MUST** 用 id 游标：`id > lastId AND deleted_at IS NULL`，按 id 升序。
- 单次运行在服务内部循环分页直到游标结束，**不得**恒取 page0。
- 软删行跳过，不重加密、不复活。
- 单行步骤：以 v2 AAD 解密 → 用当前 `keyVersion` 与 v2 AAD 重加密 → 从 JSON 明文重算 HMAC → CAS 写回。
- 写回列：`secret_ciphertext`、`key_version`、`aad_version=2`、`fingerprint`、`fingerprint_version='hmac-sha256-v1'`、`rotated_at`。

CAS **MUST** 以「读取时的密文 + `deleted_at IS NULL`」为条件。
因此 replaceSecret 与轮换互不覆盖，已删除行不会被写回。

### 5.3 失败处理

- 失败只在本次运行内分类：解密失败、未知 AAD 版本、持续 CAS 冲突记 `unmigratable`。
- `unmigratable` 行逐条记 id 与 reason 到应用日志（evidence 用途），**不**新增持久化状态列。
- 游标 **MUST** 跨过失败行，不设失败上限；失败上限会让尾部行永远到不了。
- 失败行由后续运行重试。
- 运行审计只含条数、结果与 `unmigratable` id，不含值。

### 5.4 入口与终止判据

- 入口是 internal `POST /internal/v1/credentials/rotation/runs`，Bearer service auth。
- **不得**用 `xihe credential rotate` 判定存量重加密完成：CLI 的 `pendingTotal` 只统计 key 版本，会漏掉 AAD 与指纹。
- 终止判据：一次“到达游标末尾”的运行满足「待处理行 = 0，且每条 `unmigratable` 行有本次运行 id 证据」。
- 被中断或未到游标末尾的运行不算终止。
- 旧 key 退役仍按 `key_version` 计数为 0 判定，不按总重加密计数。
- `CredentialRotationStatus` 与 internal wire **MUST NOT** 因重加密新增字段；计数走只读 SQL / evidence 与日志。

## 6. 审计

### 6.1 域动作

- 动作固定四个：`credential_created` / `credential_replaced` / `credential_deleted` / `credential_rotated`。
- detail 只含 id、owner、kind、tier 与 fingerprint；明文与后缀一律不入。
- 轮换汇总记 `credential_rotated`，计数键为 `migrated` / `conflicts` / `failures` / `remaining` / `targetVersion`，不含值。

### 6.2 域事件与交付动作

- `credential_events` 落 `created` / `replaced` / `deleted` 与交付事件；轮换只记运行汇总，不逐行写事件。
- 交付动作 `credential_lease_issued` / `credential_lease_redeemed`：actor `agent:<principalId>`，与租约行同事务。
- `credential_revealed`：actor `user:<userId>`，只在成功时记。
- step-up 失败记 `credential_reveal_failed`，只入 AUDIT 流，不写域事件行。
- 以上动作均不含值；交付与 reveal 的审计口径同时写在 `security/audit.md`。

### 6.3 读面

- `GET /api/v1/credentials/{id}/events` 返回 owner 可见的 `credential_events` 轨迹：eventType / actor / 时间，无值。
- 交付动作同时写域事件行与 AUDIT 流。

## 7. 交付边界（v1）

密文只经受控交付通道离开存储，两条通道都以 grant 求交，缺 grant 一律 fail-closed。

- `lease` 档只走一次性租约。
- `reveal` 档只走 step-up reveal，响应 `no-store`。

### 7.1 Agent 获取通道

- Agent 通过 CP-owned 工具 `acquire_credential` 取用；`credential_use` 求交与既有 ask 审批在 tool-call 边界完成。
- CP handler 只签发 `xhcred_<32 位小写十六进制>` 的 run 绑定变量 token，TTL 五分钟，不向 Agent 交付明文。
- token 只绑定 `runId + principalId + sessionId + workspaceId + credentialId + revision`。
- 过期、跨 run、revision 变更或缺少精确 `credential_use` 时原样保留，不报错。

### 7.2 变量替换

- 替换只发生在 CP MCP `tools/call` 边界。
- 会替换：`write_file.content`、`execute_command.command/args`、`edit_file.new_string`、`apply_patch.patches[].hunks[].after`，以及 MCP / HTTP 业务参数。
- 不替换：`path`、`url`、`rootId`、`cwd`、`expectedHash`、方法名、工具名、header 名。
- 未知 token 原样保留。
- 审计只记 run / tool / toolCall / credential / 字段 / 次数 / 结果，不记 token 或明文。
- shell 内 `curl` 等直接出网不在 CP 可见范围。

### 7.3 授权约束

- agent principal 的 `credential_use` 有效 cap **MUST** 是具体 `credential:<uuid>`。
- `credential:*` 在 agent cap **MUST** fail-closed，绑定写入 **MUST** 拒绝通配。
- `credential_reveal` 与 `credential_manage` **MUST NOT** 授予 agent。
- 非 owner agent 的使用资格只来自显式绑定或同 workspace 共享；跨 owner、跨 workspace 且无绑定 **MUST** 拒绝。
- 显式绑定只写 exact id，明文仍只走原有租约与兑换边界。

### 7.4 reveal 例外通道

- 仅限 reveal 档凭据，必须经 step-up（重输登录密码）与失败限流（进程内 5 次 / 15 分钟）。
- 响应 `no-store`，明文只给本次。
- 审计 `credential_revealed` 可区分且不含值。
- v1 不接 ask，不建 pending approval，不得扩展为通用读。

### 7.5 broker 预留

- 档位语义是服务端注入，消费方只持引用：不经第三方注入代理，不把明文交给消费方内存。
- 出现「凭据必须不经任何消费方内存」的真实场景时再评估。

## 8. 未决与风险

- `SYSTEM` owner 与 AGENT owner 未定，后置评估。
- 生产级轮换窗口与运行参数需在真实数据规模下复核。
- 轮换演练已通过：两版本密钥环与退役计数为零的集成证据。
- 真实环境的存量重加密尚未执行：须先确认停写窗口、重取正式备份，再按 §5.4 的终止判据运行；执行前不得宣称已收敛。
- 已升级行仍需保留旧 key 直到退役校验通过，退役前不得从环中移除旧 key。
