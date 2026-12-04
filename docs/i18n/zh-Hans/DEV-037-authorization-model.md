---
title: DEV-037 - 授权模型详解（交集授权）
category: dev-guide
sidebar_order: 37
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-20
updated: 2026-11-30
doc_type: architecture
---

# DEV-037: 授权模型详解（交集授权）

> 名称已定：**交集授权（Intersection-grant Authorization）**。
> 写作禁用词：`RBAC`、`基于角色的权限系统`、裸用「作用域」。只在与成熟模型对比时允许用 `RBAC`。
> 本文讲判据与选择理由；CP 接口与错误码见 DEV-014。

## 1. 一句话结论

一次工具调用能否通过，取决于 **动作原子 × 资源前缀** 两轴同时被显式授予，
且主体派生链的每一级都持有该原子；缺省拒。

授权预设只是把原子物化进 grants 的通道，求值阶段不读预设变量。

| 候选名 | 结论 |
|---|---|
| 交集授权 | 采纳 |
| 能力边界授权 | 备选；只说 ceil，没表达资源轴交集 |
| 原子授权 | 备选；容易被读成 ABAC 属性 |

三条反例：

- 改授权预设不改授权面：预设只物化，求值输入只有两个字段。
- 能力原子不进 grants：平台/实例能力不可授予，物化时被跳过。
- 组合语义不是多预设并集放大：并集后还要过资源前缀覆盖与写入期上限。

## 2. 决策输入

一次判定由三件事组成，但匹配维度只有两轴：

| 输入 | 来源 | 不许做的事 |
|---|---|---|
| actionClass | 工具到动作类映射 | 不由调用方声明；未分类落 UNCLASSIFIED |
| resource | 工具参数解析出的目标串 | 凭据使用必须带具体 uuid；裸 `*` 拒 |
| principal chain | 会话叶子 + agent 绑定 | 不信任请求自带主体；缺环/成环 fail-closed |
| grant scope | 由 workspace/session 派生 | 不参与两轴匹配；请求体不得携带 |

验收口径：两轴同时命中、主体链每一级都持有、候选行落在当前 grant scope 允许的档位，才 ALLOW。

### 2.1 上下文不是第三轴

工作区、组织单元、会话是上下文，回答「这次请求发生在哪儿」。它们只决定：

- 取哪一档 grant；
- 能看见哪些数据；
- 主体派生链与快照落在哪个容器。

上下文可以被条件读取，但不得当作第三匹配轴。

### 2.2 canonical 名与展示名

- canonical 名只属于契约侧：`action:<动作类>`、`cap:<…>`、大写能力原子。
- 界面上屏一律走展示名函数；未登记原子收敛为「其他权限」。
- 例外只有 hook 订阅的 `on`：开放动作类，认识的值本地化，其余保持原样。

## 3. 求值链

| 步 | 关卡 | 要点 |
|---|---|---|
| 1 | 认证与令牌 | 验签 + 用户行 + token_version |
| 2 | grant scope 派生 | 从会话/工作区上下文派生，不从请求体取 |
| 3 | 能力原子 | 平台/实例能力先判 |
| 4 | 工具面映射 | 工具到 actionClass |
| 5 | HardGuard | 路径逃逸、关键路径删除、凭据嗅探 |
| 6 | 原子与资源 | 两轴求交 + 主体链逐级持有 |
| 7 | 审批门 | 只处理在册动作类 |
| 8 | 执行 | 派发到 Runtime 或外部 MCP |
| 9 | 记账 | invocation/attempt/history |

HardGuard 是代码内置，任何 mode 或规则不可覆盖。

## 4. 判据本体

### 4.1 条件

条件是授权之外的额外限制，常见于组织树、资源标签与风险上下文。
引入条件表达式前必须先补模型说明与测试基建。

### 4.2 审批

审批是风险模态，不是权限。approval-policy 决定哪些动作类要问：

