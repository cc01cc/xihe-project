# Workspace 工作根模型

> 契约状态：`proposed`
> 实现状态：`unimplemented`
> Profile：`resource`
> Owner：CP Workspace/Session/Run、Runtime 执行面、Agent Context、UI
> 消费者：CP、Runtime、Agent、UI
> 来源：工作根模型设计
> 更新日期：2026-12-12

## 1. 范围与非目标

本规范定义 Workspace 根实体、Workspace 默认工作根、Session 可选覆盖、Run 冻结工作根。
本规范同时定义它们与 Run 权限根集合、Runtime 执行面、按根 AGENTS.md、环境/Git facts、checkpoint 和 UI 的关系。

本规范不定义以下内容：

- Docker 根映射；
- 跨 Workspace 迁移；
- 目录选择器的具体视觉稿；
- Git credential 代理；
- MXC 安装流程。

Docker 工作区在目标态中继续 fail closed。

## 2. 术语与四轴

| 名称 | 持久化位置 | 语义 |
| --- | --- | --- |
| `declaredRoot` | `workspace_roots` | 用户声明的实体根 |
| `defaultWorkingRootId` | `workspaces.default_working_root_id` | Workspace 默认工作根 |
| `sessionWorkingRootId` | `sessions.working_root_id` | Session 可选覆盖 |
| `runWorkingRoot` | `chat_runs.working_root_*` | Run 冻结的工作根快照 |
| `permissionRootSet` | `chat_runs.permission_snapshot.roots` | 按 subject 与 grant 冻结的可访问根集合 |

- `declaredRoot` 的唯一稳定键是 `rootId`。
- `defaultWorkingRootId` MUST 引用同 Workspace 的活动 `declaredRoot`。
- `sessionWorkingRootId` 为 `NULL` 表示该 Session 未覆盖；每个新 Run 继承 Workspace 当前默认值。
- `runWorkingRoot` 是 `{rootId, hostPathRef, source, resolvedAt}`，Run 创建时解析一次并冻结；continuation 复制父 Run 的路径快照并把来源记为 `continuation`。
- `permissionRootSet` 不是工作根，也不能由工作根替代。

`rootId` 是不透明字符串。`position` 只表示显示顺序，不表示权限、默认值或 Run 解析优先级。
工作根 MUST 是 `declaredRoot`；派生的 `.git` 元数据根不是工作根候选。

## 3. 静态模型

### 3.1 根实体

- 每个 `declaredRoot` MUST 在 `workspace_roots` 有且只有一行。
- `workspace_roots.id` MUST 是稳定 UUID，MUST NOT 由 `workspaceId` 派生。
- `workspace_roots.host_path` MUST 是规范化绝对宿主目录；路径创建后 MUST 不可变。
- `workspace_roots.access` MUST 只表示 `read|write`，不得扩展为 delete/exec 等第二套权限轴。
- `workspace_roots.position` MUST 只用于显示排序；重排 MUST NOT 改变默认根或 Run 的解析结果。

`workspaces.default_working_root_id` 是默认根的唯一真源。
`workspace.hostPath` 与 `workspace.access` 是默认根的只读投影，不是根身份。
任何消费者 MUST NOT 从 `rootId == workspaceId` 推导主根语义。

### 3.2 派生元数据根

`.git` 不是 `declaredRoot`，不写入 `workspace_roots`。
Runtime 可以从一个声明根派生 `rootId = "<parentRootId>:git"` 的元数据根，并把它放进 `permissionRootSet`，用于显式 Git 操作。

派生元数据根 MUST NOT：

- 成为 `defaultWorkingRootId` 或 `sessionWorkingRootId`；
- 成为 Run 的 `workingRootId`；
- 作为普通文件、目录或 AGENTS.md 的默认根；
- 被 checkpoint 当作独立工作树捕获。

### 3.3 关系

```text
Workspace 1 --- N workspace_roots (declaredRoot)
Workspace 1 --- 0..1 default_working_root_id
Session   1 --- 0..1 session_working_root_id  (NULL = inherit)
ChatRun   1 --- 1 runWorkingRoot              (frozen)
ChatRun   1 --- 1 permissionRootSet            (frozen, subject/grant)
```

