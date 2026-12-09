# MVP 持久状态、所有权与生命周期

> 契约状态：`active`；实现状态：`partial`。
> Profile：`architecture`；Owner：XH 跨边界 owner；各资源 owner 见 §3–§4。
> 消费者：launcher/manager、CP、Runtime、Agent、UI、support bundle、发布审查者。
> 来源：task-1835；D-1999/D-2000/D-2001/D-2023；基线 A03 `b08af07ec` / one `2e4516acc`；更新 2026-12-08。
> 本文冻结跨域状态、所有权、失败、兼容与发布门；字段级定义仍以
> `persistence-manifest.json`、`files/blob-storage.md`、`mvp-instance-lifecycle.md`、
> `runtime-topology.md` 为准。本文取代 2026-12-04 plan-inventory 中的矩阵表，后者只保留审查历史。

## 1. 范围与非目标

本文回答四类跨域问题：

1. 哪些状态是实例持久资产，哪些可重建或可丢弃；
2. 每类状态由谁创建、读取、修改、删除、备份和恢复；
3. 安装到删除的失败路径上，系统必须拒绝什么、保留什么、如何恢复；
4. HTTP、SSE、MCP、manifest、DB、blob、cache 和 backup 哪些面允许演进而不得静默混跑。

非目标：

- 不复制表字段、索引、RLS 和事务边界；以 `spec/persistence/` 为准。
- 不复制 blob 写入、GC 和多 root 细节；以 `spec/files/blob-storage.md` 为准。
- 不复制工作根四轴、AGENTS.md 和逐根 checkpoint 规则；以
  `spec/workspace/working-root-model.md` 为准。
- 不定义 HTTP payload、事件 schema 或 UI 视觉；以 OpenAPI、事件 catalog 和 `spec/ui/` 为准。

## 2. 基线与状态轴

| 事实 | 当前读数 | 说明 |
| --- | --- | --- |
| A03 HEAD | `b08af07ec` | 工作根 V286 已在 HEAD |
| one HEAD | `2e4516acc` | 卡账与台账基线 |
| 迁移文件 | 269 个 `V*.sql` | latest `V286__task2088_working_root.sql` |
| manifest | 268 个迁移 / `V285` / 153 表 | `generatedFrom.head=291e8e7c1`，落后 HEAD |
| `verify.mjs` | exit 1，4 项 freshness 失败 | 见 §10；这是发布门缺口，不是已通过 |
| V286 | 仅 `ALTER TABLE` | 新增工作根列/约束，不新增表；153 表计数不变 |
| Scratchpad | `scratchpad_containers` + `scratchpad_notebooks` | V294 把旧单文档迁为默认记事簿；多记事簿独立 revision/TTL |
| Harness | 15 张 harness 表 | V243/V255/V256/V258 已落库，不再是 proposed-only |

状态轴：

| 状态 | 含义 |
| --- | --- |
| `effective` | 已由 decision 冻结；实施或真实验收状态另列 |
| `partial` | 代码或契约存在，但真实栈/恢复/发布证据未完整 |
| `open` | 已知缺口；必须由 owner 收口，不得写成通过 |
| `blocked_by decision` | 未裁定；不得自行选默认 |
| `unverified` | 尚无真实证据，只有设计或定向测试 |

## 3. 持久状态清单

### 3.1 实例状态与共享只读状态

