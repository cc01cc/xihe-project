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

单元测试只回答一个问题：这个模块在自己的边界内是否正确。它不证明整个系统能跑通，也不能替代集成与 E2E。

因此单元测试允许 mock，但 mock 只能替代边界之外的东西。边界内的 bug 不能靠替身藏起来。

本册先统一 mock 红线，再按 UI、CP、Agent、Runtime 四个模块给出测试栈、目录与替身。跨模块集成见 DEV-021，E2E 见 DEV-020，评测契约见 DEV-025。

## 0. Mock 边界

所有模块共用五条红线：

- **验证 body 格式**：mock `fetch` 时除 `method: 'POST'`，还要验证 `Content-Type` 与 body 结构。
- **验证端点路径**：mock URL 必须与 OpenAPI 一致；公开面 `/api/v1`，服务间 `/internal/v1`。
- **不用 `console.warn` 替代错误**：catch 块必须有用户可见反馈。
- **新测试禁用 dynamic import**：新测试用顶层 `import`；动态加载会引入模块加载竞争。
- **显式处理 jsdom 盲区**：`Image.onload`、`canvas.toBlob` 在 jsdom 中不可靠，必须 mock 或下沉到真实浏览器层。

Host 与真实进程场景的 fake provider 只用于受控注入。配置必须经 CP Admin API 写入，不得直接改 Agent 环境变量绕过 ConfigService。

fixture 日志只记 provider、model、status、count，不记凭据。

直接调用 fixture 不能作为 ChatRun、MCP 边界或 UI 终态的完成证据。终态证据必须来自真实进程链路。

## 1. 四模块测试矩阵

xihe 是四模块架构，技术栈不同，测试框架也不同。

| 模块 | 语言 | 框架 | 测试目录 | 需要 Docker |
|---|---|---|---|---|
| UI | TypeScript | Vitest + jsdom | `packages/ui/src/**/*.spec.ts` | 否 |
| CP | Java 25 | JUnit 5 + Mockito | `packages/control-plane/src/test/` | 否（单元） |
| Agent | Python 3.12 | pytest + pytest-asyncio | `packages/agent/tests/unit/` | 否 |
| Runtime | Rust 1.97.1 | cargo test `--lib` | `packages/runtime/tests/` | 否（单元） |

覆盖率目标见 §7.1；运行入口见 DEV-045。

## 2. UI

### 2.1 技术栈

- Vitest + jsdom + `@vue/test-utils`。
- 路由测试用真实 `createRouter` + `createWebHistory`，或用 `vi.mock('vue-router')`；仓库没有 `vue-router-mock` 依赖。
- IndexedDB 测试手 mock `dexie`；没有 `fake-indexeddb` 依赖，因为 xihe 以 CP 后端为主。
- 组件测试用 `mount` 或 `shallowMount`。

### 2.2 Mock 原则

| 依赖 | Mock 方式 | 说明 |
|---|---|---|
| API 调用 | spy 全局 `fetch`；`composables/api.ts` 导出 `api` 与 `apiRaw` | 拦截所有后端 API 调用 |
| `useToast` | `vi.mock` 或 spy | 验证 Toast 调用参数 |
| `useRouter` / `useRoute` | 真实 `createRouter` + `createWebHistory`，或 `vi.mock('vue-router')` | 路由导航测试 |
| `HTMLCanvasElement.toBlob` | 无 mock | 图片压缩测试需要时补 |
| `SpeechSynthesis` | `window.speechSynthesis = vi.fn` | TTS 测试 |
| `webkitGetUserMedia` | `navigator.mediaDevices.getUserMedia = vi.fn` | 截图或语音测试 |
| Pinia Store | `setActivePinia(createPinia)` | Store 状态测试 |

### 2.3 目录

```text
packages/ui/src/
├── components/__tests__/     # 组件单元测试
├── composables/__tests__/    # Composable 单元测试
└── stores/__tests__/         # Store 单元测试
```

## 3. Control Plane

### 3.1 技术栈

