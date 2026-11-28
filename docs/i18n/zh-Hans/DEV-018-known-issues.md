---
title: DEV-018 - Known Issues 补充
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 18
status: active
created: 2026-09-02
updated: 2026-10-25
---

# DEV-018: Known Issues (Supplement)

> 面向排障：AGENTS.md 放最关键项，这里收录其余已知问题（环境/Code 两节）。已修复项保留根因供回溯。

本文件收录 AGENTS.md 之外的已知问题，供排查时参考。

## 已知问题状态总览（2026-11-20）

本节把本册 31 个小节按**册内自有状态词**归入四档，用于快速判断「哪些还没处置」。判据：标题与正文同权，取该节范围内状态词**首次出现位置最早**的一档（由此每个小节只落一档，不再出现「同时属两档」的歧义）。「环境 / Docker」与「Code」两个分组节各含多条独立条目，PLAN-0345 与 PLAN-0342 两节正文只述行为变化与已修项、无档位词 —— 这 4 节**不计入四档**。**不引入 P0–P3 之类外部等级**：本册从未把 P0–P3 用作**严重度**分级（`:54` / `:229` 的 P2/P3 是 PLAN 阶段名，`:318` 的 P1-10 是历史债务号，均非严重度），硬套即造词。

<svg viewBox="0 0 660 300" width="100%" role="img">
  <title>DEV-018 已知问题：四级状态档位与处置路径</title>
  <text x="48" y="30" font-size="10" fill="#9ca3af">状态档位</text>
  <text x="612" y="30" font-size="10" fill="#9ca3af" text-anchor="end">节数</text>
  <rect x="32" y="40" width="596" height="40" rx="5" fill="#f9fafb" stroke="#9ca3af"/>
  <text x="48" y="66" font-size="13" fill="#374151">未修复</text>
  <text x="140" y="66" font-size="10" fill="#6b7280">未立项 · 残项</text>
  <text x="612" y="66" font-size="13" fill="#374151" text-anchor="end">8 节</text>
  <polygon points="318,84 324,84 324,92 328,92 321,98 314,92 318,92" fill="#4f46e5"/>
  <text x="340" y="94" font-size="10" fill="#4f46e5">开始处置</text>
  <rect x="32" y="100" width="596" height="40" rx="5" fill="#ffffff" stroke="#9ca3af"/>
  <text x="48" y="126" font-size="13" fill="#374151">部分收口</text>
  <text x="140" y="126" font-size="10" fill="#6b7280">余项待裁</text>
  <text x="612" y="126" font-size="13" fill="#374151" text-anchor="end">1 节</text>
  <polygon points="318,144 324,144 324,152 328,152 321,158 314,152 318,152" fill="#4f46e5"/>
  <text x="340" y="154" font-size="10" fill="#4f46e5">余项收口</text>
  <rect x="32" y="160" width="596" height="40" rx="5" fill="#f3f4f6" stroke="#9ca3af"/>
  <text x="48" y="186" font-size="13" fill="#374151">已修复</text>
  <text x="140" y="186" font-size="10" fill="#6b7280">已兜底 · 收敛</text>
  <text x="612" y="186" font-size="13" fill="#374151" text-anchor="end">17 节</text>
  <polygon points="318,204 324,204 324,212 328,212 321,218 314,212 318,212" fill="#4f46e5"/>
  <text x="340" y="214" font-size="10" fill="#4f46e5">结论归档</text>
  <rect x="32" y="220" width="596" height="40" rx="5" fill="#ffffff" stroke="#9ca3af"/>
  <text x="48" y="246" font-size="13" fill="#374151">供回溯</text>
  <text x="140" y="246" font-size="10" fill="#6b7280">已修复 · 已证伪</text>
  <text x="612" y="246" font-size="13" fill="#374151" text-anchor="end">1 节</text>
  <text x="48" y="278" font-size="10" fill="#9ca3af">余 4 节不归档</text>
  <text x="48" y="294" font-size="10" fill="#9ca3af">2 分组 + 2 无档位</text>
</svg>

复算方式：按上述判据逐节扫标题与正文的状态词并取最早一档（四档 8 + 1 + 17 + 1 = 27 节，加不归档的 2 分组节与 2 无状态词节，合计 31 节）。

## PLAN-0653 XH checkpoint 自研存储（BL-207）— P3 后状态与已知限制（2026-11-04）

- **现状**：P2 已合入（store v1 + 双写 + self 读路径 + GC 分层锁 + 回切演练）；P3 起 **self 模式 store 为读写主路径**，git shadow 降级为 best-effort 备份（D53-37）；安装版默认仍 `git`。capture 性能取舍已裁定（D53-36 案 A：10k 档 capture 慢于 git 接受，不优化）。
- **已知限制**：
  1. **shadow 备份为 best-effort**：git 缺失/失败只 WARN + `shadowBackupFailures`，store 结果不变；副作用是备份期 shadow 列表可能落后于 store（回切后由 sidecar `gitTree=""` 降级校验兜底）。
  2. **`Opaque`/`Reject` 策略的 self capture 仍走 legacy git 路径**（默认 `Flatten` 才是 store 主路径）。
  3. **self 的 `cleanup` 端点仍只删 shadow**：store slice/sidecar 不随 cleanup 删除（CP 行会清但 Runtime 侧历史保留），磁盘增长需显式处理；未立项。
  4. **真实机器迁移未执行**：T3.3 只读盘点 8 roots/21 slice_refs/store 未初始化；真改写待批准，工具与对拍门禁见 `.local/evidence/plan-0653/p3/migration-sop.md`。
  5. **V3 symlink restore parity 为登记例外**（T2.1 fail-closed 契约，store 不恢复 symlink）。
- 证据：`.local/evidence/plan-0653/`（`p2.4-10k.md`、`gate4-*`、`p3/*`）。

## OpenAPI 与 MCP 入口 405 漂移（PLAN-0537 登记，未修复）

`docs/api/openapi.yaml` 的 `mcpStream`（GET）与 `mcpDisconnect`（DELETE）仍声明 `200` / `204`，而代码自 PLAN-0308 决策 #34 起固定返回 405（`MCP_STREAM_NOT_SUPPORTED` / `MCP_SESSION_NOT_SUPPORTED`）。属历史漂移，不影响运行时行为；下次修订 OpenAPI 时一并校正。

## LLM 行为断言的确定性缺口（PLAN-0532 登记，2026-10-21；2026-10-22 由 PLAN-0540 解决）

- **现象**：PLAN-0532 的 `failure_budget.no_repeat.v1` 三连跑中 1 次 A2 失败——模型未发起任何工具调用，run 正常 `completed`，没有 `RUN_BUDGET_EXHAUSTED`/`RUN_NO_PROGRESS`。
- **根因**：该断言同时要求「运行时刹车生效」（确定）与「模型至少尝试一次」（随机）；评测阈值 `runMaxTurns=2` 恰好落在「尝试=2 次 LLM 调用 / 不尝试=1 次」的分叉点，结果二值化。机制本身无缺陷（r2/r3 已真实触发预算码）。
- **判定**：测试设计缺陷，不是基础设施 flaky；不在 0532 内改 dataset/scorer/report/gate，也不以重试掩盖。
- **处置（已落地，PLAN-0540）**：拆为 `failure_budget.no_repeat.v2`（invariant，脚本化 provider 强制触发刹车，只判机制）与 `failure_budget.attempt_rate.v2`（behavior，真实模型固定 5 次统计「至少一次工具调用」率）；gate v2 对 behavior 用 `behavior_rate_min=0.8` + 最小有效样本 3 判定，infra 不计入分母。契约见 DEV-025 §3.3 / §5，实测见 `plans/PLAN-0540-XH-llm-test-determinism/evidence/behavior-gate.md`（3 轮 × 3 任务 × 5 次，单次成功率 43/45，无 infra）。
- **复现（历史）**：stack-2，`xiaomi/mimo-v2.6-flash`，eval workspace 的 `agent-runtime.runMaxTurns=2`；证据见 `plans/archive/PLAN-0532-XH-agent-eval-tool-surface/evidence/baseline-4class.md`。

## 全量 host E2E 基线口径（PLAN-0365，2026-09-18）

- **入口必须走 `node scripts/e2e-host.mjs [--llm-mode=<mode>] <spec>`**：手动 `npx playwright test` 不注入 baseURL/fake 端口会产生假失败（ERR_CONNECTION_REFUSED / invalid URL）。
- **Agent 单 workspace MCP 绑定（PLAN-262）**：Agent 进程首个 chat 绑定 workspace 后，其它 workspace 的 chat 将 fail-closed（`MCP workspace context cannot be reused across workspaces`）。全量串行 host E2E 中跨 workspace 的 write_file 审批类 spec（checkpoint-rollback S1、checkpoint-slices S1、journey-a、journey-c）因此**预期失败**；单 spec 复跑（Agent 首绑=本 spec workspace）为验证口径。**按 fail-closed 接受（PLAN-0348，2026-10-17 决策 #7）**：该行为是 Session 固定 Workspace 的既定安全边界，不实现 Session 内 rebind；根治若需要另立计划/backlog。PLAN-0348 已将本条收敛为「验证型收口」并补负向证据（CP 作用域拒绝 + Agent 跨 workspace fail-closed）。
- llm-mode 是 boot 期属性：external 复用栈时 0365 已补 fixture 启动 + provider 重导入，但**最可靠做法仍是以目标 mode boot**。
- 视觉基线（toHaveScreenshot）在 UI 结构变更后须重置，重置前先确认 DOM 断言全过。

## CP 拉取 Runtime 根 AGENTS.md 返回 403（2026-09-27 登记；2026-09-30 静态复核收敛）

