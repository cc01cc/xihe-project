[简体中文](README.zh-Hans.md)

# Xihe — General-Purpose Multi-Agent Collaboration Platform

**Xihe watched the sky to set the seasons and drove the sun to keep order.**
People and Agents each contribute their strengths and work together.

> **Development status:** Active development. APIs and data structures may change; production use is not recommended.

This file is the **English repository entry** for developers cloning the repository.
The documentation-site entry is
[DEV-028](docs/i18n/en/DEV-028-project-overview.md); the full navigation index is
[INDEX.md](docs/i18n/en/INDEX.md).

## 1. Shortest Startup Path

```bash
mise install          # install the pinned toolchain
mise run setup        # install module dependencies
mise run dev          # start the daily host development stack
```

`.env`, `.env.dev`, `.env.test`, and `.env.prod` are checked in as safe baselines;
no template copy is needed. Put personal credentials only in the gitignored `.env.local`.

Docker runs **only PostgreSQL**.
The Control Plane, Agent, Runtime, and UI run as native processes started by mise.
The UI uses port `12630` by default (stack-1); for parallel stacks, see
[DEV-043 §4](docs/i18n/en/DEV-043-runtime-modes.md) "Parallel stacks".
The full-Docker Compose entrypoint is retired (frozen 2026-10-07); daily work uses
`mise run dev` only.

Run these commands after startup as needed.
`mise run dev` does not perform these steps automatically:

```bash
mise run dev:import-config     # import non-secret configuration
mise run xihe -- provider add <provider> --scope USER --label <label>  # create a Provider Connection
mise run reset-admin                # reset the local development admin password
```

The first-run path (fresh instance to first reply) is in
[DEV-033](docs/i18n/en/DEV-033-first-run-gold-path.md).
**First use includes default seeding** (`FirstRunContentSeeder`): onboarding seeds a default workspace and default agent presets when enabled, or you can attach additional local directories via `direct_attach`.

**Installer sources live in `packages/pkg`**: `build-installer.mjs --stage-only`
assembles the installable stage, `build-installer.mjs` builds the NSIS installer when
`makensis` is available, and `launcher.mjs` is the dev/smoke supervisor. Artifacts land
under `.tmp/pkg/` (gitignored). Build prerequisites and the verified first-run
boundaries are in [DEV-043 §5 / packaged product](docs/i18n/en/DEV-043-runtime-modes.md).

For CLI commands, single-repository operation, or port and multi-stack details, see
[DEV-002 Developer Guide](docs/i18n/en/DEV-002-developer-guide.md).

### Core paths at the current HEAD

- **First run** — The user performs two actions: confirm the seeded administrator (the password may be changed),
  then submit the DeepSeek key. The account rewrite returns a signed-in session, and `READY` lands directly in the
  default workspace's welcome session. There is no manual `/login` round trip and no "enter workspace" click.
  Resources, recommended MCP and the managed Node runtime stay in an optional guide drawer.
- **TO/CC and default recipients** — An omitted `toParticipantIds` uses the Session's default TO set; an explicit
  empty array is a message-only send. Each AGENT TO target gets its own Run, while CC and HUMAN TO targets are
  notify-only. A successful Agent send writes this turn's effective TO as the next default; a message-only send
  never changes the stored default. The workspace template is `agent-config.defaultParticipants`; editing it
  affects only sessions created afterwards.
- **B1 directional credentials** — CP→Runtime uses `XIHE_RUNTIME_INBOUND_TOKEN`, Runtime→CP uses
  `XIHE_RUNTIME_SERVICE_TOKEN`, and CP↔Agent uses `XIHE_AGENT_API_TOKEN`. Each stack also generates an
  `XIHE_OPERATOR_TOKEN` that works only on credential rotation. One key has one direction; the shared
  `XIHE_CP_API_TOKEN` is retired and must not be reintroduced.
- **Run Lease** — Every Run receives a signed, run-bound lease (`x-xh-run-lease`) carrying run/session/workspace,
  audience, operation mask and expiry. CP checks liveness and revocation; Runtime verifies signature and scope
  locally. Runtime currently shares the HMAC key, so a compromised Runtime can still forge a lease; asymmetric
  signing is the remaining B1 hardening item.
- **Parent-child Runs** — `spawn_agent` creates a child Session/Run and parks the parent in `awaiting_child`.
  Once every child is terminal, CP wakes the same parent Run with a `childResults` array of seven fields:
  `toolCallId`, `childSessionId`, `childRunId`, `state`, `summary`, `errorCode`, `truncated`.
  A join carries at most 32 children; a summary is capped at 4000 Unicode code points.
- **Single-machine multi-stack** — `stack-1` through `stack-8` each get distinct ports, PostgreSQL database
  `xihe_<n>`, stack secrets, and (stack 2 and above) `.xihe-stacks/<n>/{workspaces,logs,state}` roots.
  Start stacks on demand instead of keeping two resident stacks.

