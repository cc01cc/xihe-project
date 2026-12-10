# CP File Blob Storage

> 契约状态：`active`  
> 实现状态：`partial`  
> Profile：`files`  
> Owner：CP files owner  
> 消费者：CP 聊天附件、harness 导入、CP 生成证据、统一文件下载面  
> 来源：FILE-001 文件托管基础  
> 更新：2026-12-11

## 1. 范围

本契约只覆盖 CP-owned 的**不可变文件内容**与逻辑文件元数据。
它不覆盖 Runtime 工作区工作树、checkpoint、日志、构建产物、备份或宿主文件浏览。

三类消费共用同一套 Blob + File：

- 聊天附件；
- 外部 harness 历史导入附件；
- CP 生成的证据、图片与其他下载物。

Host 文件、Runtime 工作区文件与 CP 托管文件 MUST 保持不同命名空间。
`/files/{fileId}` 只解析 CP 托管逻辑文件，不解析 Runtime 工作区路径。

## 2. 身份

- `files.id` 是稳定外部 `fileId`。
- `blob_objects.sha256` 只用于物理内容去重，MUST NOT 作为公开文件 ID。
- 同一 SHA-256 内容可以绑定多个逻辑文件；物理字节只有一份。
- 文件名、所有者、workspace、kind 和业务绑定属于逻辑文件，不属于物理 blob。
- 文件大小与 MIME 的 canonical 值在 `blob_objects`；客户端声明不作为权威。

## 3. 数据模型

### 3.1 blob_objects

| 字段 | 语义 |
| --- | --- |
| `id` | 物理对象内部 ID |
| `sha256` | 64 位小写十六进制，全局唯一 |
| `size_bytes` | 已提交字节数 |
| `mime_type` | canonical MIME，可为空 |
| `storage_backend` | `local`；后续允许 `s3` / `r2` |
| `storage_root_id` | 当前实例内稳定本地 root id，旧行回填 `default` |
| `storage_key` | backend 相对 key，不含绝对路径 |
| `storage_format` | 内容格式版本，首版为 `1` |
| `status` | `pending` / `committed` / `missing` / `quarantined` / `deleted` |
| `verified_at` | 最近一次物理存在性校验时间 |
| `created_at` | 首次登记时间 |

`storage_key` MUST 为相对 key，MUST NOT 含 `..`、反斜杠或绝对路径前缀。
对象定位 MUST 使用 `(storage_root_id, storage_key)`，唯一约束也以该组合为准。

### 3.2 files

| 字段 | 语义 |
| --- | --- |
| `id` | 稳定 `fileId` |
| `blob_id` | 指向 `blob_objects.id` |
| `owner_user_id` | 人类或 Agent 所属用户主体 |
| `workspace_id` | 可选上下文；不作为跨 workspace 放大依据 |
| `filename` | 逻辑文件名，不含路径分隔符 |
| `kind` | `chat_attachment` / `harness_attachment` / `generated` |
| `status` | `active` / `deleted` |
| `metadata` | JSON object；不得替代业务绑定 |
| `created_at` / `deleted_at` | 生命周期时间 |

canonical `files` 表 MUST NOT 包含 `storage_path`。
canonical `files` shape 由 Flyway 基线 schema 建立；基线中不存在旧聊天附件表
`legacy_chat_attachment_files`。该表不属于本契约，不做回填、双读、双写或兼容。

### 3.3 typed bindings

业务绑定 MUST 使用强类型表，禁止无外键 polymorphic `resource_type/resource_id`：

- `message_attachments(message_id, file_id, position)`；
- `session_draft_files(session_id, file_id, position)`；
- `harness_attachment_links(...)`。

`harness_attachment_links` 当前以 `workspace_id + harness_event_id` 为父子范围；
`workspace_id`、`harness_event_id` 均已 NOT NULL，且分别受
`fk_harness_attachment_links_workspace` 与 `fk_harness_attachment_links_event` 约束。
`ck_harness_attachment_links_file` 约束要求 `status='materialized'` 时
`file_id` 非空，其他状态为空。
其 manifest scope MUST 为 `workspace`，不能从 `file_id` 伪造 workspace 关系。
授权链由 harness event 所有者与导入者共同承载。

Session fork MUST 复制 binding，不复制 blob 字节。
同一 file 的重复字节只在物理层去重；逻辑绑定各自保留来源与顺序。

## 4. Local backend

### 4.1 根目录与多物理根

```text
<dataRoot>/data/blobs/
  staging/<name>.part
  objects/ab/cd/<sha256>
  derived/thumbnails/ab/cd/<sha256>.webp
  derived/ocr/ab/cd/<sha256>.txt
  quarantine/<uuid>
```