- **现象**：Host E2E 创建 parent/child chat 时，CP `RuntimeContextSourceClient` 以固定 body `{"path":"AGENTS.md"}` 调 `/internal/v1/runtime/workspaces/{workspaceId}/files/read` 收到 403；CP 以 `Optional.empty` 继续，不注入该文件上下文。与浏览器 `/api/v1/mcp` `list_directory` 403 是不同 route/caller，互不归因（见 PLAN-0420 `evidence/m0-auth-call-path-inventory.md`）。
- **根因（高置信，静态复核；非新问题）**：该 403 只能来自 `PathTraversal`/`SymlinkEscape`（`ws_file_handler::map_error`）；`fs.rs resolve_canonical` 把 canonicalize 任意失败（**含 ENOENT**）判为 `PathTraversal`，因此**目标文件不存在即回 403 而非 404**（`FileNotFound → 404` 在 read/stat 路径不可达）。host E2E 新注册 workspace 根目录无 `AGENTS.md` 写入者，故命中。同结论已有容器 probe 实锤：`plans/archive/20260919/PLAN-0345-XH-workspace-lifecycle-core/evidence/validation.md`、`plans/archive/20260918/PLAN-0365-XH-host-e2e-legacy-failures/{design.md,evidence/triage-matrix.md}`；**PLAN-0365 决策 #3 已裁定维持 403 现状不改 404**（0340 `readAgents` 容忍失败）。原「待诊断」系未交叉引用归档证据的重复登记。
- **为何当时无底层 error**：结构性缺口而非丢日志——Runtime 全 app 无 per-request trace、`map_error` 不打日志、problem `detail` 为静态串且 `requestId` 自造，该请求在 Runtime 侧零日志；CP 侧唯一痕迹是 `Runtime AGENTS.md read failed` WARN，并被 `ContextSourceRefreshService` 归为 `status=unchanged`，UI 无提示。
- **剩余低概率分支（未复现排除）**：① workspace 根目录未物化/挂载空（`resolve_canonical` 先试文件后试根，根缺失也先落 403）；② `AGENTS.md` 为外指 symlink/断链。单变量判定：同 workspace `files/list {"path":"."}` 200 = 根存在 → 只剩文件缺失；`files/stat` 与缺文件 `read` 同为 403 = 语义复现；`files/write` 后 read 200 = 闭环。
- **边界**：确认上述分支前不放宽 Runtime 路径安全策略；「403→404 语义矫正」与 PLAN-0365 决策 #3 冲突，属 B 类设计变更，须经用户裁定。
- **处置更新（2026-10-01，PLAN-0427）**：用户裁定机制三并立项 **PLAN-0427** 承接——`fs.rs resolve_canonical` 区分 ENOENT→`FileNotFound`（真越界/`ELOOP` 仍 403，路径安全零放宽），`files/read` 缺文件承载为 **`200 {found:false}`**（自描述成功响应，非错误通道），supersede 归档 PLAN-0365 决策 #3（#2 的 handler 特判否决维持，落点仍在 fs 层）。**本条目的 403 现象随 0427 落地关闭**；CP `readAgents` 对 `found:false` 行为与旧 403 等价（`Optional.empty`→`ContextSourceRefreshService` 同一「无文件」分支），消费 `found` 区分 missing/unavailable 归 PLAN-0382 Q2=A。**本条目保留的残项**：Runtime 零日志（无 per-request trace、`map_error` 不打日志、problem `requestId` 自造）为独立可观测性债，不随 0427 关闭，待另行立项。

## PLAN-0345 工作区生命周期 — 行为变化与已知限制（2026-09-18）

- **`destroying` 409 窗口**：destroy 进行中的 workspace，materialize/ensure 立即 409 `WORKSPACE_DESTROYING`；窗口结束（完成注销）后按 404 处理，再次 ensure = 新建。CP 原样透传该 409（不再 collapse 502）。
- **paused 恢复语义**：`unpause` 失败 fail-closed（`failed` + reason），无 recreate fallback；paused 容器若被外部 `docker kill`，ensure 探测后走正常 reconcile。
- **reaper 只剩 3 档**（15m pause / 2h stop / 24h 注销）；`Suspended/Released` 不再写入 instances，statuses 保留 `released` 字面仅供 UI「已释放」文案推导。
- **工作区生命周期操作锁为进程内存**：`WorkspaceOperationLock` 重启后全清，依赖 Docker `rebuild` 接管；它只串行化 Runtime 内 ensure materialization 与显式删除，不提供跨进程双主防护，单 Runtime v1 场景可接受。空闲回收循环与进程退出清理仍是独立流程。
- **REST read/list/stat 已走容器 exec**：无 Docker 或容器未启动时这些端点 fail-closed 503（与变更类一致）；binary write 仍 host 直写（JSON 帧 UTF-8 限制，债）。

## PLAN-0391 工作区运行资源释放 — 已知限制（2026-10-17）

实现与真实 host 栈验收见 PLAN-0391 M3 证据（`plans/PLAN-0391-XH-workspace-runtime-disconnect/evidence/m3-acceptance-2026-10-17.md`）。未关闭限制：

- **active-Job 门只覆盖 Job engine 管理的执行（host/MXC）**：Runtime release 的锁内实时复查用 `JobEngine::running_job_ids_for_workspace`（后端无关，`job_engine/mod.rs`）；Docker 容器内的 job 不在 Job engine 表中，故 docker 模式（服务容器化冻结；工作区 Docker 后端仍受支持）下 Runtime 侧无法感知在飞的容器 job。CP 侧 durable `hasRunningForWorkspace` 仍会先行拒绝，但两条路径之间无共享锁，docker 模式下存在 check-then-act 残余窗口。
- **`cleanupFailed` 目前恒为 false**：release 的清理原语（停事件 watcher / 终止 job 进程树 / 清 MCP session）当前不返回失败，`cleanupFailed` 字段为契约预留；若后续清理步骤可能失败，须在 Runtime 上报真实结果。
- **可重试冲突不消费幂等键**：Runtime 返回 `WORKSPACE_BUSY`/`WORKSPACE_DESTROYING` 时释放操作被 `discard`（不落终态）；客户端应使用**同一 Idempotency-Key 重试**，换个新键会被在飞检查拒绝为 409。

## PLAN-0354 LLM 摘要 — 适用前提、租约与回退排障（2026-09-19；0355 裁定：默认关）

- **默认关（PLAN-0355 质量门，2026-09-19）**：`context-policy.summaryProvider` 默认 `rule`（LLM 摘要需显式 `llm` 开启）；裁定 reject——失败率 35.2%、延迟 p95 44.4s（阈值 10s）、约束保留 96.97% 低于规则式基线（`plans/archive/20260919/PLAN-0355-XH-quality-cost-gate/evidence/gate-decision.md`）。重开先决：修复 F1（`shrink_failed` 截断摘要丢 `[Constraints]`）并以 p95 ≤10s 的 provider/model 按冻结判据复测。
- **BYOK 前提（显式 `llm` 时）**：LLM 摘要仅在会话绑定 provider connection（`sessions.provider_connection_id`）且 canonical pair（provider+model）完整、provider ≠ `mock` 时发起；env-only / 无连接用户回退规则式（`fallbackReason=no_credential`），属设计内回退而非故障，压缩与 run 均不受影响（I1）。默认 `rule` 时为直属规则式、无 `fallbackReason`。
- **租约 2 分钟 TTL**：摘要跳使用 `ProviderCredentialLeaseService.issue(..., 2min)` 新重载（既有调用方保持 5 分钟默认），窗口覆盖 `summaryTimeoutMs` 上限 60s；兑换仍走既有 `/internal/v1/provider-leases/redeem` 通道，租约行以 `sessionId` 落审计、不新增 purpose 列，租约 token/apiKey 不入日志。
- **回退原因对照（排障）**：
  - `no_credential`：会话未绑定 provider connection（BYOK 前提）→ 在会话中重选连接。
  - `lease_failed`：connection revision 过期 / 连接不可用 → 重选连接后重试。
  - `timeout`：模型响应超过 `summaryTimeoutMs` → 调大该键（≤ 60000）。
  - `agent_error`：Agent 非 2xx / 连接失败 / 响应不可解析（CP 不区分细分码）。
  - `invalid_output`：摘要为空 / 超 100000 chars / 无 `^[` 分节行；`shrink_failed`：产出未通过缩减校验，实际应用截断摘要（LLM usage 成本仍计）。
- **验证边界**：无 BYOK 凭据的环境（host E2E）只覆盖回退路径；LLM 成功路径由 WireMock 集成测试与 Agent 单测覆盖（`evidence/observability.md` 与 spec §10 断言清单）。

## PLAN-0342 诊断回灌 — 已知限制（2026-09-17，2026-10-28 按 PLAN-0510/0572 校正）

- **历史消息 toolCalls（已修，PLAN-0572）**：assistant 消息自 V83 起持久化有界 `toolCalls` 快照，刷新后工具卡恢复（含 only-tool 轮次）；V83 之前的消息不回填，仍无卡。注意 PLAN-0510 后结果正文/诊断在 SSE 与 durable 两侧都只保留占位符，「诊断仅本 run 可见」已不成立。
- **去重账本为进程内存（另立登记 BL-129）**：`DiagnosticsLedger` 重启即清空，仅影响去重噪音（可能重复回灌一次），不影响诊断正确性；按 PLAN-0572 D2 另立条目，不并入该计划。
- **Job 失败判定（另立登记 BL-130）**：非零 `exit_code` 的命令结果在 job/`workspace_jobs` 仍记 `succeeded`，诊断不参与工具失败判定；Operation Ledger 已退役，本项改指 job 状态；按 PLAN-0572 D3 另立条目。

