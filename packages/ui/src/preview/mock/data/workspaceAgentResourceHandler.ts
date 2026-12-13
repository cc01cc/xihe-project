/**
 * 工作区智能体资源面的**mock handler**（返回 null = 本模块不接这条路径）。
 *
 * <p>从 `data/workspaceAgents.ts` 整段外移：夹具与内存态留在原文件，这里只做 dispatch；
 * 原文件用 `export { … } from` 再导出，消费方 import 路径不变。</p>
 */
import type {
    MockAgentAtom,
    MockAgentMemoryRow,
    MockAgentRoleBindingRow,
    MockWorkspaceAgentRow,
} from "./workspaceAgents";
import {
    agent,
    agentMemoriesOf,
    agentRoleBindingsOf,
    clearWorkspaceAgentDefault,
    effectiveCapOfAgent,
    MOCK_AGENT_WORKSPACE_ID,
    setWorkspaceAgentCap,
    setWorkspaceAgentDefault,
    workspaceAgentsOfWorkspace,
} from "./workspaceAgents";
import { fixtureState } from "./workspaceAgentFixtureState";
import { ROLE_EDITOR, ROLE_VIEWER } from "./workspaceAgentRoleIds";
import { hasOwn } from "../../../lib/hasOwn";

/** 与 `handleInstanceResource` / `handleAgentSkillBinding` 同形：返回 null = 本模块不接这条路径。 */
export interface MockAgentDispatchResult {
    status: number;
    body: unknown;
}

const ROLE_CATALOG = [
    {
        id: ROLE_VIEWER,
        name: "WS_VIEWER",
        displayName: "工作区只读",
        description: "只读访问工作区文件与运行结果。",
        system: true,
        atoms: [
            {
                name: "file_read",
                scopeClass: "workspace",
                capability: false,
                resource: "workspace",
                displayName: "读取文件",
            },
        ],
        bindingCount: 1,
    },
    {
        id: ROLE_EDITOR,
        name: "WS_EDITOR",
        displayName: "工作区读写",
        description: "读写工作区文件并执行工具。",
        system: true,
        atoms: [
            {
                name: "file_read",
                scopeClass: "workspace",
                capability: false,
                resource: "workspace",
                displayName: "读取文件",
            },
            {
                name: "file_write",
                scopeClass: "workspace",
                capability: false,
                resource: "workspace",
                displayName: "写入文件",
            },
            {
                name: "tool_execute",
                scopeClass: "workspace",
                capability: false,
                resource: "workspace",
                displayName: "执行工具",
            },
        ],
        bindingCount: 2,
    },
];

function problem(status: number, code: string, detail: string): MockAgentDispatchResult {
    return {
        status,
        body: { type: "about:blank", title: code, status, code, detail, requestId: "mock-request" },
    };
}

/**
 * 工作区智能体面的 dispatch。路径与判定逐条照 CP：
 * - `WorkspaceAgentController`：list / PUT cap（空体=baseline）/ DELETE unbind / memories 子资源；
 * - `AgentPrincipalController`：create / disable / PATCH contextPolicy（整对象替换）；
 * - 授权预设绑定：`/agent-principals/{pid}/presets`（信封 `{bindings:[…]}`）+ `/presets` 目录（裸数组）。
 * 未知 suffix 一律回 null ⇒ 上层 404 `MOCK_ENDPOINT_MISSING`，**不做通配 200 掩盖缺口**。
 * 诚实边界：mock 不复刻 CP 的主体名文法（UI 侧 `principalNameError` 已守）与角色 cap 上限求值。
 */