Detailed contracts: [DEV-033](docs/i18n/en/DEV-033-first-run-gold-path.md) for first run,
[DEV-017](docs/i18n/en/DEV-017-session-architecture.md) and [USER-001](docs/i18n/en/USER-001-user-guide.md)
for TO/CC, [DEV-024](docs/i18n/en/DEV-024-authentication-matrix.md) and
[DEV-040](docs/i18n/en/DEV-040-agent-identity.md) for credentials and Run Lease,
[DEV-039](docs/i18n/en/DEV-039-principal-orchestration.md) for parent-child Runs, and
[DEV-043 §4](docs/i18n/en/DEV-043-runtime-modes.md) for multi-stack operation.

## 2. Architecture

UI and Agent are two separate operating entities.
The Control Plane (CP) owns routing, permissions, audit, and LLM egress.
Runtime provides process and file execution for workspaces; the isolation level depends
on the execution backend.

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart LR
  subgraph Actors["Operating entities"]
    UI["UI<br/>reference: Vue 3 · TypeScript"]
    AGENT["Agent<br/>reference: Python · LangChain"]
  end

  subgraph Management["Control Plane<br/>reference: Java · Spring Boot"]
    CP["Identity · permissions · audit<br/>MCP reverse proxy<br/>LLM dispatch"]
  end

  subgraph Infra["Infrastructure"]
    RUNTIME["Runtime<br/>reference: Rust · Sandbox"]
    DB[("PostgreSQL<br/>17 + pgvector")]
  end

  LLM["LLM Providers<br/>External model services"]

  UI <-->|"chat POST / SSE events"| CP
  AGENT <-->|"Agent requests / SSE stream"| CP
  AGENT -->|"MCP Streamable HTTP"| CP
  CP -->|"MCP reverse proxy / REST"| RUNTIME
  CP -->|"state / audit"| DB
  CP -->|"LLM dispatch"| LLM

  classDef ui fill:#dbeafe,stroke:#2563eb,color:#172554,stroke-width:2px
  classDef agent fill:#f3e8ff,stroke:#9333ea,color:#3b0764,stroke-width:2px
  classDef control fill:#fef3c7,stroke:#d97706,color:#451a03,stroke-width:2px
  classDef runtime fill:#dcfce7,stroke:#16a34a,color:#052e16,stroke-width:2px
  classDef data fill:#e2e8f0,stroke:#475569,color:#0f172a,stroke-width:2px
  classDef external fill:#ffe4e6,stroke:#e11d48,color:#4c0519,stroke-width:2px

  class UI ui
  class AGENT agent
  class CP control
  class RUNTIME runtime
  class DB data
  class LLM external
