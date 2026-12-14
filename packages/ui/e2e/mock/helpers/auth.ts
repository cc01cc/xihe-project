// Mock 车道的**唯一入口**（每条用例都会调 `setupMockAuth`）。两处顺序/口径陷阱先看这里：
// 1. **Playwright route 是 LIFO —— 后注册优先。** 所以本文件把兜底 `**/api/v1/**` 放在前部、
//    显式桩放在后面；spec 里自己 `page.route(...)` 的桩一定赢过 `setupMockAuth` 的桩。反过来写
//    （先显式、后兜底）会让兜底吞掉显式桩，症状是「我明明桩了却拿到兜底数据」。
// 2. **没桩不等于 `200 {}`**：兜底对未被认领的 `/api/v1/*` 回 `404` +
//    `application/problem+json { code: "NO_MOCK_FOR_ROUTE", method, path }`，并打一条带 spec 文件名的
//    `[mock-fixture]` warn。
// 3. **本夹具不提供「容忍未桩端点」的逃生阀**：一个页面级 `permissive` 开关
//    （开了就退回 `200 {}`）会让「没桩」重新变成静默通过，所以不引入；没人用的逃生阀，
//    下一个人只会顺手打开它。
//    若某条 spec 确需容忍未桩端点，**必须同批给出一条使用它的用例**，否则不许加。
// 注：本注释**刻意用行注释**而不是块注释 —— `**/api/v1/**` 里的 `*` 紧跟 `/` 会提前闭合块注释
// （`lint:e2e` 的 block-comment 门就是查这类事故）。
import { installChatSessionEventStream, installWorkspaceEventStream } from "./context-events";
import { defaultWorkingRoot } from "./workspace-fixture";
import { installRunRegistryObservers, mockRunsFor } from "./run-registry";
import { installApprovalRegistry, mockApprovalsFor } from "./approval-registry";
import { type Page } from "@playwright/test";
import { type MockAuthOptions } from "./auth-types";
import {
    type MockBranch,
    MOCK_WORKSPACE_ID,
    PERMISSION_ATOMS,
    CAPABILITY_PRESETS,
    DEFAULT_CAPABILITIES,
} from "./auth-fixtures";
import { installMockSseStream } from "./auth-sse-stream";
import { installChatFallbackRoutes } from "./auth-chat-fallback";
import { installShellConfigStubs } from "./auth-shell-config";
import { installShellAgentStubs } from "./auth-shell-agent";
import { installShellWorkspaceStubs } from "./auth-shell-workspace";
import { installStreamStubs } from "./auth-streams";
import { installWorkspaceListStubs } from "./auth-workspace";
import { installSessionGrantAndAuditStubs } from "./auth-grant-audit";

/**`XH_FIXTURE_WORKSPACE_EVENTS=off` 只在首次生效时喊一次，避免刷屏。 */
let warnedLegacyWorkspaceEvents = false;
/**`exposeFunction` 每页只能注册一次，用 WeakSet 记住已暴露的 page。 */
const settleBridgeExposed = new WeakSet<object>();

// 对外出口保持原样：类型、夹具常量与会话夹具从各自模块转出。
export type {
    MockAuthOptions,
    MockSSEStream,
    MockSessionRecord,
    MockSessionOptions,
} from "./auth-types";
export {
    CAPABILITY_PRESETS,
    INSTANCE_CONFIG_FIXTURES,
    INSTANCE_SCOPE_ATOMS,
    MOCK_WORKSPACE_ID,
    PERMISSION_ATOMS,
    permissionAtomsWithout,
    sendableSession,
} from "./auth-fixtures";
export { MOCK_DEFAULT_WORKSPACE_ID, mockSessionWire, setupMockSessions } from "./auth-sessions";

