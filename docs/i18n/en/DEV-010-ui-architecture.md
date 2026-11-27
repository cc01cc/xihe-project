---
title: DEV-010 - UI Architecture
category: dev-guide
lang: en
sidebar_group: "Developer Guide"
sidebar_order: 10
created: 2026-10-10
updated: 2026-11-05
status: active
---

# DEV-010: UI Architecture

> Vue 3 + Pinia + vue-router + Vite + Tailwind CSS 4 + reka-ui. The UI only talks to CP (`fetch POST` + persistent SSE); it never calls the Agent or Runtime directly. Boundary with DEV-017
    is "UI implementation vs Session domain": routing/views/components/transport live here; store responsibility boundaries and cross-view sync live in DEV-017.

### SPEC pointer

Cross-page interaction state, design system, and accessibility contracts live in the root-level proposed SPECs:

- [`spec/ui/interaction-model.md`](../../../spec/ui/interaction-model.md)
- [`spec/ui/design-system.md`](../../../spec/ui/design-system.md)
- [`spec/ui/accessibility.md`](../../../spec/ui/accessibility.md)

These SPECs neither copy the OpenAPI/SSE schemas nor replace the concrete page flows of a feature PLAN.

## 0.1 Workspace context (PLAN-0559)

- The workspace lives in the URL + sessionStorage; localStorage keeps only token/user.
- Each workspace-scoped request carries X-Workspace-Id; switching clears workspace-scoped caches and discards stale responses.
- Roles: OWNER/EDITOR/VIEWER. VIEWER write affordances are hidden; CP remains authoritative with 403.
- Cross-tab logout uses BroadcastChannel + storage fallback; workspace switches are not broadcast.

## 1. Routing and layout

`packages/ui/src/router/index.ts`:

| Route | Component | Behavior |
|---|---|---|
| `/` | redirect | → `/workspace` |
| `/workspace` | `WorkspacePicker` (inside `AppLayout`, when no tab context) | **Explicit workspace picker** (PLAN-0608): roles come from the authoritative `GET /workspaces`; with a tab context the guard redirects to `/workspace/{id}` |
| `/workspace/:workspaceId` | `WorkspaceView` (inside `AppLayout`) | Workbench (file tree / main area / dock); may show the no-Session empty state |
| `/workspace/:workspaceId/session/:sessionId` | `WorkspaceView` (inside `AppLayout`) | Selects a Session belonging to the Workspace and displays the session page |
| `/workspace/:workspaceId/environment` | `WorkspaceEnvironmentView` (inside `AppLayout`) | Workspace execution environment |
| `/workspace/:workspaceId/settings` | `WorkspaceSettingsView` (inside `AppLayout`, PLAN-0560) | Exactly four **real tabs**: Config (per-workspace layer domains) / Workspace MCP / Workspace skills / General (OWNER rename/delete). Members became a first-class page (this task), and the stale `?tab=members` redirects there. The stale `?tab=credentials\|knowledge` falls back to General and renders a migration notice (no 404, no silent jump). The workspace layer of MCP and skills was moved back here by this ruling  <!-- task-236 D-1432 task-41 --> |
| `/workspace/:workspaceId/scheduled-tasks` | `ScheduledTasksView` (inside `AppLayout`) | Scheduled tasks; participates in routing as one tab of the **middle route tab bar** (`router/index.ts`) |

All Workspace routes share `AppLayout`. `AppLayout` is **two-tier left nav + main area**: leftmost `GlobalRail` (collapsible: 56px icon-only ↔ icon + label) + navigation panel (default
    **280px**, collapsible and draggable 220–360) + main area. Workbench content is owned by `WorkspaceWorkbench` (structure: see the `WorkspaceView` bullet in §2), with the **middle route
    tab bar** `WorkspaceTabBar` on top (a projection of the existing routes — no new routes; `chat` is always open, the other three are a per-workspace persisted open set). Visiting
    `/workspace` with no tab context renders the **explicit workspace picker** `WorkspacePicker` (PLAN-0608). Chat is a Session view inside the Workspace feature, so there is no standalone
    `/chat` route; unmatched paths fall back to `/workspace`. A Session ID does not replace a Workspace ID (PLAN-222, archived at
    plans/archive/20260911/PLAN-222-XH-lazy-workspace-execution.md).

## 2. View layering

- **WorkspaceView** (`features/workspace/pages/WorkspaceView.vue`): an **assembly layer** — it only wires routing/layout; the workbench body is owned by `WorkspaceWorkbench` (rail 56 +
  navigation panel + file tree / main area / dock, see §1 and this bullet). It mounts Chat when a Session is selected, otherwise shows the create-Session empty state; on
  `400 WORKSPACE_CONTEXT_CONFLICT` / `409 WORKSPACE_CONTEXT_REQUIRED` it falls back to the workspace picker `WorkspacePicker` (PLAN-0608) instead of a dead-end toast. The single
  workspace-creation entry is `WorkspaceCreateDialog` (PLAN-0384: empty-state entry + toolbar "Add Workspace" share one dialog). Flow = storage mode (managed copy / direct use of a
  directory) → Runtime-visible source browser for direct-attach only → execution-mode cards gated by real capability probes (MXC experimental / windows-host high risk / docker disabled
  later) → confirmation summary and host-risk confirmation → create (`Idempotency-Key`). Managed copy v1 is file-import only (docker execution comes later) and offers no execution-mode
  choice; workspace rename/delete go through `WorkspaceSettingsView` (`features/workspace/pages/WorkspaceSettingsView.vue`, PLAN-0560: general section lets OWNER edit/delete with a second
  confirmation; config section reuses `ConfigLayerPanels`; MCP is `WorkspaceMcpPanel`; the old `WorkspaceSettingsDialog` is retired); mobile (<768px) uses a separate IA (§7: tree Sheet +
  Chat bottom drawer).
- **ChatPanel** (`features/workspace/chat/components/ChatPanel.vue`): the embedded conversation component for Workspace Chat (message list + input + `SSEStream`); receives a `sessionId`
  prop; the attachment write entry is `handleSend`.
- **FollowUpQueuePanel** (`features/workspace/chat/components/FollowUpQueuePanel.vue`, PLAN-0442): the inline durable Follow-up queue surface inside ChatPanel, driven purely by snapshots —
  FIFO count (hard cap 5), per-item withdraw, whole-queue Continue while paused, capacity footer; admitted children cannot be withdrawn, and attempted `child_ambiguous` completed items are
  echoed via message status. While a Run is in progress, `InputArea` exposes an explicit "Queue" action (`chat-queue-button`, `POST /api/v1/sessions/{sessionId}/follow-ups` with an
  Idempotency-Key) that is distinct from normal send semantics — while the queue is non-empty CP rejects normal sends with 409. Refresh/reconnect restores from snapshot rather than SSE
  memory; design preview and user visual approval are in `plans/PLAN-0442-XH-run-guidance-follow-up/design.md` decision #24.
