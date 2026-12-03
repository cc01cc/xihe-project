# MoonBit CP HTTP slice research（task-1765）

> 结论先行：MoonBit 原生 `moonbitlang/async` HTTP server 可以真实监听端口并返回契约形状，
> 不需要 Node.js/JS FFI。研究切片只实现 `health`、`status`、`version` 三个只读面，
> 不是第二套生产 CP，也未接入 Java、Go、Agent、Runtime、UI、安装器或 workspace gate。
> 代码位置：`A03-xihe/packages/control-plane-moonbit/`。
> 跨语言矩阵、成本与 `NOT ADOPTED` 决策见
> [moonbit-cp-compatibility-cost.md](moonbit-cp-compatibility-cost.md)。

## 工具链与可复现

- `moon 0.1.20261126`（`ccd306a`，2026-11-26）。
- `moonc v1.0.0-rc1+3c0520448`（2026-11-26）。
- `moonrun 0.1.20261126`（`ccd306a`）。
- 依赖固定为 `moonbitlang/async@0.22.11`。
- 工具链安装在 workspace 内 `.toolchain/`，安装脚本阻断用户 PATH 写入并复核 PATH 未变化。
- 官方版本化下载 URL 当前返回 403，只有 `latest` 通道可用；bootstrap 安装 latest 后
  强校验精确版本，版本漂移直接失败，不静默改用新工具链。
- Codex 启动环境可能看不到已刷新的用户 PATH；脚本发现顺序为
  `XH_MOONBIT_HOME` → 包内 `.toolchain` → `MOON_HOME` → `$HOME/.moon` → `PATH`。
- 用户级 `$HOME/.moon` 已存在同版本安装；可用 `XH_MOONBIT_HOME` 手动引用，无需改系统 PATH。
- 已用 `XH_MOONBIT_HOME=$HOME/.moon` 实测 build 与 smoke；用户安装缺 registry 时先执行
  其自身 `moon update`，之后 5/5 单测与 9/9 smoke 均 PASS。
- 当前工具链消费 `moon.mod` 与 `moon.pkg`；任务中的 `moon.mod.json`/`moon.pkg.json`
  只能视为 manifest 名称，JSON 形式不被当前工具链读取。

复现入口：

```powershell
./scripts/bootstrap-toolchain.ps1
./scripts/build.ps1
./scripts/smoke.ps1
```

## 真实实现

- `GET /api/v1/health`：公开 200，返回 `status/service/timestamp`。
- `GET /api/v1/status`：静态 Bearer 研究门；返回 `degraded`、`research:true` 与服务列表。
- `GET /api/v1/version`：静态 Bearer 研究门；`commit` 来自 `XH_MOON_CP_COMMIT`。
- 缺 build metadata 时 `commit` 为 JSON `null`，`status` 明确标记 metadata missing。
- 错误返回 `application/problem+json`，字段为 `type/title/status/code/detail/requestId`。
- `X-Request-ID` 支持请求头透传，否则生成 `req-<epoch-ms>`。
- `XH_MOON_CP_MAX_REQUESTS` 为正数时，服务在固定请求数后关闭 listener 并正常退出。

## 语言边界实测

### HTTP 与并发

- `moonbitlang/async/http` 提供原生 `Server`、`accept`、`read_request`、
  `send_response`、`write`、`end_response` 和 `close`。
- 原生 target 可直接构建 Windows `main.exe`，没有 JS/Node 适配层。
- 切片采用一连接一请求的串行 accept 循环；未实现 keep-alive 复用。
- 本轮没有做并发压测，也没有证明高并发行为；不能把“HTTP 可监听”扩写成“并发已验收”。
- `moonbitlang/async` 包含 signal 包，但本切片未接 OS signal 生命周期；
  已测的 graceful shutdown 是 bounded request count，不是 Ctrl+C/Ctrl+Break。

### JSON 与契约映射

- JSON 由 `moonbitlang/core/json` 的 `Json` 构造与 `stringify` 生成。
- OpenAPI 的 `health` 与 `status` 200 响应没有命名 schema，`version` 是 inline schema；
  本轮没有 OpenAPI codegen，三个响应 DTO 均为手写并逐字段验收。
- 跨语言共享类型前，应先由契约 owner 决定是否补命名 schema，不能在 MoonBit lane 反向改 spec。

### 字符串、整数与时间

- `StringView::data()` 返回底层完整字符串，不是当前切片；取切片内容必须用
  `StringView::to_owned()`。本轮 401 曾因误用 `data()` 暴露该边界。
