# XH 遥测上报与中央中继

> 契约状态：`proposed`；实现状态：`partial`；Profile：`security`；Owner：XH owner（接收端契约归 A11/TLM）
>
> 来源：`logging-observability-security`、A11/TLM
>
> 消费者：UI logger、CP TelemetryController / TelemetryRelayService、A11/TLM 接收端
>
> 更新：2026-10-17

## 1. 范围与边界

数据面是一条单向链路：

1. UI 产生结构化诊断事件，事件类型为 closed enum。
2. UI 投递到本机 CP `/api/v1/telemetry/logs`。
3. CP 写入本地 `telemetry.log` sink。
4. 实例显式开启时，CP 做 server-to-server 中继。
5. 中继投递到 A11/TLM `POST /api/v1/telemetry/events`。

本地权威与旁路定位：

- 本地日志（Console / IndexedDB / CP 文件）是唯一本地权威。
- 中央副本是 best-effort 旁路，不是业务或审计事实源。

以下内容一律不外送：

- Run Trace
- Provider attempt 明细
- Chat / Prompt / Response
- tool payload
- 自由文本 message / stack
- 逐用户身份标识

wire schema 不在本 SPEC 复制：

- TLM wire 以 A11 `docs/api/openapi.yaml` 与契约为准。
- XH 侧 wire 以本仓库 `spec/protocol/http/openapi.yaml` 与 `inventory.md` 为准。

## 2. 启用与同意

中央中继默认关闭，不提供逐用户开关。

- 开关是 instance-only 配置 `logging.centralTelemetryEnabled`，取值 `"true"` / `"false"`，代码默认 `"false"`。
- 只有 XH 实例管理员能改该开关。

部署凭据：

- `XIHE_TLM_URL` 与 `XIHE_TLM_INGEST_TOKEN` 必须同时存在。
- 任一缺失时 fail-closed 关闭中央副本，本地 sink 不受影响。
- 令牌只存在于 CP 部署面，永不进入 UI bundle、localStorage 或日志。

撤回语义：

- 关闭只停止未来上报。
- 不保存逐用户 subject ID，不提供逐用户历史删除。
- 历史事件按 TLM 项目级 retention 策略处理。

## 3. 数据最小化

### 3.1 事件与字段

v1 只发送两个封闭枚举事件：`ui.unhandled_error`、`ui.unhandled_rejection`。

允许字段：

- `level`
- `errorCode`
- 维度：`serviceVersion`、`releaseChannel`、`osFamily`、`browserFamily`、`lang`、`screenBucket`、`anonSessionId`
- CP 侧注入的实例级 `deploymentId`

`errorCode` 是错误名的封闭映射（`TypeError` / `ReferenceError` / `RangeError` / `SyntaxError` / `UnknownError`），不是自由文本。

### 3.2 维度取值

- `osFamily` 与 `browserFamily` 由 UA 粗化，不存完整 UA。
- `lang` 取 `navigator.language`。
- `screenBucket` 是宽度档。
- `anonSessionId` 匿名，随登录会话轮换：登录生成、注销清除。
- `deploymentId` 是部署级稳定标识：随机、非硬件派生、管理员可重置。

组合准指纹风险已接受并限定用途：只用于聚合与环境归因，不用于个体再识别。

### 3.3 标识与校验

- `eventId` 在事件生成时分配，跨重试与重分批稳定。
- `batchId` 在组批时分配，同批重试复用。
- CP 入口在写入或转发前校验条数、字段长度与枚举。
- TLM 侧另有独立的 body / schema / 限流边界，归 A11 契约。

## 4. 失败与降级

UI 侧：

- 单批在途。
- 失败或未登录即丢弃，有界且不阻塞调用方。
- pagehide 丢弃尚未发出的一批。

CP 侧：

- 本地 sink 先写。
- 中继 5s 超时，有界队列 256，队列满丢弃中央副本。
- 中继失败不改变 `200 {"status":"ok"}` 的含义，该响应只确认本地 sink。

TLM 接收契约（幂等键 / 限额 / 撤回）以 A11 `spec/ingestion-contract.md` 为准，XH 不复制。

## 5. 实现状态

- 当前是 `partial`：本 SPEC 随实施落地，维度扩展随落地。
- 真实浏览器 staging 闭环与 TLM 生产部署完成前，不得标记 `implemented`。