CP 使用 JUnit 5 + Mockito，以及 Spring Boot 4 的 `@WebMvcTest` 与 `@DataJpaTest`。HTTP 测试用 `MockHttpServletRequest` 与 `MockHttpServletResponse`。

H2 内存库用于非 JSONB 字段的实体测试；JSONB 字段必须用 Testcontainers PostgreSQL。

### 3.2 Mock 原则

| 依赖 | Mock 方式 | 说明 |
|---|---|---|
| 外部 HTTP 调用（Agent、Runtime） | WireMock（T2）或 Mockito；Spring Boot 4 用 `@MockitoBean` | 跨进程调用 |
| HttpServletRequest | `new MockHttpServletRequest` | Controller 测试 |
| JWT Token | `JwtTokenProvider` 真实实现 | 可直接用真实 JWT |
| ConfigService | `@MockitoBean` 或 `Mockito.mock` | Service 层测试 |

### 3.3 实体测试注意事项

- `@JdbcTypeCode(SqlTypes.JSON)` 必须用于 JSONB 列。
- H2 测试不暴露 JSONB 问题；JSONB 实体必须用 Testcontainers PG。
- `ConfigController` 用 `@Value` 注入依赖，测试时需要 mock。

## 4. Agent

### 4.1 技术栈

Agent 使用 pytest、pytest-asyncio、pytest-httpx 与 unittest.mock。

### 4.2 Mock 原则

| 依赖 | Mock 方式 | 说明 |
|---|---|---|
| httpx.AsyncClient | `httpx_mock`（pytest-httpx） | HTTP 调用不真实发出 |
| ConfigService（CP 接口） | httpx mock | 配置获取 |
| LLM 响应 | pytest-httpx 或直调请求渲染 | 传输经 CP，无 SDK 级 mock 点 |
| Embedding 模型 | mock embedding 函数 | RAG 测试 |

### 4.3 目录

```text
packages/agent/tests/
├── unit/              # T1：纯 mock
└── integration/       # T2：跨模块
```

## 5. Runtime

### 5.1 技术栈

Runtime 用 `cargo test --lib`；单元测试不启动容器。

需要 Docker 的用例标注 `#[cfg_attr(not(feature = "docker-tests"), ignore)]`。

### 5.2 Mock 原则

| 依赖 | Mock 方式 | 说明 |
|---|---|---|
| bollard（Docker API） | 无 mock 层 | Docker 用例走真实 daemon，`#[ignore]` 门控 |
| HTTP（CP 调用） | mock HTTP server（localhost） | T2 集成测试 |
| 文件系统 | 临时目录（`tempfile` crate） | 沙盒文件操作测试 |

### 5.3 测试分类

- `*_test.rs` 是纯单元测试，不依赖外部服务。
- `*_integration_test.rs` 是集成测试，需要 Docker 或外部服务。
- CP stubs 使用 `mockito` crate 或内嵌 HTTP server。

## 6. 各模块替身对照

| 依赖类型 | UI | CP | Agent | Runtime |
|---|---|---|---|---|
| HTTP 调用 | `vi.fn`（`api` / `apiRaw`） | WireMock 或 Mockito | pytest-httpx | `mockito` 或临时 server |
| 数据库 | 极少使用 | H2 或 Testcontainers PG | 不直接使用 | 不直接使用 |
| 外部服务 | `vi.fn` | `@MockitoBean` | AsyncMock | `mockito` |
| 路由 | 真实 `createRouter` 或 `vi.mock('vue-router')` | — | — | — |
| 浏览器 API | `vi.fn`（speech、canvas） | — | — | — |

## 7. 覆盖率缺口

覆盖率缺口按模块统计，判据是目标覆盖率与实测值的差值。

### 7.1 各模块缺口

各模块目标：

- UI：≥70%。
- Agent：≥80%。
- CP：≥80%。
- Runtime：≥70%。

低于目标的模块即为缺口模块；具体缺口以覆盖率报告为准，本册不记快照数字。

### 7.2 已知限制

单元层不覆盖真实容器、真实浏览器权限与真实后端；这些分别由集成测试（DEV-021）与 E2E（DEV-020）承担。
