/**
 * 工作区与资源读面：环境 / Job / 定时任务 / 仓库状态 / 技能 / 凭据 / MCP 服务器。
 */
import { type MockRouteContext } from "./api-server-support";

import {
    mockSkillDefinition,
    mockSkillDefinitions,
    mockWorkspaceSkillDefinitions,
} from "./data/skills";
import { mockWorkspaceEnvironment, mockWorkspaceJobs } from "./data/workspaceEnvironment";
import { handleInstanceResource } from "./data/instanceResources";
import { handleAgentSkillBinding } from "./data/agentSkillBindings";
// 会话/消息/投影夹具（长值样本供聊天面折行取证）。

// team-board 真挂载读数夹具（真栈无写端点 ⇒ 只能在预览车道造非空投影）。

// 工作区智能体夹具 —— capSource 四态 + 记忆/角色绑定 + 写面判定。

// 个人主体列表夹具（行内「配置」入口 + 详情抽屉的唯一数据源）。

// 工作区成员面夹具 + dispatch（没有它成员页报 API error 404）。

// 角色页的原子目录 —— 从 CP policy 源码派生（43 = 40 action + 3 capability），
// 不抄第二份清单；派生与边界见 data/roleCatalog.ts 文件头。

import {
    mockCredentialEvents,
    mockCredentialList,
    mockCredentialReferences,
    mockMcpServerStatus,
    mockStdioServers,
} from "./data/resourceReadFaces";

// 工作区**自动化任务**与**仓库状态**两条读面 —— 缺它们时页面是
// 「请求失败」红条 / 文件树面板常驻「加载失败」。夹具与出处见 data/scheduledTasks.ts 文件头。
import {
    MOCK_SCHEDULED_TASKS_WORKSPACE_ID,
    isScheduledTasksEmptyPreview,
    mockScheduledTaskListPage,
    mockWorkspaceGitStatus,
} from "./data/scheduledTasks";
import { handleWorkspaceTaskResource } from "./data/workspaceTasks";