| ID | 资源 | Owner | 路径/载体 | 版本字段 | 引用 |
| --- | --- | --- | --- | --- | --- |
| S01 | PostgreSQL cluster 与 153 张业务表 | CP persistence | `<dataRoot>/data/pg`；实例 DB | Flyway `V286`；backup `dbSchemaVersion` | `spec/persistence/README.md` |
| S02 | 实例根 / dataRoot | launcher | `%LOCALAPPDATA%\Xihe\instances\<instanceId>`；单实例 `instances/default` | `instance.json.schemaVersion=1` | `mvp-instance-lifecycle.md` §1 |
| S03 | 实例 manifest | launcher | `<instanceRoot>/instance.json` | `schemaVersion=1`；`versions.app/pg/node/mxc` | `packages/pkg/launcher/instance.schema.json` |
| S04 | manager 状态库 | manager | `%LOCALAPPDATA%\Xihe\manager\manager.db` | 无 `user_version`；当前为 `CREATE IF NOT EXISTS` | `ManagerState.java` |
| S05 | runtime 读数 | launcher | `<instanceRoot>/runtime.json` | 无持久版本；phase/ports/pids | `mvp-instance-lifecycle.md` §1.1 |
| S06 | Blob/File | CP files | `<dataRoot>/data/blobs`；`storageRoots[]` | `storage_format=1`；`(storage_root_id, storage_key)` | `spec/files/blob-storage.md` |
| S07 | Workspace 工作树 / shadow Git | CP workspace + Runtime | `<dataRoot>/data/workspaces`；`.xihe-shadow/<rootId>.git` | `rootId` 稳定；V286 工作根列 | `spec/workspace/working-root-model.md` |
| S08 | Runtime state / artifacts | Runtime | `<dataRoot>/data/runtime-state`：device_id、job-output、event-spool、browser-tools | 无持久版本；可重建 | `runtime-topology.md` §3 |
| S09 | secrets | launcher | `<instanceRoot>/secrets`；`launcher.properties`、`FIRST-RUN.txt`、启动凭据 | 无格式版本；不得入 manifest | `mvp-instance-lifecycle.md` §1.1 |
| S10 | Logs | 各服务/launcher | `<instanceRoot>/logs` | 无版本；按大小/实例保留 | `runtime-topology.md` §3 |
| S11 | PID / 锁 | launcher/Runtime | `<instanceRoot>/run/launcher.lock`、`instance-manifest.lock`；manager 命令锁 | 无版本；进程确认后清理 | `Launcher.java`、`ManagerState.java` |
| S12 | Node/MXC/MCP/plugins 实例物化 | launcher/CP | `<dataRoot>/data/node`、`data/mxc`、`data/mcp-packages`、`data/plugins` | 按 kind/version 或包版本；普通复制，不硬链接 | `RuntimeCache.java` |
| S13 | backup-v1 | manager | `%LOCALAPPDATA%\Xihe\backups\<instanceSlug>-<timestamp>` | `backupVersion=backup-v1`；`schemaVersion=1` | `mvp-instance-lifecycle.md` §3 |
| S14 | Direct-attach 用户目录 | 用户；Runtime 校验 | 用户显式授权路径；`workspace_roots` 记录 | `rootId` 稳定；`access` 受限 | `working-root-model.md` |
| S15 | Runtime cache | installer/manager | `%LOCALAPPDATA%\Xihe\runtimes\{app,pgsql,node,mxc}\<version>` | `.xh-runtime.json` `schemaVersion=1` | `RuntimeCache.java` |
| S16 | 安装 payload | installer | `<installDir>/payload` | 安装器版本；只读共享 | `packages/pkg/installer.nsi.template` |

S08 的 `runtime-state` 子项以 `device.rs`、`job-output` 和 `ws_file_handler.rs` 为准；
其中 `browser-tools/allowed-origins.json` 是浏览器 allowlist 的持久读数。

### 3.2 备份、GC、删除与恢复

| ID | 备份 | GC / 删除 | 恢复 | 状态 |
| --- | --- | --- | --- | --- |
| S01 | backup-v1 的 DB dump | 仅随实例删除；不做表级自动清空 | 同版本空/停止实例 `pg_restore` | `partial`：真实恢复未验 |
| S02 | 随实例目录；不单独备份 | 仅显式删除目标实例 | 新建实例后导入 | `effective` |
| S03 | backup-v1 复制 `instance.json` | 仅实例删除 | 用清单重建目录 | `effective` |
| S04 | 不入 backup-v1；可由实例根重扫 | 仅实例删除 | 重建；displayName 等管理偏好可能丢失 | `open`：无 schema 版本 |
| S05 | 不入备份 | 停止后重建 | 重新探测 | `effective` |
| S06 | DB + `data/blobs` + roots 清单 | mark-and-sweep；软删除后宽限 | 同实例 backup-v1 | `partial`：真实备份未验 |
| S07 | 随实例 `data/workspaces` | Workspace 生命周期；checkpoint retention | 同实例 backup-v1 | `partial`：逐根 checkpoint 未全验 |
| S08 | 不入 backup-v1 | orphan sweep；停止后清理 | 重新生成 | `effective`：可丢弃 |
| S09 | 默认排除；另行安全导出 | 仅实例删除 | 重新录入或安全恢复 | `effective` |
| S10 | 可选 support bundle | 按实例/大小轮转 | 只读排查 | `effective` |
| S11 | 不备份 | 进程确认后清理 | 启动时对账 | `effective` |
| S12 | 不入 backup-v1 | 实例删除；共享 cache 引用检查 | 重新物化 | `partial`：双实例未验 |
| S13 | backup-v1 自身 | 保留最近 3 份手动备份 | 只恢复同版本空/停止实例 | `partial`：真实演练未验 |
| S14 | 不由 XH 负责 | 用户自己管理 | 用户自己恢复 | `effective`：边界明确 |
| S15 | 不进实例备份 | manager 引用检查后删除 | 重新物化 | `partial`：共享删除未验 |
| S16 | 不进实例备份 | 安装器/manager | 重装 | `effective`：共享只读 |