- `Int64` 混合算术要求字面量带 `L`，否则常量会按 `Int` 推导并产生类型错误。
- `@env.now()` 提供 epoch 毫秒；ISO 8601 由切片内 civil-date 转换生成，不依赖第三方日期库。
- `UInt64` 转 `Int64` 使用 `reinterpret_as_int64()`，旧 `to_int64()` 已弃用。

### 错误、FFI 与打包

- HTTP 错误 envelope 由应用层显式构造；没有框架级 problem middleware。
- 端口冲突由 `@socket.TcpServer` 抛错，主函数捕获后打印 `server failed` 并以 2 退出。
- 本切片没有 C/JS FFI，也没有引入 Java/Go 生产依赖。
- release 原生可执行文件大小：621,568 bytes。
- MoonBit 源文件 3 个、404 行；`app.mbt` 299 行，`app_test.mbt` 65 行，`main.mbt` 40 行。

## 验收读数

- 包内 `.toolchain/` 从官方 latest 通道安装成功；精确版本校验 PASS，用户 PATH 未变化。
- 不设置 `MOON_HOME` 时，`build.ps1` 与 `smoke.ps1` 可只依赖包内工具链运行。
- `moon check --deny-warn --target native`：PASS；暖态 63 ms。
- `moon test --target native`：11/11 PASS（含共享 JWT fixture 26/26）。
- `moon build --release --target native`：PASS；暖态 2,631 ms。
- 真实监听 smoke：6 个 HTTP/JSON/envelope 用例 PASS。
- 负例：bounded shutdown PASS；缺 build metadata PASS；端口冲突 PASS。
- 汇总：9/9 PASS，结果文件 `conformance/results/http-basic.json`。
- JWT/HS256 runner：`scripts/jwt-conformance.ps1`，共享 auth-policy fixture
  26 例 PASS，结果文件 `conformance/results/jwt-fixtures.json`。

## JWT/HS256 切片

- 依赖 `gmlewis/sha256@0.18.3` 与 `gmlewis/base64@0.16.15`；二者是 HMAC-SHA256
  与 base64url 的最小实现，不引入 JWT 框架或 PostgreSQL 客户端。
- `jwt.mbt` 手写 JWT 结构：base64url、HMAC、header/payload 解析、exp/nbf 边界、
  `tv`/`sv` 版本比较与用户状态判定。
- 消费 Java/Go 共享的 `spec/fixtures/auth-policy/jwt-vectors.json`，参数来自
  fixture，不修改冻结契约。
- 语言边界：`Bytes::to_string()` 输出调试表示（`b"..."`），bytes→文本必须走
  `@utf8.decode`；JWT 签名段为空时仍需先解析 header 才能正确区分 `alg=none`。
- 不承诺生产 JWT 解析：没有 issuer/audience 校验、没有 clock skew、没有
  constant-time 比较，也没有密钥轮换。

### 拒绝原因码对齐（2026-12-03 追加）

- 旧 runner 只比较 `accept`/`reject`，因此 26/26 全绿掩盖了拒绝原因码偏差。
- 现按共享 fixture 的 `reason` 字段比对拒绝原因；accepted 用例的描述性 `reason`
  不参与判定。
- 已按 Java `AccessTokenAuthenticator` 的顺序修正：签名 → payload → subject UUID →
  用户存在 → 账号可用 → token/session epoch。
- 关键原因码现状：`invalid-signature`、`invalid-refresh-signature`、
  `algorithm-mismatch`、`algorithm-none`、`non-uuid-subject`、`unknown-subject`、
  `account-not-active`、`token-version-mismatch`、
  `token-version-missing`、`session-version-mismatch`、
  `session-version-missing` 与 fixture 一致。
- 结果记录新增 `expectedReason`，便于 Java/Go/MoonBit 后续统一读取。

复现命令与读数：

```powershell
./scripts/build.ps1
./scripts/jwt-conformance.ps1
./scripts/smoke.ps1 -SkipBuild
```

- `build.ps1`：`moon check --deny-warn` PASS，12/12 单测 PASS，release build PASS。
- `jwt-conformance.ps1`：26/26 PASS，0 FAIL。
- `smoke.ps1`：11 PASS + 1 SKIP（`auth-lowercase-bearer`）+ 3 negatives PASS。
- 仍未支持：JWT issuer/audience、clock skew、密钥轮换、constant-time Bearer 比较。
- 本切片不接入生产认证，不新增阻断门，不阻塞 MVP。

## atom-decisions 语义夹具

- `atom_fixture.mbt` 做只读结构/计数校验：契约名、版本、22 个用例（21 个可评估
  + 1 个 canonical）、10 个 action atom、3 个 capability atom、1 个 instance-only atom。
- `atom_eval.mbt` 实现 21 个非 canonical 用例：层级求交、结构化 `*`/`**` glob、
  `fs:` 前缀、credential 资源、scope/capability、grant-write 与 unknown action。
