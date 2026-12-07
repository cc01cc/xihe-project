# MVP Instance Lifecycle

> 契约状态：`active`；实现状态：`partial`。
> Owner：launcher/manager；消费者：CP、installer、UI、support bundle。
> 来源：D-2000/D-2001；基线：A03 `b08af07ec`；更新：2026-12-08。
> 本文只冻结实例身份、cache、backup-v1、升级失败和边界；实现细节由各实施卡承担。
> 跨域持久状态、所有权、失败与兼容性矩阵见 [mvp-state-ownership.md](mvp-state-ownership.md)。

## 1. 实例身份

- launcher 生成 UUID 作为 canonical `instanceId`。
- launcher 把 `instanceId` 写入标准 JSON `instance.json`，并注入子进程 `XIHE_INSTANCE_ID`。
- CP 只消费 launcher 注入的 `instanceId`，不另造实例身份，不把 `XIHE_INSTANCE_ID` 当安全主体。
- `stackId`、`databaseName`、`ports` 和 `dataRoot` 与 `instanceId` 绑定；启动时不一致必须拒绝。
- 单实例默认实例 id 为 `default`；新建实例不得复用已有实例的端口、DB 名或 dataRoot。

## 1.1 Manifest 分层

- `instance.json` 只放部署拓扑：`schemaVersion`、`instanceId`、`purpose`、
  `description`、`dataRoot`、`versions`、`ports`、`storageRoots`、`labels`、`notes`。
- `manager` SQLite 保存 `displayName`、`autoStart`、`desiredState`、`lastExit`。
- `runtime.json` 保存健康、实际端口和进程读数；不写入 manifest。
- 密码、密钥和 token 保存到 OS secret store；manifest 不存明文。
- `instance.schema.json` 是字段说明与校验唯一来源；
  `additionalProperties=false`，未知键报错，未来扩展通过 `schemaVersion` 升级。
- WebUI 通过 typed API 写入；使用 revision/ETag、临时文件 + fsync + 原子 replace、
  `.bak`、canonical JSON（2 空格、LF、UTF-8 no BOM、稳定键序、尾随换行）。