`runWorkingRoot` MUST 属于 `permissionRootSet`。`permissionRootSet` 可以包含多个声明根和派生 `.git` 根；
`runWorkingRoot` 只能是其中一个声明根。

`source` 表示该 Run 取得路径快照的来源。
新 Run 只写 `workspace_default | session_override`；continuation 子 Run 写 `continuation`。

## 4. 规范条款

条款编号 `WR-n` 是稳定引用键，跨模块注释与测试按编号引用。

### 4.1 根身份与默认根

**WR-1 根实体化。** CP 创建 Workspace 时 MUST 为每个声明根写入实体行；读取路径 MUST 只从实体行或单次 Run 快照解析。
任何代码 MUST NOT 用 `roots[0]`、`rootId == workspaceId`、`workspaceId=primary` 或“第一个活动根”替代根身份。

**WR-2 默认根。** `defaultWorkingRootId` MUST 引用同 Workspace 的活动声明根。Workspace 创建时：

- 单根请求把该根设为默认；
- 多根请求 MUST 显式指定 `defaultRootPath`（或等价的路径选择），不得按数组位置推断；
- 默认根缺失、跨 Workspace、已软删或不是目录时，创建 MUST fail closed。

默认根修改 MUST 走独立、可审计的 Workspace 更新操作，只影响后续 Run。
默认根删除 MUST 返回 `DEFAULT_WORKING_ROOT_IN_USE`，调用方必须先完成换绑。

### 4.2 Session 覆盖与 Run 冻结

**WR-3 Session 覆盖。** `sessionWorkingRootId` 可为空。非空时 MUST 引用 Session 所属 Workspace 的活动声明根。
修改覆盖 MUST 只影响后续 Run；活动 Run 的冻结快照不变。
Workspace 默认值变化时，显式覆盖的 Session MUST NOT 跟随变化，未覆盖的 Session 才继承新默认值。

**WR-4 Run 解析与冻结。** Run admission MUST 在同一个事务内按以下顺序解析：

1. 取 `sessionWorkingRootId`；为空时取 `defaultWorkingRootId`；
2. 读取该根实体并校验同 Workspace、活动、路径存在且为目录；
3. 冻结 `permissionRootSet`；
4. 校验工作根在权限集合内；不在则 fail closed；
5. 写入 `working_root_id`、CP 私有 `working_root_host_path`、`working_root_source` 和解析时间；Runtime 执行时仍以 `rootId` 从 execution spec 解析路径，CP 快照只作 audit/一致性校验。

解析顺序 MUST 只执行一次，不得回退到 `roots[0]`、第一个活动根、Workspace `hostPath` 或任何“找不到就换一个”的路径。
新 Run 的 `source` 闭集为 `workspace_default | session_override`；continuation 的 source 固定为 `continuation`。
workspaceless Session 没有工作根，Run admission 直接返回 `WORKING_ROOT_REQUIRED`。

Runtime 每次开始工具调用或启动进程前 MUST 复核：冻结 `rootId` 仍在 execution spec 中、路径仍可访问、canonical 路径仍等于 admission 快照。
任一不满足即 `WORKING_ROOT_UNAVAILABLE` / `ROOT_ID_INVALID`，不得回退到当前默认根。

**WR-5 工作根不是权限根。** `permissionRootSet` 仍按 subject 与 grant 求值。
工作根只决定默认 cwd、默认相对路径基准和主 AGENTS.md；它 MUST NOT 增加、扩大或替代权限根。
工作根没有写权限时，写工具按该根自身的 access/grant fail closed，不得把工作根自动提升为 write。

**WR-6 continuation。** continuation 子 Run MUST 原样复制父 Run 的 `working_root_id`、`working_root_host_path` 和工作根 AGENTS.md 快照。
子 Run 的 `working_root_source` 写为 `continuation`，解析时间写子 Run 的 admission 时间。
MUST NOT 重新读取 Workspace 默认值、Session 覆盖或当前根列表。

父 Run 缺少工作根快照时，continuation MUST 返回 `WORKING_ROOT_SNAPSHOT_MISSING`。
父 Run 的工作根已软删或路径不可用时 MUST 返回 `WORKING_ROOT_UNAVAILABLE`，不得推断或回退。

