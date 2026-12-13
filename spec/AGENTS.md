# Directory: spec

XH 的跨 PLAN 稳定领域契约层 — 只写目标态，不写实现进度。

## 职责边界

- 本目录是**契约正文的唯一权威**：状态、不变式、边界、失败与降级语义、跨模块通信、消费者映射。
- 不写 PLAN 任务状态、审查记录、原始证据、实现进度或历史沿革。
- 根目录只放治理入口（`README.md`）、撰写指南（`writing-guide.md`）与本文件；领域正文一律在子目录。

## 状态轴

两个轴必须分开写，禁止互相顶替：

| 轴 | 允许值 | 含义 |
| --- | --- | --- |
| 契约状态 | `proposed` / `active` | 规范是否已被接受 |
| 实现状态 | `implemented` / `partial` / `unimplemented` | 代码与运行态完成度 |

- 目录状态 `not-started` 只描述尚未开工的目录，不是契约状态。
- 每篇开头用引用块写契约状态、实现状态、Profile、Owner、消费者与更新日期。
- 目录清单不等于契约已实现；`not-started` 只能描述目录，不得写成契约状态。
- 未冻结的空白契约不得以 `active` 落盘。

## 写作规则

- 章节模板、规范语气与图表规则以 `writing-guide.md` 为准。
- 语气用 MUST / MUST NOT / SHOULD，不用「我们打算」这类过程叙述。
- 废止的文档直接删除，不写 `supersede` 指针，也不复述废止过程。
- 单行不超过 200 列（代码块除外）。
- `README.md` 里出现过的领域清单与状态登记不在本文件复述，避免两处漂移。

## 与其他层的关系

- `docs/i18n/*/DEV-*`：架构解释、实现导航、命令与排错。可以指向本目录，**不得复制出第二份有冲突的正文**。
- `spec/protocol/http/openapi.yaml`：HTTP route 与 schema 的唯一 SSOT；说明与生成物仍在 `docs/`。
- **OpenAPI 治理**：`spec/protocol/http/src/` 为模块化源，`openapi.yaml` 为 bundle；改动顺序 `src/` → `--bundle` → 代码 → 门；
  `RouteContractParityTest` 两侧 `unexpected` 为 0（细则见 `DEV-034 §8–§9`）。
- 内部证据库与决策台账：实测事实与取舍理由，本目录不复制。

## Where to Look

- 治理入口、领域清单与状态登记：`README.md`
- 撰写指南：`writing-guide.md`
- 上层规则：`../AGENTS.md`
