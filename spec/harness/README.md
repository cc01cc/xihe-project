# Harness 外部历史契约索引

> 契约状态：`proposed`
> 实现状态：`partial`
> Profile：`files/harness`
> Owner：CP files / harness history owner
> 消费者：CP harness importer、历史浏览 UI、Agent 历史检索工具面
> 来源：task-1884 至 task-1887
> 更新：2026-12-04

本目录只做入口与命名索引；规范条款归 `spec/files/harness-history-import.md`，
HTTP delta 归 `spec/harness-history-delta.md`。本文件不复制第二份正文。

## 文档地图

| 文档 | 职责 |
| --- | --- |
| `../files/harness-history-import.md` | 三层模型、版本轴、投影域、raw replay、导入协议 |
| `../harness-history-delta.md` | 已实现最小 HTTP delta 与待实现版本化字段 |

## 域命名

```text
harness_<harnessKind>_<formatMajor>_<object>
```

| 示例 | 含义 |
| --- | --- |
| `harness_dsh_v4_sessions` | DSH `session.v4` 会话头 |
| `harness_dsh_v4_session_edges` | DSH v4 会话树边 |
| `harness_dsh_v4_tasks` | DSH v4 团队任务板投影 |
| `harness_dsh_v4_todos` | DSH v4 agent 私有 TODO 投影 |

破坏性格式升级 MUST 新建 `<formatMajor+1>` 域；旧域只读保留，不原地改写。

## 四个版本轴

| 轴 | 示例 | 归谁 |
| --- | --- | --- |
| `harness_kind` | `dsh` | 来源产品 |
| `format_family` + `format_version` | `dsh.session` + `v4` | 源存储格式 |
| `adapter_version` | `dsh-adapter/3` | XH parser |
| `normalized_schema_version` | `harness-dsh-v4/1` | XH 投影 schema |

未知主版本 MUST fail closed：`HARNESS_FORMAT_UNSUPPORTED`，零投影写入。

## 三层边界

| 层 | 保存什么 | 是否事实源 |
| --- | --- | --- |
| XH 接入层 | source、import、cursor、错误、权限、审计、检索入口 | 是 |
| 版本化投影域 | sessions、events、edges、tasks、todos、subagents、attachments | 可重建 |
| Raw snapshot/replay | 原始会话压缩副本或引用、版本戳、offset | 原始事实源 |

接入层已落表（V255）：

| 表 | 职责 |
| --- | --- |
| `harness_sources` | 源身份 + 检测到的 family/version/adapter/confidence |
| `harness_imports` | 一次导入任务的预算、计数、状态与版本快照 |
| `harness_import_items` | 会话级 detection、outcome、completeness、错误码 |

`HarnessFormatRegistry` 从 adapter 自声明的支持矩阵构建；DSH 以 session
header `version` 为唯一判定键。未知主版本 fail closed：只写 source 检测与
import item，不写 `harness_sessions`/`harness_events`；低置信度只写
`metadata_only`。V255 的两张 ingress 表同样 ENABLE/FORCE RLS。

外部历史 MUST NOT 写入 XH 原生 `sessions`、`messages`、`chat_runs`、
`workspace_tasks`、`team_tasks`，也 MUST NOT 默认进入 Agent 上下文。

## DSH v4 实测定准

- 版本：739/739 个会话 header `version=4`；root 138，child 601。
- 树：601/601 `parentSession` 可解析；`delegationDepth=parent+1`；
  depth 0/1/2 分别为 138/593/8。
- 身份：`header.id`；父子：`header.parentSession`；物理目录不表达树。
- 审批：`approval/asked` + `approval/decided`；没有 request/response/decision。
- 任务板：`team/task` v2，按 `(teamId, task.id)` 只接受更高 revision；
  `deleted` 保留 tombstone。
- TODO：`todo/write` 是全量快照，按 `seq` 取 latest，不与任务板合并。
- 变更：`workspace/changes` 只有 `turn`，不是 diff；diff 从
  `tool/ptc-dispatch` 的 `meta.diffs/files/paths` 提取。

## 相关卡

| 卡 | 范围 |
| --- | --- |
| `task-1819` | 最小 importer 与五表切片，部分交付 |
| `task-1839` | 六个优先 adapter 的最小只读读取，部分交付 |
| `task-1884` | 版本化投影域与 adapter/format registry |
| `task-1885` | DSH `session.v4` 完整域 |
| `task-1886` | raw snapshot 与 replay |
| `task-1887` | 版本化外部历史只读验收 |
| `task-1840` | 历史浏览 UI 与 Agent search/read 工具面 |
| `task-1841` | 其余 adapter、OCR/语义检索与显式分享 |