## PLAN-0341 上下文管道与 prune — 状态（2026-09-17）

- **已接线**：`CONTEXT_OVERFLOW` relay 白名单 + 至多一次重跑（force-compact → 预检 → 同 runId）；prune 墓碑；摘要 carry-forward + 熔断；SUM 去双写；U3/U4 toast。
- **Host 证据**：`plans/PLAN-0341-…/evidence/t2.2-*.md`（journey-d D1/D2 + overflow V2）。
- **残项**：全量 `mise run validate`；U4 熔断 host 见 `journey-d-circuit.spec.ts`（与本 PLAN 同批）；LLM 摘要/SC 抽取器归 0354/0355。
- **Host E2E 注意**：本机 Docker 可能仅有 `docker-compose.exe`（e2e-host 已回退）；CP 改 Java 后须 `mvn -o package -DskipTests` 再跑 e2e-host；`/workspace/*` 固定 `toolMode=workspace`，无 Runtime 时 chat 用例走 `/chat/*`。

## PLAN-0340 上下文源注入 — 验收残项（2026-09-17）

- **V14 host/浏览器 U1/U2 截图验收**尚未跑（需 `mise run dev:host` + `e2e-host`）；定向单测已绿。
- **U2** 仅在 `AGENTS.md` 链 `created/updated` 时经 SSE `context_sources_changed` + toast；env（date/HEAD）静默替换符合设计。
- JIT 磁盘内嵌套 `AGENTS.md`：run 级 cwd 恒为 workspace root，基准链退化为根文件；目录标记已接，事件化全量就近账本见 PLAN 边界。

## PLAN-0416 上下文 epoch — 契约与实现不一致（2026-10-13 登记，部分收口）

- **现象**：`epoch.started` / `epoch.replaced` 与 `session.created` 在两条投影路径（CP `ContextProjectionService`、Agent `AgentContext.apply_event`）都有消费者，但**生产代码没有任何 producer 写入它们**——全仓只有 taxonomy 声明、投影消费、`V43` 分类排除清单与测试里的手工 append。因此 `session.created` 的「payload 带 `epoch_id` 即建首个 epoch」分支线上不可达，`epoch_id` / `baseline_hash` 在真实会话中恒为空；epoch 只有 L1（`context.source_changed`）、env（`context.env_updated`）与 SUM（compaction）三个子槽被真实更新（唯一例外：`session.forked` 的 child 会分配 `contextEpoch`）。
- **后果（当前无用户可见故障）**：普通会话在事件重放路径上 `epoch` 恒为 `None`，而 CP 投影无条件输出字段全空的 epoch 对象——两条恢复路径对「尚无 epoch」的表达不一致（`null` vs 空对象、语义等价但形态不同）。正常路径上首轮 chat 必写一次 `context.source_changed`，两端都会得到非空 epoch，故分歧被掩盖。命中场景 = 绕过 source refresh 直接写事件的路径（合成会话、测试夹具、未来的导入/迁移工具）、首轮 chat 之前的快照比对，以及未来真正接上 `epoch.*` producer 时的 payload 键映射等价性（legacy `baseline_hash` 会同时映射到 `source_hash` 与 `summary_hash`，无测试覆盖）。
- **证据**：隔离 CP+PG 恢复探针曾因此在 `agent_live_cp_recovery_equivalent` 判不等；V13 冻结判据只要求 messages 侧 `(sequence/type/payload/prune 状态)` 相等，故 V13 判通过。见 `plans/PLAN-0416-XH-context-reliability-and-retrieval/evidence/host-verification-2026-10-13.md`。
- **收口状态**：
  - **恢复路径表达不一致 — 已收口**（2026-10-13 用户裁定选项 ①，CH `1c005f92`）：`AgentContext.from_snapshot()` 仅在 epoch 携带内容时重建 `ContextEpoch`，CP 的全空占位对象读作「无 epoch」；隔离探针复测 **18/18 全绿**。
  - **`epoch.*`/`session.created` 无 producer 与 `session.created` 消费分支线上不可达 — 仍待裁定**（登记 known issue 不改 spec／修订 spec 声明为未实现／另立「接上 producer」任务）。
  - **`epoch.*` 的 payload 键映射等价性 — 无测试覆盖**，待真正接上 producer 时补。

## BL-349 / BL-352 / BL-354 处置（2026-11-06）

- **BL-349 已修**：`WS_OWNER/WS_EDITOR/WS_VIEWER` 曾携带 `MEMORY_WRITE_SELF`（agent 禁授原子）⇒ 任何"默认工作区角色绑 agent"403 `ROLE_NOT_GRANTABLE`；V130 删行 + HTTP 回归（`8f9774ff` / `5cf349f8`），真栈 bind 200。
- **BL-352 已修（不是死锁）**：首绑与 roles 端点顺序未文档化 + 被 BL-349 掩盖；门 1（创建者可见性）保留、`resolveCapFor`/cap 不变量一行未改；正确顺序与授权口径见 `DEV-014 §14b`（反指）。
- **BL-354 部分**：派生 run 的 NULL principal 已加**日志型**诊断 `run_principal_stamp`（`be388e70`）；**翻硬失败待 `BL-355` 裁定，条目未关闭**。（en 侧暂无本文档，翻译随批次补齐）

## 已修复 — Chat SSE 生命周期与真实流式（PLAN-230 已完成 M1-M4）

- **会话 SSE 一次性连接导致连续消息 409**：已修复。原因有二：CP 在每轮末尾无条件 `complete(sessionId)` 使会话 SSE 一次性，且旧 emitter `onCompletion` 按 sessionId 清理可能误删新连接；UI 侧 `onclose` 未重连。修复：CP 改持久会话 SSE（`SseEmitterManager` 按 `{sessionId, generation, emitter}` 存储 + `removeIfCurrent` 身份比对，误删记 `stale_cleanup_ignored`；`complete` 由客户端断开/发送失败等内部清理触发，服务端主动收尾仅会话删除成功路径，见下节 PLAN-0352）；UI `chatTransport` 单飞 + 指数退避重连，`SSEStream` 发送前手工确认连接。验证：同一页面连续两条 `POST /api/v1/chat` 均 202 且助手回复不空；多 `token` 事件在 `done` 前多次增长。
- **真实模型流式未生效（stream=False 单 token）**：已修复。`XiheLiteLLM` 未实现 `_astream()` 导致 `astream_events` 仅产生 `on_chat_model_end` 单包。修复：显式 `streaming=True` 使 `on_chat_model_stream` 产生多 token，`sse_adapter` 按 `run_id` 去重使 `on_chat_model_end` 仅作无流 fallback。
- **日志泄露与关联缺失**：已修复。main.py 前记录消息前缀、ChatController 记录完整 Agent error body、litellm curl debug 的 Authorization: Be****、Spring Using generated security password。修复：litellm.suppress_debug_info=True、log_redact 掩码 Authorization:、pplication.properties 占位密码、scan-log-secrets.mjs 读取失败即失败并扩展 pattern（门禁 clean 20 files）。

## PLAN-0352 会话删除 SSE 与在飞 run 收尾（2026-09-19）

- **会话删除不收尾 SSE、不处置在飞 run**：已修复。`SessionController.delete` 在删除事务外先取消该会话全部非终态 run（`ChatRunCancellationService`，与 `POST /api/v1/chat/runs/{runId}/cancel` 共用编排），再有界等待终态投递（上界 N=2s，等待信号 = relay 终结 `releaseRun`/`lease_owner` 置空；超时记 `session_delete_sse_wait_timeout` 后继续），然后执行删除事务，成功后 `complete(sessionId)` 关闭 SSE；无在飞 run 时删除后立即收尾。删除失败保留连接并记 `session_delete_failed`。
- **已知前置（阻断，非本计划范围）**：含 `operation_extensions` 行（`llm_usage`/`job_state`/`mcp_call`）的会话硬删会被 `ck_operation_extensions_target`（`V2__session_operation_ledger.sql:181-192`）阻断；登记 backlog `DDL-13`。**已修复（PLAN-0367 V34，2026-09-19）**：两目标 FK 改 `ON DELETE CASCADE`（CHECK 保留），硬删随账本删除 extension 档案（接受的取舍，登记于 backlog DDL-13）。
- **审计留存边界（2026-10-06）**：当前领域审计事实随所属 Session/Workspace 生命周期级联删除；删除后独立留存或匿名化不属于当前需求，后置债务登记为 DDL-14。
- **残余**：会话硬删时 `scope=session` 存活 job 无处置入口（依赖 BL-21 单 job 取消入口）；承接登记 PLAN-0353。

## 宿主注入畸形 `NO_PROXY`（PLAN-0539 代码侧已兜底，2026-10-20）

- **现象**：某些宿主（实测 DeepSeek Harness `0.2.1-rc.2`）向子进程注入 `NO_PROXY=…,::1,[::1]`。httpx 在**构造**客户端时把每个条目解析成 `URLPattern`，方括号写法被读成端口 `':1]'` → `httpx.InvalidURL`。Agent 在 import 期构造 CP 客户端，于是「进程启动即退、端口永不监听」；`pytest` 因 `tests/conftest.py` 收集期 import `main` 而整体不可收集。
- **代码侧处置**：`xihe_agent/__init__.py` 在任何子模块导入前归一化 `NO_PROXY`/`no_proxy`（只删含方括号的条目，裸 `::1` 保留，结果为空则删变量）；内部 CP 客户端统一 `trust_env=False`；MCP 传输经 `httpx_client_factory` 注入同等客户端。规则边界：**只有含方括号的条目会崩**，裸 `::1` 安全。
- **残余风险**：宿主注入本身未消失，其他 Python 工具仍会中招。另注意：从父 shell 改 `NO_PROXY` **对 python 子进程无效**（继承型启动会被宿主改写，只有显式传 env 块才生效），排障时不要据此判断「修复无效」。
- **排障判据**：`curl 127.0.0.1:<agent port>/internal/v1/agent/health` 有响应且 `configRevision` 非空 = 正常；若进程已退出、日志里有 `InvalidURL: Invalid port: ':1]'` 即为本条。

