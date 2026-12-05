import { request } from "../composables/api";
import type { CredentialKind, CredentialDeliveryTier } from "../types";
import { wireStateOf, type FieldStates } from "./fieldState";

/**
 * task-165 · 实例层资源 API client（D-1008 案 B：实例作用域 = **新前缀** `/api/v1/instance/<资源>`）。
 *
 * <p><b>为什么单独一个模块</b>：实例作用域是**端点级**语义（D-1008 A 被否决的理由：把层变成
 * 请求字段 ⇒ 误传即跨层写），所以凭据与 MCP 使用不同的路径前缀与鉴权挂法。Agent principal
 * 已于组织成员迁移中收口为单一 `/agent-principals` 面（没有 USER/INSTANCE ownership 轴，
 * 也没有第二套列表面）；本模块仍按实例资源页的消费面聚合它，但不另造 `/instance/...` 路由。</p>
 *
 * <p><b>字段口径（诚实标注，task-42 复核）</b>：契约**已落地** ——
 * `spec/protocol/http/openapi.yaml` 的 `/api/v1/instance/**` 已包含凭据与 MCP 资源面。
 * 但本文件的 DTO **仍是过渡形状**：归一化函数把已知的几种字段别名收口
 * （`principalId`/`agentId` → `id`、`label`/`name` → 显示名），所以 DTO 的键与契约字段名不是一一对应。</p>
 *
 * <p><b>归一化的代价（task-42）</b>：`nullableStr` / `num` / `str` 会把「键缺席」「键在但值为空」
 * 「有值」抹平成同一批默认值（`null` / `""` / `0`，`revision` 给了 `1`、`enabled` 给了 `true`）——
 * 于是调用方**无法**区分「契约没给这个字段」与「给了但这条没填」。本文件因此给每个 DTO 补 `states`
 * （见 `wireStateOf`）：值字段保持原样（面板依赖既有默认值，本卡不动它们），三态只由 `states` 承担。</p>
 * 证据 `internal/A03-xihe/evidence/2026-11-12-ui-instance-resources/README.md` §wire 差异表。</p>
 *
 * <p><b>为什么不在这里做权限判断</b>：写权限（instance admin）由 CP 在端点级判定；UI 只按
 * `capabilities` 决定**渲染哪一档**（403 卡片 vs 内容），不做第二套授权逻辑。</p>
 */

/**
 * 三个资源段的相对路径（`request` 自带 `/api/v1` 前缀）。
 *
 * task-38：**导出**是为了让 `__tests__/instanceResources.contract.spec.ts` 能对着
 * `docs/api/openapi.yaml` 断言「每个段都在契约里」。写死路径 + 没人对账 = 这个 P0 的成因。
 */
export const BASE = {
    credentials: "/instance/credentials",
    // 组织成员迁移（task-1450 / task-1471）后，Agent principal 只有
    // `/api/v1/agent-principals` 这一个读写面；旧的 `/instance/agent-principals` family 已退役且
    // 没有 controller。列表可带 workspaceId，但实例资源页本身不带工作区上下文。
    agents: "/agent-principals",
    // task-1493 起 CP 已实现（InstanceMcpController）：GET/POST 集合 + PATCH/DELETE `{name}`
    // + POST `{name}/probe`，五个操作统一 `cap:instance:admin`。GET 也要管理员能力
    // （注册表带出口地址与凭据引用）⇒ 非管理员必须由调用方先判能力位，不能靠 403 兜底。
    mcp: "/instance/mcp",
} as const;

/** 依赖 id 的路径拼装统一走这里：`encodeURIComponent` 只写一次，避免某处漏转义。 */
function withId(base: string, id: string): string {
    return `${base}/${encodeURIComponent(id)}`;
}

/* ------------------------------------------------------------------ */
/* credentials                                                         */
/* ------------------------------------------------------------------ */

/**
 * 实例凭据（D-1007/D-1009）：`owner_type = INSTANCE`、**`owner_id` 为空**、只能被实例级资源使用。
 * 投影仍是脱敏元数据（不含密文/后缀/明文），reveal 是唯一取明文的入口。
 */