- **GuidancePanel** (`features/workspace/chat/components/GuidancePanel.vue` + `composables/useGuidance.ts`, PLAN-0530): a separate "guide the running run" surface for in-flight Runs, fully
  separated from Send/Follow-up/Stop (own i18n namespace `chat.guidance*`). Its single data source is the CP snapshot `GET /api/v1/chat/runs/{runId}/guidance` (no Guidance SSE event —
  option ① of the ruling); submission goes through `POST .../guidance` + `Idempotency-Key`. It lists source/time/status (`pending`/`consumed`/`terminal_expired`) in ascending CP `sequence`
  order. Input is enabled only when the UI-projected state ∈ `{executing, thinking, awaiting_approval}` (mapping CP `{running, streaming, awaiting_approval}`); after a Run reaches a
  terminal state the input hides but the **list stays** (`ChatPanel.lastRunId`) and clears on Session switch. Refresh triggers: mount, after submission, streaming stop, the `runRecovery`
  signal, and session SSE reconnect (`handleDerivedStateRefresh`). Terminal convergence is in `spec/session/chat-run-operation.md` §Run Guidance. Error recovery (PLAN-0536):
  `409 GUIDANCE_RUN_NOT_ACTIVE` → inline banner + **clear the draft** (`useGuidance.submit` returns `ok|clear|keep`); other errors keep the draft. The former cannot be asserted in a browser
  (by the time the 409 arrives the Run is not active and the input is unmounted per §3.1), so `__tests__/GuidancePanel.spec.ts` covers it.
- **WorkspaceToolbar**: keeps only **chat-level** controls (upload/refresh); **the session dropdown is removed** (PLAN-0582 T4.1/S1) — session switching only happens through the navigation
  panel; page-level entries (Environment / Settings / scheduled tasks) moved to the **middle route tab bar** (`WorkspaceTabBar`, S3a) instead of full-page jumps from the toolbar; on mobile
  it collapses to + (new chat) and a ⋯ overflow menu.
- **FileNodeMenu** (`features/workspace/components/FileNodeMenu.vue`): reka-ui `ContextMenu` wrapper; files: Rename/Move/Duplicate/Copy Path/Delete; directories: New File/New
  Directory/Rename/Move; text goes through `write_file` MCP, binaries through `POST /api/v1/files/upload` FormData (PLAN-262 M0/B-3).
- **Sidebar (navigation panel)**: panel head = **workspace row** (current workspace name/switch/create/import/members entry) + new chat + session search box + session tree; "New Chat" opens
  the create-Session flow in the current Workspace; clicking a Session navigates to `/workspace/:workspaceId/session/:sessionId`. The **orphan bottom "Workspace" nav item is removed**
  (PLAN-0582 S1): workspace entry only exists in the panel head, `<1024` collapses the panel into a sheet drawer, and a missing workspace fails closed.

## 3. Five component families

Located in `packages/ui/src/components/ui/` — chat UI components developed in-house (replacing the old third-party virtual-list approach):

Design lessons (cross-checked against official shadcn-vue components; details in PLAN-243 appendix A):

- **Layering discipline**: alignment/avatar/timestamp belong to Message; Bubble only owns the surface (already done in-house — confirmed).
- **Explicit state**: upload state is driven by a `state` prop, never derived from the service.
- **Accessibility baseline**: decorative icons `aria-hidden`, disabled buttons `inert` + `tabindex=-1`, thinking state `role=status` (missing items are filled during the a11y pass).
- **BubbleGroup**: merges consecutive sends by the same sender, preventing tool-call bursts from flooding.
- **Footer actions slot**: the standard position for copy/retry/feedback; the hover bar converges there.
- **Coupling verdict**: the five families themselves have zero store references (verified); container-level coupling is normal separation; MessageItem holding three roles is an observed
  candidate for splitting.

| Family | Purpose |
|---|---|
| `message-scroller/` | Scroll container: following-bottom → free-scrolling → anchored-to-message → settling-jump state machine; `shallowRef` + `data-*` to avoid high-frequency reactivity |
| `message/` | Message cards: Message / MessageGroup / Avatar / Content / Header / Footer |
| `bubble/` | user / assistant / system bubbles, managed by cva |
| `attachment/` | Media/file/action buttons with state/size/orientation variants |
| `marker/` | Time/status separators |

## 4. Transport layer (persistent session-level SSE, PLAN-230)

> Layering principle: **all transport primitives are third-party; in-house code only handles session semantics**. Primitives: `@microsoft/fetch-event-source` (UI), Spring `SseEmitter` (CP),
    HTTP SSE; about 800 in-house lines: chatTransport (single-flight/backoff) + useSSE + SSEStream + useStreamParser, plus CP `SseEmitterManager` (single active/generation/lease/409).
    Off-the-shelf options (AI SDK useChat, TanStack ChatClient) solve generic chat over standard protocols; the bespoke session semantics have no off-the-shelf implementation. Tracking
    TanStack AI (PLAN-243 TD-2); re-evaluate when multi-device/multi-session arrives.

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart LR
    T["chatTransport<br/>(single-flight + backoff)"] --> S["SSEStream<br/>(hint routing / parser swap)"]
    S --> P["useStreamParser<br/>(MessagePart classification)"]
    P --> C["chatStore<br/>(Message.parts)"]
    C --> V["Message bubble rendering"]
