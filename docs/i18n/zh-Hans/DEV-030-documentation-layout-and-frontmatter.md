---
title: DEV-030 - 文档布局与 Frontmatter 要求
category: dev-guide
sidebar_order: 30
lang: zh-Hans
sidebar_group: "开发指南"
---

# DEV-030: 文档布局与 Frontmatter 要求

## 1. 文档位置概览

所有公开文档集中在 `docs/i18n/{lang}/` 下，**仓库与包 README 例外**（见本文 §1.1）。

| 位置 | 文件类型 | lang 值 |
| ---- | -------------------------------- | -------------- |
| `docs/i18n/{lang}/*.md` | DEV-NNN, USER-NNN（根文档） | zh-Hans / en |

项目根 `spec/` 是 Agent/GitHub-only 的 XH 项目级契约目录，不属于公开文档站，不使用本文 frontmatter 或 sidebar 规则。其唯一入口是 `spec/README.md`，写作规则是 `spec/writing-guide.md`；本 DEV 文档和 INDEX.md 只提供导航。

**非公开目录**（不纳入 frontmatter 标准化）：

| 目录 | 原因 |
| ------------------------- | ------------------------------------------------ |
| `plans/` | 计划文档，有自身 PLAN metadata 规范 |
| `SPRINTS/` | Sprint 文档 |
| `.github/`、`.kilo/` | Agent 配置 |
| `AGENTS.md` | AI Agent 指引 |
| `spec/` | Agent/GitHub-only 项目级 SPEC，不进入文档站 |
| `README.md`、`README.zh-Hans.md`（仓库根） | GitHub 仓库入口，不使用 frontmatter 或 sidebar |
| `CHANGELOG.md` | 变更日志，有自身格式 |
| `.changeset/` | Changeset 文件 |

### 1.1. 仓库 README 的位置

两个仓库根入口都是**实体文件**，都不是 symlink：

| 文件 | 语言 | 读者 |
| --- | --- | --- |
| `README.md` | 英文 | GitHub 默认入口 |
| `README.zh-Hans.md` | 中文 | 中文开发者入口 |

不使用 symlink 的原因：GitHub 网页端不解析软链，只显示路径字符串；
两个入口都含大量相对仓根的链接，软链会引入「文件所在目录 / 仓根」双基准。

文档站首页**不复用 README**：站点首页由独立概览页承接，
两个 README 都不扫描进站、不加 frontmatter、不参与 `check:dev-i18n-drift` 的篇目配对。

包级 README 同样是实体文件：`packages/*/README.md`（中文）与 `packages/*/README.en.md`（英文）
都由 `docs/i18n/{lang}/packages/*/README.md` **一次性拷贝**而来，不带 frontmatter。

包 README 不再使用软链：GitHub 网页端不解析软链，clone 到 `core.symlinks=false` 的机器上还会
退化成内容是路径字符串的普通文件。实体化后两类读者都能直接看到正文，代价是改文案要改两处——
`packages/*/README.md` 是包内读者入口，`docs/i18n/{lang}/packages/*/README.md` 是文档站页面，
改任一处必须同批改另一处。

## 2. 统一 Frontmatter Schema

所有公开文档必须使用以下统一的 frontmatter schema：

```yaml
---
title: "文档标题"              # text, 必填。文档显示标题
category: dev-guide              # text, 必填。枚举值见下方
sidebar_order: 1                  # number, 可选。同 category 内排序（同值冲突，INDEX 除外）
lang: zh-Hans                     # text, 必填。BCP 47 语言标签
tags:                             # list, 可选。标签列表
    - mcp
    - routing
description:                      # text, 可选。文档摘要
sidebar_group:                    # text, 可选。侧边栏分组
status: active                    # text, 可选。active | deprecated | draft
created: 2026-05-28               # date, 可选。ISO 8601，创建日期
updated: 2026-06-03               # date, 可选。ISO 8601，最后更新日期
---
```