export type InstanceCredentialField =
    | "label"
    | "kind"
    | "deliveryTier"
    | "status"
    | "fingerprint"
    | "revision"
    | "references"
    | "createdAt"
    | "replacedAt";

export interface InstanceCredential {
    id: string;
    label: string;
    kind: CredentialKind;
    deliveryTier: CredentialDeliveryTier;
    status: "active" | "disabled";
    fingerprint: string;
    revision: number;
    createdAt: string | null;
    replacedAt: string | null;
    referenceCount: number;
    /** 每个展示字段在载荷里到底属于三态中的哪一种（见 `wireStateOf`）。 */
    states: FieldStates<InstanceCredentialField>;
}

export interface InstanceCredentialListResponse {
    credentials: InstanceCredential[];
    count: number;
}

export interface InstanceCredentialCreateRequest {
    label: string;
    kind: CredentialKind;
    deliveryTier: CredentialDeliveryTier;
    token?: string;
    accessKey?: string;
    secretKey?: string;
}

/** reveal 是**一次性**明文：字段随 kind 而变（token / 或 accessKey+secretKey）。 */
export interface InstanceCredentialRevealResponse {
    id?: string;
    label?: string;
    kind?: CredentialKind;
    token?: string;
    accessKey?: string;
    secretKey?: string;
}

type RawRecord = Record<string, unknown>;

function asRecord(value: unknown): RawRecord {
    return value && typeof value === "object" ? (value as RawRecord) : {};
}

function str(value: unknown, fallback = ""): string {
    return typeof value === "string" ? value : fallback;
}

function nullableStr(value: unknown): string | null {
    return typeof value === "string" && value ? value : null;
}

function num(value: unknown, fallback = 0): number {
    return typeof value === "number" && Number.isFinite(value) ? value : fallback;
}

/**
 * 本文件只**消费**三态判据，不自己实现它（实现见 `services/fieldState.ts`）。
 *
 * <p>为什么要这一层：归一化函数（`nullableStr` / `num` / `str`）会把「键缺席」「键在但值为空」
 * 「有值」抹平成 `null` / `""` / `0`，于是详情页分不出**契约问题**（后端根本没返回这个字段）与
 * **数据问题**（返回了、这条没填）。`states` 是唯一还分得清的地方；值字段保持原样不动
 * （面板依赖它们的既有默认值）。</p>
 */
export { wireStateOf } from "./fieldState";
export type { FieldState, FieldStates } from "./fieldState";

function normalizeCredential(value: unknown): InstanceCredential {
    const raw = asRecord(value);
    return {
        id: str(raw.id),
        label: str(raw.label) || str(raw.name),
        kind: raw.kind === "key_pair" ? "key_pair" : "token",
        deliveryTier: raw.deliveryTier === "reveal" ? "reveal" : "lease",
        status: raw.status === "disabled" ? "disabled" : "active",
        fingerprint: str(raw.fingerprint),
        revision: num(raw.revision, 1),
        createdAt: nullableStr(raw.createdAt),
        replacedAt: nullableStr(raw.replacedAt),
        referenceCount: num(raw.referenceCount),
        states: {
            label: wireStateOf(raw, ["label", "name"]),
            kind: wireStateOf(raw, ["kind"]),
            deliveryTier: wireStateOf(raw, ["deliveryTier"]),
            status: wireStateOf(raw, ["status"]),
            fingerprint: wireStateOf(raw, ["fingerprint"]),
            revision: wireStateOf(raw, ["revision"]),
            references: wireStateOf(raw, ["referenceCount"]),
            createdAt: wireStateOf(raw, ["createdAt"]),
            replacedAt: wireStateOf(raw, ["replacedAt"]),
        },
    };
}

export function listInstanceCredentials(): Promise<InstanceCredentialListResponse> {
    return request<unknown>(BASE.credentials).then((payload) => {
        const raw = asRecord(payload);
        const rows = Array.isArray(raw.credentials)
            ? raw.credentials
            : Array.isArray(payload)
              ? payload
              : [];
        return {
            credentials: rows.map(normalizeCredential),
            count: num(raw.count, rows.length),
        };
    });
}

