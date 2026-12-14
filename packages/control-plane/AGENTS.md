# Control Plane 包指南

## 定位与技术栈

Control Plane（CP）负责公开 API、认证/租户边界、策略与审批、Chat/MCP 编排、Workspace Job 生命周期、Audit 读面，以及 Runtime/Agent 客户端调用。

技术栈：Java、Spring Boot、Maven、PostgreSQL、Flyway、JPA、Spring Security、springdoc。具体版本以 `pom.xml` 与 BOM 为准，不在本文件抄数。

完整架构与 API 说明：
[DEV-001](../../docs/i18n/zh-Hans/DEV-001-system-architecture.md)（系统架构）、
[DEV-002](../../docs/i18n/zh-Hans/DEV-002-developer-guide.md)（开发与构建）、
[DEV-003](../../docs/i18n/zh-Hans/DEV-003-config-management.md)（配置管理）、
[inventory.md](../../docs/api/inventory.md)。

## 源码布局

`src/main/java/com/cc01cc/p/xihe/cp/` 下按能力边界组织（无独立 `agent/` 包，Agent 适配位于所属能力包）：

- 核心主链路：`policy/`（分层策略/Tool Face）、`chat/`（ChatRun/SSE/审批/checkpoint）、`mcp/`（MCP 代理与工具面）、
  `operation/`（Workspace Job）、`event/`（Workspace 事件与 SSE 扇出）、`runtime/`（Runtime 客户端）、`context/`、`provider/`、`oauth/`、`config/`。
- 跨能力基础：`service/`、`entity/`、`repository/`；其余能力包：`audit/`、`auth/`、`channel/`、`checkpoint/`、`controller/`、
  `credentials/`、`crypto/`、`files/`、`importjob/`、`log/`、`logging/`、`observability/`、`plugin/`、`rag/`、`scheduled/`、
  `skill/`、`status/`、`telemetry/`、`timeout/`、`usage/`、`util/`。
- 测试位于 `src/test/java/`（按同名领域包组织，跨模块在 `crossmodule/`）；proposed SPEC 见 `../../spec/`，当前实现以代码、OpenAPI 与 DEV-001 为准。

## 命令与构建隔离

```bash
mvn -o test -Dtest=ApprovalServiceTest
mvn -o -q test-compile
mvn -o -q checkstyle:check
mvn -o -q test "-Dtest=CpArchitectureRuleProbeTest"
mvn -o -q test "-Dtest=CpArchitectureTest"
```

- **Checkstyle 绑在 `validate` 相位**：上述每条命令均自动过 checkstyle（基线 0 违规，不得未经裁定降级或全局抑制）；完整 `mvn -o test` 留测试波次/里程碑。
- **单目录独占写者**：Maven 无锁，严禁两个并发 `mvn` 共享同一 `target/`（会静默互覆盖造成假绿/假红，由 `TestClasspathGuard` 兜底）。
  同 checkout 并行用独立目录 `"-Dxihe.target.dir=<tmp-dir>/cp-build-a"` 或 `"-Dxihe.build.suffix=-b"`（`xihe.target.dir` 优先）。