### 4.3 执行与路径边界

**WR-7 exec 与路径边界。** `execute_command` 和 `start_background_process` 的默认 cwd MUST 是 Run 冻结工作根。
显式 `cwd` 只改变执行目录，不增加授权；它 MUST 规范化后落在 `permissionRootSet` 的某个声明根内。
相对路径以 cwd/工作根为基准；绝对路径必须落在集合内。

路径处理 MUST 统一执行：反斜杠转正斜杠、盘符大写、其余小写、拒绝 `..`、拒绝 UNC/设备路径/盘符相对路径。
文件系统 canonicalize 后 MUST 复核声明根前缀；symlink、junction、reparse point 的真实目标越出声明根时 MUST fail closed。

**WR-8 MXC 执行。** `windows-mxc` Job 的 policy MUST 包含 `permissionRootSet` 的逐根 read/write grant。
默认 cwd MUST 是工作根，且工作根必须在 policy grant 中。
MXC 无法映射该 cwd 或该根时 MUST fail closed，不得退回主根或宿主进程。

**WR-9 PTY 边界。** `windows-mxc` 的 `terminal_start` 使用 IsolationSession 的独立账户和临时工作区，`cwd` 未设置，该账户看不到宿主声明根。

- MXC PTY 的默认 cwd MUST 定义为 sandbox-local `ephemeralWorkspacePath`，不得声称等于宿主工作根。
- 若产品要求 PTY 默认 cwd 等于宿主工作根，MUST 先实现可验证的 host PTY 或明确的根映射后端。
- 在映射后端落地前，`terminal_start` 对“必须看到工作根”的调用 MUST fail closed，不得静默退化。

### 4.4 指令、事实与缓存

**WR-10 按 rootId 的 AGENTS.md。** 每个声明根有独立指令命名空间。
工作根根目录的 `AGENTS.md` 是 Run 的主规则（L1）；嵌套指令从被访问路径向上解析到该声明根为止，MUST NOT 越过声明根到父目录、父根或 Workspace 外部。

访问另一个权限根时，Runtime/CP MUST 以“最深声明根”选择该根的 rootId 和根相对路径。
该根的根 `AGENTS.md` 是该路径的顶层规则，父根规则 MUST NOT 跨边界套用。
根 `AGENTS.md` 只能作为根级 L1 出现一次，不得在嵌套链中重复注入。

**WR-11 指令快照与缓存。** Run MUST 冻结工作根 `AGENTS.md` 的内容哈希、渲染文本和来源路径；continuation MUST 复制该快照。
缓存键 MUST 至少包含 `workspaceId`、`rootId`、根相对路径和内容哈希。
`context_source_hashes` 的唯一键 MUST 含 `root_id`；Workspace 单值不得冒充所有根。

被访问根的新嵌套指令可以按调用追加到该 Run 的指令台账，但 MUST NOT 改变已冻结的工作根主规则。
根删除、路径不可读或内容哈希变化时，后续 Run 重新解析；活动 Run 与 continuation 不悄悄换上下文。

**WR-12 环境与 Git facts。** 环境/Git facts MUST 是逐根事实，至少包含 `rootId / isRepository / branch / head / platform / shell / status / observedAt`。
Workspace 级单个 `env_cwd / env_branch / env_head` 不得代表其他根。

工作根 facts 在 Run admission 后主动读取；其他权限根在首次被工具触达时读取。
缓存/失效粒度 MUST 按 `workspaceId + rootId` 计算；根新增、软删、access/alias 变化或 Git HEAD/branch 变化 MUST 使对应根失效。
Agent/UI MUST 只看到 rootId、别名和可显示的相对路径；宿主绝对路径不得进入模型 wire。

### 4.5 Checkpoint 与生命周期

**WR-13 checkpoint。** 每个声明根 MUST 使用 `<hostRoot>/.xihe-shadow/<rootId>.git` 的独立 shadow repo。
Capture 集合 MUST 来自该 Run 冻结的 `permissionRootSet` 中的声明根（不含派生 `.git` 根），不得改为当前 Workspace 的全部活动根。