- 在册 + manual：弹审批；
- 在册 + auto：放行并记 allowed_by；
- 不在册：授权通过后直过。

### 4.3 工作区层策略

工作区层策略规则的判据是工作区所有者；不是第三种 grants 来源。

## 5. 资源与原子

### 5.1 目录

- 44 个动作原子 + 3 个能力原子。
- 有工具面入口的动作类 7 个：read/write/exec/network/credential_use/spawn_agent/team_task_manage。
- `delete` 动作类存在，但当前没有工具映射到它。

| 预设 | 默认动作原子数 | 类别 |
|---|---:|---|
| SUPER_ADMIN | 46 | 平台 |
| ADMIN | 32 | 平台 |
| USER | 10 | 平台 |
| WS_OWNER | 17 | 工作区 |
| WS_EDITOR | 12 | 工作区 |
| WS_VIEWER | 2 | 工作区 |
| AGENT_DELEGATOR | 2 | 代理 |
| AGENT_USER | 11 | 代理 |
| AGENT_READER | 2 | 代理 |
| AGENT_WORKER | 3 | 代理 |

`action:clone` 表示“允许派生与自己同主体的新实例”，不是独立工具面。
只有 `AGENT_DELEGATOR`（Lead 类）与 `SUPER_ADMIN` 镜像默认持有它；`AGENT_USER` / `AGENT_READER` / `AGENT_WORKER` 均不持有。
`AGENT_USER` 保留 `action:SPAWN_AGENT`，用于向其他 Agent 委派，但不能派生同主体副本。
`AGENT_READER` / `AGENT_WORKER` 按 DSD-1500 保持只读 / 读写最小集，不含 `SPAWN_AGENT`。

判据按调用形态分三种：

- 无 target，或 target 等于调用者自己：自我派生，必须同时持有 `SPAWN_AGENT + clone`；
- target 是其他 Agent：委派，只查 `SPAWN_AGENT` 与目标 `agent-unit` 子树，不查 `clone`；
- 人类 delegation：永不因 `clone` 拒绝；其 target 总是显式目标。

复用已有子会话不消耗 `clone`；只有新建同主体子会话才消耗。

### 5.2 资源族

| 形态 | 用途 |
|---|---|
| `fs:<workspaceId>[/<rel>]` | 声明键；唯一可写入 grant 的路径形态 |
| `phys:<绝对路径>` | 求值键；只在求值期展开，永不入 grant |
| `credential:*` / `credential:<uuid>` | 管理面宽口径 / 使用面具体对象 |
| `skill:*` / `skill:<uuid>` | 技能目录 / 具体技能 |
| `mcp:*` / `mcp:<serverId>` | 通道闸，不是被作用对象 |
| `agent-unit:<path>` | spawn 的目标是否在调用方单元子树内 |

未登记前缀出现在 grant 资源里必须 fail-closed。

### 5.3 fs 与 phys

`fs:` 可审计、跨机器稳定；`phys:` 会随部署漂移，因此永不写入 grant。
提交 `phys:` grant 必须 400；同一个 `fs:` 在不同 host root 下展开后仍命中同一条授权。

### 5.4 凭证与组织树

`credential:*` 只用于管理面。使用凭证的判定请求必须带具体 uuid；
`credential:*` 或裸 `*` 在 `credential_use` 上直接拒绝。

组织树留在 conditions：它回答「能看见哪些单元」，不回答「能对哪个对象做哪个动作」。
`org:` 不注册为资源命名空间。

### 5.5 mcp 通道闸

外部 MCP server 作为通道资源进入判据。两条硬约束：

1. 只追加、不替换：`mcp:` 与对象资源同时求值。
2. `*` 不覆盖 `mcp:`：通道闸必须显式授予。

CP 自有网关 id 没有 catalog 行，天然不追加；内置工具不受通道闸影响。

### 5.6 新增资源类别