```

- **chatTransport** (`services/chatTransport.ts`): single-flight connection per `sessionId` (`connectionGeneration` + `intentionalStops`); `onerror` applies exponential backoff (from 250ms,
  capped at 5s); `onclose` schedules reconnects (no retry cap; stops only on `intentionalStops`); 401 clears the token and redirects to `/login`.
- **useSSE** (`features/workspace/chat/composables/useSSE.ts`, returns `connect/disconnect/sendMessage`; no ensure-connected method): before sending, `SSEStream` manually confirms the
  connection (if not connected: `connectSession` + wait); CP-side 409 (`SSE_SUBSCRIPTION_REQUIRED` / `CHAT_IN_PROGRESS`) is handled by the caller — the UI has no automatic 409 retry branch.
- **SSEStream**: tokens carrying a hint (`reasoning`/`text`) append via `chatStore.appendToParts`; tokens without a hint go through `useStreamParser.handleToken` and then a full
  `replaceStreamingParts` replacement; `done` only ends the run; `heartbeat` (15s) never enters a business bubble.
- **Run-level fan-out (PLAN-0645 M2, 2026-11-04)**: the session SSE is persistent and one connection may carry **`maxConcurrentRunsPerSession` (default 2) runs** at once (admission was
  opened in M0/M1). Therefore the entire path from transport to view fans out by `runId` — no assumption of "one live bubble per session" is allowed:
  - Callback signatures: `onStart(runId?)`, `onToken(token, hint?, runId?)`, `onDone(outcome?, runId?)`; `onStart` fires once per run (new bubble) and `done`/`error` only converge **their own** run.
  - `useSSE` scope is `Map<runId,{contentStarted}>` (the `""` key is the fallback scope for runId-less legacy events and never preempts runId-carrying tokens); `isStreaming` is a
    session-level aggregate (false only when the last scope closes).
  - `chatStore` live bubbles are addressed by the composite key `(sessionId, runId)` (`getStreamingMessageId(sessionId, runId?)`, `appendToParts(..., runId?)`,
    `finalizeStreaming(sessionId, runId?)`…); when `202` arrives late, `adoptRunId` re-keys the fallback-scope bubble to the real runId (otherwise an extra bubble appears).
  - `SSEStream.vue` parser / terminal errors / responder attribution are all per-run (three Maps: `parsers`/`terminalErrors`/`responders`); the envelope's `participantId` carries no runId
    and is consumed by the next run-level callback into the corresponding bubble.
  - **Wire prerequisite (T0.2 clause, see OpenAPI `GET /api/v1/events`)**: run-level events must carry `runId`; CP stamps it at the relay/dispatch exit (an explicit producer value wins).
    Any new run-level event must carry `runId`, otherwise clients cannot fan out.
- **useStreamParser** (`features/workspace/chat/composables/useStreamParser.ts`): classifies tokens in real time into `MessagePart[]` (`text`/`reasoning`/`citation`/`artifact`);
  `Message.parts` replaces the old `marked`; code rendering goes through `MarkstreamCodeBlockAdapter` + `parts/TextPart`.

### 4.2 Multi-principal thread rendering (PLAN-0659)

A session is **multi-principal** (human participants + multiple Agent principals), so one thread mixes producers. Four UI contracts (all **presentation-layer projections** — no SSE wire
    change, no delivery-backend change, no new design tokens):

- **Run grouping (T1.1)**: `chat/runView.ts` provides `runShortCode` (**display only** — any assertion or identity uses the full `runId`) and `formatRunDuration` (`createdAt → terminalAt`;
  no duration while in flight and no timers). `MessageList` segments by adjacent `runId`: in grouped mode each run gets a `RunGroupHeader` (run short code · principal name · status ·
  duration) and member messages are indented (`run-group-body` left border); **runs ≤1 are not grouped** (no extra noise for a single run); **failed/cancelled runs collapse by default**
  into a one-line run header, expandable on click. Sources: `GET /chat/sessions/{id}/runs` summaries + each message's own `runStatus/terminalOutcome` fallback; `ChatPanel.sessionRuns` has
  **only the catch-up loop as consumer while a session is active** (each tick writes summaries; terminal-point fetches happen only when no catch-up loop is running) — two consumers of the
  same event would drift call-count semantics (this backlog item lesson). <!-- BL-228 -->
- **Actor badge (T1.2)**: `chat/actorView.ts#actorOf` derives only from **server-side attribution** (`Message.participantId` → session participant roster row); no attribution ⇒ render
  nothing, never guess PRIMARY. `hasMultipleActors` (≥2 distinct producers) decides whether **process rows** (thinking/tool cards in `ProcessRow`) carry a badge: initial-letter dot + name,
  with `data-actor-principal-id`/`data-actor-kind` as DOM assertion surfaces. **Color-neutral** (no per-principal colors — D31-10): legibility comes from initial + name + kind.
- **Delivery semantics (T1.3)**: `chat/deliveryView.ts` emits the three-state message header `Send→(A) · @mentioned(highlighted chip) · CC→(B,C)`. TO/CC come from composer send parameters
  (`asParticipantId` / `cc`) and are turned by `ChatPanel` into a **local send-state view** on `Message.delivery` (not persisted to localStorage, not on the wire); `@` is rebuilt from the
  body + roster (longest name first, full tokens only). The three states are de-duplicated (@ never enters the CC list); only `role=user` does @ rebuilding. **Limitation (this backlog item,
  P3)**: delivery semantics have no durable carrier ⇒ TO/CC is lost after a session reload, while `@` survives. <!-- BL-239 -->
- **Delegation DAG (T1.4)**: `chat/delegationGraph.ts` projects sessions into a parent→child graph (`kind=SPAWN` + `spawnedFromSessionId`, same source as the 0655 session tree); node status
  comes from the parent session's derived state and budgets from the root session's delegation usage. `DelegationDagPanel` lives in the right dock (tab `delegation`, toolbar entry) and
  draws edges with SVG (no graph library); **truncated/orphan/cycle dirty data is made explicit** (a `truncated` hint, orphans are not force-attached, cycles are rooted at the current
  session with recursion protection). Root = the top of the current session's ancestor chain; DFS order, `depth` starts at 0.
- **Projection prerequisites**: session lists must pass through `kind`/`spawnedFromSessionId`/`spawnedAt` (required in the OpenAPI `Session` contract; `api.ts#normalizeSession` once dropped
  all three, making the 0655 tree / 0659 DAG permanently empty on the real path — fixed in `d880d705`). When historical messages have no `participantId` attribution (**this backlog item**),
  neither the identity row nor the actor badge is rendered — no guessing. <!-- BL-197 -->

### 4.1 Workspace-level event SSE (PLAN-0350)

- `useWorkspaceSSE` opens a separate subscription per `workspaceId`, also active when the Workspace has no Session; the connection key uses `workspace:<id>` and never shares Session
  semantics with Chat SSE.
- `WorkspaceEvent` only carries relative paths, change type, source, and the Workspace-local `sequence`; `Last-Event-ID` is saved by `chatTransport` and sent on reconnect.
- `file_changed` triggers a Workspace store refresh; unmodified open files are re-read, and files with unsaved local edits only show a conflict hint; `snapshot_required` triggers the
  existing HTTP/MCP file-tree compensation.
- File contents, directory trees, and large payloads never enter SSE; the full contract is `docs/api/inventory.md` and `plans/PLAN-0350-XH-channel-heartbeat/spec/`.

## 5. Attachments UI flow / i18n / theme

- **Attachments**: `services/attachmentService.ts` (function module) batch-uploads via `POST /api/v1/sessions/{sessionId}/attachments` with front-end whitelist/500 MiB size validation; the
  upload entry is `InputArea` (`ChatPanel.handleSend` only sends the message + passes fileIds through); with text, attachments are merged into the send, without text it is an
  attachment-only message; `MessageItem` renders via `/api/v1/files/{fileId}`; workspace files are writable through `POST /api/v1/files/upload` with a 64 MiB per-file limit (attachment
  read-only convention in DEV-017).
- **Images**: drag/select triggers automatic Canvas compression (`maxDimension(file, 2048)`); PDFs preview via pdfjs-dist (dynamic import) plus text extraction.
- **i18n**: `t()` based, `zh-CN`/`en-US` locales; convention: `t()` messages must avoid `{...}` placeholders (some historical copy still contains them — known exception).
- **Theme**: dark / light / system (`ConfigSettings` dropdown); reka-ui (coexisting with the shadcn-vue wrapper layer) + Tailwind v4 HSL variables. **Default visual language = B (dense,
  D31-M2)**: tokens live in `:root` of `packages/ui/src/styles/main.css` (body 14px / line-height 20px, 4px spacing step, primary radius 4px, single accent `#2450c8`; before this ruling it
  was a 3.5px step + line-height 1.55, see the `@theme` comment at `main.css:290`); A/C exist only via `?variant=a|c` for comparison and regression, and components must not scatter new
  color values. <!-- D-1842 -->
