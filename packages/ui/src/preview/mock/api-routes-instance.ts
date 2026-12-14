/**
 * 实例外壳读面：登录态 / 权限投影 / 工作区 / 组织 / 审批 / SSE 与 /mcp 工具面。
 */
import {
    type MockRouteContext,
    MOCK_WORKSPACE,
    callMockTool,
    CAPABILITIES,
} from "./api-server-support";

// 会话/消息/投影夹具（长值样本供聊天面折行取证）。

// team-board 真挂载读数夹具（真栈无写端点 ⇒ 只能在预览车道造非空投影）。

// 工作区智能体夹具 —— capSource 四态 + 记忆/角色绑定 + 写面判定。

// 个人主体列表夹具（行内「配置」入口 + 详情抽屉的唯一数据源）。

// 工作区成员面夹具 + dispatch（没有它成员页报 API error 404）。
import { handleWorkspaceMemberResource } from "./data/workspaceMembers";
// 角色页的原子目录 —— 从 CP policy 源码派生（43 = 40 action + 3 capability），
// 不抄第二份清单；派生与边界见 data/roleCatalog.ts 文件头。

import {
    MOCK_INSTANCE_BINDINGS,
    isDeniedPreviewMode,
    isNonAdminPreviewMode,
    mockAuthCapabilities,
    mockPermissionProjection,
} from "./data/previewPermissions";
import {
    MOCK_ORG_UNITS,
    MOCK_ORG_UNIT_MEMBERS,
    mockOrgUnitDescendants,
    mockOrgUnitSearch,
} from "./data/orgUnits";

// 工作区**自动化任务**与**仓库状态**两条读面 —— 缺它们时页面是
// 「请求失败」红条 / 文件树面板常驻「加载失败」。夹具与出处见 data/scheduledTasks.ts 文件头。

