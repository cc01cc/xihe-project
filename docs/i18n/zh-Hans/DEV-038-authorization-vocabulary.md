---
title: DEV-038 - 授权词汇类型学
category: dev-guide
sidebar_order: 38
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-22
updated: 2026-12-12
doc_type: reference
description: 授权词汇的四层：动作原子、能力原子、授权预设与资源族，以及每层的权威来源与求值关系。
tags:
  - authorization
  - vocabulary
---

# DEV-038: 授权词汇类型学

> 定位：本篇回答「授权词汇有哪几层、每层是什么、从哪里读、求值期读不读」。
> 判据本体、求值链与 scope 语义在 [DEV-037](DEV-037-authorization-model.md)，本篇不复制。
> 对外主名是 **授权预设 / grant preset**；`role` 与「角色」不再作为对外名称。

## 1 四层总览

| 层 | 判据职责 | 求值期是否读 | 权威来源 |
|---|---|---|---|
| 动作原子 | 判据单位（`actionClass × resource`） | 读，逐级求交 | `policy/PermissionAtomCatalog.java` |
| 能力原子 | 管理面入口闸 | 读，但不进交集 | `policy/PermissionAtomCatalog.java`、`policy/AuthzContext.java` |
| 授权预设 | 把原子物化进 `grants` | **不读** | `policy/SystemGrantPresetCatalog.java` |
| 资源族 | 第二轴（前缀匹配目标） | 读，做前缀覆盖 | `policy/ResourceNamespaces.java` |

求值只读动作原子、能力原子（入口闸）与资源；授权预设只在写入期物化成 `grants` 行。

## 2 动作原子

动作原子是授权判据的最小单位，代码形态是 `PermissionAtom(actionClass, resource)`。

- 原子名是闭集，定义在 `PermissionCatalogData.ACTION_ATOM_NAMES`；新增原子必须显式改目录。
- 每个原子带 `scopeClass`：`instance` 表示只能绑实例档，`both` 表示实例档与工作区档都可绑。
- `scopeClass` 由 `INSTANCE_ONLY_ATOMS` 派生，不另设 `ActionScope` 类型。
- canonical resource 由 `PermissionAtomCatalog.actionResource` 给出；默认 `*`，凭证类动作是 `credential:*`。
- 工具面到动作类的映射在 `policy/ToolFaceRegistry.java`。

求值时，请求的每个 `(actionClass, resource)` 都必须在主体派生链的每一级命中；未知 `actionClass` fail-closed。

原子是判据闭集：可以枚举、逐条测试、在新增时审视影响面。工具改名不影响原子名；原子扩张必须显式改目录。

## 3 能力原子

能力原子只有三个：

- `instance:super`
- `instance:admin`
- `workspace:admin`

它们回答「这个主体是不是管理员」，不是「能对某个对象做什么」。

- `PermissionAtomCatalog.CAPABILITY_ATOM_NAMES` 是唯一清单。
- `AuthzContext` 在认证期为当前主体解析能力快照，并按 `cp.capability-cache-ttl-ms` 短缓存。
- `instance:super` 蕴含 `instance:admin` 与 `workspace:admin`；`instance:admin` 蕴含 `workspace:admin`。
- 能力原子在入口闸读取，不进入 `(actionClass, resource)` 的交集扫描。
- 能力原子不可物化：`PresetGrantMaterializer.materializableAtom` 遇到能力原子返回 `null` 并跳过，因此永远不会出现在 `grants` 表里。

`workspace:admin` 是原子名，不是资源命名空间；资源串禁止 `workspace:` 前缀。

## 4 授权预设

授权预设是一组原子的命名集合，作用是把原子物化成 `grants` 行。

| 预设 | 域 | 用途 |
|---|---|---|
| `SUPER_ADMIN` | 实例 | 全部动作原子与能力原子 |
| `ADMIN` | 实例 | 用户默认集、凭证管理与实例管理面 |
| `USER` | 实例 | 注册默认集 |
| `WS_OWNER` | 工作区 | 工作区管理与编辑 |
| `WS_EDITOR` | 工作区 | 读写与工作区配置 |
| `WS_VIEWER` | 工作区 | 只读 |
| `AGENT_DELEGATOR` | 工作区 | 仅 `SPAWN_AGENT`，需显式绑定 |
| `AGENT_USER` | 实例 | Agent 默认集 |
| `AGENT_READER` | both | 只读 Agent 档 |
| `AGENT_WORKER` | both | 读写 Agent 档 |
| `WS_RUNNER` | both | 显式执行档 |