- **Feedback**: Toast (vue-sonner) is the primary channel; plus confirm dialogs (ApprovalModal/ConfirmModal) and inline form errors; console / IndexedDB 10k log paths both work, telemetry
  sending is currently disabled (see DEV-004).

## 6. ChatRun and toolMode

`ChatPanel` defaults to `toolMode=none`; `WorkspaceView` explicitly passes `toolMode=workspace`. `SSEStream` submits `provider`, `model`, `toolMode`, and a fresh `Idempotency-Key` together.
    Chat UI, ChatStore, and Chat lifecycle UI adaptation live in `features/workspace/chat/`; SessionStore and CP's canonical Session/Message/ChatRun lifecycle do not move with the UI
    feature.

Send state has two layers — transport run and assistant content: a user message is added only after CP returns `runId`, and an assistant message is created only on the first
    token/reasoning/artifact. `error`, `partial`, and `ambiguous` end the send state while keeping recoverable state; an empty assistant is removed; inline errors and toasts use the same
    payload.

## 7. Workspace mobile standalone IA (PLAN-262 decision 15)

> **Mobile: no new adaptation or features during the MVP phase (user ruling 2026-11-10); the existing implementation and test cases stay as they are.**
> New UI does not add mobile layouts, drawers or breakpoints. The implementation described in this section, and the existing mobile tests that cover it, are kept unchanged and keep running —
    they are the regression protection for the existing design. Released by the user once the desktop MVP is accepted.

Mobile (`<768px`, Tailwind `md:` breakpoint) is not a responsive compression of the desktop three-column layout but a separate information architecture:

- **Single-column stack**: top bar hamburger button (opens the file-tree Sheet) + breadcrumbs + Environment entry; editor full screen; desktop left/right columns hidden via `hidden md:flex`.
- **File tree**: `Sheet side="left"` full-height drawer (`features/workspace/components/MobileWorkspaceSheet.vue`); the tree component is shared with desktop `FileTree` (same
  store/controlled expanded).
- **Chat**: bottom drawer (`features/workspace/components/MobileChatSheet.vue`, `Sheet side="bottom"` `h-[75vh]`) + floating Chat button at bottom right; shares the Session store with the
  desktop ChatPanel.
- **Context menu**: long-press triggers ContextMenu on mobile (reka-ui native semantics); complex operations use a bottom action Sheet.
- **Dialogs**: Create/Settings/Prepare become full-screen Sheets on mobile (`SheetContent side="bottom"`).
- **Acceptance**: desktop 1440 is the M3/M4 Visual baseline; mobile 390px uses an independent Playwright viewport + screenshot acceptance (PLAN-262 §5.1).

## 8. Workspace complex-UI foundation (PLAN-262 decision 14)

The workspace file-management UI is built on reka-ui headless primitives plus local vendored wrappers (`components/ui/context-menu/`, `components/ui/tree/`); component sources follow
    shadcn-vue design conventions without depending on the shadcn-vue CLI package:

- **ContextMenu** (`ContextMenu/ContextMenuTrigger/Content/Item/Separator`): keyboard navigation/focus management/ARIA/submenus built in; `@select` is the selection event (`preventDefault`
  prevents closing); long-press = right-click on mobile.
- **Tree** (`TreeRoot/TreeItem`, controlled `v-model:expanded`): `getKey=node.path`, `getChildren=node.children`; `expandedPaths` (a store `Set`) ↔ array two-way mapping; `update:expanded`
  is not written back while searching (search expansion is a temporary union).
- **Constraints**: the `TreeVirtualizer` wrapper exists but is disabled by default (trees currently load fully recursively; virtualization gains await large-data validation);
  `AlertDialogAction` closes unconditionally on click — scenarios needing "stay open on validation failure" (e.g. delete confirmation) must use a plain destructive `Button` (PLAN-262 E-3).
- **Test constraints**: programmatic MenuItem selection in reka-ui is not feasible under jsdom (the internal armed ref cannot be set by synthetic events; six combinations verified);
  component interaction wiring is covered by Playwright, unit tests only cover menu content decisions and store branches (PLAN-262 §5.1 note).

## 9. Settings information architecture (PLAN-0752, implemented)

Settings is no longer "one route per page": **layer × domain** is the only skeleton — **the layer comes from the route** (`/settings/instance/**` and `/settings/user/**` are separate pages,
    so the URL is shareable and browser back works), and the domain picks the tab.

- **Single source of the matrix**: `packages/ui/src/lib/settingsIa.ts` (this module only **queries and groups**: `LAYER_DOMAINS` is **supplied by `stores/config`**),
  `settingsLayerForPath()` (the catch-all page derives the layer from the path so a 404 never wears the wrong layer title) and `settingsDomainPath()` (domain → settings route). Current
  matrix readout (re-checked 2026-11-14, matches `stores/config.ts:164-192`): **instance 11 / user 8 / workspace-default 3 / per-workspace 3** — this ruling 49A and PLAN-0766 T2.4 moved
  four model domains out of the workspace layer, and this task then withdrew `agent-templates` and moved `agent-profile` **out of the settings area** (the old
  `/settings/{instance,user}/agent-profile` now 302s to `/members`). **`INSTANCE_DOMAINS` is still the 12-domain universe** (domain classes do not shrink when matrix cells do), so never
  write the two numbers as one. <!-- D-1122 task-485 -->
- **Group pages (one page, several sections, domains not merged)**: the `lib/settingsIa.ts#SETTINGS_GROUPS` registry currently holds `model-config` (llm-provider / context-policy /
  api-request-templates) and `agent-config` (agent-templates / agent-runtime, added by this task); a group id is **not** a domain id and never enters `INSTANCE_DOMAINS`/`LAYER_DOMAINS`. A
  layer gets a group only when the intersection of `groupDomainsForLayer()` with that layer's matrix has **at least 2** members; the shared shell is `views/settings/SettingsGroupView.vue`,
  and adding a group means one registry row plus one `SETTINGS_GROUP_VIEWS` row in `router/index.ts` plus three i18n keys. <!-- task-485 -->
- **Routing** (`packages/ui/src/router/index.ts`): `/settings/:layer/:domain` serves instance/user, `/workspace/:workspaceId/settings` serves the workspace layer through `?tab=`, and
  `/settings/*` is the catch-all 404. The legacy `/settings/knowledge` route was **removed outright — there is no redirect** (decision 10). Knowledge is a **backend gap (G3: no library
  entity)**, so `/resources/knowledge` only explains the gap, and `KnowledgeBaseView` has no reachable mount point today; its behaviour is pinned by component-level tests.
