/* Org API re-exported by composables/api.ts. */
import { request, apiGet } from "./_core";
import type { ApiUserCapabilities } from "./_types";

export interface ApiOrgUnitNode {
    id: string;
    name: string;
    parentId: string | null;
    depth: number;
    hasChildren: boolean;
    /**
     * `root` / `central` / `team`, from `org_units.kind`.
     *
     * Optional because the field can be absent: a response that predates it, or a fixture
     * that does not model kinds, simply omits it. Absence is never treated as a fourth value:
     * the tree renders the plain label for an unknown kind, so the label stays stable
     * whichever wire shape arrives.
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
     * UI projection of wire `presetIds`: the HTTP contract speaks grant presets, the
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
/** 读面的形状（与 `GET /me/permissions` 同源，同 `resolveCapFor` 求值）。 */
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
     * 创建人类成员。契约 `POST /api/v1/users` 只有 `email` 必填；不给密码时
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
     * **他人**的有效权限读面。
     * 成员列表端点的限制不是系统级限制：本读面单独回答他人权限。
     *
     * <p>拒绝形态是 **404 `MEMBER_NOT_FOUND`**（故意与"不存在"同形）：调用方必须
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
        const data = await apiGet<{ nodes?: ApiOrgUnitNode[] }>(`/org-units${suffix}`);
        // 缺 `nodes`（旧 CP / 兜底桩 / 部分错误页）不能把 `undefined` 交给调用方：
        // Vue Query 会报 `Query data cannot be undefined` 并把它当异常，页面白屏且进三通道门。
        // 组织单元读面「没有单元」与「没取到」在 UI 上同形（都是空列表），所以按空数组降级。
        return Array.isArray(data.nodes) ? data.nodes : [];
    },
    async listOrgUnitMembers(
        unitId: string,
        opts: { includeDescendants?: boolean } = {},
    ): Promise<ApiOrgUnitMember[]> {
        const suffix = opts.includeDescendants ? "?includeDescendants=true" : "";
        const data = await apiGet<{ members?: ApiOrgUnitMember[] }>(
            `/org-units/${encodeURIComponent(unitId)}/members${suffix}`,
        );
        // 同上：缺字段按空列表降级，避免 `undefined` 冒泡成 Vue Query 异常。
        return Array.isArray(data.members) ? data.members : [];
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