默认 root 为 `rootId=default`，部署环境变量为 `XIHE_FILES_BASE_PATH`，默认 `/data/xihe/blobs`。
packaged Windows 的实例根为 `%LOCALAPPDATA%\Xihe\instances\<instanceId>`，
blob root 为其下 `data/blobs`，由启动器注入 `XIHE_FILES_BASE_PATH`。
同一实例可配置多个 local root；`XIHE_BLOB_STORAGE_ROOTS` 接受 JSON 数组：

```json
[
  {
    "rootId": "default",
    "kind": "local",
    "path": "<instanceRoot>/data/blobs",
    "quotaBytes": 53687091200,
    "priority": 0,
    "enabled": true
  }
]
```

`rootId`、`kind`、`path`、`quotaBytes`、`priority`、`enabled` 与
`instance.json.storageRoots[]` 同形；在线状态、用量和故障不写入 manifest。
数据库只存 `storage_backend + storage_root_id + storage_key`，
API、日志和前端不暴露绝对路径。

`staging` 与 `objects` MUST 位于同一文件系统。
根目录 MUST 为绝对路径、持久、可写，且不得位于安装目录、Runtime 工作区或临时目录。

每个实例 MUST 拥有独立 blob root 与独立 `staging` / `objects` / `derived` / `quarantine`。
禁止跨实例硬链接、junction 或 symlink，不做跨实例内容去重。
同一实例内 root 路径 MUST 规范化且互不重叠；指向同一真实目录的别名也 MUST 拒绝。

### 4.2 路由与离线

- 写入按 `default` 优先、容量足够、`priority` 降序选择 root；单文件只落一个 root。
- 没有 root 能容纳请求上界时返回 `FILE_STORAGE_CAPACITY_EXCEEDED`，不得截断或回退宿主路径。
- 已有文件不自动搬家；显式迁移使用 `migrateBlob`。
- 读取只访问 `blob_objects.storage_root_id` 指向的 root；root 不在线时返回
  `BLOB_ROOT_UNAVAILABLE`，不得静默跨 root 回退。
- root 目录恢复后，下一次读取或写入可重新上线；不要求重启进程。
- 删除仍有 `blob_objects` 引用或物理孤儿的 root MUST 拒绝。

### 4.3 写入协议

写入 MUST 按以下顺序执行：

1. 流式写入 `staging/` 下的临时 `.part` 文件，同步计算 SHA-256 与字节数；
2. 校验单文件上限与总配额；
3. `fsync` staging 文件；
4. 原子移动到 `objects/ab/cd/<sha256>`；
5. 在同一数据库事务登记 blob、file 与 typed binding；
6. 数据库提交后清理 staging 残留。

单文件上限由调用域在写入前执行，并在字节流边界再次执行；
MIME 与扩展名策略只在调用域写入前执行，blob backend 不按魔数重验。
失败 MUST 表现为稳定错误码；不得静默截断或回退到宿主路径。

### 4.4 去重与并发

- 目标对象已存在时，只有大小一致才可复用。
- 大小不一致视为内容损坏，MUST 拒绝。
- 并发写同一 SHA-256 只允许一个原子 move 成功；其余写者校验后复用。
- 不得使用易失真的引用计数；删除使用 mark-and-sweep。

### 4.5 GC 与失败孤儿

GC 候选包括两类：没有 `active` files 引用且超过宽限期的
`pending` / `committed` / `missing` blob，以及最后一份 file 软删除已超过宽限期的 blob。
候选只有在当前消费者持有数据库行锁或等价 claim 时才能标记 `deleted`。

GC 先在受行锁保护的 claim 内提交 `deleted`，事务提交成功后才能删除物理对象。
数据库事务失败时不得删除物理对象；物理删除失败时行保持 `deleted`，残留字节由 orphan sweep 回收。
任何数据库失败 MUST 只留下可 GC 的物理孤儿，MUST NOT 留下指向不存在字节的 committed 行。
staging 残留按修改时间清理。

GC MUST 逐 root 读取 live keys。root 离线时 MUST 跳过该 root 的候选与
orphan sweep，并保留 `blob_objects` 元数据；不能把离线误判成可删除。

### 4.6 读取

- 读取前 MUST 校验 `storage_key`、root containment、路径段无 symlink/reparse point
  与 regular-file 属性。
- 符号链接、目录、越界路径 MUST 拒绝。
- ETag 使用 SHA-256；下载保留 MIME 与 Content-Disposition。
- Range 只支持单个 `bytes` 区间；多区间、非 `bytes` 或畸形头返回
  `400 INVALID_RANGE`，不可满足返回 `416 RANGE_NOT_SATISFIABLE`。
