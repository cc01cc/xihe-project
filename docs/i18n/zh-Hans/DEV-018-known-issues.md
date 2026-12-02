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

本册收“现在仍能复现或仍未处置”的问题，不收已修复过程和完整历史。维护规则只有一条：修复后移出本册，留一行归档指针；需要回溯时按 PLAN 号查 `plans/archive/` 或内部证据库。

## 当前问题索引

| 类别 | 包含 | 处理方式 |
|---|---|---|
| 模块契约 | OpenAPI 405 漂移、上下文 epoch 残项 | 有复现面，尚未修复；一项收口后移出 |
| 工作区能力 | checkpoint 自研存储残余、docker 冻结解冻面 | 只保留仍可复现的边界，不把解冻步骤写成已办 |
| 运行与可观测 | Runtime 零日志、工作区资源释放 docker 盲区 | 按 DEV-015、DEV-020 的验收口径复核 |
| 技术债 | 测试基线、构建身份、进程内账本 | 进 backlog 或独立卡，不在本册装作已修 |

## 1. OpenAPI 与 MCP 入口 405 漂移

`spec/protocol/http/openapi.yaml` 的 `mcpStream`（GET）与 `mcpDisconnect`（DELETE）声明返回 `200` 或 `204`，代码却固定返回 405。

影响是契约读者按 YAML 实现时会得到错误预期；运行时行为本身不受影响。收口方式是修订 OpenAPI，并同批跑 `check:openapi`，不改运行时。证据见 PLAN-0537。

## 2. 上下文 epoch 契约与实现不一致

`epoch.started`、`epoch.replaced` 与 `session.created` 的 epoch 分支没有生产 producer；目前只有 L1、env 和 compaction 三个子槽被真实更新。

影响范围是绕过 source refresh 的合成会话、测试夹具和首轮 chat 前快照，这些路径会读到空 epoch。普通路径被 `context.source_changed` 掩盖，因此问题不容易在常规使用中暴露。

收口有三选一：登记 known issue 不改 spec；修订 spec 声明未实现；另立任务接上 producer。证据见 PLAN-0416 的 `evidence/host-verification-2026-10-13.md`。恢复路径表达不一致已收口，本条只剩 producer 与 payload 键映射。

## 3. checkpoint 自研存储残余

`self` 模式的 store 是主路径，git shadow 只是 best-effort 备份；`Opaque` 与 `Reject` 策略仍走 legacy git capture。

git 缺失时只降级备份并记 WARN，不阻断 capture。`self.cleanup` 只删 shadow，store slice 和 sidecar 仍保留，磁盘增长需要显式处理。

真实机器迁移与 store 清理策略尚未执行，需要独立卡；V3 symlink restore parity 是登记例外。证据见 BL-207、PLAN-0653。

## 4. Runtime 可观测性缺口

Runtime 没有 per-request trace，`map_error` 不打日志，problem 的 `requestId` 是自造的；CP 侧只能看到一条静态 WARN。

因此文件读取失败和非文件读取 403 在 Runtime 侧是零日志，排障只能靠 CP 与浏览器证据。这是一笔独立可观测性债，不随 403 到 404 的语义修复关闭。证据见 PLAN-0427、PLAN-0365。

## 5. 工作区资源释放的 docker 盲区

active-Job 门只覆盖 Job engine 管理的 host 和 MXC 执行；Docker 容器内 job 不在表中。

docker 模式下 Runtime 侧无法感知在飞容器 job。CP durable `hasRunningForWorkspace` 仍会先拒绝，但两条路径没有共享锁，存在 check-then-act 窗口。

随 docker 解冻批次补共享锁，或显式登记不可用面。`cleanupFailed` 目前恒为 false，也是契约预留。证据见 PLAN-0391。

## 6. docker 后端冻结范围

产品面、测试面与默认值三面一起冻结。`storageMode` 没有默认值，显式 `managed_import` 会在落库前返回 409。

既有 docker 工作区的 materialize、Job、上传和 chat 都会返回 503；读面与执行模式迁移出口保留。

解冻按 DEV-031 §7 的步骤执行，不把冻结说成 Runtime 缺陷。证据见 PLAN-0618 的 `evidence/m3-frozen-tests.md`。

## 7. 工具能力与多模态残余

`capability.tools` 已经是唯一判定源，不支持的 apiType 在 dispatch 前失败；模型级差异仍由 provider 返回 400 兜底。

能力数据需要人工证据维护；改动 `catalogRevision` 必须带证据指针。`supports.toolsPartial` 用于表达混合态。

模型级差异不在能力门内细分；新增 apiType 时同批补证据。证据见 PLAN-0591、DEV-013 §5.3。

## 8. 测试与构建身份债

`test:cp:baseline` 仍需先跑 `test:cp`，再独立跑基线。构建身份需要 jar 旁 sidecar 与树哈希双证。

只读 stage 报告会漂；没有清单的旧 jar 走内容判据；`target/test-classes` 共享写竞争已有运行时守卫，但仍需串行纪律。

基线只许缩小，条目转绿必须删；构建身份新产物必须由产出路径写清单。证据见 DEV-002 §5、DEV-020 §3.6.1、PLAN-0328。

## 9. 进程内账本与无调度器边界

`DiagnosticsLedger` 与登录失败计数都在进程内存里，重启清空。用户问答没有后台调度器，超期行只在读面或 run 终态惰性 settle。

影响是去重可能重复一次；从未被读且 run 未终态的问答行可能长期保持 `pending`。

多实例部署前必须补外置账本或显式声明单实例；问答 settle 需要调度器或读面覆盖策略。证据见 BL-129、PLAN-0660 的 `evidence/v13-asktimed.md`。