- **Sidebar**: `components/settings/SettingsSidebar.vue` (**entries grouped by layer in collapsible groups; there is no layer switcher** — the layer lives in the address, the current layer
  is expanded by default, expanding the other one is just a look, and clicking one of its entries navigates to that layer's route). **The resource group moved out of the settings area
  entirely** (PLAN-0772 M2 / this task): `SettingsResourceNav.vue` is now the row renderer of the **resources module** sidebar (`ResourcesLayout` passes `activeId`) and the settings area no
  longer mounts it, so its entries are only "config domains + instance operations and security"; the entry count is domains − group folds + group entries (the instance layer additionally
  drops permission-filtered rows; `SettingsSidebar.vue:190-203` is the only filter algorithm and `:209-214` the only counting one). **Recomputable readout**: user layer 8 − 3 (two groups
  fold three domains each into one group entry) = **5**; instance layer 11 − 3 + 2 operations + 5 security = **15**, then minus permission-filtered rows — without the `MANAGE_ROLES` atom
  `roles` drops out ⇒ **14**, and without instance-admin capability `config-locks` drops too ⇒ **13**. `e2e/mock/resources-ia.spec.ts` pins **14** for the instance-admin view. Global
  settings has **instance / user** layers only; workspace settings live inside each workspace (see the "Workspace layer is tabs, not new pages" bullet below), so the rail never shows a
  workspace layer. <!-- task-188 -->
- **Two permission faces, never mixed**: `components/settings/SettingsPermissionGate.vue` — `variant="no-atom"` is an info bar (`data-testid="settings-no-atom-notice"`, the page still loads
  because CP has no such atom); `variant="atom-denied"` is a 403 card (`data-testid="settings-atom-denied"`, names the missing atom, states "not a backend gap", and the body is not mounted
  so no useless requests fire). The five-page decision table and request-count assertions live in `internal/A03-xihe/docs/settings-m2-migration-matrix.md` §8.2 (cross-repo, one private
  layer).
- **Workspace layer is tabs, not new pages**: `features/workspace/pages/WorkspaceSettingsView.vue` has exactly four **real tabs** — `config`, `mcp`, `skills` and `general` (`SettingsTab`,
  `:55`; `data-testid="ws-settings-tab-*"`, count assertion pinned at **4**). The **workspace layer** of MCP and skills was moved back here by this ruling (this task): their panels are
  `data-testid="ws-settings-mcp"` / `ws-settings-skills` (`:434` / `:441`), and the MCP panel keeps the write gate `:readonly="!auth.canWriteWorkspace"` while the skills panel has no write
  surface at all. Members became a first-class page `/workspace/:id/members` (this task; the stale `?tab=members` redirects there), and the per-workspace config layer came back with
  PLAN-0773 M4-1 (`?tab=config`, domain set fed one-way by `LAYER_DOMAINS.workspace`). The outdated claim that `config` retires with this task no longer matched the code and has been
  corrected (this task share the root cause: an expired assertion read as a product defect). `credentials` and `knowledge` are **not tabs**: a stale `?tab=<resource>` **falls back to
  *General* silently** on this page (this task / `DSD-1511`: no "go elsewhere" shells before MVP), so it does not 404, fires no extra request and explains nothing about the move (the former
  notice `ws-settings-resource-moved` and its deep link are gone). The resources module behaves the same way: a WORKSPACE-layer deep link `?layer=WORKSPACE` **falls back silently to that
  resource's default visible layer** (`visibleLayersForResource()` / `defaultLayerForResource()`: mcp → instance, skills → user), and the pointer card `WorkspaceLayerMovedNotice` was
  removed by the same ruling. `config`, `mcp` and `skills` are real deep links and never fall back. The `?tab=` whitelist is exactly `tabFromQuery()` (`:77`) — the single judge of what
  counts as a tab. <!-- task-41 D-1432 task-236 task-253 task-468 D-1330 task-145 -->
- **Evidence**: PLAN-0752 `tasks.md` M2–M4 are done; browser harnesses live in `one/.tmp/xh/task-{78,81,82,89,91}/verify.cjs` (temp dir, not shipped; captures are in the task ledger).
- **Review record for this section**: re-checked 2026-11-14 against this task (matrix plus the `agent-config` group), this task (gap copy without internal identifiers), this task (drawer
  switched to the vendor `Sheet`, loading state to `Skeleton`, tabs to the vendor `Tabs`) and this round's `resources-ia.spec.ts` counts; all four points (counts / groups / workspace-layer
  tabs / resource-group ownership) were verified against the code. <!-- task-485 task-509 task-510 -->

## 10. Layout and region naming contract (user ruling 2026-11-10)

> This section is the **single authoritative text** for region naming and layout. The disciplines below bind **newly written** documents, code and testids from this date onward; existing
    prose is aligned in batches per §10.7.
>
> **Implementation status `partial`** (backfilled 2026-11-11): the splitter interaction described in §10.3 **is implemented** for the three workspace columns (file:line below); the
    `GlobalRail` / `ModuleStage` names in §10.1 and the two-level global structure in §10.2 **have landed** (`f97bdf039`, T2.1/T2.2); the `ListPane` / `MainPane` / `ContextPane` column
    names and the hover grip are **not implemented yet** (see the "Current state" column and §10.6).
>
> **Relationship to PLAN-0582 S2**: the S2 note at `composables/useWorkspaceLayout.ts:20-22` (fixed 56px icon-only / `48<->176` dual state gone) is **superseded by this contract for the
    global rail only** — the 2026-10-31 ruling governed the **rail inside Workspace**; the 2026-11-10 ruling asks for a dual-state **cross-module global rail**, which is a different bar.
    The collapse semantics of the Workspace navigation panel (`NavPanel`) **do not change**. That S2 code comment is updated **together with the PLAN-0762 M1 implementation**; this card
    only touches documentation, not source.

### 10.1 Region naming table (the only sanctioned names)

| Name (zh) | English / code | testid | What qualifies | Current state (backfilled 2026-11-11) |
| --- | --- | --- | --- | --- |
| 全局导航条 | `GlobalRail` | `global-rail` | single, leftmost, switches modules, collapsible (56px icons ↔ icon+label) | **landed** (`f97bdf039`, T2.1): `components/sidebar/GlobalRail.vue` — `SidebarProvider` + `collapsible="icon"` + `SidebarRail` dual state (persisted as `xihe-global-rail-open`), testid `global-rail`; mounted in `App.vue:69`. The old `components/sidebar/NavRail.vue` has **zero product mounts** (its only import is the entry-less design sheet `src/preview/mock/screens/S1SettingsAfter.vue` plus `NavRail.spec.ts`; both removed with this deletion), and it now contradicts this ruling (admin entry) /  (language entry) ⇒ **deleted** (`38c5b833`, 5 files −1,369 lines; this task read-only judgement + user approval 2026-11-11; evidence: `internal/A03-xihe/evidence/2026-11-11-navrail-residue/removal.md`)  <!-- D-933 D-899 task-38 --> |
| 模块舞台 | `ModuleStage` | `module-stage` | container right of the global rail, holds exactly one module at a time | **landed** (`f97bdf039`, T2.2): `layouts/ModuleStage.vue:13` (testid `module-stage`), wrapping the single `router-view` in `App.vue:70-72`; in-module layout stays with each module's own layout (`AppLayout` / `SettingsLayout`) |
| 模块内导航 | `SettingsNav` / `WorkspaceNav` | `settings-nav` / `workspace-nav` | in-module section/list navigation | **partial**: `settings-nav-*` already conforms (`components/settings/SettingsResourceNav.vue`); no `workspace-nav` on the Workspace side |
| 内容列 | `ListPane` / `MainPane` / `ContextPane` | `list-pane` / `main-pane` / `context-pane` | collapsible, resizable data column | **not implemented**: four segments today — navigation panel (`sidebar-resizer`) / file tree (`tree-resizer`) / main area (route container `workspace-route-viewport`) / dock (`dock-resizer`, i.e. `ContextPane`) |

