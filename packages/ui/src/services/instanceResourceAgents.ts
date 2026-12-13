/**
 * 实例代理（instance agents）的读 / 建 / 改 / 删与模型白名单归一。
 *
 * 从 `instanceResources.ts` 整段外移，引用共享底座。
 */
import { request } from "../composables/api";
import { BASE, asRecord, nullableStr, str, withId, wireStateOf } from "./instanceResourceShared";
import type { FieldStates } from "./instanceResourceShared";
/* ------------------------------------------------------------------ */
/* agents（平台智能体）                                                 */
/* ------------------------------------------------------------------ */

/**
 * 平台智能体：**默认全局可见、无需逐工作区绑定、仅 instance admin 可建**；
 * 不做 fork、不收录 `workspace_agents`。列表 = 工作区自有 + 平台预置两段拼接，
 * 本模块只负责**平台段**。
 */
export type InstanceAgentField =
    | "name"
    | "template"
    | "modelProvider"
    | "modelName"
    | "createdAt"
    | "disabled";

/** 模型白名单三态：`null` = 不限制（键恒在，present-but-null）；有项 = 白名单。`[]` 归一为 null。 */
export type ModelWhitelist = Array<{ provider: string; model: string }> | null;

/**
 * 列表投影**本来就带** `allowedModels`
 * （`AgentPrincipalWireView#principalView` 提供，契约 `AgentPrincipalView` 列它为
 * required，用户面与实例面共用同一投影）⇒ 编辑面可以拿列表行做比对基线，不必靠「勾没勾」猜。
 *
 * <p>规范化：`null` 与 `[]` 都归一为「不限制」；条目去空、去重、按 provider+model 排序 ——
 * 比的是**语义**而不是数组引用或顺序（否则同一份白名单换个顺序就被判成改动，白写一次 PATCH）。</p>
 */
export function normalizeModelWhitelist(value: unknown): ModelWhitelist {
    if (!Array.isArray(value)) return null;
    const seen = new Set<string>();
    const entries: Array<{ provider: string; model: string }> = [];
    for (const item of value) {
        const entry = asRecord(item);
        const provider = str(entry.provider).trim();
        const model = str(entry.model).trim();
        if (!provider || !model) continue;
        const key = provider + "\u0000" + model;
        if (seen.has(key)) continue;
        seen.add(key);
        entries.push({ provider, model });
    }
    if (entries.length === 0) return null;
    return entries.sort((a, b) =>
        (a.provider + "\u0000" + a.model).localeCompare(b.provider + "\u0000" + b.model),
    );
}

/** fail-closed JSON 对象判定（数组不算；非对象一律 null = 无文档）。 */
function asJsonRecord(raw: unknown): Record<string, unknown> | null {
    return typeof raw === "object" && raw !== null && !Array.isArray(raw)
        ? (raw as Record<string, unknown>)
        : null;
}

/** 规范化后逐项比（两侧都先归一，所以 null 与 [] 相等、顺序无关）。 */
export function sameModelWhitelist(a: ModelWhitelist, b: ModelWhitelist): boolean {
    const left = normalizeModelWhitelist(a);
    const right = normalizeModelWhitelist(b);
    if (left === null || right === null) return left === right;
    return (
        left.length === right.length &&
        left.every((entry, index) => {
            const other = right[index]!;
            return entry.provider === other.provider && entry.model === other.model;
        })
    );
}

export interface InstanceAgent {
    id: string;
    name: string;
    // **没有 description** —— 契约
    // AgentPrincipalView 的 properties 里没有它（principalId/name/templateId/templateName/
    // ownerUserId/defaultModel*/allowedModels/createdAt/disabledAt/hooks/contextPolicy/delegationPolicy）。
    // 真栈永远不返回 ⇒ 读面那块永不渲染，而 mock 种子却编了说明文案（mock 比真栈富）。
    // 若要「平台智能体说明」，那是契约变更 + CP 侧工作，不是 UI 私自加字段。
    templateName: string | null;
    modelProvider: string | null;
    modelName: string | null;
    /** 存量白名单（列表投影 required；null = 不限制）。编辑面 dirty-check 的基线。 */
    allowedModels: ModelWhitelist;
    createdAt: string | null;
    disabled: boolean;
    /** 每个展示字段在载荷里到底属于三种态中的哪一种（见 `wireStateOf`）。 */
    states: FieldStates<InstanceAgentField>;
    /** 列表投影（AgentPrincipalView）本就携带的文档字段，fail-closed 解析；null = 无/未设置。 */
    hooks: Record<string, unknown> | null;
    contextPolicy: Record<string, unknown> | null;
    delegationPolicy: Record<string, unknown> | null;
    /** The editable persona (AgentPrincipalView.systemPrompt). */
    systemPrompt: string | null;
    /** Target-side spawn consent; absent only when the list projection drops it. */
    acceptsDelegation?: boolean;
}

