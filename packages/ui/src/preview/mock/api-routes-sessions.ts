/**
 * 会话与策略读面：会话列表 / 隔离 / 分支 / 检查点 / 事件 / 智能体模板目录。
 */
import {
    type MockRouteContext,
    MOCK_WORKSPACE,
    mockIsolation,
    mockIsolationModes,
} from "./api-server-support";

// 会话/消息/投影夹具（长值样本供聊天面折行取证）。
import {
    mockSessionBranches,
    mockSessionMessages,
    mockSessionParticipants,
    mockSessions,
    mockSessionMonitor,
    mockSessionRuns,
    sessionsOfWorkspace,
    workspacelessSessions,
} from "./data/sessions";
// team-board 真挂载读数夹具（真栈无写端点 ⇒ 只能在预览车道造非空投影）。
import { teamTasksOfSession } from "./data/teamTasks";
// 工作区智能体夹具 —— capSource 四态 + 记忆/角色绑定 + 写面判定。
import { handleWorkspaceAgentResource } from "./data/workspaceAgents";
// 个人主体列表夹具（行内「配置」入口 + 详情抽屉的唯一数据源）。
import { mockPersonalAgentPrincipals } from "./data/agentPrincipals";
// 工作区成员面夹具 + dispatch（没有它成员页报 API error 404）。

// 角色页的原子目录 —— 从 CP policy 源码派生（43 = 40 action + 3 capability），
// 不抄第二份清单；派生与边界见 data/roleCatalog.ts 文件头。
import { mockRoleCatalog } from "./data/roleCatalog";
// 会话授权读/写面（拆出独立模块，避免本文件超 max-lines 500）。
import { handleSessionGrantRoute } from "./api-routes-sessions-grant";

// 工作区**自动化任务**与**仓库状态**两条读面 —— 缺它们时页面是
// 「请求失败」红条 / 文件树面板常驻「加载失败」。夹具与出处见 data/scheduledTasks.ts 文件头。

// 会话授权（grant）的类型、夹具与处理在 `api-routes-sessions-grant.ts`（本文件 max-lines 500）。

