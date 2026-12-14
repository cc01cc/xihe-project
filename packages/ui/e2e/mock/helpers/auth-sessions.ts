/**
 * 会话侧投影夹具：默认工作区、session wire 与 `setupMockSessions`。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import { participantRoster, stubSessionProjectionsForAllSessions } from "./session-projections";
import { type Page } from "@playwright/test";
import { randomUUID } from "node:crypto";
import { type MockSessionOptions, type MockSessionRecord } from "./auth-types";
import { type MockBranch, MOCK_ROOT_BRANCH_ID, MOCK_BOUND_PRINCIPAL_ID } from "./auth-fixtures";
import { fulfilJson } from "./route-stubs";

/**
 * 种子会话**未声明** `workspaceId`（且调用方也没给 `options.workspaceId`）时的隐式归属。
 *
 * <p>为什么保留隐式默认：存量 **83 个 spec / 130 处调用**都没逐会话声明，改成 `null` 会让它们的
 * 会话从工作区列表里消失（[实测] 扫 `e2e` 下全部 `.ts` 的 `setupMockSessions(` 调用：87 文件 / 154 处）。
 * 所以默认值不动，但**把代价显式化**：① 起个名字；② 混合形态点名；③ 新夹具可用
 * `strictSessionWorkspaces: true` 换成抛错。</p>
 */
export const MOCK_DEFAULT_WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";

/**
 * 混合形态（部分会话声明了 `workspaceId`、部分没有）是**夹具缺陷的形状** ——
 * 没声明的那些会被静默归到 `MOCK_DEFAULT_WORKSPACE_ID`，于是「B 组的会话」其实是 A 的会话；
 * 点开后路由是 `/workspace/B/session/<A 的会话>`，真实 CP 在这里回 404（三层防线），
 * 而 mock 会一路放行 ⇒ 用例读到的是「夹具造出来的混态」，不是产品行为。
 *
 * <p>存量靠隐式默认的 83 个 spec **不会**命中这条（它们一处 declaration 都没有）；只有真在写
 * 多工作区夹具的人才会被点名 —— 这正是该被拦下的那类人。</p>
 */
function diagnoseUndeclaredSessionWorkspaces(options: MockSessionOptions): void {
    // 整体声明（`options.workspaceId`）时没有歧义，跳过。
    if (options.workspaceId) return;
    const declared = (options.sessions ?? []).filter((session) => Boolean(session.workspaceId));
    if (declared.length === 0) return;
    const stranded = (options.sessions ?? []).filter((session) => !session.workspaceId);
    if (stranded.length === 0) return;
    const detail =
        "setupMockSessions: 夹具里既有声明了 workspaceId 的会话，又有未声明的（" +
        stranded.map((session) => session.id).join(", ") +
        "）；未声明的会被静默归到 " +
        MOCK_DEFAULT_WORKSPACE_ID +
        " —— D-1582：那样「别组的会话」其实是 A 的会话，点开就是真实 CP 不会有的 " +
        "/workspace/B/session/<A 的会话>（生产 404，D-1583）。请给每个会话显式写 workspaceId。";
    if (options.strictSessionWorkspaces) throw new Error(detail);
    console.warn(detail);
}

/**
 * 会话投影 wire 构造器导出 —— 分组侧栏扇出桩
 * （helpers/grouped-sessions.ts）必须产**同一条 wire**，不能自造第二份形状。
 */
export function mockSessionWire(session: MockSessionRecord, workspaceId: string | null) {
    const now = new Date().toISOString();
    return {
        id: session.id,
        title: session.title,
        createdAt: session.createdAt ?? now,
        updatedAt: session.updatedAt ?? session.createdAt ?? now,
        workspaceId,
        modelProvider: null,
        modelName: null,
        // 投影自带 provider 绑定 ⇒ guard 不拦、不需要 bind-defaults 重放。
        providerConnectionId:
            "providerConnectionId" in session ? (session.providerConnectionId ?? null) : null,
        archived: false,
        // `MockSessionRecord.agentPrincipalId` 必须带进 wire：漏掉它就建模不了「已绑定 Agent 的会话」——
        // UI 会把每次发送绕进主体绑定弹窗，`/chat` 一条 POST 都不会发（审批用例永远看不到停止键）。
        // 已绑定的主体才是常态：`POST /sessions` 要求它。
        // 默认值而不只是透传：主体为 null 的会话不是合法服务端状态 —— `POST /sessions` 会拒绝它；
        // 需要「未绑定」形态的调用方显式传 `agentPrincipalId: null`。
        agentPrincipalId:
            "agentPrincipalId" in session
                ? (session.agentPrincipalId ?? null)
                : MOCK_BOUND_PRINCIPAL_ID,
    };
}

