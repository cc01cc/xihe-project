# 导入历史浏览与 Agent 读取面（契约草稿）

> 契约状态：`draft`
> 实现状态：`partial`
> Owner：CP harness / task-1840
> 契约集成：OpenAPI 与 generated types 归 `task-2009`，本文件只交草稿
> 更新：2026-12-07

本文件定义 task-1840 的最小纵向切片：人类只读浏览与 Agent
`harness_history_search` / `harness_history_read`。它不改变导入协议，
也不把导入历史写成 XH 原生会话。

## 1. 人类只读面

公共入口使用当前认证主体与请求工作区，不接受客户端指定 owner。

```text
GET /api/v1/harness/history
GET /api/v1/harness/history/sessions/{sessionId}
GET /api/v1/harness/history/search?q=...
GET /api/v1/harness/history/detections
```

`GET /api/v1/harness/history` 支持以下 query：

| 参数 | 含义 |
| --- | --- |
| `sourceKind` | 精确匹配 harness kind |
| `project` | `cwdLabel` 子串 |
| `from` / `to` | `startedAt` 的 ISO-8601 边界 |
| `role` | 会话内至少有一个该 role 的事件 |
| `q` | 标题、目录或来源会话 id 子串 |
| `limit` | 1..500，默认 100 |

返回 `CatalogView`：

```json
{
  "generatedAt": "2026-12-07T12:00:00Z",
  "sources": [],
  "sessions": [],
  "detections": [],
  "stats": {
    "sourceCount": 0,
    "sessionCount": 0,
    "detectionCount": 0,
    "metadataOnlyCount": 0,
    "unverifiedCount": 0
  }
}
```

`sessions[]` 的每条 `SessionView` 必须带以下版本与完整度字段：

- `sourceKind`
- `formatFamily`
- `formatVersion`
- `adapterVersion`
- `normalizedSchemaVersion`
- `completeness`
- `metadataOnly`
- `unverified`

`detections[]` 来自 `harness_import_items`，用于显示没有规范化会话行的
`metadata_only`、`unverified` 或失败探测。每条带：

- `status`
- `completeness`
- `detectionConfidence`
- `detectionEvidence`
- `errorCode`
- `errorDetail`

`GET .../sessions/{sessionId}` 返回 `SessionDetailView`：

```json
{
  "session": {},
  "events": [],
  "dsh": null,
  "dshUnavailableReason": "DSH_PROJECTION_MISSING"
}
```

事件 `contentText` 是导入时写入的有界投影正文；大正文已在导入期写入
CP files/blob。附件只返回 `fileId` 与 `href`；`href` 指向
`/api/v1/files/{fileId}`，非 `materialized` 附件没有 `href`。

`GET .../search` 只返回元数据与命中计数，返回体不含 `contentText`。
响应顶层与每条 hit 都固定 `contextEligible=false`。

访问原子：

| 入口 | action atom |
| --- | --- |
| 列表、检测、检索 | `action:harness_history.search` |
| 会话详情、事件正文、附件引用 | `action:harness_history.read` |
## 2. Agent 只读面

Agent 工具使用 run-scoped internal route；actor、workspace 与 owner
全部从 `chat_runs` 行推导，工具参数不能指定它们。

```text
GET /internal/v1/harness/runs/{runId}/history/search
GET /internal/v1/harness/runs/{runId}/history/sessions/{sessionId}
```

搜索结果：

```json
{
  "contextEligible": false,
  "isInjected": false,
  "hits": []
}
```

显式读取结果：

```json
{
  "contextEligible": true,
  "isInjected": true,
  "detail": {}
}
```

约束：

- search 要求 actor 在 run 所属 workspace 持有
  `action:harness_history.search`。
- read 要求 actor 持有 `action:harness_history.read`；search 原子不放行正文。
- 非 run owner 导入的 private 会话不可见；`workspace_shared` 仍按显式分享规则。
- 读取在返回正文前写 durable `harness_history_read` 审计。
- 审计只记录 source kind、format version、完整度与事件数，不记录正文。
- 默认 `context_eligible=false`；只有显式 read 才注入。

### 2.1 能力原子

两个独立 action atom 已进入 `ToolFaceRegistry`、`PermissionAtomCatalog`、
`PermissionAtomLabels` 与 `V285__task1840_harness_history_atoms.sql`：

- `action:harness_history.search`
- `action:harness_history.read`

默认授予 `USER`、`AGENT_USER`；`ADMIN` 继承 `USER`，`SUPER_ADMIN`
按现有约定镜像全部 action atom。工作区角色不重复种子，因为 `USER`
的 instance 授予已覆盖其可访问工作区；实际行集仍由 catalog 的
workspace + `viewerPrincipalId` 过滤收窄。工作区成员资格先由
`TenantContextInterceptor` 校验，catalog 再做 private /
`workspace_shared` 对象级过滤。两原子可独立撤销，互不冒充。

## 3. DSH v4 详情

`dsh` 只在 `harness_dsh_v4_*` 投影存在时返回：

- `edges[]`：父子边、relation、depth、source seq。
- `tasks[]`：task revision、status、tombstone、source seq 范围。
- `todos[]`：最新 `todo/write` 快照的 `seq` 与位置。
- `subagents[]`：catalog/descriptor、edgeMatched。
- `approvals[]`：`approval/asked` 与 `approval/decided` 按 id 配对。
- `jobs[]`：`job/registered` 与 `job/settled` 按 id 配对。
- `diffs[]`：`tool/*` 事件中带 diff/files/paths 的引用。

没有投影时返回 `dsh=null` 与 `dshUnavailableReason`，不生成占位树或空任务。
事件 id 缺失时对应 pair 的 `paired=false`，不按位置猜测配对。

## 4. 人类入口

UI 功能目录是 `packages/ui/src/features/harness`：

- `HarnessHistoryView`：空态、检测/预览/导入、筛选、列表、详情。
- `HarnessImportWizard`：复用既有 `POST /api/v1/harness/imports?dryRun=...`。
- `HarnessSessionDetail`：事件、附件 `fileId`、DSH 高级视图。
- `HarnessCompletenessBadges`：`formatVersion`/`adapterVersion`/完整度/未验证。

独立入口语义：该页面不读取 `sessions` / `messages`，也不混入“我的会话”。
路由记录由 feature 导出为 `harnessHistoryRoute`；本 lane 不修改
`main.ts` 或 `router/index.ts`。共享 router 的精确注册片段写在
task-1840 卡面 `## 读数`，由 LEAD 单写手合并（D-2013）。
共享导航与资源 IA 位置仍归后续集成，本卡不新增导航项。

## 5. 当前差距

- OpenAPI、generated types、inventory 未改，归 `task-2009`。
- `harnessHistoryRoute` 已由 feature 导出，但尚未挂到共享 router；
  注册片段待 LEAD 单写手合并。
- UI 文案使用 feature 内本地字典，未进共享 i18n。
- DSH attachment 表当前为空；详情只展示已有行。
- 审批/job 配对只在投影事件带稳定 id 时成立。
