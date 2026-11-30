---
title: DEV-030 - 文档布局、Frontmatter 与写作骨架
category: dev-guide
sidebar_order: 30
lang: zh-Hans
sidebar_group: "开发指南"
updated: 2026-11-30
doc_type: standard
---

# DEV-030: 文档布局、Frontmatter 与写作骨架

> 定位：公开文档的位置、frontmatter、稳定编号与写作骨架。样式细则以根 `AGENTS.md` 与 `doc-design` 为准，本文不复制第二份。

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
doc_type: architecture            # text, 可选。architecture | standard | runbook | reference
family: DEV-014                   # text, 可选。拆分后指向原册稳定身份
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
| `docs/i18n/{lang}/*.md` (根文档) | title, category, lang | sidebar_order, tags, status, created, updated, doc_type, family |

> INDEX.md 由 LYJ 端排除，无需 frontmatter 约束。

### 2.5. 分类与写作骨架

`sidebar_order` 与编号同序，只决定导航位置，不再承担主题分块。主题由 `sidebar_group` 与 INDEX 分组表达。

`doc_type` 是可选的写作骨架声明，只使用以下四值：

| 值 | 用途 | 最小骨架 |
|---|---|---|
| `architecture` | 模块或系统架构 | 定位/非目标 → 边界 → 数据流 → 当前契约 → 指针 |
| `standard` | 规则与判据 | 适用范围 → 规则表 → 例外与执行器 → 验证 → 证据指针 |
| `runbook` | 可执行路径 | 前置 → 步骤 → 成功判据 → 故障处理 → 自动化入口 |
| `reference` | 速查与目录 | 索引 → 查找表 → 生成来源 → 新鲜度检查 |

拆分产生的子册可加 `family: DEV-NNN`，指向原册的稳定身份。
`doc_type` 在没有消费方之前不得扩张为准入条件；分类由 frontmatter 表达，路径继续扁平。

## 3. 文档编号约定

| 前缀 | 范围 | 说明 |
| ---- | ---- | ---- |
| DEV-NNN | 开发指南 | 稳定身份，不表达主题块；退役编号不复用 |
| USER-NNN | 用户手册 | 操作指南、快速入门 |

`adr/` 目录下的 ADR 文档使用独立编号体系（`ADR-NNN-title.md`）。

新增或拆分文档使用当前空号；不重排旧号，不改已发布链接。
INDEX 只有一份，分类视图由 frontmatter 派生，不另建第二套索引页。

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

## 6. 风格体系

### 6.0 可读性优先于压缩率

文档的目标是让读者一次读通，不是把字节数降到最低。改写时按下面三条顺序判断：

1. 先删历史叙事、一次性读数和重复判据，再考虑压缩措辞。
2. 保留解释因果的句子。不能只留“规则 + 表”，让读者自行猜为什么。
3. 一个主题一篇。不得为了缩短单篇而拆成多册；拆分只在主题确实不同、且拆后每册仍能独立读通时发生。

单篇的合格线是：从开头读到结尾，主线、适用范围、执行入口与边界都能在正文中找到，不需要跳到别的文档补前提。

具体行宽、列表形状、表格单元格、标题层级与图选型以根 `AGENTS.md` 与 `doc` skill 的 `doc-design` 为准。
本文只保留文档站特有约束：每图注代码锚点；重复内容各留摘要并指主篇；术语首次中英对照。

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

**资源边界（2026-11-22）**：Project 文档只接受 `docs/i18n/**` 内的相对图片。
引用该目录之外的资源（例如仓库根 `assets/`）时，EW 导入必须硬失败，并在错误中给出
文档路径、引用行和迁移提示，不得退化成线上静默 404。
迁移方式是把资源移入 `docs/i18n/{lang}/` 下的就近目录，再以相对路径引用。
导入器对 SVG 另有硬限制：单文件 ≤1 MiB，禁 `foreignObject`、`iframe`、`object`、`embed`，
禁外链、`@import` 与远程 `url()`。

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
| 测试 | DEV-020/021/022 |
| 认证/安全 | DEV-024 |
| 用户可见行为 | USER-001 |

## 附录：术语表

术语正名、禁用别名与分义规则统一以 [DEV-032](DEV-032-terminology.md) 为准，本文不再维护第二份词表。
