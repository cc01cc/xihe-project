# Workspace Storage 与 Checkpoint slice

> 契约状态：`proposed`
> 实现状态：`partial`（shadow Git slice 已有）
> Owner：Runtime storage/checkpoint + CP checkpoint 切片记录
> 消费者：CP workspace API、UI、Runtime、Operation audit
> 来源：DEV-015、多根与嵌套仓设计、windows-storage-safety
> 更新日期：2026-12-12

## Storage binding

- Logical Workspace identity 是 `workspaceId`；`storageRef` 是经过 CP/Runtime binding 校验的逻辑引用。
- `XIHE_WORKSPACE_HOST_ROOT` 是进程级 host root（managed 父目录加 shadow 状态根），不是每个 Workspace 一个根。
- 源值可相对，注入 Runtime 的进程值必须绝对；`hostRoot/storageRef` 是 managed 内容路径，direct_attach 内容路径来自 `hostPath`。
- Runtime canonicalizes hostRoot + storageRef，并校验 case-insensitive prefix、reparse/symlink、ownership 与 TOCTOU。
- `../`、绝对路径、junction escape、cross-workspace storageRef MUST 拒绝。
- 物理 canonical path 不作为任意 public response；UI 使用 display path 或可用性摘要，并按权限裁剪。
- execution entity destroy/rebuild、pause/stop/evict 不删除 WorkspaceStorage。

## Workspace roots

一个 Workspace 可声明 N 个根（`workspace_roots` 表）。根的身份是 `rootId`，不是 `workspaceId`。

- **新增根**：即刻可用（文件访问、授权、watcher），影子库惰性创建。
- **删除根**：软删并原地归档影子库；切片冻结可读，execute-revert 返回 409 `ROOT_DELETED`。
- **同路径重加**：分配新 `rootId`，不复用旧切片链。

根间是硬边界：路径解析先定根、再解析，canonical 后须落在声明根内。
跨根 symlink MUST 拒绝（`SymlinkEscape` 同码同义）。
嵌套根（完整包含）允许，事件只归最深声明根；部分重叠返回 400 `INVALID_ROOT_OVERLAP`。

`run_checkpoints.root_id` 是逻辑引用，不加外键；CP 服务层保证引用完整性。

嵌套仓发现面是 `GET /api/v1/workspaces/{workspaceId}/nested-repos`（TTL 缓存）。
items 为 `{path,type,declared}`，`type ∈ nested|gitdir|submodule|bare|symlink`，按深度升序。
capture outcome 另带 `nestedRepos[]`（本次 staging 检测到的清单，不落 durable）。

声明沿用既有根 CRUD，不新增端点。声明后该根拥有自有影子库与切片链；父根后续 capture 排除该路径。
flatten 只作用于仍未声明的嵌套内容。

## Checkpoint slice

### shadow repo 与 slice ref

- shadow repo 路径为 `<hostRoot>/.xihe-shadow/<rootId>.git`；每根一份，不 bind 到 Sandbox。
- shadow repo MUST NOT 读写用户仓库的 `.git`。
- slice ref 为 `refs/xihe/slices/<capturedAtEpochMs>-<commitHash>`；每个 slice 是独立 root commit，无 parent 分支语义。

### capture 与 restore

capture 顺序：短 capture lock → isolated Git index → write-tree → noChange 或新 slice。
restore 顺序：preview diff → explicit execute → delete then restore → suspects 复核。

### 嵌套仓与 revert gate

nested repo 默认 L1 文件级展开：跳过子仓 `.git`，子仓文件作普通 blob 进父切片，可按文件恢复。
L1 下 `opaqueNestedRepos[]` 为空。策略取 `flatten`（默认）/ `opaque`（子仓记为 gitlink）/ `reject`。
超过大小、凭据或 Runtime 文件排除规则的内容显式 skipped，不静默进入 slice。

revert 侧按受影响路径求祖先嵌套仓，逐仓跑 `git status --porcelain` 与 `rev-parse HEAD`。

- 脏 ⇒ 409 `NESTED_REPO_DIRTY`；`force=true` 放行并写 `nested_repo_force_revert` 审计，只记切片与仓根。
- 干净但 revert 后 ≠ HEAD（HEAD 漂移）⇒ 必须逐仓列入 `acknowledgeNestedRepos[]`，否则 409 `NESTED_REPO_UNCONFIRMED`。
- 干净且一致 ⇒ 放行并标记 `nestedRepoAffected[{repoPath,kind,dirty,headMoved}]`。

submodule 只标记，不提供声明入口。

### 声明前的父根切片

声明前捕获的父根切片仍带子路径（flatten 的结果）。
分界由 `workspace_roots.created_at` 与 `run_checkpoints.captured_at` 推导，不加列。
`captured_at <= created_at`（含同一时刻）按 fail-closed 视为声明前切片；`created_at` 缺失同样视为声明前。

这类切片 execute-revert 返回 409 `CROSS_ROOT_LEGACY_SLICE`，body 带 `sliceCapturedAt` 与 `legacyRoots[{rootId,path,declaredAt}]`。
list/diff/preview 仍可读。

### 排除与 reason

- 安全类（凭据 `*.pem`/`*.key`/`*.p12`/`.env`/`.npmrc`/`.netrc`/`id_rsa*` 与 `.xihe-*`、shadow/store 基建）恒生效。
- 噪声类（`node_modules/`/`dist/`/`build/`/`.cache/`/`.tmp/`）不进静态排除表，由该根自己的 `.gitignore` 决定。
- profile 无 env/配置开关；capture 与 restore planning 使用同一 profile。

capture reason 词表：`GIT_UNAVAILABLE/GIT_TOO_OLD/GIT_FAILED/WORKSPACE_UNKNOWN/NESTED_REPO_LIMIT`。
CP 仅在 `UNAVAILABLE` outcome 透传为 durable reason；未知或 transport 错误归一 `UNAVAILABLE`。
`EXPIRED/TOO_LARGE/MISSING/DEGRADED` 为 gate-only。

### retention

retention 有 slice count 与 TTL 上限。
cleanup busy、Git unavailable、unknown Workspace、type conflict 显式失败，不静默跳过。

## Migration/round-trip boundary

本规范覆盖 `dataMigration=yes` 面：checkpoint、import/copy 与 storage binding 都必须有字段、幂等、失败清理、备份恢复与 round-trip 证据。

负向断言：

- checkpoint 不生成 Workspace file event。
- Workspace file event 不触发 checkpoint/replay。
- checkpoint 不写用户 `.git`。
- storage entity 删除不删除 WorkspaceStorage。

## 验证映射

- Runtime implementation：`checkpoint.rs`、`storage.rs`、DEV-015。
- round-trip：端到端往返验证尚未完成真实证据。
