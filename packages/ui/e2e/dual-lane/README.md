# 双侧轨迹对账（dual lane）

同一串请求在两条车道各跑一遍，逐条比 `method` + 归一化 path + `status` + 响应顶层键集合；diff 非空 ⇒ 用例红。
两侧放进同一个脚本、同一次执行，回答的是「两侧各自绿 ≠ 两侧一致」。

## 1. 判据

| # | 判据 | 报错前缀 | 例子 |
|---|---|---|---|
| ① | 请求集合一致 | `REQ-MISSING-IN-<SIDE>` | mock 打了某条列表、契约没有这条 |
| ② | 同一请求 `status` 一致 | `STATUS` | `mock=200 contract=404` |
| ③ | 响应顶层键集合一致 | `KEYS` | `mock=[agents] contract=[principals]` |

顶层键集合口径：

- 对象 ⇒ 排序后的属性名；
- 数组 ⇒ `["<array>"]`，元素键另存 `itemKeys`，默认不参与判据；
- 非 JSON / 空 body ⇒ `null`，与空对象严格区分 —— 否则「没读到」会被当成「形状一致」。

归一化：路径里 uuid、纯数字、`workspace-1` 这类夹具 id 一律换成 `{id}`；
query 丢 `locale` / `_` / `t` / `ts` 等易变键，只把 `*id` / `*Id` 参数的值归一成 `{id}`
（否则 `?page=2` 会被写成 `{id}`，门就看不见分页差异），最后按键排序。

## 2. 运行

```bash
cd packages/ui
node e2e/dual-lane/selftest.mjs                            # 纯函数自测，24 例，秒级
node e2e/dual-lane/run.mjs --case resources-agents          # 绿路径：mock ↔ 契约，diff 空 ⇒ exit 0
node e2e/dual-lane/run.mjs --case resources-agents --mutate principals=agents   # 反例：exit 1
```

真栈车道要一栈加一个 token：

```bash
node e2e/dual-lane/run.mjs --case resources-agents \
  --real-base-url http://127.0.0.1:12631 --workspace-id <真栈 workspace uuid>
```

- token 从环境变量 `XIHE_E2E_TOKEN` 读，也可 `--token`；不要写进命令行，会进 shell history。
- `--workspace-id` 把用例里的夹具 id `workspace-1` 换成真 uuid。不换的话真栈只会回 404/400，
  那是**输入不同**而不是形状不同；输入不同必须显式登记，不能当成形状一致。

产物默认落仓库根的 `.tmp/xh/dual-lane/`（gitignored）：
`mock-<case>.json`、`contract-<case>.json`、`diff-<case>.txt`；目录可用 `--out-dir` 改。

## 3. 反例

把 mock 侧个人主体响应的顶层键 `principals` 改名成 `agents` 跑一次：

```text
- 用例: resources-agents
- 左侧: .tmp/xh/dual-lane/mock-resources-agents.json
- 右侧: .tmp/xh/dual-lane/contract-resources-agents.json
- 结论: 不一致（1 条）

KEYS      GET /api/v1/agent-principals  mock=[agents] contract=[principals]
```

⇒ `exit 1`。去掉 `--mutate` 后回到「一致（diff 为空）」`exit 0`。

反例开关长在**录制侧**而不是比对侧：比对面（契约 / 真栈）是权威，改它等于改判据。
要证明「闸会红」，必须让被测的一侧出错。`--mutate from=to` 只改该响应的**顶层**键，正是判据 ③ 的粒度。

## 4. 用例

当前只有一条：`resources-agents`，覆盖个人主体与工作区绑定两面。
加一条 = 在 `cases.mjs` 里加 `calls`（要打什么）、`stubs`（mock 回什么）、`compare`（判哪些路径）。

mock 车道的桩来自 `e2e/mock/agent-principals.spec.ts` 的 `route.fulfill` 原文；
工作区响应按 `spec/protocol/http/openapi.yaml` 的 `WorkspaceAgentListResponse` / `AgentPrincipalListResponse` 补键名。

## 5. 文件

| 文件 | 作用 |
|---|---|
| `normalize.mjs` | 归一化（path / query / 顶层键集合），两条车道共用 |
| `cases.mjs` | 用例注册表：`calls` + `stubs` + `compare` |
| `lanes.mjs` | mock 桩服务、共用录波器 `recordHttpLane`、反例开关 |
| `contract.mjs` + `openapi-shape.py` | 契约车道：从 `spec/protocol/http/openapi.yaml` 推 status 与顶层键（PyYAML） |
| `diff.mjs` | 三条判据的比对器（纯函数 + CLI，可单独比对任意两份轨迹） |
| `run.mjs` | 编排：录 mock → 录契约 → diff → 写报告 → 退出码 |
| `selftest.mjs` | 24 例夹具：归一化、键集合、三条判据各自会红 |

## 6. 边界

- mock 车道是本地桩服务，不是浏览器：判据是 HTTP 形状（method / path / status / 键集）。
  要验「页面真的那样调」属于更上一层的 E2E，不在本闸口径内。
- 真栈车道要登录态、一栈、真 uuid，按需跑，不进自动化流水线。
- 未接入 `mise` / `validate`：接入属门集分档。拿到真栈一轮绿加一轮红的读数之前，
  这条闸只证明「桩 ≈ 契约」。

## 7. 与既有门的关系

- `check:openapi`（`validate-openapi.mts`，含 redocly lint）、`RouteContractParityTest`、
  `OpenApiDuplicateKeyTest` 管契约自身与「契约 ↔ 路由表」；它们不看响应体形状，也不看 mock。
- mock 车道的 `pageFailures` 门管 console / pageerror / 非预期 4xx；它不比对形状。
  两侧不一致（mock 有桩、真栈 404）从这两类门的缝里都看不出来，这正是本闸存在的理由。
