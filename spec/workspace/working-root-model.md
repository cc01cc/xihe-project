# Workspace 工作根模型

> 契约状态：`proposed`
> 实现状态：`unimplemented`
> Profile：`resource`
> Owner：CP Workspace/Session/Run、Runtime 执行面、Agent Context、UI
> 消费者：CP、Runtime、Agent、UI、Migration/测试
> 来源：工作根模型架构评估（2026-12-07）
> 更新日期：2026-12-07
> Supersedes：`workspace/storage-checkpoint.md` 中 `root[0]` / 主根不变式与主根专属 checkpoint 噪声表条款

## 1. 范围

本规范定义 Workspace 根实体、Workspace 默认工作根、Session 可选覆盖、Run 冻结工作根，以及它们与
Run 权限根集合、Runtime 执行面、按根 AGENTS.md、环境/Git facts、checkpoint 和 UI 的关系。

本规范不定义 Docker 根映射、跨 Workspace 迁移、目录选择器的具体视觉稿、Git credential 代理和
MXC 安装流程。Docker 工作区在目标态中继续 fail closed，不进入本规范的实现批次。

## 2. 术语与四轴

| 名称 | 持久化位置 | 语义 |
| --- | --- | --- |
| `declaredRoot` | `workspace_roots` | 用户声明的实体根；唯一稳定键是 `rootId`。 |
| `defaultWorkingRootId` | `workspaces.default_working_root_id` | Workspace 层默认工作根，必须引用同 Workspace 的活动 `declaredRoot`。 |
| `sessionWorkingRootId` | `sessions.working_root_id` | Session 可选覆盖；`NULL` 表示该 Session 未覆盖，每个新 Run 继承 Workspace 当前默认值。 |
| `runWorkingRoot` | `chat_runs.working_root_*` | Run 创建时解析一次并冻结的 `{rootId, hostPathRef, source, resolvedAt}`；continuation 复制路径快照并把来源记为 `continuation`。 |
| `permissionRootSet` | `chat_runs.permission_snapshot.roots` | 按 subject 与 grant 冻结的可访问根集合；不是工作根，也不能由工作根替代。 |

`rootId` 是不透明字符串。`position` 只表示显示顺序，不表示权限、默认值或 Run 解析优先级。
工作根必须是 `declaredRoot`；派生的 `.git` 元数据根不是工作根候选。

## 3. 静态模型

### 3.1 根实体

- 每个 `declaredRoot` MUST 在 `workspace_roots` 有且只有一行，包括历史上被称为“主根”的根。
- `workspace_roots.id` MUST 是稳定 UUID；新根 MUST NOT 因“它是第一个根”而使用 `workspaceId` 作为 id。
- 存量行 `id == workspaceId` MAY 作为历史数据保留；任何消费者 MUST NOT 从相等关系推导主根语义。
- `workspace_roots.host_path` MUST 是规范化绝对宿主目录；路径创建后 MUST 不可变。
- `workspace_roots.access` MUST 只表示 `read|write`，不得扩展为 delete/exec 等第二套权限轴。
- `workspace_roots.position` MUST 只用于显示排序；重排 MUST NOT 改变默认根或 Run 的解析结果。

### 3.2 派生元数据根

`.git` 不是 `declaredRoot`，不写入 `workspace_roots`。Runtime 可以从一个声明根派生
`rootId = "<parentRootId>:git"` 的元数据根，并把它放进 `permissionRootSet`，用于显式 Git 操作。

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

`runWorkingRoot` 必须属于 `permissionRootSet`。`permissionRootSet` 可以包含多个声明根和派生 `.git` 根；
`runWorkingRoot` 只能是其中一个声明根。

`source` 表示该 Run 取得路径快照的路径：新 Run 只写 `workspace_default|session_override`，
continuation 子 Run 写 `continuation`。迁移前无快照的旧 Run 只在读面投影为
`legacy_unresolved`，不是新 Run 可写入的 source 值。

## 4. 规范条款

