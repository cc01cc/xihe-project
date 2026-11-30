---
title: DEV-022 - 单元测试与 Mock 策略
category: dev-guide
sidebar_order: 22
lang: zh-Hans
sidebar_group: "开发指南"
created: 2026-06-17
updated: 2026-11-30
tags: [testing, unit, vitest, pytest, junit, cargo]
doc_type: standard
---

# DEV-022: 单元测试与 Mock 策略

单元测试要回答的是“这一个模块在自己的边界内是否正确”，不是“整个系统是否能跑通”。因此它允许 mock，但 mock 只能模拟边界之外的东西，不能把边界内的 bug 藏起来。

本册先统一 mock 红线，再按 UI、CP、Agent、Runtime 四个模块说明各自的测试栈、目录和替身。跨模块集成见 DEV-021，E2E 见 DEV-020，评测契约见 DEV-025。

## 0. Mock 边界

下面五条是统一红线，原先散在 DEV-023，现已合并到本册：

| 原则 | 说明 |
|---|---|
| 验证 body 格式 | mock `fetch` 时不只验证 `method: 'POST'`，还要验证 `Content-Type` 与 body 结构 |
| 验证端点路径 | mock URL 必须与 OpenAPI 一致；公开面 `/api/v1`，服务间 `/internal/v1` |
| 不用 `console.warn` 替代错误 | catch 块必须有用户可见反馈，不能只写 console |
| 新测试禁用 dynamic import | 新测试文件用顶层 `import`；存量逐步迁移，避免模块加载竞争 |
| 显式处理 jsdom 盲区 | `Image.onload`、`canvas.toBlob` 在 jsdom 中不可靠，必须 mock 或下沉到真实浏览器层 |

Host 和真实进程场景的 fake provider 只用于受控注入。配置必须经 CP Admin API 写入，不得直接改 Agent 环境变量绕过 ConfigService。fixture 日志只记 provider、model、status、count，不记凭据。

直接调用 fixture 不能作为 ChatRun、MCP 边界或 UI 终态的完成证据。

## 1. 四模块测试矩阵

xihe 是四模块架构，技术栈不同，测试框架也不同：

| 模块 | 语言 | 框架 | 测试目录 | 需要 Docker |
|---|---|---|---|---|
| UI | TypeScript | Vitest 加 jsdom | `packages/ui/src/**/*.spec.ts` | 否 |
| CP | Java 25 | JUnit 5 加 Mockito | `packages/control-plane/src/test/` | 单元测试否 |
| Agent | Python 3.12 | pytest 加 pytest-asyncio | `packages/agent/tests/unit/` | 否 |
| Runtime | Rust 1.97.1 | cargo test `--lib` | `packages/runtime/tests/` | 单元测试否 |

### 1.1 当前概况

下表是 2026-09-03 的估算快照，覆盖率以各模块实测为准。写本册时不要把估算值当成实时事实。

| 模块 | 测试文件 | 估算用例 | 估算覆盖率 | 目标覆盖率 |
|---|---|---|---|---|
| UI | 约 49 spec | 约 245+ | 约 68% | ≥70% |
| Agent | 约 20 文件 | 约 60+ | 约 70% | ≥80% |
| CP | 约 50 测试类 | 约 90+ | 约 67% | ≥80% |
| Runtime | 约 13 文件 | 约 26+ | 约 55% | ≥70% |
| E2E Mock | 19 spec | 约 66 | — | — |
| E2E Real | 21 spec | 约 37+ | — | — |

数据来源是 PLAN-020 §1 基线加文件扫描更新。PLAN-034 已修复 E2E 测试债，mock 66 加 real 37 用例全绿。

## 2. UI

### 2.1 技术栈

UI 使用 Vitest、jsdom、`@vue/test-utils`。路由测试用真实 `createRouter` 加 `createWebHistory`，或用 `vi.mock('vue-router')`；仓库没有 `vue-router-mock` 依赖。

IndexedDB 测试手 mock `dexie`，没有 `fake-indexeddb` 依赖，因为 xihe 以 CP 后端为主。组件测试使用 `mount()` 或 `shallowMount()`。

