---
title: DEV-022 - Unit Test Strategy and Coverage Standards
category: dev-guide
sidebar_order: 22
lang: en
sidebar_group: "Developer Guide"
created: 2026-06-17
tags: [testing, unit, vitest, pytest, junit, cargo]
---

# DEV-022: Unit Test Strategy

> Persistent documentation for xihe project four-module unit test architecture design, Mock strategy, coverage targets, and status tracking.

## 1. Four-Module Test Architecture

xihe is a four-module architecture, each with different tech stacks and test frameworks:

| Module | Language | Framework | Test Directory | Needs Docker |
|--------|----------|-----------|----------------|--------------|
| UI (Frontend) | TypeScript | Vitest + jsdom | `packages/ui/src/**/*.spec.ts` | ❌ |
| CP (Control Plane) | Java 25 | JUnit 5 + Mockito | `packages/control-plane/src/test/` | ❌ (unit) |
| Agent (Agent Service) | Python 3.12 | pytest + pytest-asyncio | `packages/agent/tests/unit/` | ❌ |
| Runtime (Sandbox) | Rust 1.97.1 | cargo test --lib | `packages/runtime/tests/` | ❌ (unit) |

### 1.1 Current Overview (snapshot 2026-06-17; counts re-measured 2026-12-14)

The file and case counts below were re-measured on 2026-12-14 and were badly stale before that
(the 2026-06 numbers undercounted by an order of magnitude because most of the suite did not exist yet).
**Cases are static counts of test functions** (`def test_`, `@Test`, `#[test]`/`#[tokio::test]`, `it(`),
except UI, which is the executed count from a full `pnpm run test:unit` run. **Coverage columns are
still the 2026-06 estimates and have not been re-measured** -- treat them as unknown, not as fact.

| Module | Test Files | Cases (static unless noted) | Coverage | Target |
|--------|-----------|-----------------------------|----------|--------|
| UI | 639 spec | 5,364 (executed, full run) | not re-measured | ≥ 70% |
| Agent | 153 py | 1,502 `def test_` | not re-measured | ≥ 80% |
| CP | 1,084 test classes | 6,980 `@Test` | not re-measured | ≥ 80% |
| Runtime | 25 `*_test.rs` | 1,031 (`#[test]` + `#[tokio::test]`) | not re-measured | ≥ 70% |
| E2E mock | 68 spec | not counted | — | — |
| E2E real | 101 spec | not listed without a lane profile | — | — |
| E2E headed | 4 spec | 23 (executed `--list`) | — | — |

> Data source: `git ls-files` + `git grep` static counts and one executed run, 2026-12-14. The old note
> ("66 mock + 37 real tests are green") referred to the 2026-06 suite and no longer describes the lanes.

## 2. UI Unit Test Strategy

### 2.1 Tech Stack

- Vitest + jsdom + `@vue/test-utils`
- `vue-router-mock` for routing tests
- `fake-indexeddb` for IndexedDB tests (rarely used, xihe primarily uses CP backend)
- Component tests use `mount` / `shallowMount`

### 2.2 Mock Principles

| Dependency | Mock Method | Description |
|-----------|-------------|-------------|
| `cpFetch` (API) | `globalThis.cpFetch = vi.fn` | Intercept all backend API calls |
| `useToast` | `vi.mock` or spy | Verify Toast call parameters |
| `useRouter` / `useRoute` | `vue-router-mock` | Route navigation tests |
| `HTMLCanvasElement` | `HTMLCanvasElement.prototype.toBlob = vi.fn` | Image compression tests |
| `SpeechSynthesis` | `window.speechSynthesis = vi.fn` | TTS tests |
| `webkitGetUserMedia` | `navigator.mediaDevices.getUserMedia = vi.fn` | Screenshot/voice tests |
| Pinia Store | `setActivePinia(createPinia)` | Store state tests |

### 2.3 Directory Standards

```
packages/ui/src/
├── components/
│   ├── __tests__/           # Component unit tests
│   │   ├── ChatView.spec.ts
│   │   ├── InputArea.spec.ts
│   │   └── ...
│   └── ...
├── composables/
│   ├── __tests__/           # Composable unit tests
│   │   └── useToast.spec.ts
│   └── ...
└── stores/
    └── __tests__/            # Store unit tests
```

## 3. CP Unit Test Strategy

### 3.1 Tech Stack

- JUnit 5 + Mockito
- Spring Boot 4 `@WebMvcTest` / `@DataJpaTest`
- `MockHttpServletRequest` / `MockHttpServletResponse`
- H2 in-memory database (entity tests for non-JSONB fields)
- Testcontainers PostgreSQL (entity tests for JSONB fields)

### 3.2 Mock Principles

| Dependency | Mock Method | Description |
|-----------|-------------|-------------|
| External HTTP calls (Agent/Runtime) | WireMock (T2) or Mockito | T2 integration tests use WireMock |
| HttpServletRequest | `new MockHttpServletRequest` | Controller tests |
| JWT Token | `JwtTokenProvider` real implementation | Can use real JWT directly |
| ConfigService | `@MockBean` or `Mockito.mock` | Service layer tests |

### 3.3 Concrete Class Test Notes

- `@JdbcTypeCode(SqlTypes.JSON)` must be used for JSONB columns
- H2 tests don't expose JSONB issues; JSONB entities must use Testcontainers PG
- ConfigController uses `@Value` injection, tests need mocking

## 4. Agent Unit Test Strategy

### 4.1 Tech Stack

- pytest + pytest-asyncio
- pytest-httpx (HTTP mock, used for integration tests)
- unittest.mock