**WR-1 根实体化。** CP 创建 Workspace 时 MUST 为每个声明根写入实体行；读取路径 MUST 只从实体行或
单次 Run 快照解析。任何代码 MUST NOT 用 `roots[0]`、`rootId == workspaceId`、`workspaceId=primary`
或“第一个活动根”替代根身份。

**WR-2 默认根。** `defaultWorkingRootId` MUST 引用同 Workspace 的活动声明根。Workspace 创建时：

- 单根请求把该根设为默认；
- 多根请求 MUST 显式指定 `defaultRootPath`（或等价的路径选择），不得按数组位置推断；
- 默认根缺失、跨 Workspace、已软删或不是目录时，创建 MUST fail closed。

默认根修改 MUST 走独立、可审计的 Workspace 更新操作；只影响后续 Run。默认根删除 MUST 返回
`DEFAULT_WORKING_ROOT_IN_USE`，调用方必须先完成换绑。

**WR-3 Session 覆盖。** `sessionWorkingRootId` 可为空。非空时 MUST 引用 Session 所属 Workspace 的活动
声明根。修改覆盖 MUST 只影响后续 Run；活动 Run 的冻结快照不变；Workspace 默认值变化时，显式覆盖的
Session MUST NOT 跟随变化，未覆盖的 Session 才继承新默认值。

**WR-4 Run 解析与冻结。** Run admission MUST 在同一个事务内按以下顺序解析：

1. 取 `sessionWorkingRootId`；为空时取 `defaultWorkingRootId`；
2. 读取该根实体并校验同 Workspace、活动、路径存在且为目录；
3. 冻结 `permissionRootSet`；
4. 校验工作根在权限集合内；不在则 fail closed；
5. 写入 `working_root_id`、CP 私有 `working_root_host_path`、`working_root_source` 和解析时间；
   Runtime 执行时仍以 `rootId` 从 execution spec 解析路径，CP 快照只作 audit/一致性校验。

解析顺序 MUST 只执行一次。不得回退到 `roots[0]`、第一个活动根、Workspace `hostPath` 或任何
“找不到就换一个”的路径。新 Run 的 `source` 闭集为 `workspace_default | session_override`；
continuation 的 source 固定为 `continuation`。workspaceless Session 没有工作根，Run admission
直接返回 `WORKING_ROOT_REQUIRED`。

Runtime 每次开始工具调用或启动进程前 MUST 复核：冻结 `rootId` 仍在 execution spec 中、路径仍可
访问、canonical 路径仍等于 admission 快照。任一不满足即 `WORKING_ROOT_UNAVAILABLE` /
`ROOT_ID_INVALID`，不得回退到当前默认根。

**WR-5 工作根不是权限根。** `permissionRootSet` 仍按 subject 与 grant 求值。工作根只决定默认 cwd、
默认相对路径基准和主 AGENTS.md；它 MUST NOT 增加、扩大或替代权限根。工作根没有写权限时，写工具按
该根自身的 access/grant fail closed，不得把工作根自动提升为 write。

**WR-6 continuation。** continuation 子 Run MUST 原样复制父 Run 的 `working_root_id`、
`working_root_host_path` 和工作根 AGENTS.md 快照，把 `working_root_source` 写为 `continuation`，
并把解析时间写成子 Run 的 admission 时间。MUST NOT 重新读取 Workspace 默认值、Session 覆盖或
当前根列表。父 Run 缺少工作根快照时，continuation MUST 返回 `WORKING_ROOT_SNAPSHOT_MISSING`；
父 Run 的工作根已软删或路径不可用时 MUST 返回 `WORKING_ROOT_UNAVAILABLE`，不得推断或回退。

**WR-7 exec 与路径边界。** `execute_command` 和 `start_background_process` 的默认 cwd MUST 是
Run 冻结工作根。显式 `cwd` 只改变执行目录，不增加授权；它 MUST 规范化后落在 `permissionRootSet`
的某个声明根内。相对路径以 cwd/工作根为基准；绝对路径必须落在集合内。