**Three disciplines** (mandatory for new content):

1. **No bare "left/right/side bar"**: a qualifier is required (global / module / list / main / context).
2. **"Bar" only for a collapsible or resizable vertical container**; pure navigation is called a **nav** (`XxxNav`), never a bar.
3. **Four words, no overlap**: `Rail` = icon strip · `Nav` = navigation list · `Pane` = content column · `Stage` = container.

### 10.1.1 Workbench component names (user ruling 2026-11-20, DSD `D1468`)

> This subsection **supplements** §10.1, it does not replace the four-row table above: §10.1 governs the **layout skeleton** (global rail / module stage / in-module nav / content column),
    this subsection governs **each part inside the Workbench component**. Where the two disagree, this subsection wins, and the four rows stay. The `ListPane` / `MainPane` / `ContextPane`
    columns remain the **not implemented** proposal in that table — do not mix them with the two containers defined here.

**Four layers** (top to bottom, the only sanctioned names): 1. 全局导航 **Global navigation** (`GlobalRail.vue`, 56px, icon-only ↔ icon + label); 2. 导航面板 **Navigation Panel**
    (`Sidebar.vue`, 280px, resizable 220–360); 3. **主区顶部** = 工作台页签栏 **Workspace Tab Bar** (`WorkspaceTabBar.vue`, i18n `tabBarLabel`) — it is a projection of the route, not a new
    route; 4. 页面 = one of the two classes below.

Layers and container ownership (inline SVG, see DEV-030 §6.1):

<svg viewBox="0 0 660 300" width="100%" role="img">
  <title>Workbench: four layers, and which page class owns the containers</title>
  <rect x="8" y="16" width="48" height="268" rx="5" fill="#f3f4f6" stroke="#9ca3af"/>
  <text x="32" y="150" font-size="10" fill="#374151" text-anchor="middle">Global navigation</text>
  <rect x="64" y="16" width="104" height="268" rx="5" fill="#f9fafb" stroke="#9ca3af"/>
  <text x="116" y="40" font-size="11" fill="#374151" text-anchor="middle">Navigation</text>
  <text x="116" y="56" font-size="11" fill="#374151" text-anchor="middle">Panel</text>
  <rect x="176" y="16" width="476" height="268" rx="5" fill="#ffffff" stroke="#9ca3af"/>
  <text x="414" y="10" font-size="11" fill="#6b7280" text-anchor="middle">workspace</text>
  <rect x="184" y="28" width="460" height="32" rx="4" fill="#f3f4f6" stroke="#9ca3af"/>
  <text x="414" y="42" font-size="11" fill="#374151" text-anchor="middle">Workspace</text>
  <text x="414" y="55" font-size="11" fill="#374151" text-anchor="middle">Tab Bar</text>
  <rect x="184" y="74" width="460" height="90" rx="5" fill="#ffffff" stroke="#9ca3af"/>
  <text x="414" y="92" font-size="12" fill="#374151" text-anchor="middle">Workspace</text>
  <text x="414" y="106" font-size="11" fill="#374151" text-anchor="middle">Page · 5</text>
  <rect x="196" y="108" width="436" height="26" rx="4" fill="#f9fafb" stroke="#d1d5db"/>
  <text x="414" y="126" font-size="11" fill="#6b7280" text-anchor="middle">Workspace nav</text>
  <text x="414" y="152" font-size="11" fill="#6b7280" text-anchor="middle">none here</text>
  <rect x="184" y="178" width="460" height="94" rx="5" fill="#ffffff" stroke="#9ca3af"/>
  <text x="414" y="196" font-size="12" fill="#374151" text-anchor="middle">Session</text>
  <text x="414" y="210" font-size="11" fill="#374151" text-anchor="middle">Page · 2</text>
  <rect x="196" y="212" width="300" height="48" rx="4" fill="#eef2ff" stroke="#4f46e5"/>
  <text x="346" y="235" font-size="11" fill="#312e81" text-anchor="middle">Main</text>
  <text x="346" y="249" font-size="11" fill="#312e81" text-anchor="middle">Container</text>
  <rect x="508" y="212" width="124" height="48" rx="4" fill="#eef2ff" stroke="#4f46e5"/>
  <text x="570" y="235" font-size="11" fill="#312e81" text-anchor="middle">Right</text>
  <text x="570" y="249" font-size="11" fill="#312e81" text-anchor="middle">Container</text>
  <text x="414" y="288" font-size="11" fill="#6b7280" text-anchor="middle">session only</text>
</svg>

**Two page classes — the key correction: a container is not a page-level concept, it is the structure of the Workbench component.**

| Page class | How many | Component chain | Containers | Workspace nav |
| --- | --- | --- | --- | --- |
| 工作区内容页 Workspace content page | 5 (environment / scheduled tasks / resources / members / settings) | `pages/WorkspaceShell.vue` = `WorkspaceSecondaryNav` (judged by `route.meta?.workspaceSecondaryNav !== false`) + a scroll container holding `RouterView` + the workspace status bar (shared by all six pages, this ruling) | **none** — no right row either: none of the five imports a container or `WorkspaceWorkbench` | yes  <!-- D-1527 --> |
| 会话页面 Session page (2 routes, one component, one page class) | 2: `/workspace/:id` (name `workspace`, the "sessions" entry in the nav; without `:sessionId` the id falls back to `sessionStore.currentSession`, see `pages/WorkspaceView.vue:233-242`) and `/workspace/:id/session/:sessionId` (name `workspace-session`, `meta.workspaceSecondaryNav = false`) | `pages/WorkspaceView.vue` → `features/workspace/components/WorkspaceWorkbench.vue` | **two**: `CONTAINER_IDS = ["main","right"]` (`features/workspace/lib/containers.ts:32-33`); the right row renders only when `dockOpen = !layout.dockCollapsed` (`WorkspaceWorkbench.vue:239`, `:499`) | no (this ruling rev7 / this task)  <!-- D-1907 task-118 --> |

So two separate statements must be kept apart: (a) "the workspace page also carries the two containers" is **wrong** — containers belong to the **Workbench component**, not to workspace
    pages; (b) the other class is **not** some new "hosted page" — it was always the **session page**, and those 2 routes are merely its two entries (with and without `:sessionId`). There
    is **no page class called "workbench-hosted page" / "carrier page"** (user correction 2026-11-20, `D1469`).

**Name table** (sanctioned name / English / code anchor / what never to say, and why):