### 4.2 Mock Principles

| Dependency | Mock Method | Description |
|-----------|-------------|-------------|
| httpx.AsyncClient | `httpx_mock` (pytest-httpx) | HTTP calls not actually sent |
| redis | `unittest.mock.AsyncMock` | T1 unit tests use mock |
| ConfigService (CP interface) | httpx mock | Configuration fetching |
| LLM response | mock `litellm.completion` | Chat function tests |
| Embedding model | mock embedding function | RAG tests |

### 4.3 Directory Standards

```
packages/agent/tests/
├── unit/                    # T1 unit tests (pure mock)
│   ├── test_*.py
│   └── conftest.py
├── integration/             # T2 cross-module tests
│   └── ...
```

## 5. Runtime Unit Test Strategy

### 5.1 Tech Stack

- cargo test --lib (unit tests don't start containers)
- Some tests need Docker (marked with `#[cfg_attr(not(feature = "docker-tests"), ignore)]`)

### 5.2 Mock Principles

| Dependency | Mock Method | Description |
|-----------|-------------|-------------|
| bollard (Docker API) | `mockall` crate | Container operations mock |
| HTTP (CP calls) | mock HTTP server (localhost) | T2 integration tests |
| File system | Temporary directory (`tempfile` crate) | Sandbox file operation tests |

### 5.3 Test Classification

- `*_test.rs` files: Pure unit tests (no external dependencies)
- `*_integration_test.rs`: Integration tests (need Docker or external services)
- CP stubs use `mockito` crate or embedded HTTP server

## 6. Mock Strategy Summary

| Dependency Type | UI | CP | Agent | Runtime |
|----------------|-----|-----|-------|---------|
| HTTP calls | `vi.fn` (cpFetch) | WireMock / Mockito | pytest-httpx | mockito / temp server |
| Database | ❌ (rarely used) | H2 / Testcontainers PG | pytest-asyncio + mock | ❌ (not directly used) |
| External services | `vi.fn` | `@MockBean` | AsyncMock | mockall |
| Routing | vue-router-mock | ❌ | ❌ | ❌ |
| Browser APIs | `vi.fn` (speech/canvas) | ❌ | ❌ | ❌ |

## 7. Current Coverage Gaps

### 7.1 Per-module Gaps

> The percentages in this table are 2026-06 estimates and were **not** re-measured on 2026-12-14; the
> missing-file lists are also stale. Use them as a direction, not a measurement.

| Module | Current | Target | Gap | Main Missing |
|--------|---------|--------|-----|-------------|
| UI | ~65% | ≥ 70% | ~5% | 22 components + 2 composables + 6 stores without tests |
| Agent | ~75% | ≥ 80% | ~5% | main.py, mcp_client, models, watcher zero tests |
| CP | ~67% | ≥ 80% | ~13% | ImportService, ExportService, security filters, etc. 16 files |
| Runtime | ~55% | ≥ 70% | ~15% | fetch.rs, workspace.rs, dotenv_loader no inline tests |

There is no maintained detailed gap list any more: the former workspace-internal pointer is gone, and
`docs/AGENTS.md` forbids citing those paths. If a gap list is wanted, it belongs in this document.

### 7.2 additions

- Agent tests cover readiness fail-closed behavior, provider error classification, pure-chat MCP suppression, and workspace-context conflict detection.
- CP tests cover ChatRun persistence, idempotency conflict/replay, missing `done` ambiguity, provider/model forwarding, and configuration audit fingerprinting.
- UI tests cover first-content assistant creation, empty failure removal, partial/ambiguous terminal state, retry draft retention, and ready chat-capable model filtering.

### 7.3 Known Limitations

- 9 UI api-integration tests need backend, not pure unit tests
- Runtime timeout functionality not implemented, corresponding tests are `#[ignore]`
- ScreenshotCapture/VoiceInput E2E require user manual authorization, not available in CI

## 8. PLAN Status Tracking

### — Test Coverage Fill

| Milestone | Status | Description |
|-----------|--------|-------------|
| M1-M4 | ✅ Completed | Readiness, ChatRun/error, catalog/binding, and pure Chat/MCP boundaries have focused verification |
| M5 | ⚠️ Partial | Fake LLM Host cases have partial `--skip-runtime` evidence; Chrome Beta headed and full Runtime evidence remain pending |
| Coverage targets met | ⚠️ Not reached | All modules below target |

### — Unit Test Gap Fill (Current)

New PLAN created for coverage gaps, split into P0/P1/P2 three phases. Current progress:

| Phase | Task | Status |
|-------|------|--------|
| P0 | UI auth/chat/provider stores (22 tests) | ✅ Completed |
| P0 | UI fileService + useLangChainSSE composables (14 tests) | ✅ Completed |
| P0 | CP ToolNameRewriter (6 tests) + PolicyEngine (4 tests) | ✅ Completed |
| P0 | Runtime error.rs (3 tests) | ✅ Completed |
| P0 | Agent models/watcher | ⏳ Pending (HTTP/IO dependencies, P1 level) |
| P0 | Runtime dotenv_loader | ⏸ Blocked (module in main.rs not lib.rs) |
| P1 | UI 6 key component tests | ⏳ Pending |
| P1 | CP ExportService + ImportService + AuditLogger + SseEmitter | ⏳ Pending |
| P1 | Agent mcp_client | ⏳ Pending |
| P2 | CP security filters + Runtime fetch + Agent main (partial) | ⏳ Pending |

See `plans/-unit-test-gap-fill.md`.

See `plans/-unit-test-gap-fill.md`.