- `atom_eval_test.mbt` 消费共享 `spec/fixtures/auth-policy/atom-decisions.json`，
  21/21 语义用例 PASS，canonical 1 例显式 `skip`。
- 两处测试都使用 `reject_duplicate_keys=true`；未知 gate 记为 `unknown_gate`。
- canonical 用例（规范化 JSON + SHA256）未在 MoonBit 侧实现，不得把它写成语义通过。
- BCrypt 仍未覆盖：需要纯 MoonBit Blowfish/BCrypt 实现或最小 FFI，本轮未引入。

## 不承诺项

- 不实现 JWT、workspace、policy、数据库、RAG、Agent、Runtime、MCP、SSE 或业务 handler。
- 静态 Bearer 比较是普通字符串相等，不是 constant-time。
- 不宣称生产性能、并发能力、keep-alive 或 OS signal 优雅退出。
- 不把 `status: degraded` 当作生产 CP 健康证明。
- 不把本切片作为 Java CP 的替代或第二状态源。

## token/HTTP fixtures 与 DB 边界（task-1767 续）

验证冻结 HEAD 为 `a169e373bf46aa4b4f0c7c74ad1e711fdc8467e3`；该提交未改
`packages/control-plane-moonbit/**` 或本文件。结果文件绑定该 HEAD。
本 lane 未提交、未触碰共享契约，也未修改 Java/Go/UI/OpenAPI。

### 已落地

- JWT runner 直接消费 `spec/fixtures/auth-policy/jwt-vectors.json`，保留
  `jwt.access.token-version-mismatch`、`jwt.access.malformed` 等 26 个 case 的
  期望裁决与拒绝原因。
- fixture 的 `gapId` 进入结果；两个已知差距
  `jwt.issuer-audience-not-validated`、`jwt.exp-claim-not-required` 标
  `KNOWN_GAP`，不再混入普通 `PASS`。
- HTTP ProblemDetails 测试改为严格 JSON 解析，检查
  `type/title/status/code/requestId`、header/body requestId 一致、Content-Type，
  并断言响应不包含 bearer 明文或 `Authorization`。
- 新增 Go HTTP manifest 的 MoonBit 读取测试，固定 12 个 case 名称、请求形状与
  `${TOKEN}` 占位；不复制 Go 实现。
- 新增 `scripts/go-http-compat.ps1`：读取
  `packages/control-plane-go/conformance/fixtures/http-basic.json`，对真实
  MoonBit listener 执行同一批请求，写入 `conformance/results/go-http-compat.json`。
  未登记差异记 `FAIL`，脚本非零退出。
- 结果文件增加 `implementation: moonbit`、分项计数和每例状态，可供后续统一
  conformance runner 消费；本轮未改 task-1759 runner 本体。

### 读数

- 工具链固定：`moon 0.1.20261126 (ccd306a 2026-11-26)`、
  `moonc v1.0.0-rc1+3c0520448`、`moonrun 0.1.20261126 (ccd306a 2026-11-26)`。
- `moon fmt` PASS；`moon check --target native --deny-warn` PASS。
- `moon test --target native`：32/32 PASS。
- `scripts/jwt-conformance.ps1`：26 total，24 PASS，2 KNOWN_GAP，0 FAIL。
- `scripts/smoke.ps1 -SkipBuild`：17 fixture cases + 3 negatives，20/20 PASS。
- `scripts/go-http-compat.ps1 -SkipBuild`：12 total，8 PASS，4 KNOWN_DIFF，0 FAIL。

### 显式差异

- 服务身份不同：Go `xh-go-cp-research`，MoonBit `xh-moonbit-cp-research`。
- `stackId` 是配置值；探针显式设 `stack-1` 后与 Go fixture 一致。
- request ID 字符集不一致：Go 只接受字母、数字与 `-_.:`；Java
  `RequestIdFilter` 与 MoonBit 只拒绝 blank/超长值，因此 MoonBit 保留含空格值。
  该差异保持 Java 为 canonical，未静默改契约。
- MoonBit 没有生成式 route catalog：Go 对 `/api/v1/logs` 返回 501，对未实现的
  `/api/v1/auth/me` 返回 501；MoonBit 分别返回 405 与 404。

### PostgreSQL/RLS/pgvector 边界

[moonbit-cp-db-boundary.md](moonbit-cp-db-boundary.md)。
主包仍不持有 DSN 或数据库依赖；隔离的 `probes/pg-probe` 已通过 PG17.10 +
pgvector 0.8.5 最小运行探针。生产采用、TLS/SCRAM 和 XH schema 仍未验证。