export function handleWorkspaceRoutes(ctx: MockRouteContext): boolean | void {
    const { path, req, respond, url, log } = ctx;
    const methodIsGet = (req.method ?? "GET") === "GET";
    // 工作区环境页的读取面。
    // 只 mock /workspaces 与 /workspaces/current 时环境页吃 404、Job 三列不渲染。
    // 这里**只增**两条读端点，既有两条的返回结构不动；夹具见 data/workspaceEnvironment.ts。
    const environmentMatch = path.match(/^\/workspaces\/([^/]+)\/environment$/);
    if (environmentMatch && (req.method ?? "GET") === "GET") {
        log?.("[mock-api] GET workspace environment → fixtures");
        return respond(200, mockWorkspaceEnvironment(environmentMatch[1]));
    }
    const jobsMatch = path.match(/^\/workspaces\/([^/]+)\/jobs$/);
    if (jobsMatch && (req.method ?? "GET") === "GET") {
        return respond(200, mockWorkspaceJobs(jobsMatch[1]));
    }
    /**
     * 工作区任务面。没有 `/workspaces/{id}/tasks` 时
     * 任务页一进来就是 404 `MOCK_ENDPOINT_MISSING`，错误 Alert 与空态还会同时出现。
     * 这里把读面与写面都交给 `data/workspaceTasks.ts`：GET 回 `{tasks}`，
     * POST/PATCH/DELETE 回裸 TaskView，形状与 CP `WorkspaceTaskController` 一致。
     */
    if (/^\/workspaces\/[^/]+\/tasks(?:\/|$)/.test(path)) {
        const taskMethod = req.method ?? "GET";
        const readTaskBody = (): Promise<Record<string, unknown>> =>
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
        void handleWorkspaceTaskResource({
            method: taskMethod,
            path,
            url,
            readJsonBody: readTaskBody,
        })
            .then((result) => {
                if (!result) {
                    return respond(404, {
                        code: "MOCK_ENDPOINT_MISSING",
                        detail: path,
                    });
                }
                log?.(`[mock-api] ${taskMethod} ${path} → ${result.status}`);
                return respond(result.status, result.body);
            })
            .catch((cause: unknown) => {
                log?.(`[mock-api] ${taskMethod} ${path} 处理失败：${String(cause)}`);
                respond(500, {
                    code: "MOCK_HANDLER_FAILED",
                    requestId: "mock-request",
                });
            });
        return true;
    }
    /**
     * 工作区**自动化任务**页的列表读面（整页红条的唯一失败项是
     * `GET /workspaces/{id}/scheduled-tasks?size=200 => 404`）。
     *
     * 只接**列表**（正则以 `/scheduled-tasks` **结尾**，理由与 e2e 桩同一条：
     * 不会吞掉 `/scheduled-tasks/{id}` 的详情/rerun/remove/postpone 四条写面 ——
     * 那四条**故意不实现**，仍走下面的 404 兜底，免得演「mock 里点得通、真栈 409」）。
     * 外壳 `{workspaceId, page, size, tasks}` 逐字段照 `e2e/mock/helpers/auth.ts:1448-1462`
     * 的桩（预览与 e2e 共用同一形状），只把 `tasks` 换成 3 条真夹具。
     * 未知 workspace 不回假数据 —— 与成员面同一口径（反例由 coverage 测钉住）。
     */
    const scheduledTasksMatch = path.match(/^\/workspaces\/([^/]+)\/scheduled-tasks$/);
    if (scheduledTasksMatch && (req.method ?? "GET") === "GET") {
        const workspaceId = decodeURIComponent(scheduledTasksMatch[1]);
        if (workspaceId !== MOCK_SCHEDULED_TASKS_WORKSPACE_ID) {
            return respond(404, {
                type: "about:blank",
                title: "Not Found",
                status: 404,
                code: "WORKSPACE_NOT_FOUND",
                requestId: "mock-request",
            });
        }
        const empty = isScheduledTasksEmptyPreview(req.headers.referer);
        const pageParam = Number.parseInt(url.searchParams.get("page") ?? "", 10);
        const sizeParam = Number.parseInt(url.searchParams.get("size") ?? "", 10);
        log?.(`[mock-api] GET workspace scheduled-tasks → ${empty ? "空态夹具" : "3 条夹具"}`);
        return respond(
            200,
            mockScheduledTaskListPage(
                workspaceId,
                {
                    page: Number.isNaN(pageParam) ? undefined : pageParam,
                    size: Number.isNaN(sizeParam) ? undefined : sizeParam,
                },
                { empty },
            ),
        );
    }
    /**
     * 工作区**仓库状态**读面（`GET /workspaces/{id}/git-status`）。
     *
     * 消费方在产品代码里（不在 `src/preview/`）：`WorkspaceChangesPanel.vue`
     * 的「待提交」tab 调 `api.getWorkspaceGitStatus`，mock 缺 ⇒ 面板常驻
     * 「仓库状态加载失败」。形状照 openapi `/api/v1/workspaces/{workspaceId}/git-status`
     * （required `isRepository`/`entries`，entry `{status, path}`；非 Git 工作区
     * `isRepository:false` + 空 entries）。夹具三条路径都在虚拟文件系统里真实存在。
     */
    const gitStatusMatch = path.match(/^\/workspaces\/([^/]+)\/git-status$/);
    if (gitStatusMatch && (req.method ?? "GET") === "GET") {
        const workspaceId = decodeURIComponent(gitStatusMatch[1]);
        if (workspaceId !== MOCK_SCHEDULED_TASKS_WORKSPACE_ID) {
            return respond(404, {
                type: "about:blank",
                title: "Not Found",
                status: 404,
                code: "WORKSPACE_NOT_FOUND",
                requestId: "mock-request",
            });
        }
        log?.("[mock-api] GET workspace git-status → fixtures");
        return respond(200, mockWorkspaceGitStatus());
    }
    // 实例层 Skills 页的读面（`GET /skills` 默认 definitionScope=instance）。
    // 列表**不带 body**；正文只在 `?includeBody=true` 时给 —— 与 openapi 一致，
    // 免得页面在 mock lane 上养成「列表就有正文」的错误假设。
    if (path === "/skills" && (req.method ?? "GET") === "GET") {
        // `definitionScope=workspace` 是**另一个层**的读面（`getWorkspaceSkills`），
        // 不分 scope 一律回实例定义 ⇒ 技能「本工作区」页会显示实例行并被打上「本工作区」
        // 徽标（拿别层数据冒充本层的典型假象）。夹具按 scope 分开回。
        if (url.searchParams.get("definitionScope") === "workspace") {
            return respond(200, mockWorkspaceSkillDefinitions(url.searchParams.get("workspaceId")));
        }
        return respond(200, mockSkillDefinitions());
    }
    const skillMatch = path.match(/^\/skills\/([^/]+)$/);
    if (skillMatch && (req.method ?? "GET") === "GET") {
        const includeBody = url.searchParams.get("includeBody") === "true";
        const detail = mockSkillDefinition(decodeURIComponent(skillMatch[1]), includeBody);
        if (!detail) {
            return respond(404, {
                type: "about:blank",
                title: "Not Found",
                status: 404,
                code: "SKILL_NOT_FOUND",
                requestId: "mock-request",
            });
        }
        return respond(200, detail);
    }
    /**
     * 资源详情单页（`/resources/<id>/:pk?layer=`）要的**凭据**三条读面。
     *
     * <p>这里**故意不回**空壳 200：空壳会让页面的 `ready` 与"夹具缺"
     * 长得一样，等于把缺口藏起来。这里补的是真夹具（`data/resourceReadFaces.ts`），
     * 形状照 `CredentialList` / `CredentialReferencesView` / `CredentialEventsView`。</p>
     */
    if (path === "/credentials" && methodIsGet) {
        return respond(200, mockCredentialList(url.searchParams.get("ownerType")));
    }
    const credentialReferencesMatch = path.match(/^\/credentials\/([^/]+)\/references$/);
    if (credentialReferencesMatch && methodIsGet) {
        const references = mockCredentialReferences(
            decodeURIComponent(credentialReferencesMatch[1]),
        );
        if (references === null) {
            // 不存在的凭据 ⇒ 404（不编空集合：空集合会让"该凭据没有引用"和"凭据不存在"混淆）。
            return respond(404, {
                type: "about:blank",
                title: "Not Found",
                status: 404,
                code: "CREDENTIAL_NOT_FOUND",
                requestId: "mock-request",
            });
        }
        return respond(200, { references });
    }
    const credentialEventsMatch = path.match(/^\/credentials\/([^/]+)\/events$/);
    if (credentialEventsMatch && methodIsGet) {
        // limit 的 clamp 与 openapi 一致（1..500，默认 200）。
        const rawLimit = Number.parseInt(url.searchParams.get("limit") ?? "200", 10);
        const limit = Number.isFinite(rawLimit) ? Math.min(Math.max(rawLimit, 1), 500) : 200;
        const events = mockCredentialEvents(decodeURIComponent(credentialEventsMatch[1]), limit);
        if (events === null) {
            return respond(404, {
                type: "about:blank",
                title: "Not Found",
                status: 404,
                code: "CREDENTIAL_NOT_FOUND",
                requestId: "mock-request",
            });
        }
        return respond(200, { events });
    }
    /**
     * **MCP 工作区层**两条读面（缺口第 4、5 条）。详情页把 pk 认作
     * `stdio-servers` 的 `servers` 映射键，运行状态另在 `mcp/servers` 里 ——
     * 两条都缺时页面落 `error`，只补一条会落 `ready` 但没状态字段（看似成功实则半张页）。
     */
    const effectiveMatch = path.match(/^\/workspaces\/([^/]+)\/mcp-effective$/);
    if (effectiveMatch && methodIsGet) {
        const servers = Object.keys(mockStdioServers().servers ?? {}).map((name) => ({
            name,
            transport: "stdio",
            label: name,
            enabled: true,
        }));
        return respond(200, { servers, count: servers.length });
    }
    const mcpServersMatch = path.match(/^\/workspaces\/([^/]+)\/mcp\/servers$/);
    if (mcpServersMatch && methodIsGet) {
        return respond(200, mockMcpServerStatus());
    }

    // 实例层凭据与 MCP 资源（`/api/v1/instance/<资源>`）。
    // 判定与内存集合在 data/instanceResources.ts —— 这里只做一次 dispatch，
    // 免得 1000+ 行的 if 链继续变长。只接这两段，**不接** `/instance/` 全部：
    // `/instance/identity`、`/instance/owner` 等既有端点不能被这层抢走。
    // 组织成员统一走 `/agent-principals`。
    if (/^\/instance\/(credentials|mcp)(\/|$)/.test(path)) {
        const instanceMethod = req.method ?? "GET";
        const readJsonBody = (): Promise<Record<string, unknown>> =>
            new Promise((resolveBody) => {
                let raw = "";
                req.on("data", (chunk: unknown) => {
                    raw += String(chunk);
                });
                req.on("end", () => {
                    try {
                        resolveBody(raw ? (JSON.parse(raw) as Record<string, unknown>) : {});
                    } catch {
                        // 坏 JSON 不该把 mock lane 打挂：按空体处理，交给判定回 400。
                        resolveBody({});
                    }
                });
            });
        void handleInstanceResource(instanceMethod, path, readJsonBody)
            .then((result) => {
                if (!result) {
                    return respond(404, {
                        type: "about:blank",
                        title: "Not Found",
                        status: 404,
                        code: "INSTANCE_ENDPOINT_MISSING",
                        requestId: "mock-request",
                    });
                }
                log?.(`[mock-api] ${instanceMethod} ${path} → ${result.status}`);
                return result.status === 204
                    ? respond(204, null)
                    : respond(result.status, result.body);
            })
            .catch((cause: unknown) => {
                log?.(`[mock-api] ${instanceMethod} ${path} 处理失败：${String(cause)}`);
                respond(500, {
                    code: "MOCK_HANDLER_FAILED",
                    requestId: "mock-request",
                });
            });
        return true;
    }
    // agent 主体技能绑定（v1 principal 级路径）。
    // 实例档/工作区档由 `workspaceId` 有无派生（CP deriveScope:196），判定与内存集合
    // 在 data/agentSkillBindings.ts —— 这里只做一次 dispatch。真 HTTP 已验（stack-1）。
    if (/^\/agent-principals\/[^/]+\/skills(\/|$)/.test(path)) {
        const bindingMethod = req.method ?? "GET";
        const readBindingBody = (): Promise<Record<string, unknown>> =>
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
        void handleAgentSkillBinding({
            method: bindingMethod,
            path,
            url,
            readBody: readBindingBody,
        })
            .then((result) => {
                if (!result) {
                    return respond(404, {
                        code: "SKILL_BINDING_ENDPOINT_MISSING",
                        requestId: "mock-request",
                    });
                }
                log?.(`[mock-api] ${bindingMethod} ${path} → ${result.status}`);
                return result.status === 204
                    ? respond(204, null)
                    : respond(result.status, result.body);
            })
            .catch((cause: unknown) => {
                log?.(`[mock-api] ${bindingMethod} ${path} 处理失败：${String(cause)}`);
                respond(500, {
                    code: "MOCK_HANDLER_FAILED",
                    requestId: "mock-request",
                });
            });
        return true;
    }
    return;
}
