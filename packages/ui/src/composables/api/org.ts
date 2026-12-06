/* task-1032：自 composables/api.ts 拆出的 org 段（逐字节搬运）。 */
import { request, apiGet } from "./_core";
import type { ApiUserCapabilities } from "./_types";

export interface ApiOrgUnitNode {
    id: string;
    name: string;
    parentId: string | null;
    depth: number;
    hasChildren: boolean;
    /**
     * task-1909: `root` / `central` / `team`, from `org_units.kind`.
     *
     * Optional because the field is newer than the wire contract (task-2009 owns the OpenAPI
     * update): a response that predates it, or a fixture that does not model kinds, simply omits
     * it. Absence is never treated as a fourth value — the tree renders the plain label for an
     * unknown kind, exactly as it did before the column existed.
     */
    kind?: "root" | "central" | "team" | null;
}
export interface ApiOrgUnitMember {
    memberKind: "human" | "agent_principal";
    memberId: string;
    orgUnitId: string;
    displayName: string | null;
    /** Agent provenance; null for a human member. */
    origin?: "USER" | "SYSTEM_PRESET" | null;
}
export interface ApiOrgUnitMemberCandidate {
    memberKind: "human" | "agent_principal";
    memberId: string;
    displayName: string;
    /** Agent provenance; null for a human candidate. */
    origin?: "USER" | "SYSTEM_PRESET" | null;
}
export interface ApiOrgUnitCreated {
    id: string;
    path: string;
}
export interface ApiOrgUnitMemberMoveResult {
    memberId: string;
    fromOrgUnitId: string | null;
    toOrgUnitId: string;
    affectedWorkspaceIds: string[];
    auditEvent: string;
}
export interface ApiOrgUnitRoleBindingList {
    /**
     * UI projection of wire `presetIds` (task-843): the HTTP contract speaks grant presets, the
     * component-facing name stays `roleIds` so the org-members panel keeps one vocabulary.
     */
    roleIds: string[];
}
export interface ApiAdminUser {
    id: string;
    email: string;
    username?: string;
    name?: string;
    capabilities?: ApiUserCapabilities;
    status?: string;
}
export interface ApiUserCreated {
    user: ApiAdminUser;
    /** 服务端只在调用方没给密码时下发一次；页面必须当场展示，不落库、不回显第二次。 */
    temporaryPassword?: string;
}
/** task-52 读面的形状（与 `GET /me/permissions` 同源，同 `resolveCapFor` 求值）。 */
export interface ApiPermissionAtomSource {
    source: string;
    roleName?: string | null;
    grantId?: string | null;
}
export interface ApiPermissionAtom {
    actionClass: string;
    resource: string;
    sources: ApiPermissionAtomSource[];
}
export interface ApiMemberEffectivePermissions {
    userId: string;
    instanceCapabilities: string[];
    instancePermissions: ApiPermissionAtom[];
    workspaces: Array<{
        workspaceId: string;
        workspaceRole: string | null;
        workspaceAdmin: boolean;
        permissions: ApiPermissionAtom[];
    }>;
}