| # | 正名 | English | Anchor | Never say, and why |
| --- | --- | --- | --- | --- |
| 1 | 工作台 | `Workbench` | `sidebar.workbench`, this ruling | "工作区" for the module: module name vs object name (this ruling fixed exactly this)  <!-- D-924 --> |
| 2 | 工作区 | `Workspace` | `/workspace/:workspaceId` | "project" / "space": not our vocabulary |
| 3 | 工作区页面 | `Workspace Page` | `WorkspaceShell.vue` + `meta.workspacePage` | "workbench home" / "workspace detail page": sounds like a different page |
| 4 | 会话页面 (会话页) | `Session Page` | router names `workspace` (`/workspace/:id`) and `workspace-session` (`session/:sessionId`), same component `WorkspaceView.vue` | "chat page" / "conversation page": three names for one thing; "对话" is already a tab label; "workbench-hosted page" / "carrier page": no such page class exists (`D1469`) |
| 5 | 主栏容器 | `Main Container` | `CONTAINER_IDS[0] = "main"` | "中栏容器" (there are two columns, so "middle" is meaningless), "主区" / "内容区" (collides with the outer main area) |
| 6 | 右栏容器 | `Right Container` | `CONTAINER_IDS[1] = "right"` | bare "右栏" / "侧栏" (§10.1 discipline 1), "dock" (an implementation name, not a UI name) |
| 7 | 面板 | `Panel` | `DOCK_TAB_IDS`, `pane:<container>:<view>` | calling a panel a container: per this ruling the two columns are containers, a panel is the content of a tab inside one  <!-- D-1777 --> |
| 8 | 容器页签行 | `Container Tab Row` | `WorkspaceContainerTabs.vue` | "second-level tabs" / "top tab row": not the same level as the Workspace Tab Bar |
| 9 | 工作台页签栏 | `Workspace Tab Bar` | `WorkspaceTabBar.vue` | "middle tab bar" / "top tabs": describes position, not identity |
| 10 | 全局导航 | `Global navigation` | `GlobalRail.vue` | "全局条" (a short form missing the 导航 root - navigation parts are always named "qualifier + 导航", `DSD-1490`; a form suffix such as 栏 / 条 / 带 is fine in prose but is never a name-table entry), "left bar", "rail bar" |
| 11 | 导航面板 | `Navigation Panel` | `Sidebar.vue` | bare "左栏" / "侧边栏" / "sidebar": sidebar is the component name, and the panel holds both workspaces and sessions |
| 12 | 区头 | `Section Header` | `sidebar-workspaces-header`, `sidebar-sessions-header` | "group title" / "list header": a section header carries actions and a count |
| 13 | 会话行 / 工作区行 | `Session Row` / `Workspace Row` | `WorkspaceSessionGroups.vue` | "session item" / "workspace item": "item" is too vague |
| 14 | 摘要行 | `Session Settings Summary` | `session-settings-summary` (`D1450` / `D1463`) | "top settings entry": that entry was removed |
| 15 | 工作区导航 | `Workspace Nav Strip` | `workspace-nav-*` (must count 0 on a session page) | "二级导航带": a form description, the sanctioned name is 工作区导航 (`DSD-1490`); "workspace tab" / "second-level tab": collides with both the tab bar and the container tab row |
| 16 | 工作台导航 | `Workspace tab bar` | `WorkspaceTabBar.vue`, i18n `workspace.tabBarLabel` ("工作台页签", unchanged) | Same part as row 9: row 9 records the **form** (页签栏), this row the **structural name** (导航); the UI label stays `workspace.tabBarLabel` "工作台页签" and is not changed |
| 17 | 设置导航 | `Settings navigation` | `SettingsSidebar.vue` (nav `navLabel`), `SettingsLayout.vue` (aside `navScopeLabel`, narrow-screen drawer title `drawerTitle`) | "settings menu" / "settings contents" / "settings sidebar": missing the 导航 root (`DSD-1490`); §10.2 prose already uses this name, so this row promotes it into the name table |

**Additional prohibitions** (on top of the three disciplines in §10.1):

- Never use "container" and "panel" interchangeably: a container is one of the two rows; a panel is a tab's content inside a container.
- Never say "中栏 / middle column": desktop has exactly `main` and `right`; on narrow screens `activeColumn` only switches which row is visible (`containers.ts:41`) and does not create a third column.
- Never write a bare "right bar" / "side bar": either "right container" or "right session-config panel" (panel level).
- "主栏" is the short UI label (used as the tab-row label); **in documentation the sanctioned name is always 主栏容器**.
- **Never say "workbench-hosted page" / "carrier page" / "hosted page"**: there is no such page class. There are exactly two — 工作区页面 (5 content pages, no containers) and 会话页面 (2
  routes, with containers). Naming the latter a "hosted page" blurs the conclusion that containers live only on the session page (user correction 2026-11-20 ⇒ `D1469`).
- **Never use the short form "全局条"** (`DSD-1490`, user ruling 2026-11-20): navigation parts are always named "qualifier + 导航" (全局导航 / 工作台导航 / 工作区导航). A form suffix (栏 /
  条 / 带 / panel) only describes the shape - usable in prose, never a name-table entry.

**Relationship to the four-row table in §10.1**: it is extended, never deleted; the "content column" current state (nav panel / file tree / main area / dock) is the **not implemented**
    `ListPane`-to-`ContextPane` plan, while the two containers here are the **landed** `main` / `right` — different layers, never substitute one for the other.

**i18n alignment (landed in the same batch; this subsection only records the wording)**: `containerMain` "内容" → "主栏" and `containerRight` "右栏" → "右栏容器" (English `Content` →
    `Main column`, `Right panel` → `Right container`). Rationale: "内容" does not hold for the main column (it can host the file tree and other panels too; per this ruling the two containers
    are equivalent), and "右栏" violates §10.1 discipline 1. Four more alignments landed the same day: `workspace.tabBarAriaLabel` (an aria-only key, "工作台导航"; the visible `tabBarLabel`
    "工作台页签" is unchanged), `workspace.containerTabsLabelMain` / `containerTabsLabelRight` (a container tab row's landmark name is the **part** name - never the container name, never a
    question), `containerSwitcherLabel` -> "容器切换行", and `settings.ia.drawerTitle` (narrow-screen drawer title, split off from the button key `menuButton` "目录"). <!-- D-1777 D-1778 -->

### 10.2 Three-level layout model and MVP scope

- **Global level**: `GlobalRail` + `ModuleStage`. The MVP global rail carries **two modules only: Workbench and Settings** (user ruling 2026-11-10, "these two first"; the module name was
  corrected 2026-11-11 by **this ruling** — it is *Workbench*, not *Workspace*, so that it stays distinct from a workspace object). Extending the module list is **pending a ruling**
  (§10.6). <!-- D-924 -->
- **Workbench module**: hosts sessions (including sessions that belong to no workspace) plus workspaces (list / switch / new / import / members). "Workspace" is an object under the
  Workbench module, not a module name.
