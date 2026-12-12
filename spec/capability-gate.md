# XH 工具与图像能力门契约（Capability Gate）

> 契约状态：`active`
> 实现状态：`implemented`。工具门与图像门都在 transport attempt 之前求值。
> Profile：`protocol`
> Owner：CP Provider catalog 与 Agent LLM 发送路径
> 消费者：CP Provider catalog / Connection、Agent LLM 发送路径、UI ProviderHub
> 更新日期：2026-12-12

本契约定义：一条 LLM 请求能否带工具或图像发往某个 provider 路由。判定粒度是
`(providerId, apiTypeId, version)`，不是模型名，也不是 provider 整体。

## 1 判定源

- 工具能力只由 `provider-catalog/providers.json` 的 `supportedApiTypes[].capability.tools` 决定。
- 图像能力只由同一位置的 `capability.vision` 与 `api-input-types.json` 的 `visionRenderer` 共同决定。
- 字段缺失 MUST 视为「不支持」，并在加载期产生 WARN，不得静默放行。
- provider 级 `supports.tools` / `supports.vision` 是各 apiType 的 `any` 汇总，只用于展示。
- `supports.toolsPartial` / `supports.visionPartial` 表达混合态，MUST 满足 `any && !all`。
- `providers.json` MUST 保持严格 JSON，禁止注释与 `_comment` 字段。

## 2 门的位置与顺序

Agent 发送路径 MUST 按以下顺序执行：

1. 模板渲染。
2. `validate_body`。
3. 工具门：渲染后的 `tools` 非空但该路由不支持工具时失败。
4. 图像门：渲染后的请求含图像 part 但该路由不支持图像，或本构建没有该 apiType 的渲染器时失败。
5. `begin_attempt`。
6. provider 出网。

两道门都在 attempt 之前；被拒绝的请求不得计为一次出网尝试。

## 3 工具门

当 `tools` 非空且 `capability.tools=false` 时：

- MUST 以稳定终态码 `LLM_TOOL_ROUTE_UNSUPPORTED` 失败。
- MUST NOT 发起 provider 出网；传输尝试数必须为 0。
- MUST NOT 产生 `tools/call`、写文件或生成 assistant 内容。
- MUST NOT 静默改用其他 apiType 或 provider。

`tools` 为空或 `tools=[]` 时，本门 MUST NOT 新增校验。若 provider 仍拒绝，错误归
`LLM_REQUEST_REJECTED`。

## 4 图像门与渲染

图像 part 只在本轮请求带 `images[]` 引用时生成：

1. Agent 校验 CP 下发的 `images[]`：`attachmentId` 必须存在，MIME 只接受 `image/png`、`image/jpeg`、`image/webp`。
2. 每张图不得超过 10 MiB，每条消息最多 4 张。
3. Agent 凭 `runId` 调 CP 内部路由 `GET /internal/v1/attachments/{id}/content?runId=` 取字节。
4. 字节只在内存中组装为 data URL，MUST NOT 落盘、进日志、进 SSE 或写数据库。
5. 模板渲染后，渲染器把本轮最后一条 `role=user` 消息的字符串 content 改写为 text + image parts。
6. 原文本 MUST 逐字保留为第一个 text part；其他消息与字段 MUST 原样透传。

渲染器只对 `api-input-types.json` 中声明了 `visionRenderer` 的 apiType 生效。

失败语义：

| 错误码 | 触发条件 |
|---|---|
| `LLM_VISION_ROUTE_UNSUPPORTED` | 请求含图像 part，但路由不支持图像或没有渲染器 |
| `LLM_VISION_ATTACHMENT_UNAVAILABLE` | 取字节失败：403、404、413、超时或网络错误 |
| `LLM_VISION_ATTACHMENT_UNSUPPORTED` | MIME 不在允许集合 |
| `LLM_VISION_ATTACHMENT_TOO_LARGE` | 单图超过 10 MiB 或单条消息超过 4 张 |

任一步失败都必须显式失败，MUST NOT 静默降级为纯文本请求。

## 5 终态与可观测

- 拒绝 MUST 走 SSE `200` + `error` 事件的路径：`event:error` 带 `code`，`event:done` 带同一 `errorCode`。
- MUST NOT 把该错误折叠成 HTTP ≥400 的 `safeErrorCode`。
- 终态 MUST 同时写 `chat_runs`（`status=failed`、`error_code`）与 `chat_run_history`（`terminal`、同码）。
- `GET /api/v1/audit/entries?type=chat_run` MUST 能看到同一错误码。
- 每个 `supportedApiTypes[]` 条目的能力数据 MUST 带证据指针，登记在 `provider-catalog/README.md`。

## 6 非目标

- 模型级能力不在本契约内：同一 apiType 下个别模型不支持工具时，由 provider 400 归为 `LLM_REQUEST_REJECTED`。
- 音频与其他非图像附件不在本契约内；当前只渲染 `image/png`、`image/jpeg`、`image/webp`。

## 7 变更流程

- 翻转任一 `capability.tools` 或 `capability.vision` MUST 附带证据指针，并同批复核对应 `supportedApiTypes[]` 条目。
- 能力翻转 MUST 是纯数据变更，不得与逻辑改动混在同一提交。
- 触发条件：厂商或模型新增能力、注册新 apiType、出现相关 provider 400、季度复核到期。
- 触发后 MUST 先区分「provider 忽略能力字段」与「模型本轮不调用」，再判定是否翻转。

## 8 验证条件

- 不支持工具的路由：`LLM_TOOL_ROUTE_UNSUPPORTED`、0 出网、0 `tools/call`、0 文件。
- 支持工具的路由：工具真实执行并留下 `mcp_invocations` 记录与文件产物。
- 不支持图像的路由：`LLM_VISION_ROUTE_UNSUPPORTED`，0 出网。
- 图像取字节失败：`LLM_VISION_ATTACHMENT_UNAVAILABLE`，不降级为纯文本。
- 文本请求：工具门与图像门都不介入，payload 保持逐字节不变。