### 2.1. category 枚举值

| 值 | 适用范围 | LYJ sidebar 分区 |
| ----- | -------------------------------- | ---------------- |
| `user-guide` | USER-* 用户指南 | 用户手册 |
| `dev-guide` | DEV-* 开发者文档 | 开发手册 |

> `config`、`api`、`adr` 等 category 在 LYJ 中暂未渲染。如需新增分区，需同步更新 `LingYiJu/packages/project/generate-config.ts` 的 `catOrder`。
>
> > 待复核（PLAN-239）：LYJ 已冻结迁移 EW，渲染管线未知；本节保留，待确认新渲染路径后更新。

### 2.2. lang 字段

BCP 47 语言标签，使用 script-based 而非 region-based：

| 标签 | 含义 | 适用场景 |
| ---- | -------------------- | ------------------ |
| `zh-Hans` | 简体中文（书写系统） | 默认语言，地域中立 |
| `en` | 英语 | 英文翻译 |

### 2.3. 被 LYJ 站点跳过渲染的文档

以下文件会被 LYJ 自动排除，不需要特殊标记：

| 排除规则 | 效果 | 依据 |
| -------- | ---- | ---- |
| `**/INDEX.md` | 所有 INDEX.md 不生成页面 | LYJ `DocSource.excludePatterns` |
| 无 frontmatter | 跳过渲染 | `scan()` 检测 |
| category 不在 `catOrder` 中 | 跳过渲染 | `scan()` 检测 |

`skip_doc_render` 字段作为每文件覆盖开关仍然有效，但正常情况下不需要设置。

### 2.4. 各位置字段要求

| 位置 | 必填字段 | 可选字段 |
| ------------------------------------------- | ---------------------- | ----------------------------------------------------- |
| `docs/i18n/{lang}/*.md` (根文档) | title, category, lang | sidebar_order, tags, status, created, updated |

> INDEX.md 由 LYJ 端排除，无需 frontmatter 约束。

### 2.5. sidebar_order 分配策略

编号按主题分块，sidebar_order 与编号同序：

| 块 | 范围 | 内容 |
|----|------|------|
| 00x 基础 | DEV-001~004 | 系统架构、开发者指南、配置管理、日志 |
| 01x 模块 | DEV-010~019 | UI（010 架构/011 清单/012 参考）、Agent（013）、CP（014）、Runtime（015）、MCP（016）、Session（017）、Known Issues（018）、数据库设计（019） |
| 02x 测试 | DEV-020~023 | E2E、集成、单元、Mock |
| 03x 规范 | DEV-030 | 本文档 |

块内留空位可扩展（如 005-009、024-029）；新文档按主题落块，不得复用已退役编号含义。

## 3. 文档编号约定

| 前缀 | 范围 | 说明 |
| ---- | ---- | ---- |
| DEV-NNN | 开发指南 | 架构、开发环境、日志、UI 规范等 |
| USER-NNN | 用户手册 | 操作指南、快速入门 |

`adr/` 目录下的 ADR 文档使用独立编号体系（`ADR-NNN-title.md`）。

## 4. 新增文档检查清单

新增公开文档时，请确保：

1. [ ] 文件位于 `docs/i18n/{lang}/` 根（扁平存放，无子目录）
2. [ ] 包含统一 frontmatter：`title`、`category`、`lang` 必填
3. [ ] `sidebar_order` 不与该 category 内现有文档冲突
4. [ ] 仅 GitHub 展示的文档省略 frontmatter，无需 doc site 渲染
5. [ ] 想被 doc site 渲染的文件必须有 frontmatter 且 `category` 在允许值中
6. [ ] `lang` 值必须与所在目录的语言一致
7. [ ] 文件命名符合 `[PREFIX-]NNN-name.md` 格式（如 `DEV-001-system-architecture.md`）

INDEX.md 等纯导航文件不需要特殊设置——LYJ 端自动排除。

## 5. 参考