- **Workbench**: left (session/task list, `ListPane`) + centre (`MainPane`) + right (`ContextPane`, i.e. today's dock); left and right are collapsible.
- **Settings**: left = settings navigation (`SettingsNav`, **not** the global rail) + right = content. **MVP is two columns; no right pane** (§10.5).

### 10.3 Collapse and resize interaction spec (sash pattern, explicitly requested 2026-11-10)

**Contract**:

- **Edge drag**: 4–6px hit area (1px visual line), `cursor: col-resize`, **no visible arrow buttons**.
- **Hover grip**: entering the edge shows a vertical three-dot "⋮" at the column's vertical centre plus a highlighted edge line; both disappear on leave.
- **Dragging**: live width change plus a px bubble; **clamp to min/max**, and narrow-viewport clamping **affects rendering only, never writes back** the user's value.
- **Double-click reset**: double-clicking the edge restores that column's default width.
- **Collapse button toggles state only**: expanding returns to the **remembered width** (not the default); collapsed state and width are **persisted separately**.
- **Keyboard reachability (must not be dropped)**: `role="separator"` + `aria-valuenow/min/max`, `←/→` ±16px, `Home`/`End` to the bounds. VS Code's sash is keyboard-unreachable; **we must
  keep this** (WCAG).
- **Global-rail exception**: it is a two-state "icons ↔ icon+label" control (`shadcn-vue Sidebar` with `collapsible="icon"` + `⌘/Ctrl+B` + `SidebarRail` hover) and **offers no free
  dragging** — intermediate widths carry no information (VS Code's activity bar is likewise fixed).

**Current state** (item-by-item, HEAD `4204d7be8`):

| Item | Status | Where |
| --- | --- | --- |
| Two splitters + a11y | implemented | nav `layouts/AppLayout.vue:449-461` (`sidebar-resizer`), dock `features/workspace/components/WorkspaceDock.vue:342-359` (`dock-resizer`): `role="separator"` + `aria-orientation` + `aria-valuenow/min/max`. The file tree has no splitter of its own any more — this ruling (`e88bfd492`) folded it into the right-hand `files` dock panel, so its width *is* the dock width and `tree-resizer` was deleted outright; its absence is pinned by a positive assertion in `WorkspaceWorkbench.spec.ts:1176`  <!-- D-1777 D-1778 --> |
| 4–6px hit area / no arrow buttons | implemented | both use `w-1` (4px) + `cursor-col-resize` + `hover:bg-primary/20` / `focus-visible:bg-primary/30` |
| Keyboard ±16 / `Home`·`End` | implemented | constants `composables/useWorkspaceLayout.ts:55/41/48`; the dock handles them explicitly in `WorkspaceDock.vue:313-318` (`Home`→MIN, `End`→MAX); nav and file tree go through `RESIZE_KEYS` in `composables/useSplitterPanelBridge.ts:73` |
| Live px bubble | implemented (dock) | `WorkspaceDock.vue:361+`, `data-testid="dock-resize-bubble"`, display only, never persisted |
| Double-click reset | implemented | `@dblclick` at `AppLayout.vue:460` / `WorkspaceDock.vue:354` (the tree one went away with `tree-resizer`) |
| Collapsed state vs width persisted separately | implemented | `composables/useWorkspaceLayout.ts:33-34` (`xihe-layout-global` / `xihe-layout-ws:<id>`), `:88-99` (`navOpen` / `treeCollapsed` / `dockCollapsed` stored apart from their widths) |
| Narrow-viewport clamp not written back | implemented | `composables/useSplitterPanelBridge.ts:29` (stored-width clamp applied on keyboard/dblclick/release only); same stance for `clampNavWidthForViewport` |
| **Hover vertical three-dot grip** | **implemented** (`PLAN-0762 M4 T4.1`) | one shared definition, `components/shared/SashGrip.vue:2` (imports `GripVertical`) with markup at `:24-29`; nav passes it `AppLayout.vue:462` (`sidebar-resizer-grip`) and dock `WorkspaceDock.vue:358` (`dock-resizer-grip`); the earlier “only a comment mentions it and `src` never imports it” no longer holds |
| **Global-rail dual state / `SidebarRail` / `⌘B`** | **landed** (`f97bdf039`) | `components/ui/sidebar/` is vendored (**26 files: 24 `.vue` + `index.ts`/`utils.ts`**, counting command in the evidence) — **the old reason "the `shadcn-vue Sidebar` family is not vendored yet" no longer holds**; `SidebarProvider.vue:57-62` is the `⌘/Ctrl+B` handler, `SidebarRail.vue` toggles on hover, and `GlobalRail.vue:184-193` uses both; unit test `components/__tests__/GlobalRail.spec.ts:292-304` |

**Reuse, do not fork**: the single owner of layout geometry is `composables/useWorkspaceLayout.ts` (constants `:24-51`, state interface `:88-99`) plus
    `composables/useSplitterPanelBridge.ts`; new columns must go through it — **no second layout state**.

### 10.4 Mobile: scope unchanged during MVP

See the banner at the top of §7: **no new mobile adaptation or features during the MVP phase**, while the existing implementation and existing tests are kept and keep running. Not repeated here.

### 10.5 Out of scope: Settings right pane `ContextPane`
> 依据：BL-566

A right pane on Settings (domain notes / inheritance chain / provenance) is **out of MVP scope** and registered as **this backlog item** (number confirmed by the Lead; registration itself
    is not part of this card). Current Settings structure is in §9; this section only pins the "not doing it" decision so it is not read as an omission later. <!-- BL-566 -->

### 10.6 Pending rulings

Among the three items below, anything still marked **pending** must not be decided by implementers; where an item is already ruled, the ruling's source and date are recorded in place (see item 3):

1. **Which modules join the global rail later**: MVP carries two (Workbench / Settings, module naming per **this ruling**); when and what a third module would be is pending a user ruling.
    <!-- D-924 -->
2. **Right-pane parameters for Settings**: what `ContextPane` carries, its default width and whether it collapses — follows from the "not doing it" decision in §10.5 and is decided after
    the desktop MVP is accepted.
3. ~~**`shadcn-vue Sidebar` fixed three-tier width vs today's free 220–360 drag**~~ → **ruled: the global rail adopts `Sidebar`** (source: PLAN-0762 "Resolved conflicts" + decision 1, user
    ruling 2026-11-10 that `Sidebar` may be used throughout at fixed widths; landed `f97bdf039`, 2026-11-11). **Boundary (do not widen it)**: only the global rail and the Settings left nav
    use `Sidebar`'s CSS-variable steps; **the in-workspace 220–360 continuous drag model is unchanged**, and the three columns' geometry still has `useWorkspaceLayout.ts` as its single
    owner.

### 10.7 Existing wording to align (in batches)

This contract takes effect 2026-11-10; **existing prose is deliberately left untouched in this change** (a four-edit card must not become a twenty-edit card). The following spots still use
    unqualified wording; align them from this list in a later batch and run `mise run lint:links` in the same batch:

| Where (line numbers as of this change) | Current wording | Suggested naming |
| --- | --- | --- |
| **:47** (§1 `AppLayout` paragraph) | "two-tier **left nav** + main area" | global rail + in-module nav + module stage |
| **:142** (§7 "single-column stack" bullet) | "desktop **left/right columns** hidden via `hidden md:flex`" | list pane / context pane |
| **:164** (§9 skeleton, first bullet) | "`Sidebar`: `SettingsSidebar.vue` …" | in-module navigation (`SettingsNav`) |