路径处理 MUST 统一执行：反斜杠转正斜杠、盘符大写、其余小写、拒绝 `..`、拒绝 UNC/设备路径/
盘符相对路径，并在文件系统 canonicalize 后复核声明根前缀。symlink、junction、reparse point 的
真实目标越出声明根时 MUST fail closed。

**WR-8 MXC 执行。** `windows-mxc` Job 的 policy MUST 包含 `permissionRootSet` 的逐根 read/write
grant；默认 cwd MUST 是工作根，且工作根必须在 policy grant 中。MXC 无法映射该 cwd 或该根时
MUST fail closed，不得退回主根或宿主进程。

**WR-9 PTY 边界。** 当前 `windows-mxc` 的 `terminal_start` 使用 IsolationSession 的独立账户和
临时工作区，`cwd` 未设置，且该账户看不到宿主声明根。因此：

- MXC PTY 的默认 cwd MUST 被定义为 sandbox-local `ephemeralWorkspacePath`，不得声称等于宿主工作根；
- 若产品要求 PTY 默认 cwd 等于宿主工作根，MUST 先实现可验证的 host PTY 或明确的根映射后端；
- 在映射后端落地前，`terminal_start` 对“必须看到工作根”的调用 MUST fail closed，不得静默退化。

**WR-10 按 rootId 的 AGENTS.md。** 每个声明根有独立指令命名空间。工作根根目录的 `AGENTS.md` 是
Run 的主规则（L1）；嵌套指令从被访问路径向上解析到该声明根为止，MUST NOT 越过声明根到父目录、
父根或 Workspace 外部。

访问另一个权限根时，Runtime/CP MUST 以“最深声明根”选择该根的 rootId 和根相对路径；该根的根
`AGENTS.md` 是该路径的顶层规则，父根规则 MUST NOT 跨边界套用。根 `AGENTS.md` 只能作为根级 L1
出现一次，不得在嵌套链中重复注入。

**WR-11 指令快照与缓存。** Run MUST 冻结工作根 `AGENTS.md` 的内容哈希、渲染文本和来源路径；
continuation MUST 复制该快照。缓存键 MUST 至少包含 `workspaceId`、`rootId`、根相对路径和内容哈希；
`context_source_hashes` MUST 增加 root 维度，不得继续用 Workspace 单值冒充所有根。

被访问根的新嵌套指令可以按调用追加到该 Run 的指令台账，但 MUST NOT 改变已冻结的工作根主规则。
根删除、路径不可读或内容哈希变化时，后续 Run 重新解析；活动 Run/continuation 不悄悄换上下文。

**WR-12 环境与 Git facts。** 环境/Git facts MUST 是逐根事实，至少包含
`rootId / isRepository / branch / head / platform / shell / status / observedAt`。不得再用
Workspace 级单个 `env_cwd / env_branch / env_head` 代表所有根。

工作根 facts 在 Run admission 后主动读取；其他权限根在首次被工具触达时读取。缓存/失效粒度 MUST
按 `workspaceId + rootId` 计算；根新增、软删、access/alias 变化或 Git HEAD/branch 变化 MUST 使
对应根失效。Agent/UI MUST 只看到 rootId、别名和可显示的相对路径；宿主绝对路径不得进入模型 wire。

**WR-13 checkpoint。** 每个声明根 MUST 使用 `<hostRoot>/.xihe-shadow/<rootId>.git` 的独立 shadow
repo；MUST NOT 以 `rootId == workspaceId` 区分主根/附加根。Capture 集合 MUST 来自该 Run 冻结的
`permissionRootSet` 中的声明根（不含派生 `.git` 根），不得改为当前 Workspace 的全部活动根。

每个根 MUST 使用同一套安全排除（凭据、XH shadow/store、恢复标记）；其余忽略规则 MUST 只使用该根
自己的 `.gitignore`。主根专属噪声表 MUST 删除。shadow capture MUST 使用隔离 index，MUST NOT 读写
用户仓库的 `.git/index`、branch 或 reflog。父根 capture MUST 排除嵌套的已声明子根，由最深根
独立捕获。