- 单个区间响应受服务端预览预算约束：超出预算时截断响应字节，
  `Content-Range` 仍报告真实总长；预算常量以 `WorkspaceFileController` 为准。
- `If-None-Match` 支持 `*`、逗号分隔列表与弱验证器比较。
- 下载命中当前 SHA-256 ETag 时返回 `304`，不得读取对象字节。
- 对象所属 root 离线时返回 `503` + `BLOB_ROOT_UNAVAILABLE`，不得回退其他 root。
- 所有下载响应带 `X-Content-Type-Options: nosniff` 与
  `Content-Security-Policy: default-src 'none'; sandbox`。
- SVG 等主动内容不得同源内联执行。

### 4.7 迁移

显式 root 迁移 MUST 按以下顺序执行：

1. 从源 root 流式读取并在目标 root 重新计算 SHA-256；
2. 校验 SHA-256、大小与源元数据一致；
3. 短事务更新 `storage_root_id` 与 `storage_key`；
4. 提交成功后删除源对象。

字节复制 MUST NOT 放在数据库大事务内。数据库更新失败只能留下可 GC 的目标孤儿，
不能留下指向缺失字节的 committed 行。

### 4.8 实例边界

每个 XH 实例使用独立 PostgreSQL cluster 与独立物理 blob root，不共享可写 blob store。
本契约不增加 `instance_id` schema 列；实例边界由实例数据库与 dataRoot 共同承载。

未配置 `quotaBytes` 时，CP 使用默认每实例配额
（`FileStorageConfiguration.DEFAULT_INSTANCE_QUOTA_BYTES`）；配额按实例独立计算，
不跨实例合并。
GC、orphan sweep 与 quarantine 只扫描当前实例 root。
备份、恢复与卸载 MUST 按实例执行，不得把两个实例的 blob root 合并成一份备份。
备份 manifest MUST 记录每个 `rootId` 与相对路径映射；恢复可映射新盘符/新目录，
但 `rootId` 不改变。任一 root 离线时备份 MUST 失败或明确标记不完整。

### 4.9 备份与恢复

CP files service MUST 提供同一实例内的多 root 备份/恢复原语；实例编排、数据库 dump
与保留策略由 manager 负责。备份 SHOULD 在实例写入静止时执行，避免物理对象与数据库快照跨时点。

备份目录 MUST 为空，且 MUST NOT 与任一 blob root 重叠。备份至少包含：

```text
backup-manifest.json
roots/<rootId>/objects/<storageKey>
```

`backup-manifest.json` MUST 使用标准 JSON，包含 `formatVersion`、`createdAt` 与
`roots[]`；每个 root 只写稳定 `rootId` 和相对目录，每个对象只写相对
`storageKey`、相对 `backupKey`、`sha256` 与 `sizeBytes`。
manifest MUST NOT 出现主机绝对路径、盘符、blob root path 或运行时在线状态。

备份执行 MUST 满足：

- 只登记 `status=committed` 的 local blob；
- 所有启用 root MUST 在线；任一被引用 root 缺失或离线时整体失败；
- 逐对象复制时重新计算 SHA-256 与大小，必须与 `blob_objects` 一致；
- 全部对象校验通过后才原子发布 manifest；无 manifest 的目录不是有效备份。

恢复 MUST 由调用方提供 `rootId -> {path, quotaBytes}` 的显式映射，可映射新盘符或目录。
恢复前 MUST 校验 manifest 格式、rootId、相对 key、`backupKey`、大小与摘要，
拒绝绝对路径、`..`、符号链接和重叠目标；按 root 汇总字节数并预检配额。
恢复写入 MUST 复用 local backend 的内容寻址与原子移动语义，每个对象写入后再次校验
SHA-256。重复恢复 MUST 幂等，不得因已有同内容对象而产生第二份字节。

## 5. 权限与审计

- 人类访问按 owner 与 session/workspace membership 求值。
- Agent 访问按 runId、credential lease 与工具面求值。
- Harness 导入按 harness 授权求值。
- 公共上传入口 MUST 在 domain service 内创建绑定，不创建无业务绑定的孤儿文件。
- 所有文件写入、下载、删除与 GC 必须可审计；审计不记录正文或绝对路径。

本阶段只在 CP service 层声明权限边界。
`files`、`message_attachments`、`session_draft_files` 的 RLS 尚未启用；
`harness_attachment_links` 已启用并 force workspace RLS（policy
`harness_attachment_links_workspace_isolation`）。
不得把本阶段实现声明为表级隔离完成。