- 预设定义在 `policy/SystemGrantPresetCatalog.java` 的 `presetSeeds`。
- Flyway 迁移投影同样的种子；`DefaultSetMigrationParityTest` 保证代码目录与种子一致。
- 求值期不读预设定义，只读 `grants` 行。改预设定义不会自动改既有 grants，必须重新物化。
- 预设是物化包，不是判据维度；新增组合不应新增判据层。

## 5 资源族

资源是判据的第二轴，规范形态是「命名空间 + 值」的可前缀匹配串。

| 资源族 | 形态 | 能进 grants | 求值期怎么用 |
|---|---|---|---|
| 文件声明键 | `fs:<workspaceId>[/<rel>]` | 能，路径类只能写这个 | 展开成 `phys:` 比较物理身份 |
| 文件物理键 | `phys:<归一化绝对路径>` | **永不**；API 提交即 400 | 只在求值期由 `fs:` 展开 |
| 凭证 | `credential:<uuid>` / `credential:*` | 能 | 使用凭证必须具体 uuid |
| 技能 | `skill:<uuid>` / `skill:*` | 能 | 技能面按前缀匹配 |
| MCP server | `mcp:<canonicalServerId>` / `mcp:*` | 能 | 网关调用与对象资源同时求值 |
| 智能体单元 | `agent-unit:<ltree path>` | **不能**（`EVALUATION_ONLY`） | spawn 判据追加调用方自身单元子树 |
| 智能体主体 | `agent:<principalId>` | **不能**（`EVALUATION_ONLY`） | 主体治理边界 |
| 裸形态 | 裸路径 / URL / `*` | `*` 能 | 交分层匹配器 |

- `policy/ResourceNamespaces.java` 是命名空间、matcher 与 canonicalizer 的单一注册表。
- `policy/ResourceIdentity.java` 解析 `fs:` 与 `phys:`。
- `PermissionAtomCatalog.actionResource` 给默认 `*` 与凭证类 `credential:*`。
- `fs:` 两侧都展开后比物理身份，绝不回退成字符串比较。
- `credential:*` 只表示管理面的宽口径，不能替代 `credential_use` 的具体 uuid。

资源只承载「对象身份的一部分」；工作区与组织树留在 grant scope 与 visibility scope。`workspace:` 与 `session:` 禁止作为资源命名空间。

## 6 四层职责

| 层 | 设计职责 |
|---|---|
| 动作原子 | 判据闭集：决定「能不能做」 |
| 能力原子 | 入口闸：决定「能不能进管理面」 |
| 授权预设 | 物化包：决定「一次给哪些原子」 |
| 资源 | 第二轴：决定「对哪个对象」 |

四层各管一件事；求值链只读原子与资源，预设是写入期的搬运工。

## 7 读法与边界

- 判据、求值链与 scope 语义：[DEV-037 授权模型（交集授权）](DEV-037-authorization-model.md)。
- 术语用词：[DEV-032 术语规范](DEV-032-terminology.md)。
- 授权契约的输入、步骤与错误码：`spec/security/authorization.md`。
- 本篇不定义 scope，也不复制资源匹配算法；出现分歧时以 DEV-037 与源码为准。

## 8 界面词表

界面只使用三层词，不把成员关系与授权包混写：

- **成员角色**：工作区成员 `OWNER` / `EDITOR` / `VIEWER`；会话参与者角色 `MEMBER` / `GUARD`（`OWNER` 从 `sessions.user_id` 派生）；参与者类型 `HUMAN` / `AGENT`。回答「是谁」。
- **授权预设**：主体绑定的 grant preset，回答「能做什么」。
- **权限原子**：`(actionClass, resource)`，最小可授予项。

主体详情里的 `isSystem=true` 表示「默认绑定、由平台维护、不能解绑」，显示为**默认绑定**，不是「系统角色」。
Hook 区显示 **Hook 类型**与**触发事件**；`guard` 显示为「守门（guard）」，`approval.ask` 显示为「审批请求（approval.ask）」，未知值原样显示。