Capture MUST 记录 `excludePolicyHash`；restore MUST 使用捕获时记录的策略，而不是当前 `.gitignore`。
`.gitignore` 变化只影响后续 capture。根软删后，历史 `run_checkpoints.root_id` MUST 仍可解析为
历史根；list/diff/preview 可读，execute-revert MUST 返回 `ROOT_DELETED` 或等价 fail-closed 错误。

**WR-14 生命周期。** 根删除 MUST 先检查：默认根引用、未归档 Session 显式覆盖、非终态 Run 快照、
非终态 Run 的 slice 归属。任一命中 MUST 返回 409，不得级联改写 Session 或 Run。删除是软删；
shadow/store 历史不随根删除回收。根路径不可变；需要换路径时新建根并显式换绑默认/Session。

根 access/alias/position 修改只影响后续 Run 或显示；活动 Run 不受影响。Workspace 删除或 Session
删除不得删除仍可读的 checkpoint 历史；保留策略由 checkpoint retention 统一处理。

**WR-15 UI。** UI MUST 只消费三类工作根状态：Workspace 默认根、Session 显式覆盖、Run 冻结快照。
显示顺序按 `position`，选择键始终是 `rootId`；默认根 MUST 由 `defaultWorkingRootId` 标记，不得用
位置 0 或 `workspace.hostPath` 推断。

Session 设置 MUST 同时显示“显式覆盖”和“当前 effective 默认根”；修改只影响后续 Run。Run 详情
MUST 显示冻结 rootId、别名、source 和解析时间；非 owner MUST NOT 看到宿主路径。文件树 MUST 按
rootId 分组，默认根/工作根用徽标区分；默认根缺失时 MUST 显示阻断式换绑入口，不得静默回退。

**WR-16 API 形态。** Workspace 读面 MUST 暴露 `defaultWorkingRootId`；Session 读面 MUST 暴露
`workingRootId`（显式覆盖，可为空）和 `effectiveWorkingRootId`/`workingRootSource`；Run 读面 MUST
暴露冻结的 `workingRootId`、别名和 source。写面 MUST 提供默认根换绑和 Session 覆盖设置；两者
都必须审计。内部 Runtime 根路由 MUST 要求显式 rootId；Run 内工具调用缺省 rootId 时只允许解析为
该 Run 的冻结工作根，不得解析为主根。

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

恢复规则：admission 失败不创建 Run；continuation 失败不创建子 Run；根删除失败不改任何 Session/Run；
已存在但无工作根快照的历史 Run 只允许只读投影（`source=legacy_unresolved`），不得被当作新 Run 的
继承源。

## 6. 四个误用例

1. **工作根不在 permission roots。** Session 覆盖根 B，但 `scoped` 权限只冻结根 A。Run admission
   返回 `WORKING_ROOT_NOT_PERMITTED`；不得改选 A，也不得用 A 的路径执行。
2. **删除默认根。** 根 B 是 `defaultWorkingRootId`。删除请求返回 `DEFAULT_WORKING_ROOT_IN_USE`；
   用户先把默认换绑到 A，再删除 B；未覆盖的 Session 在后续 Run 继承 A，显式覆盖 B 的 Session 仍
   失败，直到清除或换绑。
3. **Session 覆盖只影响后续 Run。** Run1 冻结 X；Session 改为 Y；Run2 使用 Y；Run1 及其 continuation
   继续使用 X。Run1 的活动工具、checkpoint 和 AGENTS.md 快照不得切到 Y。
4. **AGENTS.md 跨界。** 工作根是 `repo/app`；`repo/app/AGENTS.md` 是主规则，
   `repo/app/pkg/AGENTS.md` 是嵌套规则；`repo/AGENTS.md` 和未声明根 `repo/vendor/AGENTS.md`
   不得进入该 Run。若 `repo/vendor` 是另一个声明根且被工具访问，只能使用它自己的 rootId 和
   根相对链。