## 6. 当前实现与后续

已实现：

- `blob_objects`、`files` 与三张 typed binding 的 PostgreSQL schema；
- local backend 的 streaming、SHA-256、fsync、原子 move、去重、配额、路径约束与 GC sweep；
- 同一实例多 local root：`BlobStoreRegistry` / `FileStorageRouter`、`storage_root_id`、
  `uq_blob_objects_root_key`、旧行回填 `default`、default 优先与容量 fallback；
- 离线 root fail closed、逐 root GC、引用保护、复制校验后更新元数据的显式迁移；
- 多 root 备份清单与恢复入口：`rootId` + 相对 `storageKey`、逐对象 SHA-256 校验、
  离线失败、目标配额预检与新目录映射；
- 聊天附件上传改走 `session_draft_files`，消息提交改走 `message_attachments`；
- Session fork 复制逻辑文件与 binding，共享同一个物理 blob；
- `/api/v1/files/{fileId}` 从 blob 流式提供，保留单段 Range、ETag、MIME、
  Content-Disposition、nosniff 与 sandbox CSP；
- `/api/v1/workspaces/{workspaceId}/files/upload` 承载 Runtime 工作区上传语义；
- instance manifest typed 读写 API（`GET/PATCH /api/v1/instance/manifest`）与
  launcher CLI 桥；WebUI 文件存储设置页可新增/删除非 default root（仅 `rootId`/`path`）；
- packaged launcher 把 `instance.json.storageRoots[]` 投影为 `XIHE_BLOB_STORAGE_ROOTS`；
- harness 历史浏览 UI、Agent `harness_history_search` / `harness_history_read`
  工具面与附件 `fileId` 读取入口；
- 基线 schema 中不存在 `legacy_chat_attachment_files`；
- 数据库失败孤儿、软删除、GC、实例 root 隔离的定向用例。

尚未实现 / 未验收：

- `files` / `message_attachments` / `session_draft_files` 表的 workspace RLS；
  `harness_attachment_links` 已启用并 force workspace RLS。
- 文件写入、下载、删除与 GC 的持久审计接线；当前 CP files 包没有 AuditLogger 调用。
- 主动内容防护只强制 SVG attachment；其他 HTML 系 MIME 仍 inline，但所有下载响应
  已带 `X-Content-Type-Options: nosniff` 与
  `Content-Security-Policy: default-src 'none'; sandbox`。
  主动内容 MIME 清单化与 HTML 系负例仍 `UNVERIFIED`。
- `storageRoots[]` 的临时目录与 Runtime 工作区排除尚未在 launcher/CP 完整执行；
  当前只显式拒绝安装目录、共享 runtime cache、其他实例 root 与相互重叠 root。
- WebUI 仍不能原地编辑现有 root 的 `kind` / `quotaBytes` / `priority` / `enabled`；
  新增 root 由 launcher 填默认值。typed patch 当前写面只覆盖 `rootId` / `path`。
- harness importer 的真导入链、DSH 真实样本/高级视图与首次空态多 adapter 选择仍未验收
  （`task-1840` 读数）；OpenAPI/generated 由 `task-2009` 单窗口合并。
- 跨实例 fileId 负例（B 用 A 的 fileId 读取）仍 `UNVERIFIED`；`task-2095` 已覆盖
  A/B workspace 互读 404、五服务、CORS 与同 instanceId backup/restore。
- manager 侧 backup-v1 / DB restore 已由 `task-2095` 的 packaged A/B 读数覆盖；
  跨版本、跨实例恢复按本契约拒绝，后续升级迁移不在本契约范围。

## 决策

### Stable external identity

- 裁定：`files.id` 是稳定外部身份，SHA-256 只做物理去重。
- 边界：适用于所有 CP 托管文件；Runtime 工作区路径和 checkpoint 不在此模型。
- 反例：把 SHA-256 作为下载 URL 主键，或让客户端用 digest 枚举内容，即判违规。
- 被否掉的替代方案：直接以内容哈希作为 fileId。否，因为逻辑文件、权限与删除生命周期会随内容绑定而失真。

### One-shot cutover

- 裁定：文件基础先建 canonical schema 与 local backend，聊天附件服务随后一次性切换。
- 边界：旧聊天附件表不进入基线 schema；不做回填、双读或双写。
- 反例：新服务回填旧 `storage_path`、双写两套表，或让 `/files/{fileId}` 同时解析 Runtime 路径，即判违规。
- 被否掉的替代方案：在同一个 `files` 表上保留两种行形态。否，因为字段必填性与权限语义会长期分叉。
