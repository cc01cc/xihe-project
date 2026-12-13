/**
 * 工作区列表/成员/日历/通知与其余中性读面（会话 run 列表、mcp-config 等）。 注册位置保持在兜底路由之后（LIFO 语义见 auth.ts 头注释）。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import { participantRoster, stubSessionProjectionsForAllSessions } from "./session-projections";
import { type mockRunsFor } from "./run-registry";
import { type Page } from "@playwright/test";
import { type MockAuthOptions } from "./auth-types";
import { MOCK_WORKSPACE_ID, MOCK_BOUND_PRINCIPAL_ID } from "./auth-fixtures";
import { installMockUserLayouts } from "./auth-user-layout";

export interface WorkspaceListContext {
    options: MockAuthOptions;
    runs: ReturnType<typeof mockRunsFor>;
}

export async function installWorkspaceListStubs(
    page: Page,
    ctx: WorkspaceListContext,
): Promise<void> {
    const { options, runs } = ctx;
    // `setupMockAuth` 是**每条 mock 用例都会调**的入口，所以会话侧投影与工作区智能体清单
    // 必须在这里也有默认值 —— 只在 `setupMockSessions` 挂的话，只调 `setupMockAuth` 的 spec
    // （如 `chat.spec.ts` 的 beforeeach）仍会拿到兜底的 `200 {}`，UI 解析 `activeChildren.map` /
    // `agents.map` 直接 TypeError，被判成"夹具噪声红"。
    // 形状来源同 `session-projections.ts` 头注释（2026-11-05 对 stack-1 真实 CP 记录）：
    //   GET /api/v1/workspaces/{id}/agents → { agents: [{ principalId, name, templateId,
    //        templateName, createdAt, permissionsSnapshot[], bound, hooks, contextPolicy, disabled }] }
    // `GET /api/v1/workspaces`（列表）。注册位置在兜底 `**/api/v1/**` **之后** ——
    // Playwright route 是 LIFO，后注册优先（本文件头注释第 1 条），所以这条赢兜底。
    // 默认体与 seed 同源（同一 id/name/角色），保证「列表里点进工作区」与「tab 上下文」是同一个工作区；
    // 多工作区由 `options.workspaceList` 覆盖。
    const workspaceListFixture = options.workspaceList ?? [
        {
            id: MOCK_WORKSPACE_ID,
            name: "Mock Workspace",
            ownerId: "user-1",
            workspaceRole: "OWNER",
            canWrite: true,
            createdAt: "2026-11-05T00:00:00.000Z",
            updatedAt: "2026-11-05T00:00:00.000Z",
        },
    ];
    await page.route("**/api/v1/workspaces", async (route) => {
        if (route.request().method() !== "GET") {
            // 非 GET（如 `POST /api/v1/workspaces` 新建工作区）保持既有行为：交回后面的处理器/兜底。
            await route.fallback();
            return;
        }
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(workspaceListFixture),
        });
    });

    // 受保护页面挂载时，占位账户区会读取调用者的 security-access 收件箱。
    // 空收件箱是合法状态；形状按 openapi.yaml 的 SecurityAccessNotificationList 三字段
    // （items / unreadCount / nextCursor）。页面级桩后注册仍可覆盖本默认值。
    await page.route(/\/api\/v1\/user-notifications\/security-access(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ items: [], unreadCount: 0, nextCursor: null }),
        });
    });
    // Calendar pages read the subscription surface before events. An empty calendar list
    // is the neutral fixture; calendar specs with their own calendars register later and
    // win by LIFO.
    await page.route(/\/api\/v1\/calendar\/calendars(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ calendars: [] }),
        });
    });

    // Durable layout preferences are their own resource; the shell reads and writes
    // both scopes. The mock keeps one state machine per scope so expectedRevision, CAS conflicts
    // and the returned view follow the CP contract instead of letting PATCH fall through to 404.
    await installMockUserLayouts(page);
    // 用 regex 而不是 glob：`…/agents?includeBindable=true` 匹配不上 glob（glob 要匹配整条 URL），
    // 这条会被记成未桩。带可选查询串的 regex 才能匹配。
    // 形状：`WorkspaceAgentListResponse.agents`（openapi.yaml:8545 / controller listWorkspaceAgents）；
    // 空数组是合法空集（mock 车道没有 agent 行），不是 `{}`。
    await page.route(/\/api\/v1\/workspaces\/[^/]+\/agents(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ agents: [] }),
        });
    });
    // The session-config chat surface now embeds the read-only decision context card.
    await page.route(
        /\/api\/v1\/workspaces\/[^/]+\/refs\/decision-context(?:\?.*)?$/,
        async (route) => {
            if (route.request().method() !== "GET") return route.fallback();
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify([]),
            });
        },
    );
    // The session context panel reads the isolation projection on mount.
    // "workspace" is the default isolation scope, so it is the neutral fixture state.
    // `/workspaces/mxc-install` looks like a workspace detail URL, so the
    // workspace fixture would otherwise answer 404 WORKSPACE_NOT_FOUND. The create dialog
    // probes it whenever it mounts; a "system MXC" snapshot is the neutral fixture state
    // (the card is usable, no managed download CTA is invented).
    await page.route(/\/api\/v1\/workspaces\/mxc-install(?:\?.*)?$/, async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                state: "system",
                source: "system",
                installDir: "",
                pinnedVersion: "1.0.0",
                downloadSizeBytes: 0,
                sha256: "",
                archiveName: "",
                sourceUrl: "",
                sourceConfigured: false,
                installSupported: false,
                checksumState: "not-applicable",
                managedVersion: null,
                overridePresent: false,
                overrideExecutable: null,
                availableVersions: [],
            }),
        });
    });

    // `/workspaces/import-source-roots` is a workspace-shaped help URL, not a workspace id.
    // DirectoryPickerDialog probes it on open; the neutral fixture is one host root.
    await page.route(/\/api\/v1\/workspaces\/import-source-roots(?:\?.*)?$/, async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([{ path: "H:/", label: "H:", kind: "directory" }]),
        });
    });

    // 其余读面（壳一挂载就会打，缺桩即 404 NO_MOCK_FOR_ROUTE）。
    // 语义：空集/中性值是**合法空数据**（mock 车道没有这些行），不是「不知道」；页面级桩后注册优先。
    // 形状出处是 openapi + CP controller，这里只留关键契约字段。

    // GET /api/v1/workspaces/{id}/mcp-config → `{ mcpServers }`（openapi.yaml:4615-4649；
    // ConfigController#getMcpConfig）。`canonicalIds` 是可选只读映射，空对象即可。
    await page.route(/\/api\/v1\/workspaces\/[^/]+\/mcp-config(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ mcpServers: {}, canonicalIds: {} }),
        });
    });

    // GET /api/v1/org-units/{unitId}/members → `{ members }`（openapi.yaml:7366-7395
    // OrgUnitMemberListResponse；OrgUnitMemberView 必填 memberKind/memberId/orgUnitId/displayName）。
    await page.route(/\/api\/v1\/org-units\/[^/]+\/members(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ members: [] }),
        });
    });

    // GET /api/v1/org-units/{unitId}/member-candidates → `{ candidates }`（openapi.yaml:7396-7426
    // OrgUnitMemberCandidateListResponse；候选判定在服务端，夹具只回合法空集）。
    await page.route(/\/api\/v1\/org-units\/[^/]+\/member-candidates(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ candidates: [] }),
        });
    });

    // GET /api/v1/credentials → `{ credentials, count }`（openapi.yaml:1396-1409 CredentialList；
    // CredentialController#list）。不该匹配 `/instance/credentials`（路径锚定在这里）。
    await page.route(/\/api\/v1\/credentials(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ credentials: [], count: 0 }),
        });
    });

    // GET /api/v1/config-locks?domain= → `{ domain, revision, keys[] }`（openapi.yaml:4361-4371
    // listConfigLocks；ConfigLockController#catalog）。无锁时 keys 为空，domain 原样回显。
    await page.route(/\/api\/v1\/config-locks(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                domain: url.searchParams.get("domain"),
                revision: 0,
                keys: [],
            }),
        });
    });

    // GET /api/v1/presets → `RoleView[]`（openapi.yaml:6552-6573 listRoles；RoleController#list）。
    // 空数组是合法空集（mock 车道没有自定义角色）；`/presets/catalog` 不受影响（路径锚定）。
    await page.route(/\/api\/v1\/presets(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([]),
        });
    });

    // GET /api/v1/health → `{ status }`（`src/stores/cpConnection.ts` 每页启动探一次；
    // openapi 的契约只要求 200 + `{status}`）。mock 车道没有真实 CP，未桩时请求会漏到 Vite proxy
    // 变成 502/404，被 `mock-test.ts` 的 page-failures fixture 记成 console-error ⇒ 与断言无关的连带红。
    // 这里只回最小可达性形状；**不放宽兜底**：`page-failures.ts` 的「未桩端点必须报错」原样保留，
    // 业务 spec 后注册的 page.route 仍按 LIFO 覆盖本桩。
    await page.route(/\/api\/v1\/health$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ status: "UP" }),
        });
    });
    // The entry guard asks the launcher whether a first-run account marker is pending
    // (`router/index.ts resolveBootstrap`). In the mock lane there is no launcher marker;
    // a legal "nothing pending" answer keeps the login/onboarding entry from proxying a 502.
    await page.route(/\/api\/v1\/bootstrap\/first-run-account\/status$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ pending: false }),
        });
    });

    // GET /api/v1/status → `{ status, timestamp, services[] }`（StatusController#getStatus，:32-82）。
    // mock 车道没有真实 CP/PG，回「全 up」的中性快照；只用于状态指示，不承担后端探测语义。
    await page.route(/\/api\/v1\/status$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                status: "healthy",
                timestamp: 0,
                services: [
                    { name: "Control Plane", key: "cp", status: "up", responseMs: 0 },
                    {
                        name: "Agent",
                        key: "agent",
                        status: "up",
                        liveness: "up",
                        llmReady: true,
                        configRevision: 0,
                        verifiedAt: null,
                        consecutiveFailures: 0,
                        circuitBreaker: "CLOSED",
                    },
                    {
                        name: "Runtime",
                        key: "runtime",
                        status: "up",
                        consecutiveFailures: 0,
                        circuitBreaker: "CLOSED",
                    },
                    {
                        name: "PostgreSQL",
                        key: "postgres",
                        status: "up",
                        responseMs: 0,
                        version: "unknown",
                        database: "xihe",
                        size: "unknown",
                        connections: 1,
                    },
                ],
            }),
        });
    });

    // `/settings/monitoring` 读 `versionInfo.modules.cp.version`，不桩就是 `200 {}` ⇒
    // `Cannot read properties of undefined (reading 'cp')` 未捕获 pageerror（`full-ui-domain`
    // 的保护路由矩阵实测）。形状照抄真实 CP（2026-11-05 stack-1 `GET /api/v1/version`）。
    await page.route("**/api/v1/version", async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                stackId: "stack-1",
                releaseChannel: "dev",
                startedAt: "2026-11-05T00:00:00.000Z",
                commit: null,
                modules: {
                    cp: { version: "0.1.0", commit: null },
                    agent: { version: "0.1.0", commit: null, framework: "langgraph" },
                    runtime: { version: "0.1.0", commit: null },
                },
            }),
        });
    });

    if (options.projections !== false) {
        await stubSessionProjectionsForAllSessions(page, {
            participants: participantRoster({ agentPrincipalId: MOCK_BOUND_PRINCIPAL_ID }),
            ...(options.projections ?? {}),
        });
    }

    // 会话 run 列表与委派预算投影的默认桩（不桩就是 `**/api/v1/**` 的 `200 {}`，
    // UI 侧 `runs.runs` 不是可迭代对象直接 TypeError（delegation-dag 用例实测
    // `Failed to load durable child wait links {runs.runs is not iterable}`）。
    // 形状照抄真实 CP（2026-11-05 stack-1）：
    //   GET /api/v1/chat/sessions/{id}/runs → { sessionId, page, size, runs[] }
    //   GET /api/v1/sessions/{id}/delegation-usage → { rootSessionId, usedSessions, maxCount,
    //        currentDepth, maxDepth, principalId, principalName, policySource, disabled }
    // 注意用 **regex** 而不是 glob：glob 要匹配整个 URL，带 `?page=0&size=100` 的请求用
    // `…/runs` 结尾的 glob 是匹配不上的（实测 `runs.runs is not iterable` 依旧出现）。
    await page.route(/\/api\/v1\/chat\/sessions\/[^/]+\/runs(?:\?.*)?$/, async (route) => {
        const url = new URL(route.request().url());
        const sessionId = url.pathname.split("/").filter(Boolean).slice(-2, -1)[0] ?? "";
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                sessionId,
                page: Number(url.searchParams.get("page") ?? 0),
                size: Number(url.searchParams.get("size") ?? 20),
                // 本会话登记过的 run 必须出现在摘要里 —— 审批恢复读面
                // 是「会话 run 列表 → `GET /chat/runs/{id}` 的 pendingApprovals」。
                // 回空数组等于断言「本会话没有在途 run」，重连补读就永远没有入口。
                runs: runs.runsForSession(sessionId).map((record) => ({
                    runId: record.runId,
                    sessionId: record.sessionId,
                    origin: record.origin,
                    status: record.status,
                    terminalOutcome: record.terminalOutcome,
                    errorCode: record.errorCode,
                    createdAt: null,
                    terminalAt: null,
                    waitingOnRunId: null,
                    waitingToolCallId: null,
                })),
            }),
        });
    });
    await page.route(/\/api\/v1\/sessions\/[^/]+\/delegation-usage(?:\?.*)?$/, async (route) => {
        const rootSessionId =
            new URL(route.request().url()).pathname.split("/").filter(Boolean).slice(-2, -1)[0] ??
            "";
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                rootSessionId,
                usedSessions: 0,
                maxCount: 8,
                currentDepth: 0,
                maxDepth: 3,
                principalId: MOCK_BOUND_PRINCIPAL_ID,
                principalName: "Mock Agent",
                policySource: "code-defaults",
                disabled: false,
            }),
        });
    });
}