## 4. 所有权矩阵

| ID | 创建 | 读/执行 | 修改 | 删除 | 备份/恢复 | 多实例可写 | 判定 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| S01 | bootstrap/launcher | CP app | CP app/migrator | manager | manager + CP quiesce | 仅实例 | OK |
| S02 | launcher | launcher/manager | launcher | manager | manager | 仅实例 | OK |
| S03 | launcher | launcher/manager/CP | launcher typed API | manager | manager | 仅实例 | OK |
| S04 | manager | manager | manager | manager | 重扫实例根 | manager 单写 | OPEN：无版本 |
| S05 | launcher | launcher/operator | launcher | launcher | 不备份 | 仅实例 | OK |
| S06 | CP files | CP files/授权调用方 | CP files | CP files GC | manager + CP | 仅实例 | OK |
| S07 | CP workspace/Runtime | CP/Runtime | CP/Runtime | Workspace owner | manager | 仅实例 | OK |
| S08 | Runtime | Runtime | Runtime | Runtime/launcher | 不备份 | 仅实例 | OK |
| S09 | launcher | launcher/CP 子进程 | launcher | manager | 不备份 | 仅实例 | OK |
| S10 | 各服务 | operator/support | 各服务 | manager | 可选 | 仅实例 | OK |
| S11 | launcher/Runtime | launcher/Runtime | launcher/Runtime | 进程确认 | 不备份 | 仅实例 | OK |
| S12 | launcher/CP | CP/Runtime | launcher/CP | manager | 不备份 | 仅实例 | OK：普通复制 |
| S13 | manager | manager/operator | 不可改写 | operator | backup-v1 自身 | 仅实例 | OK |
| S14 | 用户 | Runtime 校验后 | 用户/Runtime 受限 | 用户 | 不由 XH 负责 | 用户目录 | 边界明确 |
| S15 | installer/manager | 所有实例只读 | manager staging/verify | manager refcount | 不备份 | 共享只读 | OK |
| S16 | installer | 所有服务只读 | installer | installer | 重装 | 共享只读 | OK |

红色或未决项：

- `S04`：manager 状态库当前没有 schema 版本；升级时必须显式检测，不能用
  `CREATE TABLE IF NOT EXISTS` 把旧结构当成新结构。
- `S12`：Node/MXC 使用普通复制视图，不以 hard link 共享文件记录；删除共享 cache
  仍必须扫描实例引用，不能由实例内进程直接删除。
- `S15`：共享 cache 允许物理多版本，但活跃实例只能使用 manifest 指向的当前 app/PG
  版本；不同 app/PG 版本实例不得同时运行。

## 5. 生命周期与失败矩阵

### 5.1 正常生命周期

| 阶段 | Owner | 必须满足 | 状态写入 | 失败处理 |
| --- | --- | --- | --- | --- |
| install | installer | 单 app 安装；不创建实例业务数据 | 无实例清单 | 安装失败不改实例目录 |
| create instance | launcher | UUID canonical id；manifest 字段齐全；路径不越界 | `instance.json` 原子写 | 拒绝重复 stack/端口/dataRoot |
| start | launcher | `launcher.lock`；端口可用；secrets 可读 | `runtime.json` phase=starting | 清理本实例子进程，保留诊断 |
| ready | launcher/health | PG、CP、Agent、Runtime、UI 全部通过 | phase=ready | 缺一不可标 ready |
| degraded | health probes | 进程存活但业务探针失败 | phase=degraded/failed | 记录原因；不静默切换 host |
| crash | manager/launcher | 进程退出可检测；实例数据保留 | 记录 failureCount | 显式重启；退避 |
| restart | launcher | 复用实例根与冻结版本 | 对账 pid/端口 | 不自动改 dataRoot/端口 |
| stop | launcher | 只停止本实例进程树 | desiredState=stopped | 保留 DB/blob/workspace |
| backup | manager | 实例已停；backup-v1 覆盖 DB/blob/workspace/config/manifest | backup-v1 + manifest | 半成品不覆盖旧备份 |
| restore | manager | 目标空/停止；同版本 | 新实例根 + 新 DB | 版本不匹配或活实例拒绝 |
| upgrade | manager | 停止 → backup-v1 → 切 manifest → 迁移 → 验证 | manifest 版本更新 | 失败只从同版本备份恢复 |
| rollback | manager | backup-v1 + 旧版本指针 | manifest 恢复 | 不做 down migration |
| delete | manager | 先停止；显式确认；目标只属于本实例 | 删除实例根/注册信息 | 共享 cache 只按引用清理 |

