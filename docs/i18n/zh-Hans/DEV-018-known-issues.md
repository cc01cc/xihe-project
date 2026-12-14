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

## 6. 已退役看守机制留下的盲区

以下性质现在**没有机器看守**，只能靠评审或旁证发现；删掉对应脚本的理由是它们守的对象已消失或判据已被既有测试覆盖，不是为了省行数。

- **门名单漂移**：`packages/ui/AGENTS.md` 点名的门与 `package.json` 的链命令不再有门校验（原 `check-gate-docs-sync` 删除）。
  留存的旁证是 `mise.toml` 的 `[tasks.*]` 与 `scripts/gates/` 下执行文件必须一一对应；门数与门名以 `mise tasks` 现查为准，改门必须同批改本文件。
- **e2e 宿主目录名**：不再有静态扫描禁止手写 `e2e-ws-${Date.now()}`（原 `check-e2e-time-named-dirs` 删除）。
  现在是「唯一构造点 + 行为测试」模式：`e2e/real/helpers/workspace.ts` 的 `isolatedWorkspaceHostPath()` 是唯一出处，
  `e2e/fixtures/__tests__/workspace-host-path.test.mjs` 钉住 `e2e-ws-<ts>-<seq>-<nonce>` 形状；绕过 helper 手写名字只能靠评审拦住。
- **第三方 patch 退役时点**：reka-ui Tab 吞键 patch 是否可退役不再有探针（原 `check-reka-select-tab-patch` 删除）。
  版本仍由 `pnpm-workspace.yaml` 的 `patchedDependencies` 钉死，升 reka-ui 时必须手工核对上游是否已修、修了才摘 patch。
- **截图孤儿**：交付截图与 manifest 的孤儿对照不再有专用脚本（原 `e2e/scripts/check-orphan-snapshots.mjs` 删除）；现状靠 manifest 里记录的 commit sha 与镜头清单人工对照。
- **HTTP 形态对账**：mock 与 real 两条车道的响应形状对账设施已删（原 `e2e/dual-lane`）；形态一致性改由 `check:openapi` 与契约测试承担。
- **写后刷新一致性**：不再有静态扫描逐点要求「写调用同函数内带读面刷新」（原 `check-write-invalidate` 及其 15 条存量基线删除）。
    留下的是**两种真实保护**：(1) 读面已迁到 Vue Query 的域，失效由写面自身承担 —— `useOrgUnitWrites` 在成功路径里
    `invalidateQueries({ queryKey: orgUnitQueryKeys.all })`，由 `useOrgUnitWrites.spec.ts` 用**请求计数**钉住（写成功⇒活跃查询重取一次，
    写失败⇒读面不多取）；(2) 靠局部状态/事件委托收尾的域（agent 主体保存走 `@changed`、会话消息走 `chatStore.deleteMessage`、
    工作区元信息走 `auth.workspace = updated`、导入取消走 `applyStatus`、任务取消走卡片本地结局），刷新确实发生但形态不被启发式认出。
    新增写点时「该刷的读面刷了没有」只能靠评审；已迁 query 的域请顺手补一条请求计数断言。