所有根 MUST 使用同一套安全排除（凭据、XH shadow/store、恢复标记）；其余忽略规则 MUST 只使用该根自己的 `.gitignore`。
shadow capture MUST 使用隔离 index，MUST NOT 读写用户仓库的 `.git/index`、branch 或 reflog。
父根 capture MUST 排除嵌套的已声明子根，由最深根独立捕获。

Capture MUST 记录 `excludePolicyHash`；restore MUST 使用捕获时记录的策略，而不是当前 `.gitignore`。
`.gitignore` 变化只影响后续 capture。
根软删后，`run_checkpoints.root_id` MUST 仍可解析为该根；list/diff/preview 可读，execute-revert MUST 返回 `ROOT_DELETED` 或等价 fail-closed 错误。

**WR-14 生命周期。** 根删除 MUST 先检查：

- 默认根引用；
- 未归档 Session 显式覆盖；
- 非终态 Run 快照；
- 非终态 Run 的 slice 归属。

任一命中 MUST 返回 409，不得级联改写 Session 或 Run。
删除是软删，不回收 shadow/store 数据。
根路径不可变；需要换路径时新建根并显式换绑默认根或 Session 覆盖。

根 access/alias/position 修改只影响后续 Run 或显示；活动 Run 不受影响。
Workspace 删除或 Session 删除不得删除仍可读的 checkpoint 记录；保留策略由 checkpoint retention 统一处理。

### 4.6 UI 与 API

**WR-15 UI。** UI MUST 只消费三类工作根状态：Workspace 默认根、Session 显式覆盖、Run 冻结快照。
显示顺序按 `position`，选择键始终是 `rootId`；默认根 MUST 由 `defaultWorkingRootId` 标记，不得用位置 0 或 `workspace.hostPath` 推断。

Session 设置 MUST 同时显示“显式覆盖”和“当前 effective 默认根”；修改只影响后续 Run。
Run 详情 MUST 显示冻结 rootId、别名、source 和解析时间；非 owner MUST NOT 看到宿主路径。
文件树 MUST 按 rootId 分组，默认根/工作根用徽标区分；默认根缺失时 MUST 显示阻断式换绑入口，不得静默回退。

**WR-16 API 形态。** Workspace 读面 MUST 暴露 `defaultWorkingRootId`。
Session 读面 MUST 暴露 `workingRootId`（显式覆盖，可为空）和 `effectiveWorkingRootId`/`workingRootSource`。
Run 读面 MUST 暴露冻结的 `workingRootId`、别名和 source。

写面 MUST 提供默认根换绑和 Session 覆盖设置；两者都必须审计。
内部 Runtime 根路由 MUST 要求显式 rootId；Run 内工具调用缺省 rootId 时只允许解析为该 Run 的冻结工作根，不得解析为主根。

## 5. 失败与恢复

| 条件 | 错误码 | 行为 |
| --- | --- | --- |
| 无 Session 覆盖且无 Workspace 默认根 | `WORKING_ROOT_REQUIRED` | Run admission fail closed |
| 默认/覆盖根不存在、跨 Workspace 或已软删 | `WORKING_ROOT_INVALID` | 设置或 admission fail closed |
| 工作根路径不可访问或不是目录 | `WORKING_ROOT_UNAVAILABLE` | Run admission fail closed |
| 工作根不在冻结权限集合 | `WORKING_ROOT_NOT_PERMITTED` | Run admission fail closed |
| continuation 父 Run 无工作根快照 | `WORKING_ROOT_SNAPSHOT_MISSING` | continuation fail closed |
| 删除默认根 | `DEFAULT_WORKING_ROOT_IN_USE` | 409；先换绑 |
| 删除被 Session 显式覆盖的根 | `SESSION_WORKING_ROOT_IN_USE` | 409；先清除/换绑 |
| 删除仍被活动 Run 引用的根 | `ROOT_IN_USE` | 409；等待或取消 |
| Runtime 根路由缺少 rootId | `ROOT_ID_REQUIRED` | 400；CP 必须显式下发 |
| 访问未声明根或派生 `.git` 作为工作根 | `ROOT_NOT_DECLARED` / `ROOT_ID_INVALID` | fail closed |

恢复规则：