### 5.2 失败模式

| 失败 | 必须行为 | 不得行为 | 验证 owner |
| --- | --- | --- | --- |
| 磁盘满 | 写入前检查；staging 失败；返回稳定错误 | committed DB 行指向缺失字节 | task-1818/1828 |
| 端口冲突 | 启动前探测；拒绝本实例启动 | 静默漂移到其他实例端口 | task-1825 |
| DB 损坏 | 拒绝 ready；进入 failed/degraded；保留诊断 | 自动 `initdb` 覆盖现有 cluster | task-1828 |
| 半写入 | Blob 原子 move；DB 事务；manifest 原子写 | 写一半后标记成功 | task-1818/1825 |
| 并发启动 | `launcher.lock` + 端口探测；一个成功 | 两个 launcher 同时写 runtime.json | task-1825 |
| 版本混跑 | 活跃实例只允许当前 app/PG；清单不一致拒绝 | 不同 app/PG 版本实例同时运行 | task-1829/D-2000 |
| 共享 cache 删除 | 扫描实例引用；有引用拒绝 | 实例 admin 直接删共享版本 | task-1829 |
| secrets 缺失/ACL 失效 | 启动前命名拒绝；不生成开发默认密钥 | 静默使用默认密钥 | task-1825 |
| 备份/恢复并发 | 实例锁 + DB/文件一致性检查 | 在线覆盖正在写入的实例 | task-1828 |
| manager schema 漂移 | 检测 `user_version`；拒绝未知结构 | 用 `IF NOT EXISTS` 静默沿用旧表 | OPEN-03 |

## 6. 兼容性矩阵

| 面 | 当前契约 | 版本/迁移 | 回滚 | Owner | 状态 |
| --- | --- | --- | --- | --- | --- |
| HTTP API | `/api/v1`；service `/internal/v1` | 不兼容变更走新路径/新契约 | 新端点重生成；不保留双面 | CP API | `partial` |
| OpenAPI/UI types | OpenAPI 为 SSOT；生成物同 HEAD | task-2009 单写手合并 delta | 重新生成；禁止手改 | CP/UI contract | `partial`：delta |
| SSE/WS | durable state 权威；事件是 hint | `schemaVersion=1`；用户通道无 replay | 断线按 durable state 重建 | CP event | `partial` |
| MCP | stateless gateway；不签发 `mcp-session-id` | Runtime `rmcp`；协议头按当前版本 | 不引入有 session client | CP MCP/Runtime | `partial` |
| Instance manifest | `schemaVersion=1`；UUID；未知键拒绝 | 升级显式改 manifest | 恢复旧 manifest + backup-v1 | launcher | `partial` |
| DB schema | Flyway forward-only；`V286` | 新迁移同步 manifest | 不做 down migration | CP persistence | `partial`：manifest stale |
| Blob/File | `storage_format=1`；SHA-256 | 变更升 `storage_format` | 同实例重建/恢复 | CP files | `partial` |
| Runtime cache | `{app,pgsql,node,mxc}/<version>`；marker v1 | 物理多版本；活跃实例固定当前 app/PG | 切回旧 manifest + 旧目录 | launcher/manager | `partial` |
| Backup format | `backup-v1`；`schemaVersion=1` | 固定封套；默认不含 secrets | 同版本空/停止实例 | manager | `partial` |
| Manager state | SQLite；当前无 schema 版本 | 需要显式版本/迁移守卫 | 重建；管理偏好可丢 | manager | `open` |

## 7. 不可逆决策与未决项