### 2.2 Mock 原则

| 依赖 | Mock 方式 | 说明 |
|---|---|---|
| API 调用 | spy 全局 `fetch`，`composables/api.ts` 导出 `api` 和 `apiRaw` | 拦截所有后端 API 调用 |
| `useToast` | `vi.mock()` 或 spy | 验证 Toast 调用参数 |
| `useRouter` / `useRoute` | 真实 `createRouter` 加 `createWebHistory`，或 `vi.mock('vue-router')` | 路由导航测试 |
| `HTMLCanvasElement.toBlob` | 当前无 mock | 图片压缩测试需要时补 |
| `SpeechSynthesis` | `window.speechSynthesis = vi.fn()` | TTS 测试 |
| `webkitGetUserMedia` | `navigator.mediaDevices.getUserMedia = vi.fn()` | 截图或语音测试 |
| Pinia Store | `setActivePinia(createPinia())` | Store 状态测试 |

### 2.3 目录

```text
packages/ui/src/
├── components/__tests__/     # 组件单元测试
├── composables/__tests__/    # Composable 单元测试
└── stores/__tests__/         # Store 单元测试
```

## 3. Control Plane

### 3.1 技术栈

CP 使用 JUnit 5 加 Mockito，以及 Spring Boot 4 的 `@WebMvcTest` 和 `@DataJpaTest`。HTTP 测试用 `MockHttpServletRequest` 和 `MockHttpServletResponse`。

H2 内存库用于非 JSONB 字段的实体测试；JSONB 字段必须用 Testcontainers PostgreSQL。

### 3.2 Mock 原则

| 依赖 | Mock 方式 | 说明 |
|---|---|---|
| 外部 HTTP 调用（Agent、Runtime） | WireMock（T2）或 Mockito；Spring Boot 4 用 `@MockitoBean` | 不用已退役的 `@MockBean` |
| HttpServletRequest | `new MockHttpServletRequest()` | Controller 测试 |
| JWT Token | `JwtTokenProvider` 真实实现 | 可以直接用真实 JWT |
| ConfigService | `@MockitoBean` 或 `Mockito.mock()` | Service 层测试 |

### 3.3 实体测试注意事项

- `@JdbcTypeCode(SqlTypes.JSON)` 必须用于 JSONB 列。
- H2 测试不暴露 JSONB 问题；JSONB 实体必须用 Testcontainers PG。
- `ConfigController` 使用 `@Value` 注入依赖，测试时需要 mock。

## 4. Agent

### 4.1 技术栈

Agent 使用 pytest、pytest-asyncio、pytest-httpx 和 unittest.mock。

### 4.2 Mock 原则

| 依赖 | Mock 方式 | 说明 |
|---|---|---|
| httpx.AsyncClient | `httpx_mock`（pytest-httpx） | HTTP 调用不真实发出 |
| redis | `unittest.mock.AsyncMock` | T1 单元测试用 mock |
| ConfigService（CP 接口） | httpx mock | 配置获取 |
| LLM 响应 | monkeypatch `model.client.acompletion` | 没有 `litellm.completion` mock 点 |
| Embedding 模型 | mock embedding 函数 | RAG 测试 |

### 4.3 目录

```text
packages/agent/tests/
├── unit/              # T1：纯 mock
└── integration/       # T2：跨模块
```

## 5. Runtime

### 5.1 技术栈

Runtime 用 `cargo test --lib`，单元测试不启动容器。部分测试需要 Docker，标注为 `#[cfg_attr(not(feature = "docker-tests"), ignore)]`。

### 5.2 Mock 原则

| 依赖 | Mock 方式 | 说明 |
|---|---|---|
| bollard（Docker API） | 当前无 mock 层 | 没有 `mockall` 依赖；Docker 测试走真实 daemon 加 `#[ignore]` 门控 |
| HTTP（CP 调用） | mock HTTP server（localhost） | T2 集成测试 |
| 文件系统 | 临时目录（`tempfile` crate） | 沙盒文件操作测试 |

### 5.3 测试分类