export async function setupMockAuth(page: Page, options: MockAuthOptions = {}) {
    /**
     * Some `GET /workspaces/{id}` stubs answer `roots` without `defaultWorkingRootId`. The product
     * deliberately has no `roots[0]` fallback, and the CP always sends the explicit id. Fill
     * only the absent field (never overwrite an explicit `null`) so a stub that models a
     * blocked workspace keeps doing so.
     */
    await page.addInitScript(() => {
        const originalFetch = window.fetch.bind(window);
        window.fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
            const response = await originalFetch(input, init);
            try {
                const method = (
                    init?.method ?? (input instanceof Request ? input.method : "GET")
                ).toUpperCase();
                if (method !== "GET" || !response.ok) return response;
                const url = new URL(
                    input instanceof Request ? input.url : String(input),
                    location.href,
                );
                if (/^\/api\/v1\/workspaces\/[^/]+\/?$/.test(url.pathname)) {
                    const payload = (await response.clone().json()) as {
                        workspace?: {
                            roots?: Array<{ id?: unknown }>;
                            defaultWorkingRootId?: unknown;
                        };
                    };
                    const workspace = payload?.workspace;
                    const firstRoot = workspace?.roots?.[0];
                    if (
                        workspace &&
                        workspace.defaultWorkingRootId === undefined &&
                        typeof firstRoot?.id === "string" &&
                        firstRoot.id.length > 0
                    ) {
                        const headers = new Headers(response.headers);
                        headers.delete("content-length");
                        return new Response(
                            JSON.stringify({
                                ...payload,
                                workspace: {
                                    ...workspace,
                                    defaultWorkingRootId: firstRoot.id,
                                },
                            }),
                            {
                                status: response.status,
                                statusText: response.statusText,
                                headers,
                            },
                        );
                    }
                    return response;
                }
                /**
                 * Config stubs must satisfy the validated `GetConfigWithMeta` schema
                 * (`domain` + `entries` + `envOverridden`). The CP always sends the third
                 * map; fill only the absent field so template binding specs exercise the
                 * real component instead of a validation-failure branch.
                 */
                if (/^\/api\/v1\/config\/[^/]+\/?$/.test(url.pathname)) {
                    const payload = (await response.clone().json()) as {
                        domain?: unknown;
                        entries?: unknown;
                        envOverridden?: unknown;
                    };
                    if (
                        payload &&
                        typeof payload.domain === "string" &&
                        payload.entries &&
                        typeof payload.entries === "object" &&
                        payload.envOverridden === undefined
                    ) {
                        const headers = new Headers(response.headers);
                        headers.delete("content-length");
                        return new Response(JSON.stringify({ ...payload, envOverridden: {} }), {
                            status: response.status,
                            statusText: response.statusText,
                            headers,
                        });
                    }
                    return response;
                }
            } catch {
                // Not a JSON workspace projection; fall through to the original response.
            }
            return response;
        };
    });
    // The global rail is collapsed by default (`globalRailState`), and collapsing it
    // also hides the workspace nav panel. Almost every mock spec drives the session list / rail
    // header, so seed the expanded state unless a spec explicitly measures the collapsed rail.
    // `global-rail-dual-state.spec.ts` seeds its own `{ open: false }` after this entry and wins
    // (its addInitScript runs later).
    await page.addInitScript(() => {
        if (localStorage.getItem("xihe-global-rail") === null) {
            localStorage.setItem("xihe-global-rail", JSON.stringify({ open: true, width: 192 }));
        }
    });
    // 能力与角色面按用例覆盖，`capabilitiesPreset` 是**成组**的起点。
    // 优先级：显式字段 > 预设 > 默认。
    const preset = options.capabilitiesPreset
        ? CAPABILITY_PRESETS[options.capabilitiesPreset]
        : undefined;
    /**
     * A caller that only sets `workspace.workspaceRole` on the seeded
     * workspace still gets the default full atom set, so a VIEWER can read a projection that
     * says "read only" while `canWriteWorkspace` remains true (the projection-known branch
     * checks `WRITE_WORKSPACE_CONTENT`, never the role name). Derive the same coherent
     * role/permission bundle as the named presets unless the caller overrides any of the
     * three fields explicitly.
     */
    const seededRole = options.workspace?.workspaceRole;
    const derivedPreset =
        !options.capabilitiesPreset && !options.workspaceRole
            ? seededRole === "OWNER"
                ? CAPABILITY_PRESETS.owner
                : seededRole === "EDITOR"
                  ? CAPABILITY_PRESETS.editor
                  : seededRole === "VIEWER"
                    ? CAPABILITY_PRESETS.viewer
                    : undefined
            : undefined;
    const permissionAtoms =
        options.permissionAtoms ??
        preset?.permissionAtoms ??
        derivedPreset?.permissionAtoms ??
        PERMISSION_ATOMS;
    const workspaceRole =
        options.workspaceRole ??
        preset?.workspaceRole ??
        derivedPreset?.workspaceRole ??
        "WS_OWNER";
    const workspaceAdmin =
        options.workspaceAdmin ?? preset?.workspaceAdmin ?? derivedPreset?.workspaceAdmin ?? true;
    // 能力位**必须成套**给：`workspaceAdminOf` 缺失会让 `src/stores/auth.ts:237` 抛
    // `Cannot read properties of undefined (reading 'includes')`（产品对投影缺字段不健壮）。
    // **替换语义，不是合并**：`options.capabilities` 显式给出时**整份替换**默认三件套
    // （`{ capabilities: {} }` 就是「什么能力都没有」）。
    // 若写成 `{...defaults, ...options.capabilities}` 合并，`{}` 就无法清空 `isInstanceAdmin`，
    // 「无管理员能力」用例会因此从绿回落成红。
    const resolvedCapabilities = {
        workspaceAdminOf: workspaceAdmin ? [MOCK_WORKSPACE_ID] : [],
        ...(options.capabilities ??
            preset?.capabilities ??
            derivedPreset?.capabilities ??
            DEFAULT_CAPABILITIES),
    };
    // 工作区事件流必须是**长连接**。`route.fulfill` 只能给有限体，响应立刻结束 ⇒
    // 客户端 clean_close + 恒速重连（实测 101 次 / 30 s）。Playwright 没有流式 fulfill，
    // 所以这条流由 in-page `window.fetch` 覆盖提供（见 `installWorkspaceEventStream`）。
    if (process.env.XH_FIXTURE_WORKSPACE_EVENTS === "off" && !warnedLegacyWorkspaceEvents) {
        // 显式喊一声：不喊的话，shell 里残留的这个变量会让整批 spec 悄悄跑在**旧夹具**上，
        // 而报告里看不出任何区别 —— 那就是另一种假绿。
        warnedLegacyWorkspaceEvents = true;
        console.warn(
            "[fixture] XH_FIXTURE_WORKSPACE_EVENTS=off ⇒ 工作区事件流退回 task-100 之前的有限体桩" +
                "（仅 before/after 对照测量用；产品行为不变）",
        );
    }
    // `XH_FIXTURE_WORKSPACE_EVENTS=off` 是**测量用的对照开关**：它把这条流退回
    // 一次性有限体口径，从而可以在**同一次窗口、同一条命令、同一棵树**上跑出 before
    // 读数。没有它，before 只能用另一棵树/另一把尺量，前后不可比。产品代码不读这个变量。
    const workspaceEvents =
        options.workspaceEvents ??
        (process.env.XH_FIXTURE_WORKSPACE_EVENTS === "off" ? "off" : "stream");
    if (workspaceEvents === "stream") {
        await installWorkspaceEventStream(page, options.workspaceEventsScenario);
    }
    const branchesBySession = new Map<string, MockBranch[]>();
    const branchResponses = new Map<
        string,
        {
            requestHash: string;
            response: { branchId: string; parentBranchId: string; forkPointMessageId: string };
        }
    >();
    // `rootsFromWire` 还必须**让 store 真的去取**。`selectWorkspace`（stores/auth.ts:504）
    // 的短路条件是「id 命中 且已有 name 或 workspaceRole」—— seed 一旦带 name，它就直接返回内存里的
    // 对象，`GET /workspaces/{id}` 连发都不发。那时无论 wire 返回什么，多根都到不了 UI。
    // 所以这个开关同时把 seed 收窄成「只知道 id」，逼出那次请求。
    // mock 工作区 id 必须是**形状合法的 UUID**（固定值，不随机）。
    // 生产侧 CP 强制 `X-Workspace-Id` 是 UUID，而 mock 一直用 `workspace-1` 这种假 id ——
    // 假 id 自己看不出问题，直到 router 守卫（`isUuid`）按生产形态先验形状：
    // 非 UUID 的深链一律回落到工作区列表（整条 mock 车道 `6 failed`）。
    // 改夹具而不是松守卫：假 id 才是保真度缺陷，把守卫改松等于让产品迁就夹具。
    // 固定值而非随机：spec 里的 URL / route 匹配 / 断言都直接写这个常量，随机值会让它们不可复算。
    const workspaceOverrides = options.rootsFromWire ? {} : (options.workspace ?? {});
    const seededRoot = defaultWorkingRoot(
        "11111111-1111-4111-8111-111111111111",
        typeof workspaceOverrides.hostPath === "string" ? workspaceOverrides.hostPath : null,
    );
    const seedWorkspace = options.rootsFromWire
        ? { id: "11111111-1111-4111-8111-111111111111" }
        : {
              id: "11111111-1111-4111-8111-111111111111",
              name: "Mock Workspace",
              ownerId: "user-1",
              defaultWorkingRootId: seededRoot.id,
              roots: [seededRoot],
              ...workspaceOverrides,
          };
    const seedTabWorkspace = options.rootsFromWire
        ? { id: "11111111-1111-4111-8111-111111111111" }
        : {
              id: "11111111-1111-4111-8111-111111111111",
              name: "Mock Workspace",
              workspaceRole: "OWNER",
              ownerId: "user-1",
              defaultWorkingRootId: seededRoot.id,
              roots: [seededRoot],
              ...workspaceOverrides,
          };
    // SSE 发出终态事件时，页面侧要把「这条 run 已终结」告诉 Node 侧的 run 注册表
    // （`GET /chat/runs/{id}` 的桩读的就是它）。不这么做，桩会一直答 `running` ⇒ 客户端
    // `refreshRunRecovery` 把会话推回 `thinking`（`SSEStream.vue` 的 recovery 分支）⇒
    // composer 永远停在「排队发送」。暴露一次即可（重复 exposeFunction 会抛）。
    if (!settleBridgeExposed.has(page)) {
        settleBridgeExposed.add(page);
        await page.exposeFunction("__xhMockSettleRun", (runId: string, patch: unknown) => {
            const registry = mockRunsFor(page);
            const record = registry.get(runId);
            if (!record || !patch || typeof patch !== "object") return;
            registry.settle(
                runId,
                patch as {
                    status: string;
                    terminalOutcome?: string | null;
                    errorCode?: string | null;
                },
            );
        });
    }
    await page.addInitScript(
        ({ seededWorkspace, seededTabWorkspace, capabilities }) => {
            localStorage.setItem("xihe-token", "mock-token");
            localStorage.setItem(
                "xihe-user",
                JSON.stringify({
                    id: "user-1",
                    email: "test@xihe.local",
                    name: "Test User",
                    ...(capabilities ? { capabilities } : {}),
                }),
            );
            localStorage.setItem("xihe-workspace", JSON.stringify(seededWorkspace));
            // Per-tab context is authoritative; the workspace migration drops
            // role fields, so seed sessionStorage directly with the post-login shape
            // (workspace settings rely on workspaceRole).
            sessionStorage.setItem("xihe-workspace", JSON.stringify(seededTabWorkspace));
        },
        {
            seededWorkspace: seedWorkspace,
            seededTabWorkspace: seedTabWorkspace,
            capabilities:
                options.capabilities ??
                (options.capabilitiesPreset ? resolvedCapabilities : undefined),
        },
    );
    // 聊天 SSE 夹具（token/tool_call/error/done/status 装配）独立成册。
    await installMockSseStream(page, options);

    if (options.sse === false || process.env.XH_FIXTURE_CHAT_EVENTS === "finite") {
        // 显式选择的旧口径：一次性 `route.fulfill`（有限体）。Playwright 没有流式 fulfill，
        // 所以这条桩必定结束响应体 ⇒ 客户端 clean_close ⇒ isConnected 恒 false。
        await page.route("**/api/v1/events**", async (route) => {
            await route.fulfill({
                status: 200,
                headers: { "Content-Type": "text/event-stream" },
                body: "retry: 5000\n\n",
            });
        });
    } else if (!options.sse) {
        // 默认：聊天流长连接（真实 CP 的形态）。忘了传 sse 不再等于「静默发不出去」。
        await installChatSessionEventStream(page);
    }

    // run 登记表 —— 唯一生产者就是下面这条 `POST /api/v1/chat`（产品真实拿到 runId 的
    // 那一条路径），所以登记表**不是第二份清单**，它记的 sessionId 就是本次请求体里的那个。
    // 未登记的 runId 一律 404（真实 CP 对未知 run 的行为），不做「任何 id 都回同一个 run」的兜底。
    const runs = mockRunsFor(page);
    // 登记表的第二个生产者 —— 观察**任何** `POST /api/v1/chat` 的 202（含 spec 自建的
    // 202 桩，如 `follow-up-queue.spec`），否则那些 runId 在 `GET /chat/runs/{id}` 上会 404。
    installRunRegistryObservers(page, runs);
    // 审批待决摘要的派生表（每页一张；决定成功后才从摘要里消失）。
    const approvals = mockApprovalsFor(page);
    await installApprovalRegistry(page);
    // 聊天写面 + 全量兜底路由（必须先注册，LIFO 语义见本文件头注释）。
    await installChatFallbackRoutes(page, {
        options,
        workspaceEvents,
        branchesBySession,
        branchResponses,
        runs,
        approvals,
    });
    // 页面壳桩族（注册在兜底之后 ⇒ 后注册优先）。
    await installShellConfigStubs(page, {
        permissionAtoms,
        workspaceRole,
        workspaceAdmin,
        resolvedCapabilities,
    });
    await installShellAgentStubs(page);
    await installShellWorkspaceStubs(page);
    await installStreamStubs(page, { runs, approvals });
    await installWorkspaceListStubs(page, { options, runs });
    // 会话授权 + 审计流水：两条「一进页面就读」的读面，缺桩只会让严格门误红。
    await installSessionGrantAndAuditStubs(page);
}