1. 注册表加一行：namespace + matcher + canonicalizer。
2. 提取器加一个 key。
3. 校验器接受该前缀。
4. 单测或 golden 加用例。
5. 文档登记资源族。

不改表、不改求值器、不做迁移。真正的成本在定 canonical 形态。

## 6. 与成熟模型对比

| 族 | 判据形态 | 组合语义 | 资源标识 | 缺省 |
|---|---|---|---|---|
| AWS IAM | Allow/Deny on Action × Resource | 并集 + 边界收窄 | ARN | Deny |
| Kubernetes RBAC | verbs × resources | 并集，只加不减 | 类型 + 名称 | Deny |
| Zanzibar 关系族 | 关系元组 + userset | 图求值 | relation + object | Deny |
| Cedar / AVP | permit/forbid + 属性 | forbid 覆盖 | 实体属性 | Deny |
| OPA / Rego | 任意决策函数 | 由作者自定 | 任意 | 由策略定 |
| Casbin | matcher + policy 行 | 并集 | 由 model 定 | 由 model 定 |
| 本模型 | 原子 × 资源前缀 | 并集 + 写入期 ceiling + 缺省拒 | fs/credential/skill/mcp | Deny |

与 AWS IAM 最接近：两轴、缺省拒、边界式上限；最大差异是没有显式 Deny。
与 Zanzibar 最远：没有关系图与 userset 重写；需要图推理时只能用显式 grant 行铺。

## 7. 为什么不用现成件

| 现成件 | 为什么不用 |
|---|---|
| AVP | 判定走网络，绑账号与配额；本仓要求单机离线优先 |
| Cedar 嵌入 | 语义是 permit/forbid，没有逐级 ceiling；翻译成 forbid 会膨胀 |
| OPA / Rego | 要 sidecar 或独立服务，判定与业务数据跨进程，双写一致性成本高 |
| Casbin | 没有资源前缀树与 ceiling；等价于角色并集 |
| OpenFGA / SpiceDB | 关系模型不表达路径前缀；引入新服务与新库 |

反事实：纯角色模型里，「某 agent 只对子树有 write」要么把路径提升成权限类型，
要么按工作区 × 目录 × 动作 × 档位造角色。本模型压成一个二元组，撤销是删或改一行 grant。

## 8. 自研代价与优势

代价：

- explain 面与工具链要自己建；
- 新增资源类别要维护 canonicalizer 与测试；
- 没有现成的形式化分析器；
- 原子数量增长会带来目录维护成本。

优势：

- 判据与业务数据同库同事务；
- 资源前缀是原生能力，不需造角色；
- 撤销粒度是单条 grant；
- 主体链逐级 cap 可直接表达委派上限。

## 9. 换型阈值

满足以下任一条时，应重新评估是否换族：

- 需要授权关系图推理，且显式 grant 行铺不动；
- 需要可形式化证明的策略，且自研测试无法覆盖；
- 多租户外部策略管理成为主需求；
- 资源类别超过现有注册表能清晰表达的规模；
- explain 与审计要求超出当前可解释面。

三件机制：写入期 ceiling、资源前缀 matcher、主体链逐级持有。三者缺一，模型即退化。

## 10. explain 面

explain 输出一条判据的两副面孔：给机器读的结构化 verdict，与给人读的原因链。

- 能力原子不在 explain 面。
- 暴露边界只给当前主体可见的资源与原子。
- 读法：先看两轴是否命中，再看主体链哪一级缺失，最后看 grant scope 是否允许候选。

## 11. 会话级临时能力令牌

临时令牌是会话级、短期的能力封装，不替代 grant 行。
它只缩小候选集，不扩大授权；过期或撤销后必须 fail-closed。

## 12. 读者地图

| 想了解 | 读 |
|---|---|
| CP 如何查表 | DEV-014 §5.3 |
| 授权词汇正名 | DEV-032、DEV-038 |
| 主体编排 | DEV-039 |
| Agent 身份链 | DEV-040 |
