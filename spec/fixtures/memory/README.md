# Memory evaluation fixtures

本目录冻结记忆写入、隔离、删除、失效、过期、dedupe、冲突、敏感类与预算的可回放样例。
它只做回归基线，不是产品验收分数，也不复制第二套记忆模型。

## 文件

| 文件 | 内容 |
| --- | --- |
| `manifest.json` | 版本、字段映射、覆盖矩阵、预算口径与已知差集 |
| `evaluation-cases.json` | 固定输入、期望结果、当前观察结果与断言入口 |
| `verify.mjs` | 无第三方依赖的结构、覆盖与引用自检 |

## 读取约定

- 文件编码 UTF-8，JSON 遵循 RFC 8259；未知字段由 Java runner 显式拒绝。
- 每个 case id 稳定且唯一；改变输入或期望必须新增 id。
- `mode=match` 要求当前读数等于 `expect`。
- `mode=observed-gap` 要求当前读数等于 `observed`，并与 `expect` 明确不同。
- `observed-gap` 不是通过背书；它只防止实现缺口被误读成已落地。
- 抽取用例使用测试内 `literal-remember-prefix-v1`，不调用真实模型。
- 所有 fixture 只在一次性 PostgreSQL 17 测试库重放，不连接开发库。
- 用例通过数不能当作记忆质量分数，也不替代 `task-1917/1931` 的产品验收。

## 字段映射

| fixture 字段 | 持久化映射 |
| --- | --- |
| `owner` | `memories.owner_kind` 与 `user_id` / `principal_id` |
| `state` | `memories.lifecycle_state` |
| `origin` | `memories.origin` |
| `content` | `memories.content` 与服务端 `content_sha256` |
| `expiresAt` | `memories.expires_at` |
| `memoryKind` | `memories.memory_kind` |
| `injectable` | `memories.injectable` |
| `conflictGroup` | `memories.conflict_group_id` |
| `supersedes` | `memories.supersedes_memory_id` |
| `refs` | `memory_refs.ref_kind` / `ref_id` |

## 运行

结构自检（无第三方依赖）：

```powershell
node spec/fixtures/memory/verify.mjs
```

真实 PG 回放（Control Plane 测试栈）：

```powershell
cd packages/control-plane
mvn -o test "-Dxihe.target.dir=G:/zeotmp/task-1919-memory-eval/mvn-target" "-Dtest=MemoryEvaluationFixtureTest"
```

或从 A03 根使用单树锁包装器：

```powershell
node packages/xhkit/src/cp-test-run.mts "-Dxihe.target.dir=G:/zeotmp/task-1919-memory-eval/target" "-Dtest=MemoryEvaluationFixtureTest" test
```

## 失败定位

runner 的断言消息包含 `case id`、`memory alias` 与 fixture 生成的稳定 UUID。
引用失败还会包含 `ref_kind + ref_id`，因此不需要靠日志猜是哪一条记忆。

## 当前已知差集

- 同槽新值还没有 supersede 写链，两个显式写入会同时保持 active。
- 删除 `memory_refs` 行不会把记忆转成 `invalidated`。
- `expires_at` 已存储，但没有清扫或注入过滤。
- `memory_kind=credential` 与 `injectable=false` 尚未参与注入门。

这些条目在 `manifest.json` 的 `knownGaps` 与对应 case 的 `gap` 中重复登记；
实现落地后应改为 `mode=match`，而不是删除失败证据。