## 7. 跨模块数据流

```text
UI -> CP: 选择默认根 / Session 覆盖 / 创建 Run
CP: 解析默认或覆盖 -> 冻结 permissionRootSet -> 冻结 runWorkingRoot
CP -> Runtime: execution spec (declared roots + access) + run root grants + workingRootId
Runtime: fs/exec/checkpoint 消费冻结 rootId；不重新读取 Workspace 默认值
CP -> Agent: workingRootId + root-scoped AGENTS/env facts；不传宿主路径
Agent -> CP -> UI: Run 读面显示冻结工作根与 source
```

唯一 owner 划分：CP 拥有默认值、Session 覆盖、Run 解析/冻结和权限根集合；Runtime 拥有路径
canonicalization、执行边界和 checkpoint；Agent 只消费 root-scoped 上下文；UI 只投影三类状态。

## 8. 兼容与迁移

初始设计时迁移最大号为 `V285`；`V286` 已由 task-2088 落地。
`V287` 已分配给 task-1862 的配置矩阵；`V288` 由 task-2090 用于
`context_source_hashes.root_id`；工作根的旧列删除顺延到 `V289`。

- `V286`：增加 `workspaces.default_working_root_id`、`sessions.working_root_id`、
  `chat_runs.working_root_id/host_path/source/resolved_at`；为每个 direct_attach Workspace 补齐
  声明根实体（V103 行、roots[] 创建行和 legacy hostPath 无行三种来源都要归一）；把相对根路径
  按宿主路径解析为绝对路径；按 `host_path` 回填默认根；`sessions.working_root_id` 全部为 NULL；
  清空可重建的 `context_source_hashes` 后增加 `root_id`，唯一键扩展为
  `(workspace_id, root_id, source_key)`；为 `workspace_roots(id, workspace_id)` 增加复合唯一约束，
  供默认根/Session/Run 的复合外键使用。
- `V289`：代码不再读取 `workspaces.host_path/access` 后删除这两列；保留 `storage_ref` 和
  `storage_mode`。`Workspace.hostPath` 改为默认根路径的只读投影。

回填规则：

- 已有 `workspace_roots` 行按原 id 保留；`id == workspaceId` 只是历史值，不是不变式。
- 没有根行的 direct_attach Workspace（包括 V103 后用 legacy `hostPath` 创建且走
  `validatedRoots=[]` 的路径）插入新 UUID 根，路径取 `workspaces.host_path`。
- 默认根按路径匹配；无法唯一匹配时只在迁移内按最低 `position` 选一次，并在迁移日志记录；运行时
  不做这个回退。
- 旧 Session 不迁移覆盖值；本地 Session 按 MVP 策略清理。旧 Run 的 `working_root_*` 为空时只读投影为
  `legacy_unresolved`，不被 continuation 继承。

本迁移不追求历史 Session 兼容。允许清空本地 Session；不允许把旧 `root[0]`、缺省 rootId 或
Workspace 级 `host_path` 回退重新引入。代码门 MUST 扫描并拒绝上述模式。

## 9. 代码审计

以下行号基于当前 `A03-xihe` 工作树；`file:line` 是旧行为定位，不是目标契约。

### CP 持久化与 admission

- `packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/entity/WorkspaceRoot.java:14`：主根不变式注释；改为普通根实体。
- `.../entity/Workspace.java:43-51`：`host_path/access` 被当作主根真源；改为根行投影。
- `.../service/WorkspaceService.java:181-187`：创建时把 root[0] 的 id 设为 workspaceId；改为每根独立 UUID。
- `.../service/WorkspaceService.java:469-475`：主根不可删除；改为默认/ Session/活动 Run 引用检查。
- `.../service/workspace/WorkspaceCreationSupport.java:75-83`：roots[] 创建把 positions[0] 写成
  `workspaces.host_path`，legacy `hostPath` 创建反而 `validatedRoots=[]` 且不落主根行；V286 补齐。
