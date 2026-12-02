# Go CP OpenAPI codegen research（task-1760）

> 结论先行：OpenAPI 3.1 全量生成 Go 类型与 chi server 可行；研究切片只实现 system 面，
> 其余 operation 保持 501。该目录不进入生产构建，也不改变 Java CP 契约语义。
> 代码位置：`A03-xihe/packages/control-plane-go/`；不再使用顶层 `research/` 目录。

## 生成边界

- 输入：`spec/protocol/http/openapi.yaml`。
- 工具：`oapi-codegen` v2.9.0，Go module tool 依赖固定版本。
- 输出：`packages/control-plane-go/internal/openapi/api.gen.go`，包含全量模型与 chi 路由。
- 生成配置：`packages/control-plane-go/config/oapi-codegen.yaml`。
- 可复现检查：`packages/control-plane-go/scripts/generate.ps1 -Check`。

## 命名冲突

`Session.isolation` 是内联 enum，生成名也是 `SessionIsolation`；
`components.schemas.SessionIsolation` 是响应对象，同样生成 `SessionIsolation`。
生成器报告 duplicate typename。

处理方式为 OpenAPI Overlay 中的 Go 专用 `x-go-name: SessionIsolationView`：

- canonical spec 不修改；
- 契约字段和语义不变化；
- override 只存在于 Go 研究生成配置。

## 契约 owner 待确认项

- `status`、`health`、`version` 的 200 响应没有命名 schema，Go 生成器只能产出路由，
  不能产出响应类型。研究切片的三个响应 DTO 是手写件。
- 若后续要跨语言共享响应类型，应由 OpenAPI owner 评估补命名 schema；
  不应在 Go 研究 lane 反向修改 spec。

## 运行边界

- 静态 Bearer 只用于本地研究门，不是 CP JWT 实现。
- 无 PostgreSQL、RAG、Agent、Runtime、MCP、SSE 或业务 handler。
- `status` 明确返回 `degraded` 与 `research: true`，不冒充生产 CP。
- `logs` 与 `telemetry` 显式返回 `501 UNSUPPORTED`。