## 环境 / Docker

- **WSL2 OOM**: 修改 vitest config 前应先在 one workspace 侧清理 WSL 资源（清理脚本属 one 工具，见 one 的 `docker` / `windows` skill 文档；本仓库不依赖它，单独 clone 可跳过）
- **Container name**: `docker compose up -d` 前先 `docker rm -f xihe-*` 清理残留
- **Native host boundary**: 日常 host 开发只允许 PostgreSQL 运行在 Docker；CP、Agent、Runtime、UI 必须由 mise 作为 Windows 原生任务启动。不要使用不带服务筛选的 `docker compose up -d`，否则会误启动后三个后端容器。
- **工作区 Docker 后端已冻结（PLAN-0612 M4 起门禁；PLAN-0618 起完全冻结，2026-11-01 用户裁定）**：开关 `XIHE_WORKSPACE_DOCKER_BACKEND` 默认 `disabled` ⇒ **`storageMode` 必填且无默认值**（缺 → `400 INVALID_REQUEST`），显式 `managed_import` 在创建时直接返回 `409 BACKEND_DISABLED`（先于任何行/execution spec 写入）；既有 docker 工作区的 materialize / Job 启动 / 上传 / imports / **会话与聊天**返回 `503 BACKEND_DISABLED`（fail-closed，不回退宿主），读面与 `PATCH …/execution-mode` 迁移出口保持可用。产品面（UI/CLI）在调用前必须显式提示不可用并指向 `direct_attach`，不得让用户走到容器创建才收到原始错误。契约见 [DEV-014](DEV-014-control-plane-architecture.md) §8b 与 [DEV-031](DEV-031-sandbox-backend-contract.md)；**测试面与默认值同批冻结（不再有 `test:e2e:host` 豁免）**，三面范围与解冻步骤见下方「docker 后端冻结范围」节。
- **Native host startup**: 使用 `mise run dev:host`；该任务先执行 `docker compose up -d --wait postgres`，再并行管理四个原生服务。`mise run dev:host:watch` 由 Node watcher 监督健康端点并在任务组故障后重启。
- **Native host shutdown**: 在运行 `mise run dev:host` 的终端按 Ctrl+C 清理原生任务，再执行 `mise run dev:host:stop` 停止 PostgreSQL。不要依赖残留 PID 或手工猜测进程。
- **Dev data reset**: 使用 `mise run dev:reset` 先查看 dry-run；确认本地数据可丢弃后才使用 `pwsh -File scripts/dev-reset.ps1 -Reset`。该命令会先备份数据库、重建项目卷并将 host workspace 目录送入回收站，不删除 Runtime device identity。
- **Startup latency**: CP/Maven 和 Runtime/Cargo 首次编译可能需要数十秒；端口出现前不应重复启动第二组任务。用 `/actuator/health`、`/internal/v1/agent/health`、`/health` 和 UI 根路径确认就绪。
- **配置生效顺序**: 日常 host 开发推荐优先级为启动环境变量 → `.env.dev` → ConfigService / UI Settings（配置归属速查见 DEV-003 §2）。若 Chat 使用的 model/provider 与预期不一致，先用 `scripts/dev-host-check-config.mjs` 或 Agent 启动日志确认来源，不要只改 UI。
- **Playwright 视觉审查规则**: 在推进 UI 截图前必须先完成一轮真实 chat（发送 → assistant 回复 → 截图）；视觉审查不能只看 accessibility snapshot，必须人工复核截图。
- **Agent MCP lazy init**: Agent 启动阶段不会连接 CP MCP；纯 chat 即使带 current workspace 也不触发工具发现，只有明确需要 Workspace tool 的请求才触发 MCP/Sandbox。当前最小边界按单默认 workspace，其他 workspace 不复用已发现的远程工具。
- **RAG embedding 未配置**: `embedding` provider 没有 API key 时，chat 会跳过 RAG enrichment；RAG ingest/search 明确返回 `503`，不会为每条 chat 发送无凭据的 embedding 请求。
- **Runtime 日志**: host 侧 `logs/runtime.log.<YYYY-MM-DD>`（按日滚动）；容器内 `xihe-container-runtime` 按日文件（`xihe-mcp-bridge` 已随 PLAN-0347 退役）；CP/Agent/UI 用稳定 `logs/<module>.log`，host watcher 用 `logs/host.log`。
- **Host E2E data/readiness**: `test:e2e:host` 每轮使用独立 PostgreSQL 和 host root，在 Playwright 前等待 Runtime `/ready`。成功、失败和中断都必须 teardown 并反向确认无本轮用户、Workspace、Session、ExecutionSpec、Sandbox 或文件残留；不得把长期 dev DB 作为 Host E2E 数据源。
- **Screenshot reproducibility**: A03 当前忽略 `*-snapshots/*.png`，本地 baseline 需要预先生成；`toHaveScreenshot()` 通过不等于人工 UI 审查通过，也不等于 fresh checkout 能复现视觉结果。
- **Runtime CWD 测试**: `dotenv_loader` 测试会临时切换 process CWD，测试 helper 已用 mutex 串行化；默认并行 `cargo test --lib` 可稳定运行。
- **Runtime per-request exec 延迟（PLAN-235）**: Workspace 操作经 Docker exec 单次往返，M0 spike 手工实测均值约 136ms（不可复现锚点，仅供参考）；高频批量操作若不可接受，以纯性能优化另行评估 HTTP 通道，不改变 operation core。
- **Runtime 后台 job 状态文件（PLAN-235）**: job 状态存于容器 `/tmp/xihe-jobs/<jobId>/`，容器重建即自然孤儿化；查询旧 jobId 返回 not found 属设计内行为，非数据丢失。

## docker 后端冻结范围（PLAN-0618，2026-11-01 用户裁定：完全冻结）

「完全冻结」= **产品面 + 测试面 + 默认值三面一起冻，解冻时一起解冻**（与此前 2026-10-31 的"产品面冻结、测试面豁免"不同，后者已 supersede）。

**历史口径留痕（2026-11-15 从 `AGENTS.md` 下沉；均已 supersede，勿作现状引用）**：2026-10-25 曾记为「Docker 执行后端代码内部同样冻结——可继续使用但不做功能修复」；另有两条曾被当真：~~「工作区 Docker 执行后端不受冻结影响，`managed_import` 仍以 docker 为唯一执行后端，默认新建工作区继续使用它」~~ 与 ~~「`test:e2e:host` 是本条唯一豁免」~~ —— 两者均被 **2026-10-31 裁定**收紧、并被 **2026-11-01 PLAN-0618** 完全冻结取代（**不存在「唯一豁免车道」**）。

**若确需改 Docker 分支代码**（`backend.rs` / `container_runtime.rs` / `executor.rs` 的 Docker 分支 / `environment.rs` / `sandbox/`）：descope 该子任务并另立计划，不在冻结期内顺手改。`xihe/workspace:latest` 的镜像供给**不再是产品首用前置**。

**冻结命令（禁止误启）**：`dev:full` / `dev:backend` / `test:e2e:compose` / `test:e2e` / `image:workspace:build` —— 这五条会拉起 Docker 全栈或构建工作区镜像，冻结期内一律不跑；要取证先走下方「解冻步骤」。

| 面 | 冻结后的行为 | 依据 |
|---|---|---|
| **默认值** | `storageMode` **无默认值**：`POST /api/v1/workspaces` 缺该字段 → `400 INVALID_REQUEST`（指向 `direct_attach`）；DTO/实体/环境视图的兜底值统一为 `direct_attach`；枚举值 `managed_import` **保留**（解冻要用），只改默认 | PLAN-0618 M2 决策 #7/#8 |
| **产品面** | 显式 `managed_import` 创建 → `409 BACKEND_DISABLED`（先于落库）；既有 docker 工作区的 materialize / Job / 上传 / imports → `503 BACKEND_DISABLED`；**chat 与 session 创建/发消息**同样 → `503 BACKEND_DISABLED`（BL-178）；UI 不提供"托管副本"入口、环境页显示冻结横幅；读面（environment、Job 列表/输出、import 查询、附件下载）与 `PATCH …/execution-mode` 迁移出口保持可用 | DEV-014 §8b、DEV-031 §7 |
| **测试面** | CP：6 条真依赖容器的用例标 `@Tag("docker-frozen")`，Surefire `excludedGroups=docker-frozen` **默认排除**（报告里是 filtered，不是 skipped，也不会伪装通过）；E2E：受影响的 spec 从批次剔除，恢复用 `--include-docker-frozen` | `plans/PLAN-0618-XH-docker-freeze-complete/evidence/m3-frozen-tests.md`（清单 + 每条理由 + 解冻后要验证什么） |

**解冻步骤**（按顺序执行，一处开关；文件与属性名写全，避免接手人再翻代码）：

