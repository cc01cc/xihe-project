---
title: DEV-030 - 文档规范、术语与契约地图
category: dev-guide
sidebar_order: 30
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-09-20
updated: 2026-12-13
doc_type: standard
description: 公开文档的位置、frontmatter、编号与写作规则，压缩版术语表，四类契约权威指针。
---

# DEV-030: 文档规范、术语与契约地图

> 定位：写公开文档、定术语、改跨模块契约前先查本册；只给规则与指针。
> 样式细则看工作区 `AGENTS.md` 与 `doc-design`；契约正文看 `spec/`。

## 1. 文档位置与 frontmatter

公开文档扁平放在 `docs/i18n/{lang}/` 根，无子目录：

| 位置 | 内容 | lang |
|---|---|---|
| `docs/i18n/{lang}/*.md` | DEV / USER 根文档 | zh-Hans / en |
| `docs/i18n/{lang}/packages/*/README.md` | 包读者入口 | 同上 |

不进站、不加 frontmatter：`AGENTS.md`、`.github/`、`.kilo/`、`spec/`、仓根 `README*.md`、`CHANGELOG.md`。
`spec/` 是 Agent/GitHub-only 的项目级契约目录，入口 `spec/README.md`，写作规则 `spec/writing-guide.md`。

入口用实体文件：GitHub 不解析软链，`core.symlinks=false` 时软链退化成路径字符串。
`README*.md` 不参与站点扫描；包 README 由 `docs/i18n/{lang}/packages/*/README.md` 拷贝，改一处必须同批改另一处。

### 1.1. frontmatter schema

```yaml
---
title: "标题"              # 必填
category: dev-guide         # 必填
lang: zh-Hans               # 必填，BCP 47
sidebar_order: 1            # 可选，同组排序
tags: [docs]                # 可选
description: "摘要"         # 可选
sidebar_group: "开发指南"   # 可选
status: active              # 可选：active/deprecated/draft
created: 2026-01-01         # 可选，日期
updated: 2026-01-01         # 可选，日期
doc_type: standard          # 可选
family: DEV-NNN             # 可选，拆分后指回原册
---
```

`lang` 用书写系统而非地区：`zh-Hans`（默认）、`en`。
`category` 只有 `user-guide`（USER）与 `dev-guide`（DEV）进站，其他值被扫描跳过。

### 1.2. 进站与跳过

站点自动跳过 `**/INDEX.md`、无 frontmatter 与 `category` 不在白名单的文件。
`skip_doc_render: true` 只是单文件覆盖开关，INDEX.md 已用；INDEX 只做导航，不受 frontmatter 约束。

### 1.3. doc_type 写作骨架

| 值 | 用途 | 最小骨架 |
|---|---|---|
| `architecture` | 模块或系统架构 | 定位/非目标 → 边界 → 数据流 → 契约 → 指针 |
| `standard` | 规则与判据 | 适用范围 → 规则 → 例外与执行器 → 验证 → 指针 |
| `runbook` | 可执行路径 | 前置 → 步骤 → 成功判据 → 故障处理 → 入口 |
| `reference` | 速查与目录 | 索引 → 查找表 → 生成来源 → 新鲜度检查 |

`doc_type` 只是骨架声明，有消费方之前不得扩为准入条件；分类靠 frontmatter，路径保持扁平。

## 2. 编号、命名与生命周期

| 前缀 | 范围 |
|---|---|
| `DEV-NNN` | 开发指南，稳定身份，不表达主题块 |
| `USER-NNN` | 用户手册 |
| `ADR-NNN-title` | 独立 ADR 体系 |

文件名 `[PREFIX-]NNN-name.md`。