export interface InstanceAgentListResponse {
    agents: InstanceAgent[];
    count: number;
}

export interface InstanceAgentCreateRequest {
    name: string;
    // **没有 description** —— `AgentPrincipalCreateRequest` 是
    // `additionalProperties: false`，白名单只有 name/templateId/defaultModel*/allowedModels/hooks/presetIds。
    // 发 description ⇒ 400 INVALID_REQUEST。
    templateId?: string;
    /**
     * 契约 `AgentPrincipalCreateRequest`（openapi.yaml:6950）**已收**这三个，
     * CP `InstanceAgentPrincipalService#create` 也透传 ⇒ 创建面是纯 UI 缺口。
     * 语义：`defaultModel*` 是**模型意图**，principal 不持有连接（契约原文）；
     * `allowedModels` 省略/null = 不限制，给值 = 白名单。
     */
    defaultModelProvider?: string;
    defaultModelName?: string;
    allowedModels?: Array<{ provider: string; model: string }> | null;
    hooks?: Record<string, unknown> | null;
    presetIds?: string[];
}

/**
 * `POST /agent-principals` 回的是 `AgentPrincipalCreateView`，不是列表行：
 * 它没有 `name`，但带 `origin`、持久化文档与实际写入的 `presetIds`。
 */
export interface InstanceAgentCreateView {
    principalId: string;
    templateId: string | null;
    templateName: string | null;
    createdAt: string | null;
    origin: "USER" | "SYSTEM_PRESET" | null;
    defaultModelProvider: string | null;
    defaultModelName: string | null;
    allowedModels: ModelWhitelist;
    hooks: Record<string, unknown> | null;
    contextPolicy: Record<string, unknown> | null;
    systemPrompt: string | null;
    presetIds: string[];
}

function normalizeAgent(value: unknown): InstanceAgent {
    const raw = asRecord(value);
    return {
        id: str(raw.principalId),
        name: str(raw.name),
        templateName: nullableStr(raw.templateName),
        modelProvider: nullableStr(raw.defaultModelProvider),
        modelName: nullableStr(raw.defaultModelName),
        allowedModels: normalizeModelWhitelist(raw.allowedModels),
        createdAt: nullableStr(raw.createdAt),
        disabled: nullableStr(raw.disabledAt) !== null,
        hooks: asJsonRecord(raw.hooks),
        contextPolicy: asJsonRecord(raw.contextPolicy),
        delegationPolicy: asJsonRecord(raw.delegationPolicy),
        acceptsDelegation:
            typeof raw.acceptsDelegation === "boolean" ? raw.acceptsDelegation : undefined,
        systemPrompt: nullableStr(raw.systemPrompt),
        states: {
            name: wireStateOf(raw, ["name"]),
            template: wireStateOf(raw, ["templateName"]),
            modelProvider: wireStateOf(raw, ["defaultModelProvider"]),
            modelName: wireStateOf(raw, ["defaultModelName"]),
            createdAt: wireStateOf(raw, ["createdAt"]),
            disabled: wireStateOf(raw, ["disabledAt"]),
        },
    };
}

function normalizeAgentCreateView(value: unknown): InstanceAgentCreateView {
    const raw = asRecord(value);
    return {
        principalId: str(raw.principalId),
        templateId: nullableStr(raw.templateId),
        templateName: nullableStr(raw.templateName),
        createdAt: nullableStr(raw.createdAt),
        origin: raw.origin === "USER" || raw.origin === "SYSTEM_PRESET" ? raw.origin : null,
        defaultModelProvider: nullableStr(raw.defaultModelProvider),
        defaultModelName: nullableStr(raw.defaultModelName),
        allowedModels: normalizeModelWhitelist(raw.allowedModels),
        hooks: asJsonRecord(raw.hooks),
        contextPolicy: asJsonRecord(raw.contextPolicy),
        systemPrompt: nullableStr(raw.systemPrompt),
        presetIds: Array.isArray(raw.presetIds)
            ? raw.presetIds.filter((entry): entry is string => typeof entry === "string")
            : [],
    };
}

