/* task-1032：自 composables/api.ts 拆出的 agentPrincipal 段（逐字节搬运）。 */
import { logger } from "../../lib/logger";
import { request } from "./_core";
import { asRecord } from "./_normalize";
import type { AgentModelRef } from "./_types";

export interface WorkspaceAgentMemory {
    id: string;
    pinned: boolean;
    /** ISO-8601 instant（CP 写入时的时间戳，UI 只负责本地化显示）。 */
    updatedAt: string;
    /** 已归一化的存储文本；UI 只做展示截断/滚动，不改写内容。 */
    content: string;
    /**
     * 来源：`manual`（用户手动维护）/ `run`（运行过程产生）。
     * CP 尚未透出时缺省；未知取值同样不渲染（fail-closed，不猜）。
     */
    origin?: WorkspaceAgentMemoryOrigin;
}
export type WorkspaceAgentMemoryOrigin = "manual" | "run";
export type AgentPrincipalOrigin = "USER" | "SYSTEM_PRESET";
export interface AgentPrincipalOption {
    principalId: string;
    name: string;
}
export interface WorkspaceAgentMemoryInput {
    content: string;
    pinned: boolean;
}
export type WorkspaceAgentMemoryStatus = "active" | "retired" | "all";
export interface AgentPrincipalCreateInput {
    name: string;
    templateId?: string;
    defaultModelProvider?: string;
    defaultModelName?: string;
    /** `undefined` = 不限制；空数组也按"不限制"处理，避免误锁死。 */
    allowedModels?: AgentModelRef[];
}
export interface AgentPrincipalCreateResponse {
    principalId: string;
    templateId: string | null;
    templateName: string | null;
    createdAt: string;
    origin: AgentPrincipalOrigin;
    defaultModelProvider?: string | null;
    defaultModelName?: string | null;
    allowedModels?: AgentModelRef[] | null;
}
export interface AgentPrincipalSummary {
    principalId: string;
    name: string;
    templateId: string | null;
    templateName: string | null;
    createdAt: string;
    disabled: boolean;
    /** 组织成员来源：普通成员或内建系统预置。与权限归属无关。 */
    origin: AgentPrincipalOrigin;
    defaultModelProvider?: string | null;
    defaultModelName?: string | null;
    /**
     * task-191：契约 `AgentPrincipalView` 本就携带（列表投影 required），旧解析器损耗丢弃。
     * `null` = 不限制可用模型集。
     */
    allowedModels?: AgentModelRef[] | null;
    /** 同上：V96 hook 订阅文档；`null` = 无订阅。 */
    hooks?: Record<string, unknown> | null;
    /** 同上：D29-21 记忆策略文档；`null` = 无策略（记忆关）。 */
    contextPolicy?: Record<string, unknown> | null;
    /** 同上：V100 委派预算 {maxCount,maxDepth}；`null` = 代码默认（8/3）。 */
    delegationPolicy?: Record<string, unknown> | null;
    /** task-1889: target-side spawn consent; absent only when the list projection drops it. */
    acceptsDelegation?: boolean;
    /** 当前人设文本；`null` = 未设置。 */
    systemPrompt?: string | null;
}
export function parseAgentPrincipalSummaryRow(
    row: Record<string, unknown>,
): AgentPrincipalSummary | null {
    const principalId = typeof row.principalId === "string" ? row.principalId : "";
    const name = typeof row.name === "string" ? row.name : "";
    const origin = row.origin === "USER" || row.origin === "SYSTEM_PRESET" ? row.origin : null;
    if (!principalId || !name || origin === null) return null;
    return {
        principalId,
        name,
        templateId: typeof row.templateId === "string" ? row.templateId : null,
        templateName: typeof row.templateName === "string" ? row.templateName : null,
        createdAt: typeof row.createdAt === "string" ? row.createdAt : "",
        disabled: typeof row.disabledAt === "string" && row.disabledAt.length > 0,
        defaultModelProvider:
            typeof row.defaultModelProvider === "string" ? row.defaultModelProvider : null,
        defaultModelName: typeof row.defaultModelName === "string" ? row.defaultModelName : null,
        // task-191：列表视图本就携带的文档字段（fail-closed 解析：非对象/畸形一律 null，
        // 与 getWorkspaceAgents 的 hooks 口径一致，不让单行畸形污染整列）。
        allowedModels: parseAgentModelRefs(row.allowedModels),
        hooks: isPlainRecord(row.hooks) ? row.hooks : null,
        contextPolicy: isPlainRecord(row.contextPolicy) ? row.contextPolicy : null,
        delegationPolicy: isPlainRecord(row.delegationPolicy) ? row.delegationPolicy : null,
        acceptsDelegation:
            typeof row.acceptsDelegation === "boolean" ? row.acceptsDelegation : undefined,
        systemPrompt: typeof row.systemPrompt === "string" ? row.systemPrompt : null,
        origin,
    };
}
export interface AgentPrincipalUpdateBody {
    hooks?: Record<string, unknown> | null;
    contextPolicy?: Record<string, unknown> | null;
    delegationPolicy?: Record<string, unknown> | null;
    acceptsDelegation?: boolean;
    defaultModelProvider?: string | null;
    defaultModelName?: string | null;
    allowedModels?: AgentModelRef[] | null;
    /** task-974 / R35: the persona; absent keeps it, null clears it. */
    systemPrompt?: string | null;
}
export interface AgentPrincipalUpdateView {
    principalId: string;
    defaultModelProvider: string | null;
    defaultModelName: string | null;
    allowedModels: AgentModelRef[] | null;
    hooks: Record<string, unknown> | null;
    contextPolicy: Record<string, unknown> | null;
    delegationPolicy: Record<string, unknown> | null;
    acceptsDelegation: boolean;
    systemPrompt: string | null;
}
export function parseAgentModelRefs(raw: unknown): AgentModelRef[] | null {
    if (!Array.isArray(raw)) return null;
    const refs: AgentModelRef[] = [];
    for (const entry of raw) {
        if (!isPlainRecord(entry)) return null;
        const provider = entry.provider;
        const model = entry.model;
        if (typeof provider !== "string" || typeof model !== "string") return null;
        refs.push({ provider, model });
    }
    return refs;
}
export function isPlainRecord(raw: unknown): raw is Record<string, unknown> {
    return typeof raw === "object" && raw !== null && !Array.isArray(raw);
}
export interface AgentTemplateSummary {
    id: string;
    name: string;
    description?: string;
    systemPrompt: string;
    toolMode: "none" | "workspace";
    provider?: string;
    model?: string;
    /** task-901：CP 模板下发只写 `presetId`（`roleId` 是已退役键），UI 不得再读旧键。 */
    presetId?: string;
    /**
     * task-1915: the list face is the same wire for every layer; these fields are optional because
     * the older `agent-config` JSON documents never carried them. A system guard template is
     * `category === "system"` and must not appear in an ordinary picker.
     */
    category?: string;
    templateKind?: string;
    version?: number;
    status?: string;
}
export interface AgentTemplateLayerResponse {
    layer: "instance" | "user" | "workspace-default" | "workspace";
    workspaceId: string | null;
    templates: AgentTemplateSummary[];
}
/** task-1915: the template detail/history/reference read faces already live in CP. */
export interface AgentTemplateVersionSummary {
    id: string;
    name: string;
    version: number;
    status: string;
    updatedAt?: string;
}
export interface AgentTemplateReferences {
    templateId: string;
    count: number;
    principalIds: string[];
}
export function normalizeWorkspaceAgentMemory(value: unknown): WorkspaceAgentMemory | null {
    const record = asRecord(value);
    if (
        !record ||
        typeof record.id !== "string" ||
        record.id === "" ||
        typeof record.pinned !== "boolean" ||
        typeof record.updatedAt !== "string" ||
        record.updatedAt === "" ||
        typeof record.content !== "string"
    ) {
        logger.warn("[agents] memory row malformed; skipped");
        return null;
    }
    const origin =
        record.origin === "manual" || record.origin === "run" ? record.origin : undefined;
    return {
        id: record.id,
        pinned: record.pinned,
        updatedAt: record.updatedAt,
        content: record.content,
        ...(origin ? { origin } : {}),
    };
}