- `.../service/workspace/WorkspaceRootSupport.java:110-125`: `rootId.equals(workspaceId)` 主根保护；改为统一生命周期校验。
- `.../service/workspace/WorkspaceRootSupport.java:218-255`：注册时主根先写入并显式跳过同 id 根；改为完整实体列表。
- `.../service/WorkspacePermissionRootsService.java:118-150`：从 `workspaces.host_path` 合成主根并跳过同 id 行；改为只读实体 + 派生根。
- `.../policy/FsResourceKeys.java:112-145`：`fs:` 资源键只按 workspace 主根解析，二级根返回 null；
  V286 与后续 V289 必须把 grant 求值锚点改成 rootId，否则逐根权限无法表达。
- `.../service/WorkspacePermissionRootsService.java:175-205`：freeze 只产出权限根；增加工作根解析与集合成员校验。
- `.../service/WorkspacePermissionRootsService.java:325-352`：执行 spec 和权限快照无工作根；增加 Run 快照字段。
- `.../service/WorkspaceExecutionSpecService.java:74-76,118-121`：roots JSON 由权限服务生成；
  改为所有声明根实体 + 显式 access。
- `.../runtime/RuntimeExecutionSpecController.java:45-55`：roots 为空时用 `hostPath` 合成主根；改为空集 fail closed。
- `.../chat/RunConfigFreeze.java:344-353`：只冻结文件权限根；增加工作根冻结与 fail-closed 校验。
- `.../chat/RunConfigFreeze.java:252-257`：continuation 只继承四类事实；增加工作根快照。
- `.../chat/ChatRunContinuationService.java:137-163`：子 Run 复制身份/快照；加入工作根复制，禁止重解析。
- `.../service/RunCheckpointService.java:280,312,375-390,594-613,1052-1078`：主根优先 capture、
  主根走旧无 rootId wire、旧切片合成主根；改为从 Run 冻结权限根取声明根，旧历史无法解析时 fail closed。
- `.../repository/RunCheckpointRepository.java:22-25`、`.../repository/ChatRunRepository.java:254-272`：
  主根投影/补偿把空 root_id 或 `workspaceId` 当主根；改为显式历史根解析。
- `.../service/WorkspaceNestedReposService.java:79-84`：只有主根 capture 才 warm nested-repo 缓存；改为按 rootId。
- `.../event/WorkspaceEventManager.java:143-147,311-328`：空 rootId 被解释为主根；改为必填。
- `.../runtime/RuntimeWorkspaceEventController.java:104-121`：缺省 rootId 表示主根；改为必填。
- `.../runtime/RuntimeWorkspaceEventIngressService.java:99-101`：空白 rootId 替换成 workspaceId；改为 `ROOT_ID_REQUIRED`。
- `.../runtime/RuntimeCheckpointClient.java:218-249`：主根 capture 省略 rootId；改为始终发送。
- `.../service/WorkspaceBackendPolicy.java:120-139`：错误文案与“主根”假设；改为声明根语义。
- `.../workspace/WorkspaceWireView.java:25-60`：root 投影只有 `id/alias/position/path`；补默认根与 access，path 按可见性裁剪。
- `packages/control-plane/src/main/resources/db/migration/V103__workspace_roots.sql:5-12,50-58`：
  主根不变式与 `id = workspace_id` 回填；V286 改为实体化且不依赖 id 相等。
- `.../V76__run_checkpoints_root_id.sql:14`：旧 checkpoint 回填 `root_id=workspace_id`；历史保留，新捕获显式 rootId。
- `.../V232__session_isolation_mode_and_root_access.sql:7-12`：称主根没有根行，与 V103/roots[] 创建矛盾；V286 归一。
- `spec/protocol/http/openapi.yaml:12154-12155`：Workspace roots 的 root[0] 描述；
  `:12950` 的 Session 无工作根；`:12963` 的 SessionCreate 无工作根；`:15056` 的 ExecutionSpec
  主根兼容描述；`:15077` 的 RootView 仍要求 `root[0].id == workspace.id`；同批更新。