- 编号只增不改：退役不复用，不重排旧号，不改已发布链接。
- 新增走当前空号；拆分子册加 `family: DEV-NNN` 指回原册。
- 废止直接删两侧同名文件，不写 supersede 指针，不复述废止过程。
- 新增前先检索：命中 ≥1 扩充既有文件，命中 0 才新建，并同批补 INDEX。
- INDEX 只有一份，分类视图由 frontmatter 派生；`sidebar_order` 与编号同序，只决定导航位置，主题由 `sidebar_group` 与 INDEX 表达。
- 改模块代码时收尾同步归属 DEV；模块与 DEV 对应以 INDEX 与各模块 `AGENTS.md` 为准。

语言节奏按 `docs/AGENTS.md` 三阶段：MVP 前只写 `zh-Hans`，en 允许缺失与陈旧；定稿集中翻译，翻译与校对同卡；之后改一侧必须同批改另一侧。

## 3. 写作与渲染规则

- 单行 ≤200 显示列（CJK 记 2，代码块除外）；一条一行一义，并列超过 3 项拆行。
- 逻辑段落合并软换行后 >400 列 WARN、>600 列 ERROR；形态自查在工作区根跑 `mise run check:docs-gates`。
- 表格单元格只放短语：不放整句、代码块、多级列表；API 写 `METHOD 路径` 加 JSON 代码框。
- 标题不跳级，H1 只有标题；H2 下 H3 ≤8，超出拆文件；单文件 ≤32 KiB 或 400 行必须拆册。
- 有序列表只用于先后、按序引用与优先级；其余用 `-`；连续块超过 15 条必须拆。
- 粗体只用于禁用与必读；全 ASCII、禁 emoji；命令、路径、标识符一律行内代码。
- 中文为主；代码符号、route、event、字段名、状态值、协议关键字保留英文；术语首次中英对照。
- 不写宿主绝对路径，不引内部治理目录；实测读数进卡面，不进正文；重复内容留摘要并指向主篇。

### 3.1. 图表

- 默认 Mermaid（结构、分层、流程、时序、状态机、矩阵）；只有画不了的空间排布才用内联 SVG。
- SVG 坐标由脚本生成、提交前校验端点与包围盒；用裸内联 HTML 不包 `svg` 围栏，`viewBox` 定比例、`width="100%"`、`role="img"` 加 `<title>`。
- SVG ≤1 MiB，禁 `foreignObject`/`iframe`/`object`/`embed`、外链与 `@import`。
- 图片只接受 `docs/i18n/**` 内相对路径；越界引用硬失败，不得退化为线上静默 404；图内文字取归属文档正名表。

## 4. 术语表（易误用词）

总则：一词一正名；同形异义必须分义；同义归一名；产品词优先于实现词，实现词只用于契约与源码锚点。

### 4.1. 分义

| 原词 | 语境 | 正名与禁用 |
|---|---|---|
| session | 对话容器 | Session，与「对话消息」区分时禁写「会话」 |
| run | 一次执行 | ChatRun，禁「任务」「job」 |
| job | 后台任务 | Workspace Job，禁「任务」「run」 |
| scope | 授权分区 | `grant scope`，禁裸用 scope |
| scope | 可见范围 | `visibility scope`，禁裸用 scope |
| workspace | 工作区 | Workspace，禁「项目」「空间」 |
| workbench | 工作台 | Workbench，禁「工作区」 |
| pane / panel / container | 内容列 / 页签 / 两栏之一 | Pane / Panel / Container |
| principal | 含 agent 的主体 | principal，禁「用户」 |
| agent | 智能体 | Agent，禁「机器人」「助手」 |
| provider | 模型提供方 | Provider，产品文案用「提供商」 |

### 4.2. 多词一义（别名只作理解）

| 别名 | 正名 |
|---|---|
| 会话页、聊天页、承载页 | 会话页面 |
| 左栏、侧边栏、sidebar | 导航面板 |
| 右栏、侧栏、dock | 右栏容器 |
| 全局条、rail 栏 | 全局导航 |
| 工作区 tab、二级导航带 | 工作区导航 |
| 设置菜单、设置侧栏 | 设置导航 |