export function listInstanceAgents(): Promise<InstanceAgentListResponse> {
    return request<unknown>(BASE.agents).then((payload) => {
        const raw = asRecord(payload);
        const rows = Array.isArray(raw.principals) ? raw.principals : [];
        return { agents: rows.map(normalizeAgent), count: rows.length };
    });
}

export function createInstanceAgent(
    input: InstanceAgentCreateRequest,
): Promise<InstanceAgentCreateView> {
    return request<unknown>(BASE.agents, {
        method: "POST",
        body: JSON.stringify(input),
    }).then(normalizeAgentCreateView);
}

/**
 * 实例层 PATCH 收**模型意图三字段**
 * （外加 documents），`additionalProperties: false`、`minProperties: 1`。
 * 语义（契约原文）：present key 替换、absent key 保留存量、显式 null 清除；
 * `defaultModelProvider` 与 `defaultModelName` 在**合并结果**上 both-or-neither。
 * 名称/说明/disabled **仍不在**这个写面上 ⇒ 不发（发了就是 400）。
 */
export interface InstanceAgentUpdateRequest {
    defaultModelProvider?: string | null;
    defaultModelName?: string | null;
    allowedModels?: Array<{ provider: string; model: string }> | null;
    hooks?: Record<string, unknown> | null;
    contextPolicy?: Record<string, unknown> | null;
    delegationPolicy?: Record<string, unknown> | null;
    acceptsDelegation?: boolean;
    /** Absent keeps the persona, null clears it. */
    systemPrompt?: string | null;
}

/** PATCH 回的是 `AgentPrincipalUpdateView`（回读存量），**不是**整行智能体。 */
export interface InstanceAgentUpdateView {
    principalId: string;
    defaultModelProvider: string | null;
    defaultModelName: string | null;
    allowedModels: Array<{ provider: string; model: string }> | null;
    hooks?: Record<string, unknown> | null;
    contextPolicy?: Record<string, unknown> | null;
    delegationPolicy?: Record<string, unknown> | null;
    acceptsDelegation: boolean;
    systemPrompt: string | null;
}

function normalizeUpdateView(value: unknown): InstanceAgentUpdateView {
    const raw = asRecord(value);
    return {
        principalId: str(raw.principalId),
        defaultModelProvider: nullableStr(raw.defaultModelProvider),
        defaultModelName: nullableStr(raw.defaultModelName),
        // 与列表行同一套归一：两个面读同一投影，规范化不许有第二份。
        allowedModels: normalizeModelWhitelist(raw.allowedModels),
        hooks: asJsonRecord(raw.hooks),
        contextPolicy: asJsonRecord(raw.contextPolicy),
        delegationPolicy: asJsonRecord(raw.delegationPolicy),
        acceptsDelegation: raw.acceptsDelegation !== false,
        systemPrompt: nullableStr(raw.systemPrompt),
    };
}

export function updateInstanceAgent(
    id: string,
    input: InstanceAgentUpdateRequest,
): Promise<InstanceAgentUpdateView> {
    return request<unknown>(withId(BASE.agents, id), {
        method: "PATCH",
        body: JSON.stringify(input),
    }).then(normalizeUpdateView);
}

/*
 * 写面没有 `updateInstanceAgent(id, {name, description, disabled})` 这种形态：
 * `PATCH /agent-principals/{id}` 的 body 是
 * `AgentPrincipalUpdateRequest`（`additionalProperties: false`；控制器走 `parseDocuments`）
 * ⇒ 发 name/description/disabled 会 400。
 * 一个「看起来能改名字」的函数就是假入口。
 * 改名不在写面上；模型意图与 systemPrompt 按真契约保留在 `updateInstanceAgent`。
 */

/**
 * CP 对 Agent principal 不提供硬删除：`DELETE /agent-principals/{id}` 不在契约里。
 * 用户侧的“删除”语义是幂等停用，走 `POST /agent-principals/{id}/disable`。
 */
export function deleteInstanceAgent(id: string): Promise<void> {
    return request<void>(`${withId(BASE.agents, id)}/disable`, { method: "POST" });
}