1. **恢复测试基类的后端开关**：把这 5 个文件里的 `XIHE_WORKSPACE_DOCKER_BACKEND` 从 `disabled`（或删除该属性）改回 `enabled`：
   - `packages/control-plane/src/test/java/com/cc01cc/p/xihe/cp/AbstractH2Test.java:27`
   - `packages/control-plane/src/test/java/com/cc01cc/p/xihe/cp/AbstractIntegrationTest.java:42`
   - `packages/control-plane/src/test/java/com/cc01cc/p/xihe/cp/AbstractReusableIntegrationTest.java:46`（task-251 的复用上下文试点基类，91 个子类；2026-11-08 `9c432c333` 新增，不继承上面三个基类，解冻漏掉它等于 91 个类仍停在冻结态）
   - `packages/control-plane/src/test/java/com/cc01cc/p/xihe/cp/crossmodule/AbstractWireMockTest.java:32`
   - `packages/control-plane/src/test/resources/application-test.properties:38`（test profile 兜底键）

   另有 4 个单类自钉同值 —— `service/AgentPrincipalScopeUpgradeBehaviorTest.java:59`、`plugin/kv/PluginKvFeatureFlagTest.java:43`、`config/OnboardingFirstRunWithoutSeedTest.java:28`、`config/OnboardingSeededAdminLoginTest.java:32`：它们的用途是**与 `.env.dev` 的研发默认隔离**（不继承上面任何基类），不是冻结面，解冻时按需一并处理。

   这 4 条 lane 注释仍停在冻结前的措辞（写着「lane 需要 docker 后端可用」，而属性值在 PLAN-0618 M3 已翻成 `disabled`）：`AbstractH2Test.java:24-25`、`AbstractIntegrationTest.java:37-40`、`AbstractWireMockTest.java:27-30`、`application-test.properties:35-37`。解冻时连注释一起改回，否则下一个读代码的人会以为「注释与值相反是笔误」。
2. **放开冻结分组**：清空 `packages/control-plane/pom.xml` 里 `PLAN-0618 M3` 新增的属性 `<docker.frozen.excludedGroups>docker-frozen</docker.frozen.excludedGroups>`（Surefire 的 `<excludedGroups>${docker.frozen.excludedGroups}</excludedGroups>` 随之失效），或运行时覆盖：`mvn -o test "-Ddocker.frozen.excludedGroups="`。只想单独跑冻结组时用 `mvn -o test "-Ddocker.frozen.excludedGroups=" -Dgroups=docker-frozen`。
3. **恢复 E2E 收集**：给受影响批次加 `--include-docker-frozen`（PLAN-0618 M3 的 runner 开关；口径以 `m3-frozen-tests.md` 定稿为准），并按该文件逐条核对应恢复全绿的 spec（冻结清单 6 条 CP 用例 + E2E spec 列表都在里面）。
4. **产品面开关只用于解冻/取证**：`XIHE_WORKSPACE_DOCKER_BACKEND=enabled` 只在解冻验证或取证时注入，不写进 `.env.dev` 日常默认（见 `.env.example`）；恢复后 `POST /api/v1/workspaces` 才重新接受 `storageMode=managed_import`。

**测试面不可见项（2026-11-06 审计）**：`WorkspaceServiceCustomPathTest` 的**唯一**用例带 `@Tag("docker-frozen")` ⇒ **整类 100% 默认排除，且 `target/surefire-reports/` 里没有该类的 `.txt`**（Surefire 在执行前过滤，连 `Skipped` 都不计）。全量汇总只会显示"全绿"，查覆盖时**不要**把它当作已跑。恢复：`mvn -o test "-Ddocker.frozen.excludedGroups=" -Dgroups=docker-frozen`（先按上文解冻步骤 1 恢复后端开关）。其余 5 条冻结用例所在类还有别的用例，仍会出现报告（部分执行）。

> 冻结清单与理由只维护在 evidence（`m3-frozen-tests.md`），本文件不复制条目；新增/取消冻结必须同步该 evidence 与本节三面口径。

## host 车道全矩阵基建阻断（PLAN-0560 补跑发现，2026-10-28 登记；2026-10-29 PLAN-0578 定根因；PLAN-0579 修复；2026-10-29 PLAN-0564 P2 整批复跑收口）

- **状态：根因闭环 + 整批口径已恢复（2026-10-29）**。0579 修复的契约漂移/启动链问题在本轮复跑中未再复现；P2 在隔离栈取得首个可归因整批结果，并修掉了阻断 0F 的 test-infra 债。
- **原根因（保留历史）**：`mock-full` 不可跑不是 runtime 缺陷——是 `journey-b.spec.ts` `B1-fail-human` 断言旧契约（502 + 「沙盒未就绪」）与 PLAN-0557 `87f5986c` 的 503 `RUNTIME_UNAVAILABLE` 漂移 → 5 min 超时 + `serial` 跳过 B1-recover（唯一 runtime 重启点）→ 后续 runtime 依赖 spec 502/503 连锁。原「runtime 静默 exit 1」经 PLAN-0578 证伪为设计内 `taskkill /F /T`（`TerminateProcess` 语义）。
- **0579 修复（保持有效）**：① journey-b B1 对齐 503 `RUNTIME_UNAVAILABLE` 与现行文案；② `resolveRuntimeBinary()` 多候选解析 + 注入 `XIHE_RUNTIME_EXE`；③ B1 恢复改 `finally`/无条件（`ensureRuntimeUp`）。本轮复跑未见 502/503 级联。
- **P2 整批复跑（证据 `one/plans/PLAN-0564-XH-dev-debt-series/evidence/p2-host-e2e-baseline.md`）**：
  - `mock-full` 首跑（`--retries=0`，runId `host-1793278634179-43e0`）：**74 passed / 15 failed / 79 skipped（含 14 did-not-run）/ 0 flaky（22.9 min）**；15 失败全部可归因，**无一是 0579 根因复现**：5 例专用车道门控缺口（auth×2 / checkpoint-resume / saver-probe / plan0536）、2 例 fake-LLM 车道前提（plan0470/plan0550）、1 例 MXC 拓扑前提、1 例 spec 间状态污染源（`plan-0503` V4 旧 UI 断言写 instance 配置）+ 4 例污染级联（0507/0508/0470/0550 的 Agent rebind `missing_credentials`）、2 例待定性（provider-connection-keys 90s 超时 / workspace-import cancel 不前进）。
  - 已实施 test-infra 修复（不改产品代码，A03 `6b8ca57c` 20 文件）：`XIHE_E2E_AUTH_LANE` 透传 + 5 类车道/topology gate；`plan-0507` mobile 对齐 PLAN-0560 收敛入口；`plan-0503` V4 暂 skip（旧 testid 已由 PLAN-0523 退役，重写跟踪 **BL-137**）；`plan-0505` instance `llm-provider` 快照/恢复（**BL-136**）。
  - 修复后终版 `mock-full`：**82 expected / 0 unexpected / 0 flaky / 86 skipped（7.5 min；首跑 22.9 min，−67%；用例体 911.7→339.6 s、间隔 458.9→111.2 s）**；判据 = 0 unexpected + 0 flaky，skip/fixme 台账见该证据 §4.7/§4.12。
  - `real-full` 历史首跑（ProviderConnection fixture 前）：**73 expected / 5 unexpected / 0 flaky / 91 skipped（9.3 min，网络类错误 0）**；4 红为 BL-148 前置缺失、1 红为 BL-139 环境敏感；**该批不作 real 通过基线**。
  - **BL-148 fixture 已合入 develop（2026-10-30，merge `b3fd1730`；证据 one `plans/PLAN-0564-XH-dev-debt-series/evidence/bl148-real-lane-fixture.md`）**：分支链 `88f14bb7`（fixture）→ `e2ba0cc3` → `f151e503`（plan-0507 real readiness）→ `c8556535`（real-key 存在时 `trace=off`）；`--no-ff` 合入 `develop`，7 文件 +273/−46，ort 零冲突。分支期证据：mock 3-spec 6P/3S/0F；real chat-availability PASS、plan-0507 4/4 PASS、session-branch 目标用例 PASS；累计 8 次真实调用、无网络类错误。**D1-real 仍失败，见 BL-149**；real-full 仍未重跑、不作 real 通过基线。另 session-branch 第二个 real 用例 90 s 超时（多轮 provider 预算）仍未归因。

  - teardown：每轮反向断言（容器/卷/网络/端口/进程）全过；失败 run 的 host root 按设计保留待 3 天 prune，不视为泄漏。
- **本轮新登记（test-infra / 产品兼容债）**：**BL-135**（专用车道/拓扑前提 spec 未自跳过，整批混跑必红；已修）、**BL-136**（instance `llm-provider` 写入未复原 → rebind `missing_credentials` 级联；已修）、**BL-137**（plan-0503 profile-panel 重写为 ProviderHub 断言）、**BL-138**（provider-connection-keys 的 scope 流程重写）、**BL-139**（workspace-import cancel 负载敏感）、**BL-142**（plan0550 forced-failure seam + degraded 契约）、**BL-144**（UI reload 后 workspace 层 config 首屏 select 为空）、**BL-145**（plan-0348 整批顺序依赖，二分负结果）、**BL-148**（real lane ProviderConnection fixture；已合入 develop `b3fd1730`，real 基线仍待 BL-149 修复后重跑）、**BL-149**（PLAN-0439 sender 未保留 native+tools 显式拒绝契约；PLAN-0591 round-2 design `d2b34eb0` 已提交，待独立复审后开工）、**BL-143**（Agent readiness 180 s→30 s + 终态快速失败；已修）。
- **剩余待续项**：① `e2e-preflight.mjs` Windows `queryListeners()` 不枚举 dev/stack slot 端口（仅 e2e 段），stack-2..8 runtime 端口与 runtime 二进制锁可能漏检 → 证据 §5.1，建议另立小批；② 旧口径 `41P/0F/30S` 是 71 collected / 28 文件时代，当前 168 collected / 74 文件，**41 不再作为回归判据**；③ 历史保留物（`.tmp/e2e-host/host-1793234434260-08dc`、退出型 `xihe-ws-s3-*` 容器）非 e2e-carried，未清理，待空间复议；④ **BL-149 / PLAN-0591** native+tools 显式拒绝契约回归待独立审查与实施，期间 real-full 不作通过基线；⑤ session-branch 第二个 real 用例 90 s timeout 待判定（多轮 provider latency vs test budget）；⑥ **PLAN-0586 已完成**：合入 A03 `develop`（merge `febe06d1`，终版 mock-full 6.23 min / 82P / 86S / 0 unexpected / 0 flaky），one 侧已完成回写并归档 `plans/archive/PLAN-0586-XH-e2e-runtime-slim/`。