- admission 失败不创建 Run。
- continuation 失败不创建子 Run。
- 根删除失败不改任何 Session 或 Run。
- 缺少工作根快照的 Run 只允许只读投影（`source=legacy_unresolved`），不得作为新 Run 的继承源。

## 6. 典型误用

1. **工作根不在 permission roots。** Session 覆盖根 B，但 `scoped` 权限只冻结根 A。Run admission 返回 `WORKING_ROOT_NOT_PERMITTED`；不得改选 A，也不得用 A 的路径执行。
2. **删除默认根。** 根 B 是 `defaultWorkingRootId`。删除请求返回 `DEFAULT_WORKING_ROOT_IN_USE`。
   用户先把默认换绑到 A，再删除 B；未覆盖的 Session 在后续 Run 继承 A，显式覆盖 B 的 Session 继续失败，直到清除或换绑。
3. **Session 覆盖只影响后续 Run。** Run1 冻结 X；Session 改为 Y；Run2 使用 Y。Run1 及其 continuation 继续使用 X，其活动工具、checkpoint 和 AGENTS.md 快照不得切到 Y。
4. **AGENTS.md 跨界。** 工作根是 `repo/app`，`repo/app/AGENTS.md` 是主规则，`repo/app/pkg/AGENTS.md` 是嵌套规则。
   `repo/AGENTS.md` 和未声明根 `repo/vendor/AGENTS.md` 不得进入该 Run。
   若 `repo/vendor` 是另一个声明根且被工具访问，只能使用它自己的 rootId 和根相对链。

## 7. 跨模块数据流与 owner

```text
UI -> CP: 选择默认根 / Session 覆盖 / 创建 Run
CP: 解析默认或覆盖 -> 冻结 permissionRootSet -> 冻结 runWorkingRoot
CP -> Runtime: execution spec (declared roots + access) + run root grants + workingRootId
Runtime: fs/exec/checkpoint 消费冻结 rootId；不重新读取 Workspace 默认值
CP -> Agent: workingRootId + root-scoped AGENTS/env facts；不传宿主路径
Agent -> CP -> UI: Run 读面显示冻结工作根与 source
```

owner 划分：

- CP：默认值、Session 覆盖、Run 解析/冻结、权限根集合。
- Runtime：路径 canonicalization、执行边界、checkpoint。
- Agent：只消费 root-scoped 上下文。
- UI：只投影三类状态。

## 8. 验证映射

- CP：Workspace 创建（单根/多根/显式默认）、默认根换绑、根删除 409、Session 覆盖只影响后续 Run、Run 冻结与 continuation 复制、scoped 排除工作根 fail closed。
- Runtime：无 `roots[0]` 的 storage/hydrate、显式 rootId 文件路由、相对/绝对/`..`/UNC/symlink 边界、MXC job cwd grant、checkpoint 逐根排除与嵌套根。
- Context/Agent：工作根 AGENTS.md L1、嵌套边界、跨根拒绝、root-scoped hash/cache、env/Git facts 不得单值冒充、continuation 不重读。
- UI：默认根、Session 覆盖、Run 快照三态、显示顺序与 rootId 选择分离、默认根缺失阻断。

## 9. 未决边界

- `windows-mxc` IsolationSession 的 PTY 没有宿主根映射；只能先定义 sandbox-local cwd。若产品坚持宿主工作根 PTY，需要独立的 host PTY 或根映射后端。
- 现有 `fs:` grant 词汇只有 Workspace 级 read/write，无法表达逐根成员；工作根在集合内可验证，但“某根只读/某根可写”的细粒度仍受 grant 词汇限制。
- 所有根统一使用各自 `.gitignore` 会让附加根 capture 更多内容；没有 `.gitignore` 的根可能捕获构建产物，需要 workspace owner 显式维护忽略文件。
- 根删除后的可读性依赖软删行；物理清理前必须先补根投影和 checkpoint 引用策略。
- 根事实进入 context fingerprint 会触碰跨语言稳定哈希；必须用 golden vectors 锁定层序和字段。
- UI/Agent 只能看 rootId、别名和相对路径；宿主路径一旦进入模型 wire，工作根设计会重新泄露根边界。