export async function handleWorkspaceAgentResource(request: {
    method: string;
    path: string;
    url: URL;
    readJsonBody: () => Promise<Record<string, unknown>>;
}): Promise<MockAgentDispatchResult | null> {
    const { method, path, url, readJsonBody } = request;
    const listMatch = path.match(/^\/workspaces\/([^/]+)\/agents$/);
    if (listMatch && method === "GET") {
        return { status: 200, body: { agents: workspaceAgentsOfWorkspace(listMatch[1]) } };
    }
    // `PUT|DELETE /workspaces/{ws}/agents/{pid}/default`。两侧都回 204（CP 的写面
    // 不带实体），读回仍走列表面 —— 与 `GET /agents` 的 `isDefault` 构成唯一事实源。
    const defaultMatch = path.match(/^\/workspaces\/([^/]+)\/agents\/([^/]+)\/default$/);
    if (defaultMatch) {
        const [, workspaceId, principalId] = defaultMatch;
        if (method === "PUT") {
            return setWorkspaceAgentDefault(workspaceId, principalId)
                ? { status: 204, body: null }
                : problem(404, "WORKSPACE_AGENT_NOT_FOUND", "Workspace Agent binding not found");
        }
        if (method === "DELETE") {
            return clearWorkspaceAgentDefault(workspaceId, principalId)
                ? { status: 204, body: null }
                : problem(404, "WORKSPACE_AGENT_NOT_FOUND", "Workspace Agent binding not found");
        }
    }
    const itemMatch = path.match(/^\/workspaces\/([^/]+)\/agents\/([^/]+)$/);
    if (itemMatch) {
        const [, workspaceId, principalId] = itemMatch;
        if (method === "PUT") {
            const body = await readJsonBody();
            const keys = Object.keys(body);
            const hasPermissions = hasOwn(body, "permissions");
            // CP:248-251：只接受空体或**只含** permissions 数组；其余一律 400 INVALID_REQUEST。
            if (keys.length > 1 || (hasPermissions && !Array.isArray(body.permissions))) {
                return problem(
                    400,
                    "INVALID_REQUEST",
                    "Body must be empty or contain only a permissions array",
                );
            }
            const result = setWorkspaceAgentCap(
                workspaceId,
                principalId,
                hasPermissions ? (body.permissions as MockAgentAtom[]) : undefined,
            );
            return result
                ? { status: 200, body: result }
                : problem(404, "WORKSPACE_AGENT_NOT_FOUND", "Workspace Agent binding not found");
        }
        if (method === "DELETE") {
            const before = fixtureState.agents.length;
            fixtureState.agents = fixtureState.agents.filter(
                (row) =>
                    !(row.principalId === principalId && workspaceId === MOCK_AGENT_WORKSPACE_ID),
            );
            return fixtureState.agents.length === before
                ? problem(404, "WORKSPACE_AGENT_NOT_FOUND", "Workspace Agent binding not found")
                : { status: 204, body: null };
        }
    }
    // live 生效权限读面。**显式接线** —— 未知 suffix 仍回 null ⇒ 404
    // MOCK_ENDPOINT_MISSING，不用通配 200 掩盖缺口。非 GET 落到同样的 null 分支
    // （与 memories 子资源同口径；mock 不复刻 Spring 的 405 形状）。
    const effectiveCapMatch = path.match(/^\/workspaces\/([^/]+)\/agents\/([^/]+)\/effective-cap$/);
    if (effectiveCapMatch && method === "GET") {
        const [, workspaceId, principalId] = effectiveCapMatch;
        const view = effectiveCapOfAgent(workspaceId, principalId);
        return view
            ? { status: 200, body: view }
            : problem(404, "WORKSPACE_AGENT_NOT_FOUND", "Workspace Agent binding not found");
    }
    const memoryMatch = path.match(
        /^\/workspaces\/([^/]+)\/agents\/([^/]+)\/memories(?:\/([^/]+))?$/,
    );
    if (memoryMatch) {
        const principalId = memoryMatch[2];
        const memoryId = memoryMatch[3];
        if (!memoryId && method === "GET") {
            const status = url.searchParams.get("status");
            const filter = status === "retired" || status === "all" ? status : "active";
            return { status: 200, body: { memories: agentMemoriesOf(principalId, filter) } };
        }
        if (!memoryId && method === "POST") {
            const body = await readJsonBody();
            const content = typeof body.content === "string" ? body.content.trim() : "";
            if (!content) return problem(400, "INVALID_REQUEST", "content is required");
            const row: MockAgentMemoryRow = {
                id: `m-new-${fixtureState.memories.length + 1}`,
                principalId,
                content,
                pinned: body.pinned === true,
                updatedAt: new Date().toISOString(),
                origin: "manual",
                retired: false,
            };
            fixtureState.memories.push(row);
            return { status: 201, body: { ...row } };
        }
        if (memoryId && method === "PATCH") {
            const row = fixtureState.memories.find((item) => item.id === memoryId);
            if (!row) return problem(404, "MEMORY_NOT_FOUND", "Memory not found");
            const body = await readJsonBody();
            if (typeof body.content === "string") row.content = body.content;
            if (typeof body.pinned === "boolean") row.pinned = body.pinned;
            row.updatedAt = new Date().toISOString();
            return { status: 200, body: { ...row } };
        }
        if (memoryId && method === "DELETE") {
            const row = fixtureState.memories.find((item) => item.id === memoryId);
            if (!row) return problem(404, "MEMORY_NOT_FOUND", "Memory not found");
            row.retired = true; // 归档软删，不是物理删除
            return { status: 204, body: null };
        }
    }
    const rolesMatch = path.match(/^\/agent-principals\/([^/]+)\/presets(?:\/([^/]+))?$/);
    if (rolesMatch) {
        const [, principalId, bindingId] = rolesMatch;
        if (!bindingId && method === "GET") {
            return { status: 200, body: { bindings: agentRoleBindingsOf(principalId) } };
        }
        if (!bindingId && method === "POST") {
            const body = await readJsonBody();
            const roleId = typeof body.roleId === "string" ? body.roleId : "";
            const role = ROLE_CATALOG.find((item) => item.id === roleId);
            if (!role) return problem(404, "ROLE_NOT_FOUND", "Role not found");
            const row: MockAgentRoleBindingRow = {
                bindingId: `b-new-${fixtureState.roleBindings.length + 1}`,
                principalId,
                roleId: role.id,
                roleName: role.name,
                roleDisplayName: role.displayName,
                scopeType: "workspace",
                scopeId: url.searchParams.get("workspaceId"),
                scopeName: "Mock 主工作区",
                isSystem: role.system,
                grantedBy: "u1f0c4d2-7b3e-4c55-8f10-5d2c9b000001",
                atomSummary: role.atoms.slice(0, 3).map((atom) => atom.name),
                atomCount: role.atoms.length,
                atomsTruncated: role.atoms.length > 3,
            };
            fixtureState.roleBindings.push(row);
            return { status: 201, body: { ...row } };
        }
        if (bindingId && method === "DELETE") {
            const row = fixtureState.roleBindings.find((item) => item.bindingId === bindingId);
            if (!row) return problem(404, "ROLE_BINDING_NOT_FOUND", "Role binding not found");
            // 种子绑定不可解（CP 409 兜底，UI 据 isSystem 不渲染解绑按钮）。
            if (row.isSystem) {
                return problem(
                    409,
                    "ROLE_BINDING_IMMUTABLE",
                    "Seed role binding cannot be removed",
                );
            }
            fixtureState.roleBindings = fixtureState.roleBindings.filter(
                (item) => item.bindingId !== bindingId,
            );
            return { status: 204, body: null };
        }
    }
    if (path === "/presets" && method === "GET") {
        return { status: 200, body: ROLE_CATALOG.map((role) => structuredClone(role)) };
    }
    if (path === "/agent-principals" && method === "POST") {
        const body = await readJsonBody();
        const name = typeof body.name === "string" ? body.name.trim() : "";
        if (!name) return problem(400, "INVALID_REQUEST", "name is required");
        const principalId = `a-new-${fixtureState.agents.length + 1}`;
        fixtureState.agents.push(
            agent(principalId, name, {
                capSource: "explicit",
                permissionsSnapshot: [],
                overrides: {
                    bound: false,
                    roleIds: [],
                    templateId: typeof body.templateId === "string" ? body.templateId : null,
                },
            }),
        );
        return {
            status: 201,
            body: {
                principalId,
                templateId: null,
                templateName: null,
                createdAt: new Date().toISOString(),
                origin: "USER",
                defaultModelProvider: null,
                defaultModelName: null,
                allowedModels: null,
                hooks: null,
                contextPolicy: null,
                systemPrompt: null,
                presetIds: [],
            },
        };
    }
    const principalMatch = path.match(/^\/agent-principals\/([^/]+)(\/disable)?$/);
    if (principalMatch) {
        const [, principalId, disableSuffix] = principalMatch;
        const row = fixtureState.agents.find((item) => item.principalId === principalId);
        if (disableSuffix && method === "POST") {
            if (!row) return problem(404, "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found");
            row.disabled = true;
            return { status: 204, body: null };
        }
        if (!disableSuffix && method === "PATCH") {
            if (!row) return problem(404, "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found");
            const body = await readJsonBody();
            // contextPolicy 是**整对象替换**（UI 侧必须先合并现值再发）。
            if (body.contextPolicy && typeof body.contextPolicy === "object") {
                row.contextPolicy = body.contextPolicy as MockWorkspaceAgentRow["contextPolicy"];
            }
            return { status: 204, body: null };
        }
    }
    return null;
}