## IPv6 /64 掩蔽致认证回环豁免失效（PLAN-0566 T0.9 实证，2026-10-28 登记；已修复，PLAN-0571）

- **根因**：`AuthController.register` 把 `ClientIpResolver.resolve()` 已按 `cp.auth.login.ipv6-prefix-length=64` 掩蔽的桶键传给 `LoginAttemptService.checkAndRecordRegister`，`::1` 被掩蔽为未指定地址 `::`，`isLoopback()=false` → `register.exempt-loopback` 对 localhost 直连失效（jshell 探针 + `ClientIpResolverTest.ipv6_aggregatesTo64` 证实掩蔽本身为设计内行为，缺陷在"掩蔽先于豁免判定"的组合位）。
- **修复（PLAN-0571，2026-10-28）**：`ClientIpResolver.resolveClientIp()` 返回 raw 字面量 + 桶键，`checkAndRegister` 的豁免判定改读 raw（计数仍用桶键，公网 /64 聚合反爆破语义不变）；定向 25/25 + auth 集成 15/15 + host ratelimit 车道实证（直连 `::1` ×8 全 201 零 429，非回环 XFF 仍 429）。E2E 豁免口径由 PLAN-0566 按 D6 双栈（既有 `XIHE_CP_AUTH_*` 键 runner serviceEnv 注入）承接。

## 非管理员 UI 拉取 config/logging 403（PLAN-0566 T3.1 复跑发现，2026-10-28 登记；已修复，PLAN-0573）

- **现象**：非 ADMIN 用户触发的 `GET /api/v1/config/logging`（无 `layer` 参数）返回 403 `FORBIDDEN`（"Configuration domain is not readable"），浏览器 console 出现 `Failed to load resource: 403`。PLAN-0566 T3.1 复跑 `session-branch.spec.ts`（0566 worktree + develop `69d9c220`）时由严格 console 门捕获（trace：`GET /api/v1/config/logging` 403，带用户 JWT + 自身 `X-Workspace-Id`）。
- **根因**：`src/stores/config.ts` `INSTANCE_DOMAINS` 含 `logging`（:39），`CONFIG_DOMAINS` 过滤后仍包含它，`loadAllDomains()` 对每个域发 `GET /config/{domain}`；而 CP `ConfigService.isReadableByNonAdmin` 只放行 USER_WRITABLE/WORKSPACE_WRITABLE/explicit-only 域，`logging` 三者皆不在（`ConfigController:161` → 403）。UI 域清单与 CP 可读域元数据不一致。
- **影响**：非管理员会话里触发该拉取面的页面出现 403 console 错误；严格 console 门的 real spec（session-branch 等）被阻断。admin 会话不受影响（`isAdmin()` 放行）。
- **修复方向**：二选一——① UI 侧按角色/域元数据过滤可读域（`GET /config/{domain}/meta` 已提供 writability 信息）；② CP 侧将 `logging` 纳入非管理员可读（如属有意放开）。需先裁定哪个语义是对的。查重：归档区无同例（`round-19.md` 仅记录过 `api-request-templates` 的同类缺口，已修）。
- **修复（PLAN-0573，2026-10-28）**：用户裁定方案①改前端。M0 核实 meta 端点对不可读域非管理员**三层全 403**（`layer` 必填；instance 恒 403，user/workspace 走 `isLayerWritable`），不能作可读性来源；CP config 面也无域清单端点 → 落地方案 A：UI 静态域元数据 `isDomainReadableWithoutAdmin` 镜像 CP `isReadableByNonAdmin`（CONFIG_DOMAINS/INSTANCE_DOMAINS 全域比对，唯一不可读域 = `logging`；`pricing`/`context-templates` 不在 UI 清单无请求面），`loadAllDomains({ isAdmin })` 按角色过滤，admin 旁路与 CP 语义零改动。验证：session-branch 严格门复跑 **2 passed**（45.9s）；新增 `plan0573-config-domain-filter.spec.ts` 双会话验收 **2 passed**（V1 非管理员零 `logging` 请求 + console 干净，V2 admin `logging` 200 + instance tab 渲染）；单测覆盖全域分类镜像（27 passed）。

## Mock E2E ProviderHub 夹具债务（PLAN-0505 审查发现，2026-10-15 登记；已修：PLAN-0577，2026-10-29 合入 develop）

- **现象**：`e2e/mock/full-ui-acceptance.spec.ts` 的 ProviderHub-creates 用例在 develop 基线（e42d95c0）即红：点击 provider 卡片后 `provider-connection-modal`（连接表单）不出现，15s 超时。同轮 sidebar、message-search（PLAN-0401 evidence 已登记同族）、workspace-file、PDF、FileEditor 共 6 个红点。0505 的双端对照实证见 `plans/PLAN-0505-*/evidence/reports/plan0505-baseline-mock.log`。
- **影响**：mock lane 对 ProviderHub 表单类流程（创建/类型变更 UI 流）失去回归能力；0505 删除流的浏览器证据由 real lane `plan-0505-delete-impact.spec.ts` 承载（真实链路一次通过），不受影响。
- **修复方向**：独立小批次修 mock 夹具（route mock 与组件接线的对齐），修好后补删除流桌面/移动断言。真实链路回归不可因此省略（0505 复跑曾靠 real lane 逮住单测漏掉的对话框回归）。
- **PLAN-0560 复核（2026-10-27）**：develop `3516901b` 与 `plan-0560` worktree 双侧仍红，与 0505 同根（picker→connection form 打开链路），同族新增 `e2e/mock/provider-protocol-groups.spec.ts:133`（discovery select 选项缺失，同为 picker 表单链路）。另发现独立根因一例：`workspace-management.spec.ts:180` empty-state（`workspace-picker-empty` 断言；用例 `page.goto("/workspace")` 起于 `:177`）——router 守卫对 `/workspace/new` 执行 `writeTabWorkspaceId("new")`，而 helper 对任意 id 的 `GET /api/v1/workspaces/*` 一律返回 Mock Workspace，导致空态分支永不可达。三例均已在两侧复跑归因（`one/plans/PLAN-0560-*/evidence/m4-wave.md`）。全量 mock lane 并行 run 在两侧都大面积环境性 flaky（分支 17F / develop ≥25F，失败集互相重叠且含大量非 ProviderHub spec），逐 spec 串行为准。
- **修复（PLAN-0577，2026-10-29，合入 develop `b4f3f051`）**：8 例单进程串行复跑 **8 passed**（`--workers=1 --retries=0`）。根因分三类：① mock provider catalog 缺 `supportedApiTypes`/`defaultApiType`，组件 `resetForm` 读取即中断 picker→form 链路（ProviderHub、protocol groups）；② workspace 空态入口误用 `/workspace/new`，改为 `/workspace`，managed 创建按现行对话框不传 `executionMode`；③ 新增根因：未 mock 的 `/api/v1/chat/sessions/*/monitor` 经 dev 代理命中真实 CP 返回 401，触发全局登出，使 sidebar/message-search/workspace-file 依赖外部服务状态——已在 `helpers/auth.ts` 补 SSE 桩。两处过时断言按现行契约更新（discovery 四种模式见 PLAN-0438；managed 跳过执行模式），未放宽为纯删除：当时的「LiteLLM 目录」正向断言、退役标签仍拒绝；该值已于 task-1422 整体删除（discovery 现为 remote-models / curated / manual），相应断言随之移除。real lane `plan-0505-delete-impact.spec.ts` 补齐桌面 `1920x1080` + 移动 `390x844` 双视口、取消后服务端零变更读回，隔离栈 1 passed 并完成截图复核。并行 flaky（D4）未修，仍按逐 spec 串行口径。证据：`one/plans/PLAN-0577-XH-fixture-debt-batch/evidence/m1-mock.md`。

## PLAN-0505 审查次生回归 — 状态机守卫须双侧验证（已修复，供回溯）

- **教训**：为 `cancelDelete` 加 `deleting` 守卫（防中途取消吞错）时，成功路径调用的同一函数被守卫拦截，删除成功后确认对话框不关闭。单测未断言「成功后对话框关闭」而漏过；真实链路 spec（`plan-0505-delete-impact.spec.ts`）复跑一次逮住。
- **修复**：拆出无守卫的 `closeDeleteDialog()` 供成功路径（commit `a70d5425`），单测补断言。
- **规则**：破坏性操作的状态机守卫改动，必须同时验证守卫路径与既有成功路径两侧；UI 门禁类修复的真实浏览器回归不可省。

## PLAN-0505 D-1 判定修正 — 部分唯一索引可命中非前导列（已证伪，供回溯）

- 审查曾判定「`config` 表 `WHERE layer=? AND domain=?` 无法走索引，删除事务锁持有时间随表规模线性增长」。经 600k 行合成基准实测推翻：Postgres 对 partial index 的 `WHERE layer='user'` 谓词匹配后，可按非前导列 `domain` 做 Bitmap Index Scan（8.9ms，含 2KB config_value 堆取），4 次扫描合计 ≈36ms。删除路径无需 `(layer, domain)` 迁移（V72+ 备用）；证据与口径见 `plans/PLAN-0505-*/design.md` 技术债 D-1。