export function createInstanceCredential(
    input: InstanceCredentialCreateRequest,
): Promise<InstanceCredential> {
    return request<unknown>(BASE.credentials, {
        method: "POST",
        body: JSON.stringify(input),
    }).then(normalizeCredential);
}

export function updateInstanceCredential(
    id: string,
    input: Partial<Pick<InstanceCredential, "label" | "status">>,
): Promise<InstanceCredential> {
    return request<unknown>(withId(BASE.credentials, id), {
        method: "PATCH",
        body: JSON.stringify(input),
    }).then(normalizeCredential);
}

export function deleteInstanceCredential(id: string): Promise<void> {
    return request<void>(withId(BASE.credentials, id), { method: "DELETE" });
}

/**
 * 一次性取明文（`{id}/reveal`）。注意：既有的用户作用域 reveal 要求 step-up 密码
 * （`/credentials/{id}/reveal` + `{password}`）；实例作用域是否沿用同一道 step-up 由 CP 定，
 * 这里**按同一形态发**，缺密码时 CP 的 4xx 会走错误面 —— 不在这里猜。
 */
export function revealInstanceCredential(
    id: string,
    password: string,
): Promise<InstanceCredentialRevealResponse> {
    return request<unknown>(withId(BASE.credentials, `${id}/reveal`), {
        method: "POST",
        body: JSON.stringify({ password }),
    }).then((payload) => {
        const raw = asRecord(payload);
        return {
            id: nullableStr(raw.id) ?? id,
            label: nullableStr(raw.label) ?? undefined,
            kind: raw.kind === "key_pair" ? "key_pair" : raw.kind === "token" ? "token" : undefined,
            token: nullableStr(raw.token) ?? undefined,
            accessKey: nullableStr(raw.accessKey) ?? undefined,
            secretKey: nullableStr(raw.secretKey) ?? undefined,
        };
    });
}

/* ------------------------------------------------------------------ */
/* agents（平台智能体）                                                 */
/* ------------------------------------------------------------------ */

/**
 * 平台智能体（D-1006 B4）：**默认全局可见、无需逐工作区绑定、仅 instance admin 可建**；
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
 * task-431 / cp-1 `task-423`（c7ace6f42）：列表投影**本来就带** `allowedModels`
 * （`AgentPrincipalWireView#principalView` 自 task-179 起 put，契约 `AgentPrincipalView` 列它为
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
    // task-430 A（Lead 裁定 / D-1263 backlog 记 B）：**没有 description** —— 契约
    // AgentPrincipalView 的 properties 里没有它（principalId/name/templateId/templateName/
    // ownerUserId/defaultModel*/allowedModels/createdAt/disabledAt/hooks/contextPolicy/delegationPolicy）。
    // 真栈永远不返回 ⇒ 读面那块永不渲染，而 mock 种子却编了说明文案（mock 比真栈富）。
    // 撤之无损；若产品要「平台智能体说明」，那是契约变更 + CP 卡（B），不是 UI 私自加字段。
    templateName: string | null;
    modelProvider: string | null;
    modelName: string | null;
    /** task-431：存量白名单（列表投影 required；null = 不限制）。编辑面 dirty-check 的基线。 */
    allowedModels: ModelWhitelist;
    createdAt: string | null;
    disabled: boolean;
    /** 每个展示字段在载荷里到底属于三种态中的哪一种（见 `wireStateOf`）。 */
    states: FieldStates<InstanceAgentField>;
    /** task-191：列表投影（AgentPrincipalView）本就携带的文档字段，fail-closed 解析；null = 无/未设置。 */
    hooks: Record<string, unknown> | null;
    contextPolicy: Record<string, unknown> | null;
    delegationPolicy: Record<string, unknown> | null;
    /** task-974 / R35: the editable persona (AgentPrincipalView.systemPrompt). */
    systemPrompt: string | null;
    /** task-1889: target-side spawn consent; absent only when the list projection drops it. */
    acceptsDelegation?: boolean;
}

