---
title: DEV-018 - 当前已知问题
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 18
status: active
created: 2026-09-02
updated: 2026-12-14
doc_type: reference
---

# DEV-018: 当前已知问题

本册只收当前仍能复现或尚未处置的问题；修复后直接删除对应条目，不保留修复过程。

## 1. docker 后端冻结

产品面的新建与执行都以 `BACKEND_DISABLED` fail-closed：新建返回 409，既有 docker 工作区的执行与 chat 返回 503，不回退宿主。
冻结是产品决策，不算 Runtime 缺陷；读面与解冻路径见 DEV-031。

## 2. 上下文 epoch 无 producer

`epoch.started`、`epoch.replaced` 与 `session.created` 的 epoch 分支只有消费方（`ContextProjectionService` 与 Agent 投影），没有生产 producer。
真实更新 epoch 的只有 source refresh、env、compaction 与 fork seed 四条路径；绕过 source refresh 的合成会话、测试夹具与首轮前快照会读到空 epoch。
普通路径被 `context.source_changed` 掩盖，常规使用不易暴露。收口方式：补 producer，或修订 spec 声明该分支未实现。

## 3. 进程内状态仅限单实例

`LoginAttemptService` 的登录失败计数在进程内存中，重启清空；锁定状态丢失会短暂放宽暴力破解保护。
多实例部署前必须把该状态外置，或显式声明单实例边界。


## 4. 迁移登记册与清单

基线收敛后登记册与清单尚未同步：`check:migrations` 报 `E_REGISTRY_STALE` 并以 exit 1 阻断，`verify.mjs` 报清单与 `V*.sql` 不一致。
以实测迁移清单与 `verify.mjs` 为准，同批刷新登记册与 manifest。

## 5. 取数层迁移只完成一个域

Vue Query 目前只覆盖组织成员域的组织单元清单（`orgUnitChoicesQuery.spec.ts` 以请求计数钉住缓存与失效）。其余读面仍是手写的 `idle/loading/ready/error` 状态机，约 233 个文件含此类 `loading` 标记。
未迁移期间两套口径并存：Vue Query 的读面自动失效，手写读面靠调用点回调重取；跨域写操作若只失效前者，另一个域不会刷新。收口方向是按域逐个迁移，不新增手写状态机。