## PLAN-247 已修复边界

- Chat provider readiness 由 Agent 明确报告，CP 对 `unknown`/non-ready fail-closed；缺凭据不会创建 ChatRun、Message 或空 assistant。
- ChatRun、`Message.runId` 和 Idempotency-Key 持久化执行终态；断流且无法证明 provider 未执行时为 `ambiguous`，禁止自动重试。
- 普通 Chat 固定 `toolMode=none`，Agent 启动不做 MCP discovery；Workspace/tool 操作才按 workspace 懒加载 MCP，跨 workspace 复用会 fail-fast。
- provider catalog 只返回状态、模型能力和验证时间；ConfigAudit 的 provider secret 只保留 present/missing 与 fingerprint。

## PLAN-0327 已修复边界

- **stdio MCP 会话（PLAN-0347 起，替代 bridge）**：配置轮询失败（连接错/非 2xx/解析失败）返回 `Err` 并跳过该 workspace reconcile，**不得被当作"配置为空"停会话**；会话按 `(workspace, serverId)` 共享、FIFO 单飞，预算 3 次 + 退避 1/5/15s + 冷却 5 分钟（半开）；终止用容器内 `ps` 固定串 kill（`inspect_exec` pid 属宿主命名空间、EOF 不保证退出）；容器重建/evict 后会话表清理，首调/轮询惰性重建。原 bridge 生命周期问题（CHN-2/3/4）随之关闭。
- **CP→Runtime 调用超时（CHN-5）**：CP 端 `RestTemplate` 加 connect 2s / read 10s（该 bean 仅 CP→Runtime 调用点消费），Runtime 半死（TCP 可连不响应）不再悬挂 CP 请求线程；超时走各调用点既有显式降级（状态 `blocked`、文件/上下文 `Optional.empty`/`false`），无 host fallback。
- **工作区删除语义（STO-1）**：Runtime 清理移出事务、在提交后 best-effort 执行；失败记 `RUNTIME_CLEANUP_FAILED` 日志（含 stacktrace），DB 逻辑删除为权威，接口恒返回 `204`（与 OpenAPI 一致；旧实现返回未文档化的 `502`）。孤儿沙盒容器由 Runtime 启动期 `cleanup_orphans` 兜底。
- **Agent 配置（CFG-1/2/3）**：修复 llm-ready 守卫读死键 `effective`（改读 `status`），fail-closed 恢复生效；非必需域瞬断保留上一份有效值并在 `SyncReport.degraded` + 日志上报，不再整体替换缓存导致静默丢配置；user 层 `embedding`/`rag`/`agent-runtime` 覆盖随 run payload（`userOverrides`/`workspaceOverrides`）送达 Agent（`context-policy`/`user-preference` 无 Agent 读取点，不纳入）。

## PLAN-0328 当前残余

- **真实预算阈值**：H: 盘冷缓存实测仍为 2 PASS / 7 FAIL；建立、seal 与 100 文件 revert 延迟超过冻结阈值，不能改写为通过。证据：`plans/PLAN-0328-XH-change-safety-net/evidence/m3-revert-and-ui-2026-09-16.md` §8.3。
- **Full UI 上传/树刷新竞态**：workspace 初始 `loadTree` 在途时上传触发的刷新可能被静默丢弃；`full-ui-acceptance` 仍为 5 PASS / 1 FAIL。不得用手动 Refresh 冒充通过。证据：同一 PLAN evidence §8.3。
- **T3.10 审计不变量**：双路径落库及 revert 摘要无文件内容已验证，但 checkpoint×revert 合并矩阵仍待收尾。证据：`plans/PLAN-0328-XH-change-safety-net/evidence/m3-revert-and-ui-2026-09-16.md` §7。
- **T1.9 后置证据**：`headless`/后台/断线 `ask → deny`、`auto_review` 实现及其失败回退仍是后置/待补证据；当前只保留 seam 与 fail-closed 设计，不宣称已完成。证据：`plans/PLAN-0328-XH-change-safety-net/evidence/m1-reuse-and-answerer-2026-09-15.md`。

> UI 触发 revert 的账本来源已修正为 `source=ui`；不要再登记或声称存在未解决的 `source=cp` 缺陷。

## CP 全量测试的 `target/test-classes` 共享写竞争（2026-11-03 定位，已加运行时守卫）

- **现象**：CP 全量跑每次都有 10–14 个集成类报错，形状固定为 `No qualifying bean of type WorkspaceFixture` 或 `NoClassDefFoundError: Xxx$1`（而类文件确实存在），单跑同类全绿，且**每次中招的类不同**。两轮实测：`TerminalTransactionCoreIntegrationTest` 10E；`WorkspaceJobStartIntegrationTest` 13E + `AgentRagIntegrationTest` 1E。
- **根因（实测，不是 Spring Test context cache 污染）**：同一 `target/` 上有第二个 Maven 写者。证据链：① 全量跑（17:55:58–18:04:52，字母序）期间，`chat.DelegationTimeoutPropagationIntegrationTest` 的报告落在 18:03:19 的 policy 段中间——chat 包 4 分钟前已跑完 ⇒ 存在第二个 surefire 会话；② 单源增量触发的一次 `mvn -o -q test-compile` 会把 `target/test-classes` 清空再回填（567 个 class → t+2.4 s 变 0 → t+7.5 s 回 567），正在跑的 JVM 按路径懒加载类、按目录扫描组件；③ 测试源码里**唯一**的 `@Component` 就是 `WorkspaceFixture`（全仓仅此一处），所以扫描窗口只产出一个可观察症状：该类的 fixture 注入失败 ⇒ 全类 ERROR。context cache 只是把这一次坏掉的扫描留给建它的那一个类（`@DirtiesContext(AFTER_CLASS)` 下正好一类一个），因此**顺序本身不构成污染**：同 JVM 连跑三个"受害者" 29/29 全绿（2026-11-03 复现实验），而注入并发编译后同一套件立刻出现 `NoClassDefFoundError: TestDatabaseProvider$DatabaseRef` 等同类失败。
- **修复**：① `TestFixtureContextCustomizer`（`ContextCustomizerFactory`，经测试资源 `META-INF/spring.factories` 全局注册）在**配置类解析之前**为所有以 `CpApplication` 为配置的 Spring 测试上下文注册 `workspaceFixture` 定义（lazy）；扫描器遇到同名同类型的既有定义会判为兼容并跳过 ⇒ 不重复定义，且 fixture 一旦随上下文加载过就不再依赖目录列举（无需改任何测试类）；② `TestClasspathGuard` 在每次上下文创建时比对 `target/test-classes` 的指纹（文件数/字节数/最新 mtime），检测到重写就打印**一次**写明 cause 的横幅（不主动判红，避免把本来能过的类弄红）。
- **验证（红→绿，确定性复刻）**：`.tmp/ctx/fixture-vanish.ps1` 在首个测试类跑完后删除 `WorkspaceFixture.class`（= 扫描窗口缺失）——修复前 44 测试 **23E**，错误串正是 `No qualifying bean of type '…WorkspaceFixture'`；修复后 **44/44 绿** + 守卫横幅（`McpProxyControllerTest` 处打印）。
- **纪律**：临时验证（`mvn test -Dtest=X`）也必须独占 `target/`（另一个 worktree，或 `-Dxihe.build.suffix=-b`）。见 `packages/control-plane/AGENTS.md` §L2。

## Code

- **Jackson 2/3 混用**: CP 同时依赖 Jackson2（`com.fasterxml.jackson.databind`，如 `McpProxyController` 仍用 `fieldNames()`）与 Jackson3（`tools.jackson`）。3.x 新增 `propertyNames()`（返回 `Collection<String>`）；按所在模块的依赖对齐选用，禁跨版本混调
- **Jackson-2 `JsonNode` 不得出 wire**（PLAN-0633 C1，2026-11-02）：Boot 4 用 Jackson 3 序列化 HTTP，把 Jackson-2 节点直接放进响应 Map 或从 handler `return`，Jackson 3 会把它当普通 bean 内省，客户端收到 `{"array":false,…,"nodeType":"OBJECT",…}` 而不是文档本身（三处实证：`a1219a21` agent-principal 创建/列表、`a3e8d90a` 工作区 agents 列表、C1-1 `WorkspaceEnvironmentController` 的 `fileOperations`）。**唯一出口** = `cp/util/JacksonNodeExit.toDocument(...)`（或显式标量投影如 `path(...).asText()`）。两道门：静态 `Jackson2NodeWireScanTest`（含 `// jackson2-wire-ok: <理由>` 豁免，豁免会逐条打印且受预算约束）+ 运行时 `Jackson2NodeWireInterceptor`（挂在三个真 HTTP 测试基类的 `RestTemplate` 上，指纹判据 = 同时出现 `nodeType` 与 `array|containerNode|missingNode|valueNode`）
- **Jackson-2 `JsonNode` 不得入 wire（出站那条的孪生，2026-11-16 / task-67）**：同一处 Jackson 2/3 分裂在**入站**侧同样会炸 —— 若 `@RequestBody` 的参数类型（含其 record 组件）是 Jackson-2 `JsonNode`，Boot 4 用 Jackson 3 反序列化 ⇒ `InvalidDefinitionException: Cannot construct instance of com.fasterxml.jackson.databind.JsonNode (no Creators)` ⇒ **请求在 handler 之前就 500**，单测看不见（单测自己构造 record，从不过 mapper）。实测穿入站边界的 J2 类型**恰好 1 处**（`ScheduledTaskApiService.CreateRequest.payload`，`targetKind=job_dispatch` 因此长期不可用），已于 task-67 修复（入站换 `tools.jackson`、域内仍 J2、边界 `domainPayload(...)` 桥）并加静态门 `Jackson2NodeInboundScanTest`（ArchUnit 类型图判定，非源码正则：这是「类型图里有没有 J2 node」的类型问题，正则答不了）。**出站有门、入站此前无门 —— 这个缺口本身才是本条的落点。** 判据区分：J3 `JsonNode` 接请求体完全合法（`SkillController`/`ChatRunContinuationController` 就是），缺陷只在**版本用错**，故禁的是「J2 版本入站」而非「JsonNode 入站」。门只扫生产面（`test-classes` 已过滤），**已知盲区**：测试里的控制器若用 J2 绑定，MockMvc 同样用 J3 converter、同样抛该异常（实测 2026-11-16：J2 绑定抛异常、J3 绑定 200）⇒ 会响而非静默，但可能让本来正确的产品代码看起来红。
- **JSONB @JdbcTypeCode**: JPA 实体含 `columnDefinition = "jsonb"` 的 String 字段必须加 `@JdbcTypeCode(SqlTypes.JSON)`，否则 PG 报类型不匹配
- **ConfigClient URL 路径**（Agent `config_client.py`、Runtime `config_client.rs`）：CP 内部端点路径为 `/internal/v1/config/{layer}/{domain}`（注意是 `/internal/v1` 前缀；PLAN-049 T3 测试暴露过误用公开前缀拼接内部路径的 bug）。新增模块调用时确认路径为 `/internal/v1/config/...`