### 4.3. 授权与记录类

- 交集授权禁写 `RBAC`、「基于角色的权限系统」与裸「作用域」；`grant scope` 与 `visibility scope` 必须写全。
- 账本 / 台账 → 记录 / 清单：运行记录、步骤列表、任务记录、预算池、操作记录、时间记录；新结构不得再叫 `ledger`。

### 4.4. UI 禁用（P0）

| 禁用 | 正名 |
|---|---|
| 切片（检查点语境） | 检查点；`slice`/`sliceRef`/DTO 保留 |
| 代决 / 代读 | 代表用户决策 / 代表用户读取 |
| 收口 | 关闭 / 归档 / 标记，带对象与终态 |
| 孤儿 | 已失联；资源场景写「无归属资源」 |
| 记账 | 计费用量 / 计量 |
| 口径 | 计量方式 / 说明 |
| 钳制 | 限制 / 上限 |
| 原始枚举（`to`、`PRIMARY`） | 本地化显示名，见 §4.5 |

P1/P2 收敛：链路→路径、读面/写面→读取/写入接口、兜底→默认回退、守卫→内置成员；不新增 抓手、颗粒度、拉齐、赋能。

### 4.5. 枚举与保留词

- 原始枚举只渲染展示名：`to` 收件人（TO）、`cc` 抄送（CC）、`PRIMARY` 主智能体、`MEMBER` 成员、`GUARD` 系统内置成员；新增枚举同批补中英映射与测试。
- `run`、`session`、`checkpoint`、`approval`、`steer`、`lane`、`sink`、`dispatch`、DTO 与表名只改展示名；主界面写「临时访问凭据（租约）」；工位、钉靶不上屏。
- 文档慎用：闭环、落地、沉淀、打通、复盘、切面、破窗 不新引入。

## 5. spec 四类契约地图

`spec/` 是 XH 项目级稳定契约的唯一权威：入口 `spec/README.md`，写作 `spec/writing-guide.md`；契约状态与实现状态两条轴分开，不得互替。
本册只指路，冲突以权威为准。

| 契约类 | 唯一权威 | 辅助入口 |
|---|---|---|
| HTTP 路由与 schema | `spec/protocol/http/openapi.yaml` | `spec/protocol/http/src/`、`docs/api/inventory.md` |
| 事件流 SSE / AgentEvent | `spec/protocol/event-stream.md` | OpenAPI 与代码类型 |
| MCP 工具面 | `tools/list` 握手 | `docs/api/mcp-tools.md`、`mcp-protocol-matrix.md` |
| 持久化 | Flyway `V*.sql` | `spec/persistence/README.md`、`persistence-manifest.json` |

- HTTP / 事件：bundle 由 `src/` 生成、禁止手改 `openapi.yaml`；字段级判定回 OpenAPI 与代码类型，inventory 不是 schema 正文；`event-stream.md` 管生命周期、ownership 与通道。
- MCP / 持久化：运行时权威是 `tools/list`，不用静态快照判断工具；JSON-RPC 遵当前 MCP 版本，自有 JSON 用 camelCase；manifest 由 `generate-manifest.mjs` 派生、`verify.mjs` 校验，禁止手写。

变更顺序：改 `spec/protocol/http/src/` 或 Flyway → bundle → 代码与消费者 → 门；反转顺序即先上车后补票。

验证入口：

- `check:openapi` 管结构 lint、bundle 对账与 SSE 同步；`RouteContractParityTest` 对 live 路由与契约，两侧 `unexpected` 必须为 0。
- `check:migrations` 管迁移编号与不可变；聚合入口 `mise run validate`，门清单与档位以 `xhkit gate list --json` 现查。

原生 `/v3/api-docs`、`/openapi.json` 只用于调试，不是 SSOT；破坏性变更同批更新消费者，不留 deprecated 别名。