export function handleInstanceRoutes(ctx: MockRouteContext): boolean | void {
    const { path, req, res, respond, url, log } = ctx;
    // 会话与权限：真页面只要有 token 就会走这两条。
    if (path === "/auth/me") {
        /**
         * 截图证据通道：`?nonadmin=1` ⇒ 摘掉 `isInstanceAdmin`，
         * 让 `SettingsForbiddenView`（403）在 mock 车道上真的可达（默认能力位恒 true 时
         * 该视图没有任何路径）。切换判据与 `?denied=1` 同形：从 Referer 读页面查询串。
         */
        const nonAdmin =
            process.env.XIHE_UI_MOCK_NONADMIN === "1" || isNonAdminPreviewMode(req.headers.referer);
        log?.(`[mock-api] /auth/me → ${nonAdmin ? "non-admin（无 isInstanceAdmin）" : "admin"}`);
        return respond(200, {
            id: "mock-user",
            name: "张安",
            email: "mock@xihe.dev",
            capabilities: mockAuthCapabilities(CAPABILITIES, nonAdmin),
        });
    }
    /**
     * 组织成员**详情抽屉段②**读的实例绑定面。
     *
     * <p>没有这条面时抽屉拿到 404 ⇒ 段②渲染成 error 态（`accessState` "error"）。
     * 只实现 `scopeType=instance`（抽屉唯一用到的那个）；`workspace` **响亮 404**，
     * 不返回空集合 —— 空集合会让「没实现」看起来像「本来就没有绑定」。</p>
     */
    if (path === "/bindings" && (req.method ?? "GET") === "GET") {
        const scope = url.searchParams.get("scopeType") ?? "instance";
        if (scope !== "instance") {
            return respond(404, {
                code: "MOCK_ENDPOINT_MISSING",
                endpoint: path + "?scopeType=" + scope,
            });
        }
        log?.("[mock-api] GET /bindings?scopeType=instance → fixtures");
        return respond(200, MOCK_INSTANCE_BINDINGS);
    }

    if (path === "/me/permissions") {
        /**
         * 权限投影在 `data/previewPermissions.ts`（原子清单 + 受限模式判定），
         * 这里只做一次 dispatch。受限模式的切换通道见该文件头注释：页面 URL 带
         * `?denied=1` ⇒ 从 `Referer` 读出来并**扣留 credential_manage**（保留 403 形态可演）。
         */
        const denied =
            process.env.XIHE_UI_MOCK_DENIED === "1" || isDeniedPreviewMode(req.headers.referer);
        log?.(
            `[mock-api] /me/permissions → ${denied ? "denied（扣留 credential_manage）" : "granted"}`,
        );
        const nonAdmin = isNonAdminPreviewMode(req.headers.referer);
        // 先算能力包再交给投影：三层实参嵌套会撞 `unicorn/max-nested-calls` 上限。
        const capabilities = Object.keys(mockAuthCapabilities(CAPABILITIES, nonAdmin));
        return respond(200, mockPermissionProjection({ capabilities, denied }));
    }

    // 运行期端点（契约已登记、缺口在 mock 层）。
    // /workspaces 与 /workspaces/current 是产品 api.ts 在用的读取面；
    // 返回一条「当前工作区」，让设置页 / 工作区相关能力探测不再吃 404。
    if (path === "/workspaces" && (req.method ?? "GET") === "GET") {
        return respond(200, [MOCK_WORKSPACE]);
    }
    if (path === "/workspaces/current" && (req.method ?? "GET") === "GET") {
        return respond(200, { workspace: MOCK_WORKSPACE });
    }

    /**
     * 进入 `/workspace/:id` 时页面会打这两个读面，mock 缺 ⇒
     * `WorkspaceView.vue:173` 打出 `Load workspace failed (API error 404)`，工作区存储形态
     * 也就读不到，**文件树连锁不加载**。这不是「树端点缺失」，是「工作区详情缺失」——
     * 树自己的通路是上面的 `/mcp`。
     */
    if (path === `/workspaces/${MOCK_WORKSPACE.id}` && (req.method ?? "GET") === "GET") {
        return respond(200, { workspace: MOCK_WORKSPACE });
    }

    /**
     * 工作区事件 SSE：`useWorkspaceSSE` 要求 200 + `text/event-stream`，否则顶部出现
     * 「与实时更新的连接已断开」横幅（实测 2026-11-13）。mock 只发心跳，不发业务事件 ——
     * 发假事件会让「文件树刷新」这类逻辑在预览里跳动，预览要的是静默一致的画面。
     */
    if (path === `/workspaces/${MOCK_WORKSPACE.id}/events` && (req.method ?? "GET") === "GET") {
        res.statusCode = 200;
        res.setHeader("content-type", "text/event-stream; charset=utf-8");
        res.setHeader("cache-control", "no-cache, no-transform");
        res.setHeader("connection", "keep-alive");
        res.setHeader("x-accel-buffering", "no");
        // 只保持连接、**不写任何帧**：前端的解析器把 retry 行与 SSE 注释行也当事件解析，
        // 会打 workspace_sse_invalid_json 警告（2026-11-13 实测：每次连接 2 条）。
        // 心跳靠 TCP 保活即可，预览要的是静默一致的画面。
        const keepAlive = setInterval(() => {
            if (res.writableEnded) clearInterval(keepAlive);
        }, 25_000);
        keepAlive.unref?.();
        res.on("close", () => clearInterval(keepAlive));
        return true;
    }

    /**
     * 待答问句读面（openapi:2231 `GET /api/v1/user-questions`）：`listUserQuestions`
     * 是**严格信封**校验（`api.ts:3331-3346`），形状不符会抛错 —— 所以给合法的空集，
     * 而不是 404 或裸数组。
     */
    /** 嵌套仓库发现读面：形状 {workspaceId, cachedAt, items}；
     *  mock 没有未声明的嵌套仓库，给合法空集（不是 404 —— 404 会在页面留红点）。 */
    if (
        path === `/workspaces/${MOCK_WORKSPACE.id}/nested-repos` &&
        (req.method ?? "GET") === "GET"
    ) {
        return respond(200, {
            workspaceId: MOCK_WORKSPACE.id,
            cachedAt: new Date().toISOString(),
            items: [],
        });
    }

    /**
     * **工作区成员面**（openapi:548-629 四条 path）。只实现 `/org-units/{id}/members`
     * （组织成员）时，`/workspaces/{id}/members` 不存在
     * ⇒ 成员页 `/workspace/:id/members` 一进来就渲染 `出错: API error 404`。
     * 形状（裸数组 MemberView[] / 201 / 204 / 403 / 404 / 409）与判定边界见
     * `data/workspaceMembers.ts` 文件头；未知 workspace 仍 404（反例不许放宽）。
     */
    if (/^\/workspaces\/[^/]+\/members(\/|$)/.test(path)) {
        const memberMethod = req.method ?? "GET";
        const readMemberBody = (): Promise<Record<string, unknown>> =>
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
        void handleWorkspaceMemberResource({
            method: memberMethod,
            path,
            readJsonBody: readMemberBody,
        })
            .then((result) => {
                if (!result) {
                    return respond(404, {
                        code: "MOCK_ENDPOINT_MISSING",
                        detail: path,
                    });
                }
                log?.(`[mock-api] ${memberMethod} ${path} → ${result.status}`);
                return result.status === 204
                    ? respond(204, null)
                    : respond(result.status, result.body);
            })
            .catch((cause: unknown) => {
                log?.(`[mock-api] ${memberMethod} ${path} 处理失败：${String(cause)}`);
                respond(500, {
                    code: "MOCK_HANDLER_FAILED",
                    requestId: "mock-request",
                });
            });
        return true;
    }

    /**
     * 组织单元读面（openapi.yaml :6040）。
     * 形状按契约：`{ nodes }` / `{ members }` —— 不是裸数组（api.ts 的信封校验会抛）。
     * `parentId` = 直接子级、`q` = 名搜（服务端忽略 parentId），夹具见 data/orgUnits.ts。
     */
    if (path === "/org-units" && (req.method ?? "GET") === "GET") {
        const parentId = url.searchParams.get("parentId");
        const q = url.searchParams.get("q");
        if (q) return respond(200, { nodes: mockOrgUnitSearch(q) });
        if (parentId) {
            return respond(200, {
                nodes: MOCK_ORG_UNITS.filter((unit) => unit.parentId === parentId),
            });
        }
        return respond(200, {
            nodes: MOCK_ORG_UNITS.filter((unit) => unit.parentId === null),
        });
    }
    const membersMatch = /^\/org-units\/([^/]+)\/members$/.exec(path);
    if (membersMatch && (req.method ?? "GET") === "GET") {
        const unitId = decodeURIComponent(membersMatch[1]);
        const includeDescendants = url.searchParams.get("includeDescendants") === "true";
        const scope = includeDescendants ? mockOrgUnitDescendants(unitId) : [unitId];
        return respond(200, {
            members: MOCK_ORG_UNIT_MEMBERS.filter((member) => scope.includes(member.orgUnitId)),
        });
    }

    /** 待审批摘要（api.ts:4182）：**裸数组**，元素形状不符会被逐条判 malformed；
     *  空数组 = 合法的「没有待审批」，与 mock 账号一致。 */
    if (path === "/approvals/pending" && (req.method ?? "GET") === "GET") {
        return respond(200, []);
    }

    if (path === "/user-questions" && (req.method ?? "GET") === "GET") {
        return respond(200, { items: [], pendingCount: 0 });
    }

    /**
     * 文件树**不走 REST**，走 MCP 工具网关 ——
     * `stores/workspace.ts:182 fetchDirectoryTree` → `api.ts:4354` → `api.ts:2662`
     * `callRuntimeTool` → `POST /api/v1/mcp` 的 JSON-RPC `tools/call{name:"list_directory"}`，
     * **递归在前端**（每个目录一次调用）。所以这里补的是 `/mcp` 分派，
     * 不是 `GET /workspaces/{id}/tree` —— 契约里没有那个面，造了就是又一条假面。
     *
     * 外壳与 `callRuntimeTool` 的取值顺序（`api.ts:2703-2712`）对齐：
     * 对象结果 → `structuredContent`；字符串结果 → `content[0].text`；
     * 工具级失败 → `result.isError=true`（不是 JSON-RPC error，前端两条通路的文案不同）。
     */
    /**
     * 审计列表（`api.listAuditEntries`，`composables/api/misc.ts:181-193`）：
     * 真页面（审计页、MCP 审计区块、审批策略页的关联流水）一进来就 GET 这条，
     * 缺它即 404 + 红条。预览账号确实没有审计流水 ⇒ 给**合法空集**（空态是真实形态；
     * 编行数据会把「无记录」这条形态从预览里抹掉）。分页字段照 openapi 回显，不是 0。
     */
    if (path === "/audit/entries" && (req.method ?? "GET") === "GET") {
        const rawPage = Number(url.searchParams.get("page") ?? 0);
        const rawSize = Number(url.searchParams.get("size") ?? 20);
        const page = Number.isFinite(rawPage) ? Math.max(Math.trunc(rawPage), 0) : 0;
        const size = Number.isFinite(rawSize)
            ? Math.min(Math.max(Math.trunc(rawSize), 1), 200)
            : 20;
        return respond(200, { entries: [], page, size, total: 0 });
    }

    if (path === "/mcp" && (req.method ?? "GET") === "POST") {
        let raw = "";
        req.on("data", (chunk) => {
            raw += String(chunk);
        });
        req.on("end", () => {
            const sendMcp = (payload: unknown) => {
                res.statusCode = 200;
                res.setHeader("content-type", "application/json; charset=utf-8");
                res.setHeader("cache-control", "no-store");
                res.end(JSON.stringify(payload));
            };
            let envelope: {
                id?: unknown;
                jsonrpc?: unknown;
                method?: unknown;
                params?: { name?: unknown; arguments?: unknown };
            };
            try {
                envelope = JSON.parse(raw || "{}") as typeof envelope;
            } catch {
                // 解析失败属协议级错误：JSON-RPC error 帧（不是 isError）。
                sendMcp({
                    jsonrpc: "2.0",
                    id: null,
                    error: { code: -32700, message: "Parse error" },
                });
                return true;
            }
            const id = envelope.id ?? null;
            if (envelope.jsonrpc !== "2.0" || typeof envelope.method !== "string") {
                sendMcp({
                    jsonrpc: "2.0",
                    id,
                    error: { code: -32600, message: "Invalid Request" },
                });
                return true;
            }
            if (envelope.method !== "tools/call") {
                // 前端只发 `tools/call`（api.ts:2667-2675）；`initialize`/`tools/list` 明确回 -32601，
                // 不假装支持 —— 否则日后有人会拿 mock 当 MCP 契约证据。
                sendMcp({
                    jsonrpc: "2.0",
                    id,
                    error: {
                        code: -32601,
                        message: `Method not supported by mock: ${envelope.method}`,
                    },
                });
                return true;
            }
            const name = String(envelope.params?.name ?? "");
            const args = (envelope.params?.arguments ?? {}) as Record<string, unknown>;
            const outcome = callMockTool(name, args);
            if (!outcome.ok) {
                log?.(`[mock-api] /mcp ${name} → ${outcome.code}`);
                sendMcp({
                    jsonrpc: "2.0",
                    id,
                    result: {
                        content: [
                            {
                                type: "text",
                                text: `${outcome.code}${outcome.detail ? `: ${outcome.detail}` : ""}`,
                            },
                        ],
                        isError: true,
                    },
                });
                return true;
            }
            log?.(`[mock-api] /mcp ${name} → ok`);
            if (outcome.structured !== undefined) {
                sendMcp({
                    jsonrpc: "2.0",
                    id,
                    result: {
                        content: [{ type: "text", text: JSON.stringify(outcome.structured) }],
                        structuredContent: outcome.structured,
                    },
                });
                return true;
            }
            sendMcp({
                jsonrpc: "2.0",
                id,
                result: { content: [{ type: "text", text: outcome.text ?? "" }] },
            });
        });
        return true;
    }
    return;
}