- CMTX 仓同名文档布局规范 — 原始规范（含完整调研背景）
- `LingYiJu/packages/project/generate-config.ts` — LYJ 端扫描和排除逻辑（待复核，见 §2.1 注）

## 6. 风格体系（PLAN-241 可读性基线）

三原则：① **倒金字塔**：H1 下导读（读者 + 内容 + 前置阅读），先结论后细节；② **表格优先**：对比/矩阵/清单用表不用段；③ **渐进披露**：正文留结论与常用路径，考据/历史/全量清单进附录。

- 标题：H1 唯一，H2/H3 编号，禁 H4+（超层拆表或进附录）。
- 图：默认 Mermaid——流程/时序/状态、结构/分层/区域命名/对照矩阵，只要能落成「节点 + 边」就用 Mermaid（含 subgraph 承载细节）；仅 Mermaid 表达不了的空间排布才用脚本生成并校验过的内联 SVG。目录树/层级一览保持 ASCII（Mermaid 无更优类型）；转换图必须与原文信息一一对齐（PLAN-241 Decision 7 教训：压缩式转换丢信息）；每图注代码锚点。ASCII 流程图不再新增。
- 重复内容：各留摘要 + 指主篇（传输主篇 DEV-010，附件领域主篇 DEV-017），保证单篇自包含。
- 符号：保留 ✅/⚠️/❌/→ 扫描标记（项目例外，见下）；中英文术语首次对照，后续用中文。

> 项目例外声明：workspace DOC-002 要求全 ASCII、无 emoji。本系列因扫描可读性与存量一致，保留 ✅/⚠️/❌/→ 四个标记，其余仍遵守 DOC-002（无其他 emoji/装饰字符）。

### 6.1 示意图选用（2026-11-22 修订）

§6 的「图」一条在此落成可执行口径：**默认 Mermaid**——结构、分层、区域命名、对照矩阵只要能画成「节点 + 边」就用 Mermaid；**只有 Mermaid 表达不了的空间排布**（自由几何、非图结构布局）才用内联 SVG。

| 内容形态 | 首选 | 说明 |
| --- | --- | --- |
| 结构、分层、区域命名、对照矩阵 | Mermaid（`flowchart` / `subgraph`） | 能落到节点与边就用它；图内细节交给 subgraph，渲染管线原生支持 |
| 流程、时序、状态机 | Mermaid | 存量 15 篇 28 块不动 |
| Mermaid 表达不了的空间排布 | 内联 SVG（裸 HTML，脚本生成） | 仅限自由几何/非图布局，且须过下面三条硬约束 |
| 目录树、层级一览 | ASCII | Mermaid 无更优类型（§6 原口径） |

**SVG 例外三条硬约束**（只在上表「Mermaid 表达不了的空间排布」成立时适用）：

1. **脚本生成**：坐标由脚本产出，禁止手写 `path` / `rect` 坐标——手写容易留悬空线段、偏心布局、线头插进盒子（DEV-001 旧图即实例）。
2. **几何校验**：提交前校验连线端点与节点包围盒——无悬空起止点、无穿模、无重叠，并保留校验脚本与读数作证据。
3. **双语同批**：zh / en 同批（图内文字各自本地化），否则 `check:dev-i18n-drift` 的小节标题对拍会多出命中。

**图片来源**：默认仍是 Mermaid；需要位图时走相对路径（`![](./assets/x.png)`），由 EW 文档站导入器在导入时发布——「本地相对路径 + 导入时发布」是用户 2026-11-22 的裁定，因此不再要求把图内联进 `.md`。图内文字仍只取归属文档的正名表（如 DEV-010 §10.1.1），双语同批。