- **L2 runner**：全量 runner 原为 `node packages/xhkit/src/cli.mts l2 run-shards`（已随 `packages/xhkit` 退役），仓外的 mock 分片 runner 也已退役；现行 mock 入口是一次 `mise run test:mock`（`packages/ui` 内单次 `playwright test`，报告直写rnance/run-mock-shards.mjs`），real 车道用 `mise run test:e2e:host:real`。
  （设 `$env:JAVA_TOOL_OPTIONS = "-Xmx4g"` 并先 `ff-only` 钉住 HEAD）。有效性看 `clean-sequential-result.json` 的 `ok=true`、`coverage.ok=true`、
  `headStable=true` 与环境白名单差集为 0；`ShardPartitionTest` 落 shard B，单跑 A 不算验证分区。
- **worktree Python 环境**：跑 `ContextEventReadContractIntegrationTest` 在 worktree 内必须显式传 `-Dxihe.context.python=<主检出 .venv 的 python>`（缺 `.venv` 会直接失败而非 skip）。
- **Native 与 ArchUnit**：Native profile 仅 `native-build` / `native-test-probe` / `native-aot`（无 `nativeTest`）；
  `CpArchitectureTest` 严格检查生产代码（报告落 `target/cp-architecture/baseline.json`），禁为求绿删导入或冻结豁免；POM 不引入 PMD。

## API、迁移与跨层契约

- 公开接口统一 `/api/v1` + Bearer 认证 + `TenantContext` + RFC 9457 Problem Details（含 `code`、`requestId`）；服务间接口 `/internal/v1` + Bearer service auth，禁混用。
- Branch-aware context：internal snapshot 接受 `?branchId`/`?runId`（并存冲突 409、缺省 root），events 请求体禁带 `branch_id`；
  read/replay 用显式 read DTO（`ContextEventReadView`），不直接返回 Entity。
- Route、OpenAPI、inventory、SSE/AgentEvent、Flyway durable record 须同波次同步；跨协议改动按 `xc-cross-cutting-checklist` 对齐。
- **Flyway 迁移三条铁律**：
  1. 迁移号按**合并那一刻 `develop` 最大号 + 1** 分配（`out-of-order` 未开），合并前复核主干/worktree/`flyway_schema_history`，号段不回收。
  2. 已并入 `develop` 的 `.sql` 严禁改动任何字节（含注释/格式，防 checksum mismatch）；`git log --oneline develop -- <file>` 非空即只读。
  3. 迁移改名/改号后必须 `clean` 再测，防增量构建残留旧号 `.sql` 导致 `42P07`。
- **Provider 与凭据**：连接绑定单一 API Type，模板发布修订不可变，Chat-only 对 `operation=chat` fail-closed；
  `llm-provider` profile 按层选 owner 无隐式 workspace→user 回退（`userId` 空 409）；`provider_connections` 只存 `credential_id`，引用中删除返回 409 `CREDENTIAL_IN_USE`。

## 实现边界与安全

- **CP 包结构**：新代码「能力切片优先」，技术层只收跨能力 `entity`/`repository`，由 `CpArchitectureRules` + `CpModuleAssignment` 兜底；`architectureprobe` 单文件包必须在 `CpApplication` 扫描面之外。
- **权限面先定能力原子**：可见性/受众/操作面在 `PermissionAtomCatalog` 求值，**禁** `isInstanceAdmin()` 类角色名特判；新面同批定义默认授予集与命中来源审计。
- **配置域、元数据与锁定**：`{domain}` 权威是 `ConfigService.DOMAINS`；source/locked/writable 由 `ConfigService.meta` 统一计算；
  生效链 `env > lock > workspace > user > instance > code`；env 锁返回 409 `CONFIG_ENV_LOCKED`，管理员锁返回 409 `CONFIG_KEY_LOCKED`
  （仅 `/api/v1/config-locks` 可写，全部 ADMIN，403 不带键名，审计不记值；job-policy 两键不可锁）。
- **MCP 授权**：CP 管 OAuth 凭证/策略，用户直连 MCP mutation 与 Agent-mediated approval 是不同路径，Fake OAuth/MCP 通过 ≠ 真实链路完成（`DEV-001` / `DEV-024`）。
- **Chat RAG 与审计**：仅未转义 `xh.rag_context` 数据槽触发 authenticated profile 解析，失败沿 Run/SSE 收敛；policy/audit 禁写原始 arguments/secret（preview 仅 ≤4096 有界截断，不参与授权）。
- **状态机与调用**：禁绕过状态机直接写状态表；CP→Runtime/Agent 调用显式超时与错误，禁 host fallback；禁固定 `sleep` / `Thread.sleep`。
- **Jackson-2 `JsonNode` 不得出 wire**：唯一出口 `cp/util/JacksonNodeExit.toDocument(...)`（或显式标量投影），由 `Jackson2NodeWireScanTest` + `Jackson2NodeWireInterceptor` 守门（见 `DEV-018`）。

## 验证与权限

- 优先跑受影响测试、checkstyle 与契约测试；新增 API/SSE/Flyway/认证边界须同步测试与 inventory。
- 允许修改本包源码、测试与构建配置；新增依赖、协议/架构变更与生产操作须先获批准。

父级指南：[`A03-xihe/AGENTS.md`](../../AGENTS.md)。
