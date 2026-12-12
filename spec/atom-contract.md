# XH 权限面原子契约（Authz Atom Contract）

> 契约状态：`active`
> 实现状态：`implemented`。原子求值、默认授予集与 agent 禁授已接入调用面。
> Profile：`security`
> Owner：Security owner（CP `policy/`）
> 消费者：CP `PermissionAtomCatalog` / `AuthzContext` / `RequesterAuthority` / `SystemGrantPresetCatalog`、Flyway 种子迁移、UI `/me/permissions`

本契约定义「面 → action atom → 默认授予集」的求值规则。原子全集由
`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy/PermissionCatalogData.java`
定义，本文不复制名单；wire 事实是 `spec/protocol/http/openapi.yaml`。

## 1 不变式

- 可见性、投递受众与操作面 MUST 在 action atom 层求值。
  业务代码 MUST NOT 用 `isInstanceAdmin()`、`role === 'ADMIN'` 或 `WorkspaceRole.canWrite(role)` 之类的角色名回答面问题。
- 每个面 MUST 有一个显式原子；新增面 MUST 同批定义 `scope_class`、默认授予集与 agent 可授性。
- capability atom 只有 `instance:super`、`instance:admin`、`workspace:admin` 三个；capability atom MUST NOT 进入 `grants`。
- 新原子 MUST 显式声明是否可授 agent principal；`both` 只表示可绑作用域，不等于可授 agent。
- 拒绝形态 MUST 保持三态：403、404 掩蔽或字段掩码；变更 MUST NOT 制造新的信息泄露面。
- 名单类结果 MUST 落请求内快照，MUST NOT 事后回溯。
  放行审计 MUST 记 `atom` 与绑定来源；拒绝审计 MUST 记 `atom`、`subject`、`workspaceId` 与 `source=none`，MUST NOT 记他人的 `grantId`。

## 2 作用域与求值

| 事实 | 规则 |
|---|---|
| `scope_class` | 只有 `instance` 与 `both`；SSOT 在 `PermissionAtomCatalog`，`grant_preset_atoms` 只存原子与 resource pattern |
| instance 绑定 | 覆盖全部 Workspace |
| workspace 绑定 | 只覆盖该 Workspace，MUST NOT 跨 Workspace 生效 |
| 一次求值 | `holdsActionAtom(subject, atom, workspaceId)` 返回「instance 行 ∪ 该 workspace 行」；`workspaceId=null` 时只返回 instance 行 |
| 成员资格 | 不是角色判据，MUST 原样保留（例如会话参与者的 `isWorkspaceMember` 前置条件） |
| 请求内一致 | 同一请求的读权判据与掩码/视图判据 MUST 同源 |
| fail-closed | 求值异常 MUST 视为拒绝 |

求值 MUST NOT 拆成两次独立的「取或」判断，避免被误读为可以单独判断 workspace 行。

## 3 原子类型

| 类型 | 用途 | 能否进入 `grants` |
|---|---|---|
| action atom | 回答「某主体能否在资源上执行某动作」 | 能 |
| capability atom | 回答「某主体是否管理员」 | 不能 |

action atom 的全集、`scope_class`、canonical resource 与 agent 禁授标记都由
`PermissionCatalogData` 与 `ToolFaceRegistry` 生成，不在文档里维护第二份清单。

`agentPrincipalForbiddenAtoms()` 由每个原子的禁授标记派生：包含全部 capability atom、除
`credential_use` 外的 instance-only 原子，以及 Workspace 管理类原子。新增原子必须显式决定是否加入该集合。

## 4 隐含关系

- `instance:super ⇒ instance:admin`，`instance:admin` / `instance:super ⇒ workspace:admin`。
- 该链 MUST 只由 `RequesterAuthority.mayGrantCapability` 在授予校验时使用。
- 该链 MUST NOT 扩展为内置角色对 action atom 的隐含授予；内置角色 MUST 通过显式种子获得原子。
- 自定义角色 MUST NOT 享受任何隐含授予；其原子只能由显式 `grant_preset_atoms` 行给出。

## 5 默认授予集

默认授予集 MUST 三处同批交付：

- Flyway 迁移：写入 `grant_preset_atoms`，并回填 `grants` 的 instance 段与 workspace 段。
  回填 MUST 幂等（`NOT EXISTS` + 唯一索引 `uq_grants_role_atom`），迁移文件头 MUST 写可逆步骤。
- 代码侧镜像：`SystemGrantPresetCatalog.presetSeeds()`，供 H2/entity 建库的 `ensureSeeded()` 使用。
- parity 断言：`DefaultSetMigrationParityTest#freshDatabaseMaterializesExactlyTheCodeSideCatalog` MUST 绿，证明 head 种子与代码侧目录一致。

迁移 MUST 同批提供「零遗漏」校验查询，并以自动化断言落地，不得只写在文档里。

## 6 审查判据

| 判据 | 命令或断言 |
|---|---|
| 角色名旁路 | `rg -n 'isInstanceAdmin\|WorkspaceRole\\.\|"ADMIN"\|"OWNER"\|"VIEWER"\|"EDITOR"' packages/control-plane/src/main`，命中必须在白名单内 |
| 原子集合一致 | `actionAtoms()`、`capabilityAtoms()`、`builtinActionClasses()` 三集合相等 |
| agent 禁授 | `agentPrincipalForbiddenAtoms()` 覆盖全部管理类原子 |
| 种子零遗漏 | 迁移校验查询返回 0 行 |
| 授予越权 | 授予者无该原子且无 `GRANT_ANY_ATOM` 时返回 403 `PRIVILEGE_ESCALATION` |

`GRANT_ANY_ATOM` 与 `MANAGE_ROLES` 是不同面：前者只绕过「授予者必须持有该原子」的子集校验，
后者管理角色定义与绑定。`GRANT_ANY_ATOM` 只授 `instance` scope、默认只给 SUPER_ADMIN，且不得授 agent principal。