**资源边界（2026-11-22）**：Project 文档只接受 `docs/i18n/**` 内的相对图片；引用该目录之外的资源（例如仓库根 `assets/`）时，EW 导入必须硬失败，并在错误中给出**文档路径 + 引用行 + 迁移提示**，不得退化成线上静默 404。迁移方式是把资源移入 `docs/i18n/{lang}/` 下的就近目录，再以相对路径引用。导入器对 SVG 另有硬限制：单文件 ≤1 MiB，禁 `foreignObject` / `iframe` / `object` / `embed`，禁外链、`@import` 与远程 `url()`。

**最终产物形态**（由脚本产出，勿手改坐标；`viewBox` 定比例、`width="100%"` 不超正文宽、`role="img"` + `<title>` 供无障碍）：

```html
<svg viewBox="0 0 660 300" width="100%" role="img">
  <title>示意图标题</title>
  <rect x="12" y="12" width="200" height="48" rx="6" fill="#f9fafb" stroke="#9ca3af"/>
  <text x="112" y="41" font-size="12" fill="#374151" text-anchor="middle">正名</text>
  <path d="M212 36 L260 36" stroke="#9ca3af"/>
</svg>
```

> 不要包成 `svg` 围栏：代码围栏语言白名单（`packages/libs/utils/src/code-fence.ts:12`）没有 `svg`，会被按纯文本高亮成代码块并原样打印；必须是裸内联 HTML。

## 7. 文档归属制（PLAN-239 防漂移门禁）

每篇文档指定归属模块；修改该模块代码的 PLAN 收尾必须同步其归属文档（见 A03-xihe/AGENTS.md 收尾检查清单）：

| 模块 | 归属文档 |
|------|---------|
| 全局架构/协议 | DEV-001 |
| 环境/运行/调试 | DEV-002 |
| 配置 | DEV-003 |
| 日志 | DEV-004 |
| UI | DEV-010/011/012 |
| Agent | DEV-013 |
| CP | DEV-014 |
| Runtime | DEV-015 |
| MCP | DEV-016 |
| Session | DEV-017 |
| DB schema | DEV-019 |
| 测试 | DEV-020/021/022/023 |
| 认证/安全 | DEV-024 |
| 用户可见行为 | USER-001 |

## 附录：术语表（全系列通用，首次出现中英对照）

| 术语 | 英文 | 说明 |
|------|------|------|
| 物化 | materialization | Runtime 按需创建 Sandbox / 加载 Workspace 的过程 |
| 执行规格 | ExecutionSpec | CP 下发的工作区执行描述，Runtime 按 `workspaceId` 定向获取 |
| 存储引用 | storageRef | WorkspaceStorage 的持久化定位 |
| 连接代数 | generation | SSE 会话连接的递增版本号，用于隔离新旧 emitter |
| 轮次 | run / runId | 一次 `POST /api/v1/chat` 触发的单次模型执行 |
| 消息分区 | MessagePart | 流式消息的内容单元（text/reasoning/citation/artifact） |
| 工具命名空间 | tool namespace | 冲突时加 `serverId__` 前缀的按需隔离（sticky 落盘永不晋升，见 DEV-016 §4） |
| 服务标识 | serverId | 路由键：STDIO 取用户配置顶层 key，remote 取 `mcp_servers` 表行 |
| 工具代数 | tool generation | 每次 `tools/list` 合并递增，随审计四元组记录，用于历史回放 |
| 免鉴权远端 | no-auth remote | `authMode=no-auth` 的公开 remote server，跳过 CP token broker |
| 沙盒 | Sandbox | Agent 操作的执行实体抽象（`SandboxBackend` 接缝）：docker 后端即 per-workspace 容器，`windows-mxc` / `windows-host` 后端为宿主侧执行面 |
| 桥 | bridge（已退役） | 原容器内 STDIO MCP server ↔ HTTP 的桥接进程，随 PLAN-0347 删除；现为宿主 `exec attach` 长驻会话（见 DEV-016 §5） |
| 画像 | profile（Strict/Coding/Isolated） | docker 后端的容器隔离等级；MXC/host 后端无此维度（MXC 走 policy 路径白名单，host 无进程级隔离） |