export const orgApi = {
    async listAdminUsers(query: string): Promise<ApiAdminUser[]> {
        const params = new URLSearchParams({ size: "50" });
        if (query.trim()) params.set("q", query.trim());
        const body = await request<{ items?: ApiAdminUser[] }>(`/users?${params.toString()}`);
        return Array.isArray(body?.items) ? body.items : [];
    },
    /**
     * task-1400 M5：创建人类成员。契约 `POST /api/v1/users` 只有 `email` 必填；不给密码时
     * 服务端生成强密码并**只返回一次** `temporaryPassword`（不发邮件、不落日志）。
     */
    createUser(input: {
        email: string;
        username?: string;
        name?: string;
    }): Promise<ApiUserCreated> {
        const body: Record<string, string> = { email: input.email };
        if (input.username) body.username = input.username;
        if (input.name) body.name = input.name;
        return request<ApiUserCreated>("/users", { method: "POST", body: JSON.stringify(body) });
    },
    /**
     * task-52 / task-1406 D1：**他人**的有效权限读面。此前 UI 零调用点，界面因此写着
     * 「他人权限不在本页展示」—— 那是把成员列表端点的限制误读成系统级限制。
     *
     * <p>拒绝形态是 **404 `MEMBER_NOT_FOUND`**（故意与"不存在"同形，D-1437）：调用方必须
     * 显示「无权读取」，不得显示「该成员没有权限」。</p>
     */
    getMemberEffectivePermissions(
        workspaceId: string,
        userId: string,
    ): Promise<ApiMemberEffectivePermissions> {
        return request<ApiMemberEffectivePermissions>(
            `/workspaces/${encodeURIComponent(workspaceId)}/members/${encodeURIComponent(userId)}/effective-permissions`,
        );
    },
    async listOrgUnits(params: { parentId?: string; q?: string } = {}): Promise<ApiOrgUnitNode[]> {
        const search = new URLSearchParams();
        if (params.parentId) search.set("parentId", params.parentId);
        if (params.q) search.set("q", params.q);
        const suffix = search.size > 0 ? `?${search.toString()}` : "";
        const data = await apiGet<{ nodes: ApiOrgUnitNode[] }>(`/org-units${suffix}`);
        return data.nodes;
    },
    async listOrgUnitMembers(
        unitId: string,
        opts: { includeDescendants?: boolean } = {},
    ): Promise<ApiOrgUnitMember[]> {
        const suffix = opts.includeDescendants ? "?includeDescendants=true" : "";
        const data = await apiGet<{ members: ApiOrgUnitMember[] }>(
            `/org-units/${encodeURIComponent(unitId)}/members${suffix}`,
        );
        return data.members;
    },
    async listOrgUnitMemberCandidates(
        unitId: string,
        opts: { memberKind: ApiOrgUnitMember["memberKind"]; q?: string },
    ): Promise<ApiOrgUnitMemberCandidate[]> {
        const search = new URLSearchParams({ memberKind: opts.memberKind });
        if (opts.q && opts.q.trim()) search.set("q", opts.q.trim());
        const data = await apiGet<{ candidates: ApiOrgUnitMemberCandidate[] }>(
            `/org-units/${encodeURIComponent(unitId)}/member-candidates?${search.toString()}`,
        );
        return data.candidates;
    },
    createOrgUnit(input: { name: string; parentId: string | null }): Promise<ApiOrgUnitCreated> {
        return request<ApiOrgUnitCreated>("/org-units", {
            method: "POST",
            body: JSON.stringify(input),
        });
    },
    renameOrgUnit(unitId: string, name: string): Promise<ApiOrgUnitNode> {
        return request<ApiOrgUnitNode>(`/org-units/${encodeURIComponent(unitId)}`, {
            method: "PATCH",
            body: JSON.stringify({ name }),
        });
    },
    moveOrgUnit(unitId: string, parentId: string | null): Promise<ApiOrgUnitNode> {
        return request<ApiOrgUnitNode>(`/org-units/${encodeURIComponent(unitId)}/parent`, {
            method: "PUT",
            body: JSON.stringify({ parentId }),
        });
    },
    placeOrgUnitMember(
        unitId: string,
        memberId: string,
        spec: {
            memberKind: ApiOrgUnitMember["memberKind"];
            confirmAffected?: boolean;
        },
    ): Promise<ApiOrgUnitMemberMoveResult> {
        const { memberKind, confirmAffected } = spec;
        return request<ApiOrgUnitMemberMoveResult>(
            `/org-units/${encodeURIComponent(unitId)}/members/${encodeURIComponent(memberId)}?memberKind=${encodeURIComponent(memberKind)}`,
            {
                method: "PUT",
                body: JSON.stringify({ confirmAffected: confirmAffected === true }),
            },
        );
    },
    removeOrgUnitMember(
        unitId: string,
        memberId: string,
        memberKind: ApiOrgUnitMember["memberKind"],
    ): Promise<void> {
        return request<void>(
            `/org-units/${encodeURIComponent(unitId)}/members/${encodeURIComponent(memberId)}?memberKind=${encodeURIComponent(memberKind)}`,
            { method: "DELETE" },
        );
    },
    async replaceOrgUnitRoleBindings(
        unitId: string,
        roleIds: string[],
    ): Promise<ApiOrgUnitRoleBindingList> {
        const wire = await request<{ presetIds?: string[] }>(
            `/org-units/${encodeURIComponent(unitId)}/preset-bindings`,
            { method: "PUT", body: JSON.stringify({ presetIds: roleIds }) },
        );
        return { roleIds: Array.isArray(wire?.presetIds) ? wire.presetIds : [] };
    },
};