export const agentPrincipalApi = {
    async listAgentPrincipals(): Promise<AgentPrincipalOption[]> {
        const raw = await request<{ principals?: Array<Record<string, unknown>> }>(
            "/agent-principals",
        );
        if (!Array.isArray(raw.principals)) {
            logger.warn("[bindings] agent principal envelope malformed; treated as empty");
            return [];
        }
        return raw.principals.flatMap((row) => {
            const principalId = typeof row.principalId === "string" ? row.principalId : "";
            const name = typeof row.name === "string" ? row.name : "";
            if (!principalId || !name) return [];
            return [{ principalId, name }];
        });
    },
    async listMyAgentPrincipals(): Promise<AgentPrincipalSummary[]> {
        const raw = await request<{ principals?: Array<Record<string, unknown>> }>(
            "/agent-principals",
        );
        if (!Array.isArray(raw.principals)) {
            logger.warn("[agent-principals] agent principal envelope malformed; treated as empty");
            return [];
        }
        // task-195：行解析与单条读面共用 parseAgentPrincipalSummaryRow —— 两处各写一份，
        // 迟早会有一边漏字段而没人发现。
        return raw.principals.flatMap((row) => {
            const parsed = parseAgentPrincipalSummaryRow(row);
            return parsed ? [parsed] : [];
        });
    },
    async getAgentPrincipal(principalId: string): Promise<AgentPrincipalSummary> {
        const row = await request<Record<string, unknown>>(
            `/agent-principals/${encodeURIComponent(principalId)}`,
        );
        const parsed = parseAgentPrincipalSummaryRow(row);
        if (parsed === null) {
            throw new Error(
                "[agent-principals] single read returned a row without principalId/name/origin",
            );
        }
        return parsed;
    },
    /** task-1864: subject-scoped list; `workspaceId` is the authorization query, not a partition. */
    async getWorkspaceAgentMemories(
        principalId: string,
        workspaceId: string,
        status?: WorkspaceAgentMemoryStatus,
    ): Promise<WorkspaceAgentMemory[]> {
        const query = `?workspaceId=${encodeURIComponent(workspaceId)}${
            status ? `&status=${encodeURIComponent(status)}` : ""
        }`;
        const raw = await request<{ memories?: Array<Record<string, unknown>> }>(
            `/agent-principals/${encodeURIComponent(principalId)}/memories${query}`,
        );
        if (!Array.isArray(raw?.memories)) {
            logger.warn("[agents] memory envelope malformed; treated as empty");
            return [];
        }
        return raw.memories
            .map(normalizeWorkspaceAgentMemory)
            .filter((row): row is WorkspaceAgentMemory => row !== null);
    },
    /**
     * task-1918: the current subject's own `user` + `agent_user` memories. The path principal is a
     * shape/route carrier only — CP derives the target user from the authenticated subject, and
     * `agent`-private rows are never included.
     */
    exportMyAgentMemories(principalId: string): Promise<unknown> {
        return request<unknown>(
            `/agent-principals/${encodeURIComponent(principalId)}/memories/export`,
        );
    },
    /** task-1918: soft-delete one own memory; Agent-private ids answer the same 404. */
    async deleteMyAgentMemory(principalId: string, memoryId: string): Promise<void> {
        await request<void>(
            `/agent-principals/${encodeURIComponent(principalId)}/memories/own/${encodeURIComponent(memoryId)}`,
            { method: "DELETE" },
        );
    },
    async createAgentMemory(
        principalId: string,
        workspaceId: string,
        input: WorkspaceAgentMemoryInput,
    ): Promise<void> {
        await request<void>(
            `/agent-principals/${encodeURIComponent(principalId)}/memories?workspaceId=${encodeURIComponent(workspaceId)}`,
            {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(input),
            },
        );
    },
    async updateAgentMemory(
        principalId: string,
        workspaceId: string,
        target: { memoryId: string; input: WorkspaceAgentMemoryInput },
    ): Promise<void> {
        const { memoryId, input } = target;
        await request<void>(
            `/agent-principals/${encodeURIComponent(principalId)}/memories/${encodeURIComponent(memoryId)}?workspaceId=${encodeURIComponent(workspaceId)}`,
            {
                method: "PATCH",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(input),
            },
        );
    },
    async deleteAgentMemory(
        principalId: string,
        workspaceId: string,
        memoryId: string,
    ): Promise<void> {
        await request<void>(
            `/agent-principals/${encodeURIComponent(principalId)}/memories/${encodeURIComponent(memoryId)}?workspaceId=${encodeURIComponent(workspaceId)}`,
            { method: "DELETE" },
        );
    },
    async updateAgentPrincipal(
        principalId: string,
        body: AgentPrincipalUpdateBody,
    ): Promise<AgentPrincipalUpdateView> {
        const payload: Record<string, unknown> = {};
        if (body.systemPrompt !== undefined) payload.systemPrompt = body.systemPrompt;
        if (body.hooks !== undefined) payload.hooks = body.hooks;
        if (body.contextPolicy !== undefined) payload.contextPolicy = body.contextPolicy;
        if (body.delegationPolicy !== undefined) payload.delegationPolicy = body.delegationPolicy;
        if (body.acceptsDelegation !== undefined) {
            payload.acceptsDelegation = body.acceptsDelegation;
        }
        if (body.defaultModelProvider !== undefined) {
            payload.defaultModelProvider = body.defaultModelProvider;
        }
        if (body.defaultModelName !== undefined) payload.defaultModelName = body.defaultModelName;
        if (body.allowedModels !== undefined) payload.allowedModels = body.allowedModels;
        return request<AgentPrincipalUpdateView>(
            `/agent-principals/${encodeURIComponent(principalId)}`,
            {
                method: "PATCH",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(payload),
            },
        );
    },
    async updateAgentPrincipalContextPolicy(
        principalId: string,
        contextPolicy: Record<string, unknown> | null,
    ): Promise<void> {
        await request<void>(`/agent-principals/${encodeURIComponent(principalId)}`, {
            method: "PATCH",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ contextPolicy }),
        });
    },
    getAgentTemplates(
        layer: AgentTemplateLayerResponse["layer"],
        workspaceId?: string,
    ): Promise<AgentTemplateLayerResponse> {
        const query = new URLSearchParams({ layer });
        if (layer === "workspace" && workspaceId) query.set("workspaceId", workspaceId);
        return request<AgentTemplateLayerResponse>(`/agent-templates?${query.toString()}`);
    },
    getAgentTemplate(templateId: string): Promise<AgentTemplateSummary> {
        return request<AgentTemplateSummary>(
            `/agent-templates/${encodeURIComponent(templateId)}`,
        );
    },
    getAgentTemplateVersions(templateId: string): Promise<AgentTemplateVersionSummary[]> {
        return request<AgentTemplateVersionSummary[]>(
            `/agent-templates/${encodeURIComponent(templateId)}/versions`,
        );
    },
    getAgentTemplateReferences(templateId: string): Promise<AgentTemplateReferences> {
        return request<AgentTemplateReferences>(
            `/agent-templates/${encodeURIComponent(templateId)}/references`,
        );
    },
    createAgentPrincipal(input: AgentPrincipalCreateInput): Promise<AgentPrincipalCreateResponse> {
        const body: Record<string, unknown> = { name: input.name };
        if (input.templateId) body.templateId = input.templateId;
        if (input.defaultModelProvider) body.defaultModelProvider = input.defaultModelProvider;
        if (input.defaultModelName) body.defaultModelName = input.defaultModelName;
        if (input.allowedModels && input.allowedModels.length > 0) {
            body.allowedModels = input.allowedModels;
        }
        return request<AgentPrincipalCreateResponse>("/agent-principals", {
            method: "POST",
            body: JSON.stringify(body),
        });
    },
    /**
     * task-1915: the clone/save-as-template endpoints exist in CP (`AgentCloneController`) but had
     * no UI consumer. The paths and bodies are copied from the controller, not invented here.
     */
    cloneAgentPrincipal(
        principalId: string,
        input: { mode: "runtime" | "template"; name: string; presetIds?: string[] },
    ): Promise<AgentPrincipalCreateResponse> {
        return request<AgentPrincipalCreateResponse>(
            `/agent-principals/${encodeURIComponent(principalId)}/clone`,
            {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(input),
            },
        );
    },
    saveAgentPrincipalAsTemplate(
        principalId: string,
        input: { name?: string; description?: string; scope?: string; scopeId?: string },
    ): Promise<AgentTemplateSummary> {
        return request<AgentTemplateSummary>(
            `/agent-principals/${encodeURIComponent(principalId)}/save-as-template`,
            {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(input),
            },
        );
    },
    disableAgentPrincipal(principalId: string): Promise<void> {
        return request<void>(`/agent-principals/${encodeURIComponent(principalId)}/disable`, {
            method: "POST",
        });
    },
};