## 技术债（PLAN-0317 收尾登记）

- **账本权威纯度**（**2026-09-14 已修复，PLAN-0326 M1**）：原状：`operation_items` 两类写者（MCP 网关 `source=mcp` 与 SSE 中继 `source=agent`）抢同一行，中继靠 `findLatestOpenItem(toolName)` 启发式匹配。修复（写者模型 v3，决策 #8/#9）：**账本单位 = 通道事实**——中继按事件阶段经 `LedgerToolRecorder` 记 Agent 侧事实（`source=agent` 行），网关自建派发事实行（`source=mcp`），唯一键 `(operation_id, source, tool_call_id)`（V14），`toolCallId` 降级为跨通道关联键，启发式删除；同键同源重放幂等、跨源两行并存。
- **`runtime_jobs` durable registry**（**2026-09-14 已删除，PLAN-0326 M2**）：schema 与服务已建但无 writer/caller（PLAN-274 债务 #11）→ V14 drop 空表 + 删除三层代码；J-3/P1-10 立项时按需重新设计（不沿用 V3）。
- **Rust lint/format 预存问题**（**2026-09-13 已修复，PLAN-0323**）：原状：`cargo clippy --all-targets` 报 `type_complexity`、rustfmt 漂移 ~190 处 / 20 文件、门禁无 fmt 无 `--all-targets`、`format.sh` 吞错。现状：fmt 全量清零（208 处 / 22 文件，style-only `cbb6bbe`）；2 告警清零；门禁 `lint:runtime` = `cargo fmt --check && cargo clippy --all-targets -- -D warnings`；`format.sh` 三段 fail-fast；Rust 工具链 pin 1.97.1（`packages/runtime/rust-toolchain.toml` + mise `[tools].rust`）。**新登记**：`packages/agent` ruff format 漂移（42/85 文件待重排；`format.sh` 长期未执行），同类问题待独立批次。
- **容器侧改动生效条件**：修改 `container_runtime.rs` 后必须重建 `xihe/workspace` 镜像，否则沙盒内仍是旧二进制（PLAN-0317 实测曾据此误判）。
- **UI toast 基础样式缺失**（2026-09-13 由 PLAN-0323 验证发现；**2026-09-14 已修复，PLAN-0325**）：原状：`vue-sonner/style.css`（含 `[data-sonner-toaster]{position:fixed}`）从未被导入（全仓零引用；JS bundle 仅设置 `data-sonner-toaster` 属性、无内联 CSS）→ toaster 无定位样式，toast 以未样式化元素落文档流底部（实测 `rect.y=1080` 视口外、`position: static`），全应用 toast 反馈实际不可见。修复：`packages/ui/src/components/ui/sonner/Sonner.vue` 显式 `import "vue-sonner/style.css"`；浏览器复验 = 真实时间用例 `toBeInViewport()` 通过 + 截图可见（`sse-liveness.spec.ts`，`.local/plan-0323/` 留档）。
- **存量盘点入口**：调用链/审批/物化/SSE 未闭环项与去向以 workspace `plans/PLAN-0318-XH-call-chain-audit/evidence/call-chain-audit-2026-09.md` §9 活表为准；跨来源（审计/缺口审计/挂起项/架构收敛）统一总表见 `internal/A03-xihe/docs/xh-backlog-and-debt.md`（本文件技术债段为项目侧入口，三者互为补充）。

- **effective-cap 读面的组织单元授权来源不可见（2026-11-21，task-56 定性；用户裁「不做」）**：`org_unit` 授权能算进 `effective-cap`，但读面 `provenance` 只覆盖 durable `grants` 行（合成行 id 恒 `null`）⇒ 列不出来源；按用户 18:36 裁定取选项 3 记缺口、不扩字段（选项 1「滤 null 止血」仍按 task-57 落）。将来若要显示「来自组织单元 X 的角色 Y」，须另立卡请用户点头。

## 工具能力门与多模态输入残余（PLAN-0591 收尾登记，2026-10-31）

- **能力门已闭环（BL-149）**：工具能力下沉为 catalog `supportedApiTypes[].capability.tools`（`catalogRevision=v2`），不支持的 apiType 在 dispatch 前以 `LLM_TOOL_ROUTE_UNSUPPORTED` 显式失败（`attempt=0`、0 `tools/call`、0 文件）；契约见 `spec/capability-gate.md` 与 `spec/protocol/provider-api-types.md`，证据见 `plans/PLAN-0591-XH-provider-tool-capability/evidence/`。
- **模型级 capability 残余（未立项，需新 BL）**：同一 apiType 下个别模型不支持工具的情况不在能力门内，仍由 provider 400 → `LLM_REQUEST_REJECTED` 兜底；翻转或细分到模型级需先跑 PLAN-0591 `evidence/m0-hypotheses.md` 的 E2/E3 实验。
- **多模态图像输入已实现（PLAN-0605，2026-10-31；原缺口登记已关闭）**：CP 在 dispatch 中下发 `images[]` 引用（仅 `attachmentId/mimeType/sizeBytes`，无字节），Agent 经 run 绑定 internal 路由 `GET /internal/v1/attachments/{id}/content?runId=` 按需取字节、内存组 data URL，再由 `openai-chat-completions` 渲染器**后置变换**为 content parts（`text` + `image_url`）；能力门按 catalog `supportedApiTypes[].capability.vision`（`catalogRevision v3`）在出网前判定，`vision=false` 时 `LLM_VISION_ROUTE_UNSUPPORTED` 且四路 0 外呼。真实验收：`qwen3.8-omni-flash` 单次正例返回「红色圆形」描述；V5 浏览器 fake LLM 0 调用。契约见 `spec/capability-gate.md` §2a 与 `DEV-013` §5.4，证据 `plans/PLAN-0605-XH-multimodal-image-input/evidence/m3-real-vision.md`。**残余**：首批仅 `dashscope-qwen/openai-chat-completions@1` 为 `vision=true`（其余 provider 待证）；模型级 vision 差异仍走 provider 400 兜底。
- **Bailian key 按模型授权（2026-10-31 M4b 更正）**：`GET /compatible-mode/v1/models` 200（184 条）**不代表**有权调用——授权按模型授予。实测 `qwen3.8-omni-flash` 可调用（product 路径 chat `succeeded`、assistant 53 字符；直连 vision 200 返回图片描述；直连 embedding `tongyi-embedding-vision-flash-2026-03-06` 200/768 维），而 `qwen-plus`/`qwen3.8-flash`/`cmaas-qwen3.8-flash` 直连仍 `403 Model.AccessDenied`（产品侧正确映射为 `LLM_CREDENTIALS_INVALID`）。早期「环境权限阻塞」结论作废；**残余**：授权模型清单未文档化，换 provider/模型前需先确认授权集（证据 `plans/PLAN-0591-XH-provider-tool-capability/evidence/m4-real-lane.md` §3/§3b）。
- **百炼文本 embedding（1024 维）未接入（backlog，PLAN-0606 M0 结论，2026-10-31）**：账号已授权 `qwen3.7-text-embedding-flash`（compatible-mode `/embeddings`，实测 200、**dim 1024**），但 RAG 索引 `document_chunks` 由 Agent 运行时建 `vector(768)` 且无 Flyway 迁移，catalog 只有 `dashscope-multimodal-embedding@1`（`tongyi-embedding-vision-flash-2026-03-06`、768 维、host 钉原生 API）。接 1024 维必须同时改索引维度（需迁移/重建）或依赖未验证的 `dimensions=768` 入参，且需改 CP/Agent/store 至少 5 处硬编码；本计划已按 backlog 关闭并保留冻结设计（见 `plans/PLAN-0606-XH-dashscope-text-embedding/design.md` §7 与 `review/`）。**重新立项前置**：先证明 `dimensions=768` 可用（1 次真实调用）或先立索引维度迁移计划。
- **e2e 用例体格式漂移（存量，非 0591）**：`packages/ui/e2e/real/*.spec.ts` 在 0591 分支基线（`72a2d542`）上有 45 个文件未过 `oxfmt --check`，均非本计划改动文件（本计划 UI 改动 4 文件定向 `oxfmt --check` 通过）；漂移来自分支相对 develop 落后（develop 的 0586/0602 已重排用例体），合并后自然收敛。
