---
title: DEV-018 - 当前已知问题
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 18
status: active
created: 2026-09-02
updated: 2026-11-30
doc_type: reference
---

# DEV-018: 当前已知问题

> 定位：当前仍未闭环、仍会影响使用的已知问题与技术债。
> 读者：排障与验收人员。
> 不负责：已修复问题、历史回溯与 PLAN 过程；这些留在 `evidence/` 或内部台账。
> 维护规则：只进入仍可复现或未处置的条目；修复后移出本册并留一行归档指针。

## 当前问题索引

| 类别 | 本章节 | 处理方式 |
|---|---|---|
| 模块契约 | OpenAPI 405 漂移、上下文 epoch 残项 | 有复现面，未修复；一项收口后移出 |
| 工作区能力 | checkpoint 自研存储残余、docker 冻结解冻面 | 只保留仍可复现的边界，不把解冻步骤写成已办 |
| 运行与可观测 | Runtime 零日志、工作区资源释放 docker 盲区 | 按 DEV-015、DEV-020 的验收口径复核 |
| 技术债 | 测试基线、构建身份、进程内账本 | 进 backlog 或独立卡，不在本册装作已修 |

已修复与已证伪条目不再在本册保留完整过程；需要回溯时按 PLAN 号查 `plans/archive/` 或内部证据库。

## 1. OpenAPI 与 MCP 入口 405 漂移

- 现状：`docs/api/openapi.yaml` 的 `mcpStream`（GET）与 `mcpDisconnect`（DELETE）声明 `200`/`204`，代码固定返回 405。
- 影响：契约读者据 yaml 实现会得到错误预期；运行时行为本身不受影响。
- 收口：修订 OpenAPI 同批跑 `check:openapi`；不改运行时。
- 证据：PLAN-0537。

## 2. 上下文 epoch 契约与实现不一致

- 现状：`epoch.started`/`epoch.replaced` 与 `session.created` 的 epoch 分支没有生产 producer；只有 L1、env 与 compaction 三个子槽被真实更新。
- 影响：绕过 source refresh 的合成会话、测试夹具与首轮 chat 前快照会读到空 epoch；普通路径被 `context.source_changed` 掩盖。
- 收口：三选一——登记 known issue 不改 spec；修订 spec 声明未实现；另立任务接上 producer。
- 证据：PLAN-0416 `evidence/host-verification-2026-10-13.md`；恢复路径表达不一致已收口，本条只剩 producer 与 payload 键映射。

## 3. checkpoint 自研存储残余

- 现状：`self` 模式的 store 是主路径，git shadow 只是 best-effort 备份；`Opaque`/`Reject` 策略仍走 legacy git capture。
- 影响：git 缺失只降级备份并记 WARN，不阻断 capture；`self.cleanup` 只删 shadow，store slice/sidecar 仍保留，磁盘增长需显式处理。
- 收口：真实机器迁移与 store 清理策略未执行，需独立卡；V3 symlink restore parity 是登记例外。
- 证据：BL-207、PLAN-0653。

## 4. Runtime 可观测性缺口

- 现状：Runtime 无 per-request trace，`map_error` 不打日志，problem `requestId` 自造；CP 侧只能看到一条静态 WARN。
- 影响：文件读取失败与非文件读取 403 在 Runtime 侧零日志，排障只能靠 CP 与浏览器证据。
- 收口：独立可观测性债，不随 403→404 语义修复关闭。
- 证据：PLAN-0427、PLAN-0365。

## 5. 工作区资源释放的 docker 盲区

- 现状：active-Job 门只覆盖 Job engine 管理的 host/MXC 执行；Docker 容器内 job 不在表中。
- 影响：docker 模式下 Runtime 侧无法感知在飞容器 job；CP durable `hasRunningForWorkspace` 仍先拒绝，但两条路径无共享锁，存在 check-then-act 窗口。
- 收口：随 docker 解冻批次补共享锁或显式登记不可用面；`cleanupFailed` 目前恒 false，也是契约预留。
- 证据：PLAN-0391。

## 6. docker 后端冻结范围

- 现状：产品面、测试面与默认值三面一起冻结；`storageMode` 无默认值，显式 `managed_import` 先于落库返回 409。
- 影响：既有 docker 工作区的 materialize、Job、上传与 chat 均 503；读面与执行模式迁移出口保留。
- 收口：解冻按 DEV-031 §7 步骤；不把冻结说成 Runtime 缺陷。
- 证据：PLAN-0618 `evidence/m3-frozen-tests.md`。

## 7. 工具能力与多模态残余

- 现状：`capability.tools` 已是唯一判定源，不支持的 apiType 在 dispatch 前失败；模型级差异仍走 provider 400 兜底。
- 影响：能力数据需人工证据维护，改动 `catalogRevision` 必须带证据指针；`supports.toolsPartial` 表达混合态。
- 收口：模型级差异不在能力门内细分；新增 apiType 时同批补证据。
- 证据：PLAN-0591、DEV-013 §5.3。

## 8. 测试与构建身份债

- 现状：`test:cp:baseline` 仍需先跑 `test:cp` 再独立跑基线；构建身份需 jar 旁 sidecar 与树哈希双证。
- 影响：只读 stage 报告会漂；没有清单的旧 jar 走内容判据；`target/test-classes` 共享写竞争已有运行时守卫但仍需串行纪律。
- 收口：基线只许缩小、条目转绿必须删；构建身份新产物必须由产出路径写清单。
- 证据：DEV-002 §5、DEV-020 §3.6.1、PLAN-0328。

## 9. 进程内账本与无调度器边界

- 现状：`DiagnosticsLedger` 与登录失败计数为进程内存，重启清空；用户问答无后台调度器，超期行只在读面或 run 终态惰性 settle。
- 影响：去重会重复一次；从未被读且 run 未终态的问答行可能长期 `pending`。
- 收口：多实例部署前必须补外置账本或显式声明单实例；问答 settle 需调度器或读面覆盖策略。
- 证据：BL-129、PLAN-0660 `evidence/v13-asktimed.md`。

