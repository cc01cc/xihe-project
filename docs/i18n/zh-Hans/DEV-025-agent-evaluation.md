---
title: DEV-025 - Agent 评测套件与 LLM 测试确定性
category: dev-guide
sidebar_order: 25
lang: zh-Hans
sidebar_group: "开发指南"
created: 2026-10-22
updated: 2026-11-30
doc_type: standard
---

# DEV-025: Agent 评测套件与 LLM 测试确定性

> 定位：评测 dataset / report / gate 三份契约，以及 LLM 测试的确定性分层。
> 单元 Mock 见 DEV-022；集成见 DEV-021。

## 1. 归属与版本

评测套件全部在 `packages/agent/src/xihe_agent/evaluation/`。v2 是当前契约；v1 冻结只读，只用于历史报告复现。

这样处理的原因是评测结果必须可复算。旧数据集和旧报告如果被重写，历史结论就无法再解释，因此版本冻结比“统一成最新格式”更重要。

## 2. 命令

```powershell
mise run eval
mise run eval -- --dataset <path>
mise run eval:gate -- --report <path>
```

评测产生 token 费用；只在隔离环境跑，不并入提交门。

## 3. dataset 契约

dataset 是纯数据，不含可执行代码。它回答“输入什么、期望什么、如何筛选”，不负责怎么跑。

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | 是 | 稳定用例 id |
| `input` | 是 | 用户输入 |
| `expect` | 是 | 期望断言 |
| `tags` | 否 | 分层与筛选 |
| `timeout` | 否 | 单例超时 |
| `metadata` | 否 | 不计分附加信息 |

加载失败必须显式失败，不能悄悄跳过坏用例，否则通过率会变成假的。

## 4. report 契约

report 是某一轮的完整事实快照，必须能回答“用了哪份数据、哪个模型、结果如何、花了多少”。

| 字段 | 说明 |
|---|---|
| `runId` | 本轮标识 |
| `datasetHash` | 输入指纹 |
| `model` / `provider` | 实际调用 |
| `items[]` | 逐例结果 |
| `summary` | 通过/失败/跳过计数 |
| `usage` | token 与成本 |

报告必须可复算：同 dataset、同模型、同参数应得到相同判定集。LLM 输出的文本可以不同，但不能改变通过布尔。

## 5. gate 契约

gate 只读 report，不在评测过程中做副作用。它把“这轮结果是否可接受”与“这轮怎么跑”分开，避免门本身改变被测行为。

| 规则 | 判据 |
|---|---|
| 通过率 | 不低于基线 |
| 必需项 | invariant 全过 |
| 回归 | 相对基线不得下降 |
| 超时 | 单例与整轮都有上限 |

## 6. LLM 测试确定性

LLM 输出天然有波动，因此测试要按“必须稳定的不变量”和“允许分布的统计行为”分层。把两者混在一起，最常见的结果就是 flaky 门。

| 层 | 做法 |
|---|---|
| invariant | 必须全过；不依赖模型措辞 |
| behavior | N 次统计；看分布不看单次 |
| snapshot | 只用于稳定结构，不比对全文 |
| live | 真实模型；专项，不进默认验收 |

## 7. 命名

dataset 文件按主题命名，不以日期命名。用例 id 稳定且不复用；report 按轮次落盘，不覆盖历史；gate 规则名表达判据，不表达实现。

## 8. 版本迁移

v1 到 v2 的迁移按四步：保留 v1 只读；新 dataset 用 v2；报告同时记契约版本；旧报告不重写。

## 9. 参考

- `packages/agent/AGENTS.md`
- `spec/agent/`
- 评测证据落 `evidence/`
