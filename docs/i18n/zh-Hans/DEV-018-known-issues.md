---
title: DEV-018 - 当前已知问题
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 18
status: active
created: 2026-09-02
updated: 2026-12-12
doc_type: reference
---

# DEV-018: 当前已知问题

本册只收当前仍能复现或尚未处置的问题。修复后直接删除对应条目，不保留修复过程。

## 当前问题索引

| 类别 | 包含 | 处理方式 |
|---|---|---|
| 模块契约 | 上下文 epoch 缺少 producer | 三选一收口 |
| 工作区能力 | checkpoint 存储边界、docker 冻结与释放盲区 | 保留边界；解冻前补锁 |
| 运行与可观测 | Runtime 错误细节、进程内状态 | 按 DEV-015、DEV-020 复核 |
| 能力数据 | provider 工具能力证据 | 同批补证据 |

## 1. 上下文 epoch 契约缺口

`epoch.started`、`epoch.replaced` 与 `session.created` 的 epoch 分支没有生产 producer。

投影默认初始化空 epoch；真实更新 epoch 的只有 source refresh、env、compaction 与 fork seed 四条路径。

影响范围是绕过 source refresh 的合成会话、测试夹具和首轮 chat 前快照；这些路径会读到空 epoch。普通路径被 `context.source_changed` 掩盖，常规使用中不容易暴露。

收口有三选一：

- 登记为已知问题，不改 spec。
- 修订 spec，声明该分支未实现。
- 另立任务接上 producer。

## 2. checkpoint 存储边界

`XIHE_CHECKPOINT_STORAGE` 默认是 `git`；`dual` 与 `self` 是 opt-in。`self` 只允许在 `XIHE_ENV=dev|staging` 且设置 `XIHE_CHECKPOINT_SELF_ACK=1` 时启动。

`self` 模式下 store 是主路径，git shadow 是 best-effort 备份；普通路径在 git 缺失时只降级备份并记 WARN，不阻断 capture。

`Opaque` 嵌套仓策略是例外：它的 store capture 由 git tree 喂入，不能当成纯 store 路径。`Reject` 策略在检测到嵌套仓时拒绝 capture，不静默降级。

store restore 对 symlink 条目 fail-closed，不猜测还原。

显式 cleanup 删除 shadow、store slice 与 index/refs/stat；manifest 与 blob 留给显式 store GC。磁盘增长需要跑清理或 GC，不会随 workspace 释放自动消失。

收口条件：若把 `self` 推出 dev/staging，先解决 `Opaque` 对 git 的依赖与 symlink restore；否则维持 opt-in 边界。

## 3. Runtime 错误可观测性

Runtime 已为每个请求打一条 access log，带 method、path、status、elapsed 与 requestId；4xx 记 WARN，5xx 记 ERROR。

requestId 由 `x-request-id` 中间件透传或生成，写回响应头；problem body 复用同一个值。

缺口在错误细节：`map_error` 把文件操作错误压成少量通用 code，detail 固定为 `Runtime file operation failed`，且不打日志。

access log 只有状态码；403 是路径越界还是 symlink escape、404 是文件不存在还是 workspace 不存在，都无法从日志区分。

收口方式是在 `map_error` 返回前记录映射分支与原始 detail，或把结构化 reason 挂到 problem；requestId 继续作为跨层关联键。

## 4. docker 后端

### 4.1 docker 后端冻结范围

产品面、测试面与默认值一起冻结。`storageMode` 没有默认值：省略或留空返回 400 `INVALID_REQUEST`，显式 `managed_import` 在落库前返回 409 `BACKEND_DISABLED`。

既有 docker 工作区的 materialize、Job start、上传与 chat 返回 503 `BACKEND_DISABLED`；读面、cancel、release 与 execution-mode 切换保持可用。

解冻按 DEV-031 §7 执行，不把冻结说成 Runtime 缺陷。

### 4.2 资源释放盲区

active-Job 门只覆盖 Job engine 管理的 host 与 MXC 执行；Docker 容器内 job 不在表中。docker 模式下 Runtime 侧无法感知在飞容器 job。

CP durable `hasRunningForWorkspace` 仍会先拒绝，但两条路径没有共享锁，存在 check-then-act 窗口。

`cleanupFailed` 目前恒为 false，是契约预留。

解冻前必须补共享锁，或显式登记该面不可用。

## 5. provider 工具能力数据

`capability.tools` 已经是唯一判定源；缺失按 unsupported fail-closed。不支持的 apiType 在 dispatch 前失败，模型级差异仍由 provider 返回 400 兜底。

能力数据需要人工证据维护。改动 `catalogRevision` 必须带证据指针；`supports.toolsPartial` 用于表达混合态。

口径见 DEV-003 §5；证据登记规则见 `packages/control-plane/src/main/resources/provider-catalog/README.md`。

新增 apiType 时同批补证据；模型级差异不在能力门内细分。

## 6. 进程内状态与单实例边界

`DiagnosticsLog` 的去重记录与 `LoginAttemptService` 的登录失败计数都在进程内存里，重启清空。

去重状态丢失只会多报一次噪声；登录锁定状态丢失会短暂放宽暴力破解保护。

多实例部署前必须把这两类状态外置，或显式声明单实例边界。