export interface InstanceAgentListResponse {
    agents: InstanceAgent[];
    count: number;
}

export interface InstanceAgentCreateRequest {
    name: string;
    // task-430：**没有 description** —— `AgentPrincipalCreateRequest` 是
    // `additionalProperties: false`，白名单只有 name/templateId/defaultModel*/allowedModels/hooks/presetIds。
    // 发 description ⇒ 400 INVALID_REQUEST。
    templateId?: string;
    /**
     * task-401 / `D-1248`：契约 `AgentPrincipalCreateRequest`（openapi.yaml:6950）**已收**这三个，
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
 * task-401 / `D-1248` + cp-1 `task-413`（dedd832a5）：实例层 PATCH 现在收**模型意图三字段**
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
    /** task-974 / R35: absent keeps the persona, null clears it. */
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
        // 与列表行同一套归一（task-431）：两个面读同一投影，规范化不许有第二份。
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

/**
 * 历史留痕：这里原先有一个 `updateInstanceAgent(id, {name, description, disabled})`。
 * 它与契约不符且**无任何消费方**：`PATCH /agent-principals/{id}` 的 body 是
 * `AgentPrincipalUpdateRequest`（`additionalProperties: false`；控制器走 `parseDocuments`）
 * ⇒ 发 name/description/disabled 会 400。
 * 留着一个「看起来能改名字/模型」的函数就是给后人埋假入口（`D-1136`），故移除。
 * 改名仍不在写面上；模型意图与 systemPrompt 已按真契约保留在 `updateInstanceAgent`。
 */

/**
 * CP 对 Agent principal 不提供硬删除：`DELETE /agent-principals/{id}` 不在契约里。
 * 用户侧的“删除”语义是幂等停用，走 `POST /agent-principals/{id}/disable`。
 */
export function deleteInstanceAgent(id: string): Promise<void> {
    return request<void>(`${withId(BASE.agents, id)}/disable`, { method: "POST" });
}

/* ------------------------------------------------------------------ */
/* mcp（实例级 MCP 注册表）                                             */
/* ------------------------------------------------------------------ */

/**
 * 实例级 MCP（task-1493；D-1006 B5）：实例注册表 + 与工作区级「继承 + 工作区可覆盖同名」；
 * 唯一标识用 **`name`**（D-1007 第 2 条：同 url 可换协议/auth，换掉不该算同一 server）；
 * 只可引用**实例凭据**。五个操作都要求 `cap:instance:admin`。
 */
export type InstanceMcpField =
    | "name"
    | "transport"
    | "url"
    | "command"
    | "args"
    | "enabled"
    | "toolAllowlist"
    | "credentialId"
    | "credentialScope"
    | "packageId"
    | "catalogId"
    | "createdAt";

export interface InstanceMcpServer {
    id: string;
    name: string;
    transport: string;
    url: string | null;
    command: string | null;
    args: string[] | null;
    cwd: string | null;
    enabled: boolean;
    /** `null` = 不限制工具；有值 = 只暴露名单内的工具。 */
    toolAllowlist: string[] | null;
    credentialId: string | null;
    credentialScope: string;
    packageId: string | null;
    packageVersion: string | null;
    catalogId: string | null;
    createdAt: string | null;
    updatedAt: string | null;
    /** 每个展示字段在载荷里到底属于三态中的哪一种（见 `wireStateOf`）。 */
    states: FieldStates<InstanceMcpField>;
}

export interface InstanceMcpListResponse {
    servers: InstanceMcpServer[];
    count: number;
}

export interface InstanceMcpCreateRequest {
    name: string;
    transport: string;
    url?: string;
    command?: string;
    args?: string[];
    cwd?: string;
    enabled?: boolean;
    toolAllowlist?: string[];
    credentialId?: string;
}

/** PATCH 语义：出现的键才替换；`credentialId: ""` 解绑，`toolAllowlist: []` 清白名单。 */
export type InstanceMcpUpdateRequest = Omit<Partial<InstanceMcpCreateRequest>, "name">;

export type InstanceMcpProbeState = "ready" | "credential_required" | "unreachable";

export interface InstanceMcpProbeResult {
    name: string;
    result: InstanceMcpProbeState;
    status: number | null;
    detail: string | null;
    checkedAt: string | null;
}

function normalizeMcpServer(value: unknown): InstanceMcpServer {
    const raw = asRecord(value);
    return {
        id: str(raw.id) || str(raw.serverId) || str(raw.name),
        name: str(raw.name),
        transport: str(raw.transport) || str(raw.type) || "http",
        url: nullableStr(raw.url),
        command: nullableStr(raw.command),
        args: Array.isArray(raw.args)
            ? raw.args.filter((arg): arg is string => typeof arg === "string")
            : null,
        cwd: nullableStr(raw.cwd),
        enabled: raw.enabled !== false,
        toolAllowlist: Array.isArray(raw.toolAllowlist)
            ? raw.toolAllowlist.filter((tool): tool is string => typeof tool === "string")
            : null,
        credentialId: nullableStr(raw.credentialId),
        credentialScope: str(raw.credentialScope, "instance"),
        packageId: nullableStr(raw.packageId),
        packageVersion: nullableStr(raw.packageVersion),
        catalogId: nullableStr(raw.catalogId),
        createdAt: nullableStr(raw.createdAt),
        updatedAt: nullableStr(raw.updatedAt),
        states: {
            name: wireStateOf(raw, ["name"]),
            transport: wireStateOf(raw, ["transport", "type"]),
            url: wireStateOf(raw, ["url"]),
            command: wireStateOf(raw, ["command"]),
            args: wireStateOf(raw, ["args"]),
            enabled: wireStateOf(raw, ["enabled"]),
            toolAllowlist: wireStateOf(raw, ["toolAllowlist"]),
            credentialId: wireStateOf(raw, ["credentialId"]),
            credentialScope: wireStateOf(raw, ["credentialScope"]),
            packageId: wireStateOf(raw, ["packageId"]),
            catalogId: wireStateOf(raw, ["catalogId"]),
            createdAt: wireStateOf(raw, ["createdAt"]),
        },
    };
}

export function listInstanceMcpServers(): Promise<InstanceMcpListResponse> {
    return request<unknown>(BASE.mcp).then((payload) => {
        const raw = asRecord(payload);
        const rows = Array.isArray(raw.servers)
            ? raw.servers
            : Array.isArray(raw.items)
              ? raw.items
              : Array.isArray(payload)
                ? payload
                : [];
        return { servers: rows.map(normalizeMcpServer), count: num(raw.count, rows.length) };
    });
}

export function createInstanceMcpServer(
    input: InstanceMcpCreateRequest,
): Promise<InstanceMcpServer> {
    return request<unknown>(BASE.mcp, {
        method: "POST",
        body: JSON.stringify(input),
    }).then(normalizeMcpServer);
}

export function updateInstanceMcpServer(
    nameOrId: string,
    input: InstanceMcpUpdateRequest,
): Promise<InstanceMcpServer> {
    return request<unknown>(withId(BASE.mcp, nameOrId), {
        method: "PATCH",
        body: JSON.stringify(input),
    }).then(normalizeMcpServer);
}

export function deleteInstanceMcpServer(nameOrId: string): Promise<void> {
    return request<void>(withId(BASE.mcp, nameOrId), { method: "DELETE" });
}

export function probeInstanceMcpServer(nameOrId: string): Promise<InstanceMcpProbeResult> {
    // 路径是 `/{name}/probe`：只编码 name 段；把 `/probe` 一起 encode 会变成 %2F 并 404。
    return request<unknown>(`${BASE.mcp}/${encodeURIComponent(nameOrId)}/probe`, {
        method: "POST",
    }).then((payload) => {
        const raw = asRecord(payload);
        const result = raw.result;
        return {
            name: str(raw.name) || nameOrId,
            result: result === "ready" || result === "credential_required" ? result : "unreachable",
            status: typeof raw.status === "number" ? raw.status : null,
            detail: nullableStr(raw.detail),
            checkedAt: nullableStr(raw.checkedAt),
        };
    });
}