export function handleSessionRoutes(ctx: MockRouteContext): boolean | void {
    const { path, req, res, respond, url, log } = ctx;
    /**
     * 三条读面缺任何一条，真页面（`/resources/agents`、工作台外壳）一进来就吃 404，
     * 页面上出现 `API error 404` 红条（交付图会被污染）。
     *
     * 口径：只补**读面最小合法响应**，形状对齐 openapi（`{sessions}` / `{principals}` /
     * `{layer, workspaceId, templates}`）；列表给**合法空集**而不是假行 —— mock 账号确实没有这些数据，
     * 给假行会把「空态」这条真实形态从预览里抹掉（「各层数据来自各自契约」的同一判据）。
     */
    const methodIsGet = (req.method ?? "GET") === "GET";
    if (path === "/sessions" && methodIsGet) {
        // `api.getSessions()`：顶层 `{sessions:[…]}`（也接受裸数组，这里按信封给）。
        // `scope=workspaceless` 是**另一份**读面（独立会话）。
        // 回非空夹具：空集让聊天面在 mock 车道没有消息体与工具卡挂载，
        // 折行取证只能测到「短值+已渲染」的子集。夹具见 `data/sessions.ts`
        // （形状照 openapi，长值样本齐全）。
        // 未知 scope 仍 fail-closed 400，与 CP 同口径。
        const sessionScope = url.searchParams.get("scope");
        if (sessionScope !== null && sessionScope !== "workspaceless") {
            return respond(400, { code: "INVALID_REQUEST", detail: "unknown scope" });
        }
        return respond(200, {
            sessions:
                sessionScope === "workspaceless"
                    ? workspacelessSessions()
                    : sessionsOfWorkspace(MOCK_WORKSPACE.id),
        });
    }
    // `GET /workspaces/{id}/sessions` 不是 CP 契约（该路径只有 POST）。若被误打，
    // 必须显式失败而不是返回本工作区的假列表，避免 mock 替产品掩盖读面漂移。
    if (path.match(/^\/workspaces\/([^/]+)\/sessions$/) && methodIsGet) {
        return respond(405, { code: "METHOD_NOT_ALLOWED" });
    }
    const sessionIsolationMatch = path.match(/^\/sessions\/([^/]+)\/isolation$/);
    if (sessionIsolationMatch) {
        const sessionId = sessionIsolationMatch[1];
        if (!mockSessions.some((item) => item.id === sessionId)) {
            return respond(404, { code: "SESSION_NOT_FOUND" });
        }
        if (methodIsGet) {
            return respond(200, { sessionId, isolation: mockIsolation(sessionId) });
        }
        if (req.method === "PATCH") {
            let raw = "";
            req.on("data", (chunk) => {
                raw += String(chunk);
            });
            req.on("end", () => {
                let isolation: unknown;
                try {
                    isolation = (JSON.parse(raw || "{}") as { isolation?: unknown }).isolation;
                } catch {
                    return respond(400, {
                        code: "INVALID_REQUEST",
                        detail: "isolation must be scoped or workspace",
                    });
                }
                if (isolation !== "scoped" && isolation !== "workspace") {
                    return respond(400, {
                        code: "INVALID_REQUEST",
                        detail: "isolation must be scoped or workspace",
                    });
                }
                mockIsolationModes.set(sessionId, isolation);
                return respond(200, { sessionId, isolation });
            });
            return true;
        }
        return respond(405, { code: "METHOD_NOT_ALLOWED" });
    }
    /**
     * 会话子资源读面。四类投影的形状照 `e2e/mock/helpers/session-projections.ts`
     * 里对真实 CP 的逐条留档 —— 不桩它们，聊天列一挂载就是真 404 +
     * 「Failed to load …」console error（夹具缺口会伪装成产品回归）。
     */
    // 会话级授权（GET 读投影 / PUT 带 If-Match 写）在 `api-routes-sessions-grant.ts`。
    if (handleSessionGrantRoute(ctx)) return true;
    const sessionItemMatch = path.match(/^\/sessions\/([^/]+)(\/.*)?$/);
    if (sessionItemMatch && methodIsGet) {
        const sessionId = sessionItemMatch[1];
        const suffix = sessionItemMatch[2] ?? "";
        const session = mockSessions.find((item) => item.id === sessionId);
        if (!session) return respond(404, { code: "SESSION_NOT_FOUND" });
        if (suffix === "") return respond(200, session);
        if (suffix === "/messages") {
            /**
             * 契约（openapi listMessages）：
             *   无 limit/before ⇒ **裸数组**（全量、升序）；
             *   带 limit 或 before ⇒ **分页信封** `{messages, limit, truncated, nextCursor?}`。
             * 客户端（`composables/api/sessionMessage.ts:275-285` 的 getMessages）恒带 limit，
             * 所以这里必须两种形态都实现 —— 只给裸数组会让聊天面首屏抛 TypeError，
             * 而那会被 page-failures 判成「真 404/console error」，把夹具缺口伪装成产品回归。
             */
            const all = mockSessionMessages[sessionId] ?? [];
            const limitParam = url.searchParams.get("limit");
            const beforeParam = url.searchParams.get("before");
            if (limitParam === null && beforeParam === null) return respond(200, all);
            const parsed = Number(limitParam ?? 50);
            const limit = Number.isFinite(parsed)
                ? Math.min(Math.max(Math.trunc(parsed), 1), 200)
                : 50;
            // 游标指向上一页最旧一条；再往前取 limit 条。未知游标 ⇒ 合法空页（不猜位置）。
            let end = all.length;
            if (beforeParam !== null) {
                const cursor = all.findIndex((row) => row.id === beforeParam);
                if (cursor < 0) return respond(200, { messages: [], limit, truncated: false });
                end = cursor;
            }
            const start = Math.max(0, end - limit);
            const page = all.slice(start, end);
            const hasOlder = start > 0;
            return respond(200, {
                messages: page,
                limit,
                truncated: hasOlder,
                ...(hasOlder ? { nextCursor: page[0]?.id ?? null } : {}),
            });
        }
        if (suffix === "/branches") {
            return respond(200, {
                sessionId,
                items: mockSessionBranches[sessionId] ?? [],
            });
        }
        if (suffix === "/participants") {
            return respond(200, {
                participants: mockSessionParticipants,
                capabilities: {
                    view: true,
                    manage: true,
                    mention: true,
                    speakAs: true,
                },
            });
        }
        if (suffix === "/derived-state") {
            return respond(200, {
                sessionId,
                activeChildren: [],
                terminalNotices: [],
            });
        }
        if (suffix === "/follow-ups") {
            return respond(200, {
                sessionId,
                queueState: "empty",
                outstandingCount: 0,
                capacityLimit: 5,
                pauseReason: null,
                items: [],
            });
        }
        if (suffix === "/commands") {
            return respond(200, {
                commands: [
                    {
                        name: "/export",
                        source: "builtin",
                        available: true,
                        reason: null,
                    },
                    {
                        name: "/compact",
                        source: "builtin",
                        available: true,
                        reason: null,
                    },
                ],
            });
        }
        if (suffix === "/tier" && methodIsGet) {
            // 会话权限档位读面（api.ts:4964）；预览按「继承工作区档」呈现。
            return respond(200, {
                tier: "workspace",
                source: "workspace",
                workspaceTier: "workspace",
                canConfigure: false,
                denyReason: null,
                available: ["view", "workspace", "full"],
            });
        }
        if (suffix === "/team-tasks") {
            // 只读投影（api.ts:3477 已调）。
            // S1 给非空夹具（看板的真挂载读数需要 hasContent 成立）；
            // 其余会话仍回合法空集 —— 空态是真实形态，不因造样本而被抹掉。
            return respond(200, { tasks: teamTasksOfSession(sessionId) });
        }
        return respond(404, { code: "MOCK_ENDPOINT_MISSING", detail: suffix });
    }
    /**
     * 会话一旦真的能点开，聊天面还会打这 5 条读面。
     * 聊天面打不开时这些缺口被空集掩盖；夹具一富化就会照出来：
     * runs / monitor / policy-mode / checkpoints / 会话级 SSE。形状来源：
     * `e2e/mock/helpers/auth.ts` 对真实 CP 的留档（runs / monitor / policy）与 `api.ts` 的解析器
     * （checkpoints 是**裸数组**、policy/mode 严格校验 sessionId + mode enum）。
     */
    const chatSessionMatch = path.match(/^\/chat\/sessions\/([^/]+)\/(runs|monitor)$/);
    if (chatSessionMatch && methodIsGet) {
        const sessionId = chatSessionMatch[1];
        if (chatSessionMatch[2] === "runs") {
            return respond(200, {
                sessionId,
                page: Number(url.searchParams.get("page") ?? 0),
                size: Number(url.searchParams.get("size") ?? 100),
                runs: mockSessionRuns(sessionId),
            });
        }
        return respond(200, mockSessionMonitor(sessionId));
    }
    if (path === "/policy/mode" && methodIsGet) {
        // 严格校验：sessionId 必须回显请求里的那个，mode ∈ {manual, auto}（api.ts:1948）。
        return respond(200, {
            sessionId: url.searchParams.get("sessionId") ?? "",
            mode: "manual",
            sessionRules: 0,
        });
    }
    const checkpointsMatch = path.match(/^\/workspaces\/([^/]+)\/checkpoints$/);
    if (checkpointsMatch && methodIsGet) {
        // api.listWorkspaceCheckpoints 要求**裸数组**（不是信封）；预览没有检查点 ⇒ 合法空集。
        return respond(200, []);
    }
    const contextSourcesMatch = path.match(/^\/context\/([^/]+)\/sources$/);
    if (contextSourcesMatch && methodIsGet) {
        // U1 上下文来源：**只给元数据、永不带正文**（契约 openapi:4197 与 CP
        // ContextPublicController:66-68 同口径）。mock 没有真实上下文快照 ⇒ status 用
        // CP 自己的缺省 "unknown"、hashPrefix 空串，而不是编一个看起来像已加载的值。
        return respond(200, {
            sourceKey: "AGENTS.md",
            status: "unknown",
            hashPrefix: "",
        });
    }
    if (path === "/events" && methodIsGet) {
        // 会话级 SSE：与工作区事件同口径 —— 只保活、**不写任何帧**（retry 行与注释行都会被
        // 前端解析器当事件，打 invalid_json 警告，2026-11-13 实测）。404 更不行：
        // fetch-event-source 对 404 会无限退避重连把日志刷满。
        res.statusCode = 200;
        res.setHeader("content-type", "text/event-stream; charset=utf-8");
        res.setHeader("cache-control", "no-cache, no-transform");
        res.setHeader("connection", "keep-alive");
        res.setHeader("x-accel-buffering", "no");
        const sessionKeepAlive = setInterval(() => {
            if (res.writableEnded) clearInterval(sessionKeepAlive);
        }, 25_000);
        sessionKeepAlive.unref?.();
        res.on("close", () => clearInterval(sessionKeepAlive));
        return true;
    }
    if (path === "/agent-principals" && methodIsGet) {
        // `api.listMyAgentPrincipals()`：`{principals:[…]}`；个人视图只回 `created_by=self`。
        // 回非空夹具 —— 空集让行内「配置」入口与详情抽屉在浏览器车道无路可走
        // （空集不是没有缺口，是看不见缺口）。夹具见 data/agentPrincipals.ts。
        return respond(200, { principals: mockPersonalAgentPrincipals() });
    }
    /**
     * `GET /api/v1/presets/catalog?locale=` —— 授权预设页（/settings/presets 与
     * /settings/principal-grants，后者是前者的 redirect）的**唯一**原子词表来源。
     *
     * <p>补之前这条面在 mock 车道是 404 `MOCK_ENDPOINT_MISSING`，而 `RolesView` 把
     * `Promise.all([presetsCatalog(), listPresets()])` 的失败当**后端缺口**渲染成整页
     * 「该页面需要的服务端能力还没提供」（`SettingsErrorSurface` 缺口卡）——
     * 结论正好相反：CP 有这条面（`RoleController:68-73`），缺的是这个 mock 夹具。</p>
     *
     * <p>数据**不是手抄的清单**：`mockRoleCatalog()` 在 Node 侧从 CP policy 源码派生
     * 43 个原子（40 action + 3 capability）与 8 条 defaultGrants，派生规则与边界见
     * `data/roleCatalog.ts` 文件头。派生失败（CP 源码不在同检出 / 结构变了）⇒ **500 显式**
     * 且带原因，不回空清单、不回短清单 —— 后者会让「少 30 个原子」看起来像「本来只有 13 个」。</p>
     *
     * <p><b>写面仍不补</b>（`POST /presets` / `PATCH|DELETE /presets/{presetId}` / 绑定写面）：
     * CP 侧有配额、`MANAGE_ROLES` 授权、`ROLE_IN_USE` 409 与系统角色不可变，只复刻一半
     * 就是「mock 里点得通、真栈 409」的假通过。</p>
     */
    if (path === "/presets/catalog" && methodIsGet) {
        const locale = url.searchParams.get("locale") ?? "zh-CN";
        try {
            return respond(200, mockRoleCatalog(locale));
        } catch (cause) {
            log?.(`[mock-api] GET /presets/catalog 派生失败：${String(cause)}`);
            return respond(500, {
                code: "MOCK_ROLE_CATALOG_DERIVATION_FAILED",
                detail: String(cause),
                requestId: "mock-request",
            });
        }
    }
    /**
     * 回 `{agents:[]}`（合法空集）会让
     * `WorkspaceAgentsPanel` 在 mock 车道**没有行可渲染** ⇒「冻结上限快照」标注与
     * `capSource` 来源徽标拿不到浏览器证据，且面板消费的 21 条面里缺哪些**看不见**
     * （空集不是没有缺口，是看不见缺口）。所以走夹具驱动：六行覆盖 capSource 四态
     * （explicit 非空 / explicit 空=零权限 / baseline 空=继承 / 缺省=无来源）+ disabled + bound=false。
     * 判定与内存集合在 `data/workspaceAgents.ts`，这里只做一次 dispatch（与 instance/skills 同形）。
     * 未知 suffix 仍回 404 `MOCK_ENDPOINT_MISSING`，**不做通配 200**。
     */
    if (
        /^\/workspaces\/[^/]+\/agents(\/|$)/.test(path) ||
        /^\/agent-principals(\/|$)/.test(path) ||
        path === "/presets"
    ) {
        const agentMethod = req.method ?? "GET";
        const readAgentBody = (): Promise<Record<string, unknown>> =>
            new Promise((resolveBody) => {
                let raw = "";
                req.on("data", (chunk: unknown) => {
                    raw += String(chunk);
                });
                req.on("end", () => {
                    try {
                        resolveBody(raw ? (JSON.parse(raw) as Record<string, unknown>) : {});
                    } catch {
                        resolveBody({});
                    }
                });
            });
        // 个人主体列表（`GET /agent-principals`）形状不变：本模块只接写面与子资源。
        if (agentMethod === "GET" && path === "/agent-principals") {
            return respond(200, { principals: mockPersonalAgentPrincipals() });
        }
        void handleWorkspaceAgentResource({
            method: agentMethod,
            path,
            url,
            readJsonBody: readAgentBody,
        })
            .then((result) => {
                if (!result) {
                    return respond(404, {
                        type: "about:blank",
                        title: "Not Found",
                        status: 404,
                        code: "MOCK_ENDPOINT_MISSING",
                        requestId: "mock-request",
                    });
                }
                log?.(`[mock-api] ${agentMethod} ${path} → ${result.status}`);
                return result.status === 204
                    ? respond(204, null)
                    : respond(result.status, result.body);
            })
            .catch((cause: unknown) => {
                log?.(`[mock-api] ${agentMethod} ${path} 处理失败：${String(cause)}`);
                respond(500, {
                    code: "MOCK_HANDLER_FAILED",
                    requestId: "mock-request",
                });
            });
        return true;
    }
    if (path === "/agent-config" && methodIsGet) {
        // `api.getAgentTemplates(layer, workspaceId)`：`AgentTemplateLayerResponse`。
        // `layer` 原样回显（调用方要么按 `layer=workspace` 要，要么拿 instance 层）。
        const layer = url.searchParams.get("layer");
        return respond(200, {
            layer: layer === "user" || layer === "workspace" ? layer : "instance",
            workspaceId: url.searchParams.get("workspaceId"),
            templates: [],
        });
    }
    return;
}