| ID | 事项 | 状态 | 依据 | 实现/验证 | 已裁边界 |
| --- | --- | --- | --- | --- | --- |
| ARCH-01 | Runtime cache 版本策略 | `effective` | D-2000 | task-1825/1829 | 物理多版本；活跃实例固定当前 app/PG |
| ARCH-02 | 备份封套与恢复语义 | `effective` | D-2000 | task-1828 | backup-v1；默认无 secrets；保留 3 份；同版本空/停止 |
| ARCH-03 | DB 回滚语义 | `effective` | D-2000 | task-1822/1828 | 不做 down migration；失败只从同版本备份恢复 |
| ARCH-04 | 实例身份映射 | `effective` | D-2000 | task-1825/1829 | launcher 生成 UUID；CP 只消费；不是安全主体 |
| ARCH-05 | 安装/卸载保留策略 | `effective` | D-2000/D-2001 | task-1828 | 卸载默认保留数据；按实例删除 |
| ARCH-06 | 文件授权边界 | `effective` | D-2000/FILE-001 | task-1818 | principal/workspace 授权；不跨实例共享 |
| ARCH-07 | Provider 本地/私网边界 | `effective` | D-2000 | task-1833/1821 | local/private 显式 allowlist；metadata/link-local 拒绝 |
| ARCH-08 | Harness 落库边界 | `effective` | D-2000 | V243–V258/V285 | 不伪装原生 session/message；15 表已落库 |
| ARCH-09 | Candidate 实例边界 | `effective` | D-2000 | task-1825/1828 | 只可创建/快照启动；不自晋升、不共享可写 |
| ARCH-10 | 工作根四轴分离 | `effective` | D-2023 | V286/task-2088 | 默认根、Session 覆盖、Run 快照、权限根集分离 |
| ARCH-11 | 用户身份与实例边界 | `effective` | D-1999/D-2000/D-1984 | MULTIUSER | 每实例 users；无跨实例 SSO；principal ≠ OS account |
| ARCH-12 | Scratchpad 多记事簿 | `effective` | task-2205 | V294/task-2205 | 每主体一个容器 + 多本独立记事簿；归档可恢复 |
| OPEN-01 | `dbSchemaVersion` 是否进入 `instance.json` | `blocked_by decision` | D-2000/D-2001 口径未完全一致 | 当前在 manager/backup，不在 manifest | 不在本卡自行选默认 |
| OPEN-02 | `persistence-manifest` 落后 `V286` | `open` | 本文 §2 | `verify.mjs` exit 1 | CP persistence 必须在封板 HEAD 前重建 |
| OPEN-03 | manager SQLite 无 schema 版本 | `open` | `ManagerState.java` | 需版本/迁移守卫 | manager/launcher owner |
| OPEN-04 | 文档表数/迁移数陈旧 | `open` | `spec/README.md`、DEV-019 | 需同批刷新 | docs owner |
| OPEN-05 | 真实双实例/备份/恢复/W4 | `unverified` | 发布门 | 尚无真实证据 | 发布 owner + 用户桶 |
| OPEN-06 | 表级 FORCE RLS 未全覆盖 | `open` | `spec/persistence/README.md` §4 | 18 表已 force；其余仍目标态 | 不阻塞单实例 MVP，但不得声称全覆盖 |

## 8. 静态门禁建议

| Gate | 检查对象 | 失败条件 | Owner/例外 |
| --- | --- | --- | --- |
| `gate:instance-scope` | `packages/pkg`、CP 配置、Runtime env | 新增 `stack-1`/`xihe_1` 或安装目录级 dataRoot | launcher；测试 fixture 显式 allowlist |
| `gate:instance-manifest` | `instance.json`/`runtime.json` | 缺 schemaVersion、UUID、路径越界或未知键 | launcher |
| `gate:shared-write` | pkg/CP/Runtime | 实例写共享 cache/blob/log/pid/payload | manager/installer |
| `gate:cache-refcount` | cache delete | 未扫描实例引用即删除版本 | task-1829 |
| `gate:egress` | Agent/Runtime/CP provider 调用 | 私网/回环/metadata 默认放行 | task-1833/security |
| `gate:durable-idempotency` | trigger/webhook/scheduled action | 无幂等键、超时、attempts/dead-letter | task-1763 |
| `gate:persistent-version` | manifest/blob/backup/event/checkpoint | 新持久格式无 schemaVersion/storage_format | domain owner |
| `gate:backup-v1` | manager/installer | 默认打包 secrets、跨版本/活实例恢复、超 3 份 | task-1828 |
| `gate:support-bundle` | launcher/support export | 缺 instanceId、版本、manifest、健康或日志 | task-1828 |
| `gate:persistence-manifest` | `spec/persistence` | `verify.mjs` 非 0 或 `generatedFrom.head` 落后 | CP persistence |
| `gate:manager-state` | `ManagerState` | 无 schema 版本；未知旧结构被静默沿用 | launcher/manager |
| `gate:state-owner` | 新持久状态 PR | 未声明 owner/路径/实例级/版本/备份/GC | 架构审查者 |