```

The diagram reads left to right: operating entities, the Control Plane, and
infrastructure. LLM Providers is an external service reached through CP dispatch.
Chat requests and SSE events use independent HTTP channels in opposite directions;
tool calls go through CP's MCP reverse proxy.

The diagram shows the current reference assembly, not a language requirement.
The language-neutral contract lives under `spec/` (HTTP, events, persistence,
and fixtures); any implementation that satisfies that contract can fill a module slot.
Java + Spring Boot is the current Control Plane reference implementation.
The Go and MoonBit Control Plane implementations are partial research tracks,
not production-equivalent replacements. UI, Agent, and Runtime labels below
likewise describe the current reference implementations.
This portability is about implementation language; PostgreSQL + pgvector remain
the persistence contract for this milestone and are not implied to be swappable.

**LLM egress is consolidated behind CP**: the Agent renders the request body for the
selected apiType and sends it to CP's `/internal/v1/llm/dispatch`; CP forwards it to the
provider. Provider credentials and base URLs are never sent to the Agent. CP reads the
forwarded body without injecting fields.

For protocol and module boundaries, see
[DEV-001](docs/i18n/en/DEV-001-system-architecture.md) and
[DEV-014](docs/i18n/zh-Hans/DEV-014-control-plane-architecture.md) (zh).

## 3. Modules and Reference Stack

| Module | Responsibility | Current reference stack |
|---|---|---|
| UI | Human interaction surface | Vue 3, TypeScript, Vite, Pinia, Tailwind CSS |
| Agent | LLM orchestration and tool selection | Python, FastAPI, LangChain, LangGraph |
| Control Plane | Authentication, routing, permissions, audit | Java, Spring Boot (reference); Go and MoonBit research tracks are partial |
| Runtime | Isolated workspace and process execution | Rust, rmcp, Axum |
| Data layer | Persistence and vector retrieval | PostgreSQL, pgvector |
| Development tools | Build and local orchestration | Node.js, pnpm, Maven, uv, mise, Docker |

Versions are authoritative only in each package manifest:
`packages/ui/package.json`, `packages/agent/pyproject.toml`,
`packages/control-plane/pom.xml`, `packages/control-plane-go/go.mod`,
`packages/control-plane-moonbit/moon.mod`, and `packages/runtime/Cargo.toml`.
This file does not copy version numbers; they have drifted here before.
The toolchain pin is in `mise.toml` and `packages/runtime/rust-toolchain.toml`.

## 4. Feature Status

The status vocabulary has four values: Available / Limited / In progress / Frozen.
This table gives conclusions by capability domain; per-item identifiers, error codes,
acceptance evidence, and full boundaries live in the domain documents and are not
repeated here.

| Capability domain | Status | Available now | Main boundary | Details |
|---|---|---|---|---|
| Sessions and multi-principal collaboration | Limited | Sessions, attribution, mentions, Judge, delegation, per-Agent Session grants | No delegation across workspaces or instances | DEV-017, DEV-039 |
| Authorization, approvals, and audit | Available | JWT auth, principals, policies, Session grants, checkpoints | Create, bind, and use are separately authorized | DEV-024, DEV-037, DEV-040 |
| Model egress, tools, and streaming | Limited | CP dispatch, templates, Session-scoped MCP/tool/skill/credential grants, MCP proxy, SSE | Single `workingRoot` per Session; no per-root selection | DEV-013 §2.3, DEV-016 |
| Context and Agent capabilities | Limited | Per-run Skill catalog snapshot paired with `skill_read`, memory slots, nested AGENTS.md JIT | No memory vector search; `toolMode=none` suppresses both catalog and `skill_read` | DEV-013, DEV-017 |
| Workspace execution | Limited | `direct_attach` with `windows-mxc` or `windows-host` | Docker backend fully frozen; `windows-host` is a path guard, not a process sandbox | DEV-018, DEV-031 |
| Files, knowledge, and multimodal input | Limited | Images, PDF, voice, RAG, KaTeX | Mermaid/OCR absent; one `workingRoot`; RAG needs an embedding profile | USER-001, DEV-010, DEV-018 |
| UI and localization | Available | Themes, zh-Hans/en, multi-tab dock | Layout only in localStorage | DEV-010, DEV-011 |
| Development, testing, and distribution | In progress | `mise run dev`, `xihe` CLI, `validate` | Packaging from `packages/pkg`; NSIS shell unverified | DEV-002, DEV-033 |

## 5. Testing

During implementation, start with the affected subset (L0; the full definition is in
[DEV-045](docs/i18n/en/DEV-045-test-entry-points.md)):

```bash
mise run test:ui:changed      # run related UI unit tests from git diff
# Also run test:agent / test:cp / test:runtime for changed modules.
```

At closeout and milestones (L1/L2; record the trigger in the task record before running):

```bash
mise run validate             # closeout aggregate (lint, types, build, tests, fixtures)
mise run validate:full        # validate + test:runtime + test:integration (no E2E)
mise run test:e2e:fixtures    # e2e fixture self-tests; no stack, seconds
mise run test:e2e:host        # host E2E; the dev stack may keep running; each round is isolated
```

The full gate command list, per-gate semantics, and current readings are not maintained
here: see [DEV-002](docs/i18n/en/DEV-002-developer-guide.md) and
`packages/devkit-core/gates.registry.json` (the single source of truth for the gate list).
Test strategy: DEV-020/021/022.

Cargo tasks in this repository run through `scripts/cargo-run.mjs`.
When `XH_CARGO_TARGET_ROOT` is set, builds land under that root instead of the H: volume.
Bare `cargo` and the IDE still follow `.cargo/config.toml`; see DEV-046 §1.

## 6. Documentation

The full index is [INDEX.md](docs/i18n/en/INDEX.md); it is a pure navigation file and is
not rendered by the documentation site. The English index lists translated pages; pages
without an English version remain in the Chinese original.

| Document | Content |
|---|---|
| [DEV-001](docs/i18n/en/DEV-001-system-architecture.md) | System architecture and communication protocols |
| [DEV-002](docs/i18n/en/DEV-002-developer-guide.md) | Environment setup, run modes, and debugging |
| [DEV-033](docs/i18n/en/DEV-033-first-run-gold-path.md) | First run: from blank instance to first reply |
| [DEV-034](docs/i18n/en/DEV-034-spec-contract-map.md) | Contract map for the four specification surfaces |
| [DEV-018](docs/i18n/en/DEV-018-known-issues.md) | Known issues and frozen boundaries |
| [USER-001](docs/i18n/en/USER-001-user-guide.md) | User guide |
| [spec/README.md](spec/README.md) | Project-level contract entry; not rendered by the documentation site |
| [AGENTS.md](AGENTS.md) | Development guide and project conventions |

### MVP acceptance entry

The MVP milestone is the only milestone; `M0`–`M4` are gates and `W1`–`W5` are acceptance
dimensions. The acceptance entry is `internal/A03-xihe/milestones/`;
the retired acceptance contract remains history only:

```bash
onekit a03 milestones list
node A03-xihe/scripts/mvp-verify.mjs --help
```

`mvp-verify.mjs` reads `internal/A03-xihe/milestones/index.json` and the recorded
frontmatter; its row set is exactly `MVP + M0–M4 + W1–W5`. Evidence is discovered under
`internal/A03-xihe/evidence/YYYY-MM-DD-*`; `--contract` is retired and rejected.
A dirty A03 tree downgrades any otherwise-PASS row to `IN_PROGRESS`, never PASS.

## 7. Philosophy

**An Agent is not a tool; it is a role on the team.**
People and Agents both have responsibilities and permission boundaries.
CP applies shared policy and audit; Runtime provides the constrained execution space.

## 8. License

Apache-2.0