- JSON 路径统一序列化为 `/`，读取时兼容 `\` 并内部规范化。

`storageRoots[]` 只描述静态配置：

- `rootId`、`kind`、`path`、`quotaBytes`、`priority`、`enabled`。
- 在线/离线、用量和故障是 runtime 读数，不写入 manifest。
- 文件对象定位为 `storage_root_id + storage_key`，唯一约束为
  `(storage_root_id, storage_key)`。

## 2. Runtime cache

- 共享 cache 根为 `%LOCALAPPDATA%\Xihe\runtimes`。
- 物理目录按 `{app,pgsql,node,mxc}/<version>` 并列保存多个版本。
- 实例 manifest 固定 `appVersion`、`pgVersion`、`nodeVersion`、`mxcVersion`。
- `dbSchemaVersion` 当前由 manager 状态与 backup-v1 manifest 记录，不在 `instance.json`；
  是否把它加入 manifest 仍待 D-2000/D-2001 口径收口（见 `mvp-state-ownership.md` OPEN-01）。
- 活跃实例只能使用 manifest 指向的当前 app/PG 版本。
- 不同 app/PG 版本的实例不得同时运行；启动探测发现版本混跑必须拒绝。
- 旧版本目录可以保留；删除必须扫描实例引用，不能被实例内进程直接删除。

## 3. backup-v1

backup-v1 是实例级一致性备份，不跨实例去重，不默认包含 secrets。

### 3.1 封套

manifest 至少包含：

- `schemaVersion`；
- `instanceId`；
- `appVersion`、`pgVersion`、`nodeVersion`、`mxcVersion`、`dbSchemaVersion`；
- `createdAt`；
- 每个备份项的路径、大小和 SHA-256。

### 3.2 内容

- PostgreSQL dump；
- `data/blobs`；
- `data/workspaces`；
- `config` 与 `instance.json`；
- 备份 manifest。

默认不包含 `secrets`、`data/runtime-state`、`data/mcp-packages`、共享 runtime cache 或安装 payload。

### 3.3 保留与恢复

- 默认保留最近 3 份手动备份，不自动无限增长。
- 恢复目标必须是同版本的**空实例或停止实例**。
- 不允许覆盖正在运行的实例，不允许把旧版本备份恢复到新版本实例。
- backup-v1 的 manifest 是恢复前校验；缺失或 SHA-256 不符必须拒绝恢复。

## 4. 升级、恢复与删除

- 升级顺序：停止实例 → 生成 backup-v1 → 校验 → 切换 manifest/版本 → 启动并迁移 → 验证。
- 升级失败只允许从同版本 backup-v1 恢复；不做 down migration。
- 回滚不删除共享 cache 中的旧版本；旧版本是否可删由引用检查决定。
- 卸载默认保留实例数据；按实例删除必须有显式确认，不能删除其他实例。
- `candidate` 实例只能创建、空数据或备份快照启动；不能自晋升、不能共享可写状态。

## 5. 资源与安全边界

- files 按 principal 与 workspace 授权；不因实例级托管而绕过 workspace 边界。
- provider 的 local/private endpoint 必须显式 allowlist；metadata、link-local 仍默认拒绝。
- Harness 历史导入从 `V243+` 开始；不得伪装成 XH 原生 `sessions/messages/chat_runs`。
- 每个实例的 dataRoot、DB、blobs、workspaces、secrets、logs、pid、ports 和 backup 独立。
- 共享的只有只读、版本化、可校验的程序目录；不共享可写业务状态。

## 5.1 实例内多用户边界

- 实例是部署、数据库、blob、端口和备份边界；用户/principal 是实例内的身份与资源归属。
- 工作区是用户之间的协作边界，不是部署边界；组织单元是可见范围与组织治理，不是授权资源轴。
- 会话属于工作区/用户上下文，不能反过来定义实例或工作区归属。
- 停用或软删账号必须经过单一生命周期服务；组织成员移除、用户管理 API 和未来入口共用同一守卫链。
- 守卫链至少包含 self、instance owner、last admin、workspace owner 和 owned agent principal。
- 仍是任一 workspace owner 的用户不得被删除，必须先转移 owner；不允许留下悬空 owner binding。
- 用户软删时同事务停用其个人 Agent principal；workspace-scoped Agent 不随个人账号删除。
- 成员列表、owner 统计和 last-owner 判定只计 ACTIVE 且未软删的账号。
- 多用户配额以权威表聚合，不新增第二套用量真相表；默认 `0=unlimited`，开启硬配额时事务内锁定目标用户后统计，超限返回 `409 PRINCIPAL_QUOTA_EXCEEDED`。
- 删除、停用、退出组织单元是三种不同语义；UI 与 API 文案不得把停用伪装成“移除成员”。

## 6. 验收

- `instance.json`、runtime cache、backup-v1 manifest 均有版本字段和 schema 校验。
- 两个同版本实例同时启动、登录、建 workspace、上传附件、发消息，数据互不可见。
- 不同 app/PG 版本实例同时启动被拒绝；manifest 不一致被拒绝。
- backup-v1 的 manifest、每项 SHA-256、默认无 secrets、保留 3 份均有读数。
- 同版本空/停止实例恢复成功；活实例、跨版本和普通文件损坏均拒绝。
- 升级失败能从同版本 backup-v1 恢复；不存在 down migration 路径。
- 卸载 A 保留 B；candidate 不能自晋升或共享可写状态。
- 实例 owner 与最后管理员不能经组织成员移除路径被停用；workspace owner 删除被拒并可转移。
- 软删用户不出现在成员列表和 owner 统计；其个人 Agent 不可再创建新 run。
- 用量读面返回真实聚合；默认不阻断，开启硬配额后并发创建/上传不超卖。