### Runtime
- `packages/runtime/src/storage.rs:84-129`：`roots[0]` 主根不变式；改为每根独立校验。
- `.../storage.rs:146-187`：相对/绝对根与非存在路径拼接；保留边界检查，去掉主根语义。
- `.../hydrate.rs:162-200`：空/缺 roots 回退 `hostPath`；改为 fail closed。
- `.../hydrate.rs:619-640`：`direct_attach` 以 `roots[0]` 为 materialize 主路径；改为显式默认根/Run 根。
- `.../fs.rs:355-421`：`root_id = None` 直接返回 primary boundary；改为 Run 工作根 scope 或显式 rootId。
- `.../ws_file_handler.rs:889-969`：REST 文件请求缺 rootId 视为主根；改为必填。
- `.../http/workspace.rs:36-38,341-377`：注册要求 `roots[0].rootId == workspaceId`；删除该不变式。
- `.../executor/file_ops.rs:192-208`：rootId 空时加载空根列表并回退主根；改为 working-root scope。
- `.../executor/router.rs:11-33,317-340`：exec 以 primary path 组装，rootId 为空即主根；
  改为工作根/显式根。
- `.../call_scope.rs:314-320,372-390`：无 target 时整包放行，相对路径基准取 `roots.first()`；
  改为默认 cwd = 工作根、基准 = 工作根。
- `.../run_scope.rs`：已有 per-run root grant task-local；扩展携带 `workingRootId`，不得新增第二授权源。
- `.../checkpoint.rs:196-215`：`ExcludeProfile` 用 `root_id == workspaceId` 分主根/附加根；
  改为所有根同一安全表 + 各自 `.gitignore`。
- `.../checkpoint.rs:359-364`：capture 仍以 `workspaceId` 表示主根；改为显式 rootId。
- `.../checkpoint_api.rs:387-405`、`.../checkpoint/capture.rs:16-29`、`.../checkpoint_revert_api.rs:470-478`：
  无 rootId 的 capture/revert 仍以 `workspaceId` 充当根；改为显式 Run 冻结根。
- `.../checkpoint/engine.rs:261-274`：`is_routable_root` 对主根特殊放行；改为只按声明根/派生根判定。
- `.../checkpoint/capture.rs:17-40,313-320`：按 root 捕获与嵌套根排除已有接缝；改为消费 Run 冻结根集。
- `.../checkpoint/init.rs:369-375,567-580`：嵌套仓路径仍以 primary work tree 为父根基准；
  改为按当前声明根相对路径，不得把父根/primary 冒充 deepest root。
- `.../checkpoint/store.rs:670-690`：sidecar 迁移把 `root_id` 固定为 `workspace_id`；历史可保留，
  新记录必须使用真实 rootId。
- `.../http/mcp_tools.rs:904-955`：`terminal_start` 的 `cwd: None` 与 IsolationSession 无文件策略；
  按 WR-9 显式建模，不能宣称宿主工作根 cwd。
- `.../job_mxc_adapter.rs:58-103`：MXC job cwd 可选、缺省 cwd 仍取 `workspace_path`；改为默认工作根
  并校验 grant，cwd 不允许回退到 primary。

### Context 与 Agent
- `packages/control-plane/.../context/service/ContextSourceRefreshService.java:48-50,138`：
  固定 `AGENTS.md` 路径、按 workspaceId 读取；改为 rootId + 根相对路径。
- `.../ContextSourceRefreshService.java:173-175,284-355`：workspace 级 source hash 与单套 env facts；
  改为 root 级 hash 与 `env_roots`。
- `.../context/entity/ContextSourceHash.java:17-19,27-32` 与
  `.../db/migration/V1__init_schema.sql:319-330`：唯一键只有 `(workspace_id, source_key)`；
  V286 增加 `root_id`，迁移可清空该可重建缓存。
- `.../context/service/NestedAgentsMdResolver.java:18-25,117-136,217-240`：上界是 workspace root，
  根文件被排除；改为声明根边界，按 rootId 解析。