export async function setupMockSessions(page: Page, options: MockSessionOptions = {}) {
    const now = new Date().toISOString();
    // 两种作用域共用同一条映射（含 agentPrincipalId 的默认值口径），差别只有
    // workspaceId —— 独立会话是显式 null，不是缺字段。
    // 隐式归属是**有代价的** —— 见 diagnoseUndeclaredSessionWorkspaces 的注释。
    const defaultWorkspaceId = options.workspaceId ?? MOCK_DEFAULT_WORKSPACE_ID;
    diagnoseUndeclaredSessionWorkspaces(options);
    /**
     * "no workspace sessions fixture" is how the ws-less account cases declare
     * themselves. `setupMockAuth` seeds a tab workspace; without clearing it, `/workbench`
     * redirects into that workspace and the standalone group can never render (the
     * workspace-overview cases clear the same seed explicitly). Clear only when the caller omitted `sessions`
     * entirely; an explicit `sessions: []` keeps the workspace context (overview/picker
     * cases). The init script is registered after setupMockAuth's seed, so it wins.
     */
    if (options.sessions === undefined && (options.workspacelessSessions?.length ?? 0) > 0) {
        await page.addInitScript(() => {
            localStorage.removeItem("xihe-workspace");
            sessionStorage.removeItem("xihe-workspace");
        });
    }
    const sessions = (options.sessions ?? []).map((session) =>
        mockSessionWire(session, session.workspaceId ?? defaultWorkspaceId),
    );
    const workspaceless = (options.workspacelessSessions ?? []).map((session) =>
        mockSessionWire(session, null),
    );
    const createRootBranch = (createdAt: string): MockBranch[] => [
        {
            branchId: MOCK_ROOT_BRANCH_ID,
            parentBranchId: null,
            forkPointMessageId: null,
            forkPointRunId: null,
            createdAt,
        },
    ];
    const messages = options.messages ?? {};
    const branches = new Map<string, MockBranch[]>(
        [...sessions, ...workspaceless].map((session) => [session.id, createRootBranch(now)]),
    );

    // The UI creates sessions on the workspace-addressed path
    // (`POST /api/v1/workspaces/{workspaceId}/sessions`). Registering only the
    // A glob limited to `/sessions` lets every `createSession: true` stub silently fall through to
    // the `**/api/v1/**` catch-all, which answers `200 {}` — a *silent* failure
    // that reads as success to the spec. Match both write surfaces by regex instead,
    // but never answer a workspace-addressed GET with the list.
    const matchesSessionCreate = (url: URL) => {
        const pathname = url.pathname;
        return (
            pathname === "/api/v1/sessions" ||
            /^\/api\/v1\/workspaces\/[^/]+\/sessions$/.test(pathname)
        );
    };

    await page.route(matchesSessionCreate, async (route) => {
        const pathname = new URL(route.request().url()).pathname;
        if (route.request().method() === "GET") {
            // CP 的 `/workspaces/{id}/sessions` 只有 POST；GET 列表是 `/api/v1/sessions`
            // + `X-Workspace-Id`。若误打工作区地址读面，必须显式失败，不能拿假列表喂绿。
            if (pathname !== "/api/v1/sessions") {
                await route.fulfill({
                    status: 405,
                    contentType: "application/problem+json",
                    body: JSON.stringify({ code: "METHOD_NOT_ALLOWED" }),
                });
                return;
            }
            // 不带 scope 逐字节不变；带 workspaceless 回独立会话；
            // 未知值 fail-closed 400（与 CP 同口径，夹具不替契约放宽）。
            const scope = new URL(route.request().url()).searchParams.get("scope");
            if (scope !== null && scope !== "workspaceless") {
                await route.fulfill({
                    status: 400,
                    contentType: "application/problem+json",
                    body: JSON.stringify({ code: "INVALID_REQUEST", detail: "unknown scope" }),
                });
                return;
            }
            await fulfilJson(route, {
                sessions: scope === "workspaceless" ? workspaceless : sessions,
            });
            return;
        }
        if (route.request().method() === "POST" && options.createSession) {
            const body = route.request().postDataJSON() as {
                title?: string;
                agentPrincipalId?: string;
            } | null;
            // `POST /sessions`（无工作区段）= 独立会话；工作区路径仍落工作区。
            const isWorkspaceless = pathname === "/api/v1/sessions";
            const created = {
                id: `mock-session-${Date.now()}`,
                // 默认标题已本地化（`workspace.sessionDefaultTitle`）。
                // mock 侧沿用同一句中文文案：客户端现在**总是**显式传 title，这个 fallback 只在
                // 别处直接 POST 而没有 title 时兜底（与 CP 的 `"Untitled"` 同为后端兜底角色）。
                title: body?.title ?? "未命名会话",
                agentPrincipalId: body?.agentPrincipalId ?? null,
                createdAt: new Date().toISOString(),
                updatedAt: new Date().toISOString(),
                workspaceId: isWorkspaceless ? null : "11111111-1111-4111-8111-111111111111",
                modelProvider: null,
                modelName: null,
                // 新建会话与既有会话同形（投影字段集必须一致，否则 typecheck:e2e 记账）。
                providerConnectionId: null,
                archived: false,
            };
            if (isWorkspaceless) workspaceless.unshift(created);
            else sessions.unshift(created);
            branches.set(created.id, createRootBranch(created.createdAt));
            await route.fulfill({
                status: 201,
                contentType: "application/json",
                body: JSON.stringify(created),
            });
            return;
        }
        await route.fulfill({
            status: 409,
            contentType: "application/json",
            body: JSON.stringify({ code: "SESSION_CREATION_DISABLED" }),
        });
    });

    // composer 发送前会先 `POST /sessions/{id}/bind-defaults`，
    // 只有端点回带 `providerConnectionId` 才会真正发送；否则弹「绑定引导」并把消息挂起
    // （ChatPanel.handleSend → guardProviderBinding）。统一在此补齐夹具，否则所有
    // 「发送后断言」的 mock 用例都会在发送前被拦下（mock lane 基线红）。
    await page.route("**/api/v1/sessions/*/bind-defaults", async (route) => {
        const sessionId =
            new URL(route.request().url()).pathname.split("/").filter(Boolean).at(-2) ??
            sessions[0]?.id ??
            "mock-session";
        const base = sessions.find((item) => item.id === sessionId) ?? sessions[0];
        await fulfilJson(route, {
            id: base?.id ?? sessionId,
            title: base?.title ?? "Mock Session",
            workspaceId: base?.workspaceId ?? "11111111-1111-4111-8111-111111111111",
            agentPrincipalId: base?.agentPrincipalId ?? MOCK_BOUND_PRINCIPAL_ID,
            createdAt: base?.createdAt ?? now,
            updatedAt: base?.updatedAt ?? now,
            archived: false,
            providerConnectionId: "conn-mock-default",
            connectionRevision: 1,
            modelProvider: "openai",
            modelName: "fake-openai",
        });
    });

    await page.route("**/api/v1/sessions/**", async (route) => {
        const url = new URL(route.request().url()),
            parts = url.pathname.split("/").filter(Boolean);
        // 会话授权投影（`GET /sessions/{id}/grant`）也有专用桩（`auth-grant-audit.ts`，注册更早）：
        // 这里必须 fallback 交回去。不交的话本兜底会把这个 URL 的最后一段当成 sessionId（"grant"），
        // 于是一挂「会话设置」面板就按 404 `SESSION_NOT_FOUND` 掉；凡是「先 setupMockAuth、再
        // setupMockSessions」的顺序都会踩到（后注册者优先 ⇒ 本兜底盖住了授权桩）。
        if (parts.at(-1) === "grant") {
            await route.fallback();
            return;
        }
        // bind-defaults 有专用桩（注册在本路由之前）：fallback 交给它，避免被这里的
        // 通用分支吃掉（Playwright 后注册优先，fallback 会回退到更早的 handler）。
        if (parts.at(-1) === "bind-defaults") {
            await route.fallback();
            return;
        }
        // team_tasks 只读投影（`api.ts:3477` 已调）。缺桩时
        // 落到下面「sessionId = team-tasks ⇒ 404」分支，page-failures 把它算成真失败
        // （两个 spec 共 6 条红）。空列表是合法读面（面板空态），不伪造任务行。
        if (parts.at(-1) === "team-tasks" && route.request().method() === "GET") {
            await fulfilJson(route, { tasks: [] });
            return;
        }
        if (parts.at(-1) === "tools" && route.request().method() === "GET") {
            await fulfilJson(route, []);
            return;
        }
        const sessionId = parts.at(-1) === "messages" ? parts.at(-2) : parts.at(-1);
        if (!sessionId) {
            await route.fulfill({
                status: 404,
                contentType: "application/json",
                body: JSON.stringify({}),
            });
            return;
        }
        if (parts.at(-1) === "branches") {
            if (route.request().method() === "GET") {
                // Sessions addressed directly by URL are not always declared in
                // `options.sessions`; mirror the auth-level fallback so branch
                // selection and sends do not dead-end on an empty list.
                const items = branches.get(sessionId) ?? createRootBranch(now);
                branches.set(sessionId, items);
                await fulfilJson(route, { sessionId, items });
                return;
            }
            if (route.request().method() === "POST") {
                const body = route.request().postDataJSON() as {
                    sourceBranchId?: string;
                    anchorMessageId?: string;
                } | null;
                const key = route.request().headers()["idempotency-key"];
                if (!body?.sourceBranchId || !body.anchorMessageId || !key) {
                    await route.fulfill({
                        status: 400,
                        contentType: "application/problem+json",
                        body: JSON.stringify({
                            code: "INVALID_REQUEST",
                            detail: "branch request is incomplete",
                        }),
                    });
                    return;
                }
                const branchId = randomUUID();
                const response = {
                    branchId,
                    parentBranchId: body.sourceBranchId,
                    forkPointMessageId: body.anchorMessageId,
                };
                const items = branches.get(sessionId) ?? createRootBranch(now);
                items.push({
                    branchId,
                    parentBranchId: body.sourceBranchId,
                    forkPointMessageId: body.anchorMessageId,
                    forkPointRunId: null,
                    createdAt: new Date().toISOString(),
                });
                branches.set(sessionId, items);
                await route.fulfill({
                    status: 201,
                    contentType: "application/json",
                    body: JSON.stringify(response),
                });
                return;
            }
        }
        if (parts.at(-1) === "messages" && route.request().method() === "GET") {
            // 分页请求（`?before=`）必须交给调用方注册的窄路由 —— 否则通配兜底会把
            // 「加载更早」的响应替换成首屏数据，prepend 结果被覆盖（实测 scrollHeight
            // 从 88530 崩回 698 重载）。通配只应答**首屏**（无 before）。
            //
            // 首屏也走契约的分页信封：客户端 `getMessages` 恒带 `limit`，只认
            // `{messages, limit, truncated}`（`composables/api/sessionMessage.ts:275-285`）。
            // 这里回裸数组会让首屏 `messagePage.messages` 为 undefined，
            // 抛 TypeError 并被 page-failures 判成「产品回归」——夹具缺口伪装成真 bug。
            const firstPageUrl = new URL(route.request().url());
            if (!firstPageUrl.searchParams.has("before")) {
                const limitParam = firstPageUrl.searchParams.get("limit");
                const received = messages[sessionId] ?? [];
                if (limitParam === null) {
                    await fulfilJson(route, received);
                    return;
                }
                const parsed = Number(limitParam);
                const limit = Number.isFinite(parsed)
                    ? Math.min(Math.max(Math.trunc(parsed), 1), 200)
                    : 50;
                const end = received.length;
                const start = Math.max(0, end - limit);
                const pageItems = received.slice(start, end);
                const hasOlder = start > 0;
                await fulfilJson(route, {
                    messages: pageItems,
                    limit,
                    truncated: hasOlder,
                    ...(hasOlder ? { nextCursor: pageItems[0]?.id ?? null } : {}),
                });
                return;
            }
        }
        const session =
            sessions.find((item) => item.id === sessionId) ??
            workspaceless.find((item) => item.id === sessionId);
        if (route.request().method() === "GET" && session) {
            await fulfilJson(route, session);
            return;
        }
        await route.fulfill({
            status: session ? 200 : 404,
            contentType: "application/json",
            body: JSON.stringify(session ?? {}),
        });
    });

    // 四类会话投影默认桩。注册在本函数**最后**——Playwright 后注册者优先，所以它们会
    // 盖过上面的 `**/api/v1/sessions/**` 兜底；未知后缀仍按上面的规则落 404（本段只匹配这四条
    // 固定后缀，不做通配 200）。
    // 取证用临时开关：默认 true。跑"先红"对照时置 false（关掉公共投影桩，露出真 404 噪声）。
    if (options.projections !== false && process.env.XIHE_MOCK_PROJECTIONS !== "0") {
        await stubSessionProjectionsForAllSessions(page, {
            participants: participantRoster({ agentPrincipalId: MOCK_BOUND_PRINCIPAL_ID }),
            ...(options.projections ?? {}),
        });
    }
}