## 9. MVP 发布门

- 所有已进入卡表的已知功能和已知缺陷完成，或被用户明确裁定移出 MVP；不得用
  `post-MVP` 处理已知 P0/P1。
- WebUI 在冻结 HEAD、干净工作树上逐页逐按钮验收；桌面、移动、中英文、空态、错误态和权限态均有证据。
- 双实例同版本同时启动、登录、建 Workspace、上传附件、发消息；数据、blob、日志、端口和 browser origin 互不可见。
- 每实例 backup-v1 备份、恢复、升级、回滚和删除演练通过；删除 A 不删除 B，不误删共享 runtime。
- backup-v1 默认不含 secrets；保留最近 3 份手动备份；只恢复到同版本空/停止实例。
- 不做 down migration；升级失败只从同版本备份恢复，不把降级写成数据库回滚。
- 关键失败路径通过：磁盘满、端口冲突、DB 损坏、半写入、并发启动、版本混跑、secrets ACL 失败。
- 跨实例泄漏检查通过：DB、blob、workspace、runtime-state、secrets、MCP package、browser localhost。
- OpenAPI、generated types、`persistence-manifest.json`、事件 catalog 与实现同 HEAD；
  `verify.mjs` exit 0，无 stale artifact。
- `instance.json`/manager/backup 的版本字段口径已裁定；manager SQLite 有显式 schema 版本或等价守卫。
- 支持包可定位 instanceId、manifest、版本、健康、日志和失败阶段；不得包含 secrets 或明文凭据。
- 没有把 mock 绿、旧 build 截图或未提交 WIP 写成真实栈验收。
- 验证债按 D-2024 分桶：clean-tree 桶、真实栈桶、用户桶；W4 必须用户本人在场。

## 10. 验证映射

| 命令/入口 | 用途 | 当前读数 |
| --- | --- | --- |
| `node spec/persistence/verify.mjs` | manifest 新鲜度、哈希、表集合、RLS 枚举 | exit 1：4 项 freshness 失败 |
| `node scripts/check-md-tables.mjs <paths> --enforce` | 矩阵表完整性 | 待本轮复核 |
| `node scripts/check-md-width.mjs <paths>` | 行宽与逻辑段落 | 待本轮复核 |
| `mise run check:docs-index` | 文档索引与链接 | 待本轮复核 |
| `node --test packages/pkg/launcher-security-behavior.test.mjs` | manifest/cache/backup 安全行为 | 现有测试；真实 packed 未验 |
| `WorkingRootMigrationPostgresTest` | V286 迁移、约束、回填 | 现有定向测试 |
| `WorkingRootFoundationIntegrationTest` | CP 默认根/Session/Run 冻结 | 现有定向测试 |
| `git -C A03-xihe status --short` + `git log -1` | dirty 范围与 HEAD | 需在汇报时重取 |

## 11. 来源与变更关系

- 实例身份、manifest 分层、cache、backup-v1 与升级失败：
  [mvp-instance-lifecycle.md](mvp-instance-lifecycle.md)。
- Runtime 进程、宿主机资源与执行面：
  [runtime-topology.md](runtime-topology.md)。
- 工作根四轴、AGENTS.md/env/Git facts、逐根 checkpoint：
  [../workspace/working-root-model.md](../workspace/working-root-model.md)。
- 表清单、迁移哈希、workspace scope、RLS 与事务边界：
  [../persistence/README.md](../persistence/README.md)。
- Blob/File 身份、写入、GC、多 root 与备份：
  [../files/blob-storage.md](../files/blob-storage.md)。
- 决策正文：`internal/A03-xihe/docs/lead-decisions-ledger-2.md` 的
  D-1999、D-2000、D-2001、D-2006、D-2010、D-2023、D-2024。

变更规则：

- 新增持久状态必须在本文件或对应 domain SPEC 声明 owner、路径、实例级、版本、备份、
  GC/删除和恢复；没有这些字段不得进入实现卡。
- 改变不可逆边界必须升级 decision；不得用实现默认值替代裁定。
- 本文的 `open`/`unverified` 项不得被引用为已交付或已验收。