- `*_test.rs` 是纯单元测试，不依赖外部服务。
- `*_integration_test.rs` 是集成测试，需要 Docker 或外部服务。
- CP stubs 使用 `mockito` crate 或内嵌 HTTP server。

## 6. 各模块替身对照

| 依赖类型 | UI | CP | Agent | Runtime |
|---|---|---|---|---|
| HTTP 调用 | `vi.fn()`（`api` / `apiRaw`） | WireMock 或 Mockito | pytest-httpx | mockito 或临时 server |
| 数据库 | 极少使用 | H2 或 Testcontainers PG | pytest-asyncio 加 mock | 不直接使用 |
| 外部服务 | `vi.fn()` | `@MockitoBean` | AsyncMock | mockall |
| 路由 | 真实 `createRouter` 或 `vi.mock('vue-router')` | — | — | — |
| 浏览器 API | `vi.fn()`（speech、canvas） | — | — | — |

## 7. 覆盖率缺口

### 7.1 各模块缺口

| 模块 | 当前 | 目标 | 缺口 | 主要缺失 |
|---|---|---|---|---|
| UI | 约 65% | ≥70% | 约 5% | 22 个组件、2 个 composable、6 个 store 无测试 |
| Agent | 约 75% | ≥80% | 约 5% | main.py、mcp_client、models、watcher 零测试 |
| CP | 约 67% | ≥80% | 约 13% | ImportService、ExportService、安全过滤器等 16 个文件 |
| Runtime | 约 55% | ≥70% | 约 15% | fetch.rs、workspace.rs、dotenv_loader 无 inline test |

完整缺口见 `plans/archive/20260629/A03-xihe/PLAN-052-unit-test-gap-fill.md` §2.1。

### 7.2 已知限制

- UI 有 9 个 api-integration 测试需要后端，不是纯单元测试。
- Runtime timeout 已由 PLAN-235 M2 实现，对应测试见 `container_runtime` 超时用例。
- ScreenshotCapture 和 VoiceInput E2E 需要用户手动授权，CI 不可用。

## 8. 历史跟踪

### 8.1 覆盖率补齐（原 PLAN-020）

| 里程碑 | 状态 | 说明 |
|---|---|---|
| M1 到 M4 | 已完成 | readiness、ChatRun/error、catalog/binding、纯 Chat/MCP 边界已完成定向验证 |
| M5 | 部分完成 | fake LLM Host 场景已建立，部分 `--skip-runtime` 验证完成；Chrome Beta headed 加 Runtime 全栈证据仍待补 |
| 覆盖率达标 | 未达到 | 全部模块低于目标 |

### 8.2 缺口补齐（原 PLAN-052）

原 PLAN 分 P0、P1、P2 三阶段。P0 已完成 UI auth/chat/provider stores、fileService、
LangChain SSE、CP ToolNameRewriter、PolicyEngine 与 Runtime error.rs。
仍在待实施的是 Agent models/watcher、UI 6 个关键组件、CP ExportService、ImportService、
AuditLogger、SseEmitter、Agent mcp_client、CP 安全过滤器与 Runtime fetch。

Runtime dotenv_loader 已解决：PLAN-235 M3 全量 210+ 通过，dotenv CWD 测试用 mutex 串行化，见 DEV-018。

### 8.3 状态机与契约测试（原 PLAN-247）

Agent 覆盖 `llmReady` fail-closed、provider error classification、纯 Chat MCP suppression、workspace context conflict 和 workspace MCP init failure。

CP 覆盖 ChatRun 持久化、幂等 replay/conflict、missing `done` ambiguity、Agent down 与最近 readiness 的 queue 判定、provider/model forward 和 ConfigAudit fingerprint。

UI 覆盖首 content 创建 assistant、空失败移除、partial/ambiguous 终态、retry 草稿保留、ready chat-capable 模型过滤和 user switch cache 清理。

Host 的 fake LLM fixture 只证明受控 provider 行为；必须结合真实 CP、Agent、UI 进程、readiness、请求链路和 teardown 结果，不能用 fixture 直连替代。