- `.../runtime/RuntimeContextSourceClient.java:88-89,101-110,226-232`：readAgents/readFile/gitFacts
  都没有 rootId；增加 rootId 参数并保持三态读契约。
- `packages/agent/src/xihe_agent/context/builder.py:97-121`：单一 `root_agents_md`；
  改为工作根 L1 + 按 rootId 的受控根指令。
- `.../builder.py:323-344`：单一 `runtime_environment` 值集；改为工作根事实 + 根数组。
- `packages/agent/src/xihe_agent/interfaces/context_epoch.py:286-350`：epoch 只有单套 env 字段；
  增加 `env_roots`/root instruction 快照，旧字段降为工作根投影或删除。
- `packages/control-plane/.../chat/ContextFingerprintCalculator.java:50-52`：固定 layer 顺序；
  根事实进入既有 layer 或版本化 schema，禁止静默改层序。

### UI 与契约

- `packages/ui/src/features/workspace/stores/workspace.ts:252-267`：`primaryRootId = roots[0]`；
  改为 `defaultWorkingRootId` + 显示排序。
- `.../stores/workspace.ts:617-619`：主根 group 走 `loadTree()` 特判；改为按 rootId 统一加载。
- `.../stores/workspace.ts:680-695`：`rootIdOf(path)` 依赖已加载树；改为根路径键，不把未匹配当主根。
- `packages/ui/src/composables/api/_types.ts:23-29,40-41`：`ApiWorkspaceRoot` 无 access/default；
  `ApiWorkspace` 无 `defaultWorkingRootId`；补契约。
- `packages/ui/src/features/workspace/components/FileTreePanel.vue:185-194`：主根 label 回退 hostPath；
  改为默认根/别名/相对路径，不依赖主根。

## 10. 验证映射

- CP：Workspace 创建（单根/多根/显式默认）、默认根换绑、根删除 409、Session 覆盖只影响后续 Run、
  Run 冻结/continuation 复制、scoped 排除工作根 fail closed。
- Runtime：无 root[0] 的 storage/hydrate、显式 rootId 文件路由、相对/绝对/`..`/UNC/symlink 边界、
  MXC job cwd grant、checkpoint 逐根排除与嵌套根。
- Context/Agent：工作根 AGENTS.md L1、嵌套边界、跨根拒绝、root-scoped hash/cache、env/Git facts
  不得单值冒充、continuation 不重读。
- UI：默认根、Session 覆盖、Run 快照三态、显示顺序与 rootId 选择分离、默认根缺失阻断。
- Migration：V286/V288/V289 在空库、单根存量、V103 主根行、嵌套根、删除根历史和旧 Run 上可重复执行；
  迁移后不存在 `workspaces.host_path/access` 读取。

实现顺序：先 CP 根实体/默认值/API/冻结（无需 root[0] 即可开工），再并行 Runtime 执行/checkpoint
与 Context/Agent，最后 UI；四张子卡写域见卡面读数。

## 11. 未决边界与风险

- `windows-mxc` IsolationSession 的 PTY 没有宿主根映射；WR-9 只能先定义 sandbox-local cwd，
  若产品坚持宿主工作根 PTY，需要独立后端决策。
- 现有 `fs:` grant 词汇只有 Workspace 级 read/write，无法表达逐根成员；工作根在集合内可验证，
  但“某根只读/某根可写”的细粒度仍受 grant 词汇限制。
- 把所有根统一到“各自 `.gitignore`”会改变附加根 capture 体积；没有 `.gitignore` 的根可能捕获
  构建产物，需要 workspace owner 显式维护忽略文件。
- 根删除与历史可读性依赖软删行；若后续做物理清理，必须先补历史根投影和 checkpoint 引用策略。
- 根事实进入 context fingerprint 会触碰跨语言稳定哈希；必须用 golden vectors 锁定层序和字段。
- UI/Agent 只能看 rootId、别名和相对路径；宿主路径一旦进入模型 wire，工作根设计会重新泄露根边界。
