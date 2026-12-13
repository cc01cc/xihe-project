/**
 * 实例资源服务的**共用底座**：BASE 路径、凭据/代理/MCP 的 wire 类型与取值小工具。
 *
 * 从 `instanceResources.ts` 整段外移（原文件保留为再导出枢纽），内容与判据原样。
 */
import type { CredentialKind, CredentialDeliveryTier } from "../types";
import type { FieldStates } from "./fieldState";

export type {
    InstanceMcpCreateRequest,
    InstanceMcpField,
    InstanceMcpListResponse,
    InstanceMcpProbeResult,
    InstanceMcpProbeState,
    InstanceMcpServer,
    InstanceMcpUpdateRequest,
} from "./instanceMcpTypes";

/**
 * 实例层资源 API client（实例作用域 = **独立前缀** `/api/v1/instance/<资源>`）。
 *
 * <p><b>为什么单独一个模块</b>：实例作用域是**端点级**语义（把层变成
 * 请求字段 ⇒ 误传即跨层写），所以凭据与 MCP 使用不同的路径前缀与鉴权挂法。Agent principal
 * 是单一 `/agent-principals` 面（没有 USER/INSTANCE ownership 轴，
 * 也没有第二套列表面）；本模块仍按实例资源页的消费面聚合它，但不另造 `/instance/...` 路由。</p>
 *
 * <p><b>字段口径（诚实标注）</b>：契约**已落地** ——
 * `spec/protocol/http/openapi.yaml` 的 `/api/v1/instance/**` 已包含凭据与 MCP 资源面。
 * 但本文件的 DTO **仍是过渡形状**：归一化函数把已知的几种字段别名收口
 * （`principalId`/`agentId` → `id`、`label`/`name` → 显示名），所以 DTO 的键与契约字段名不是一一对应。</p>
 *
 * <p>归一化会把「键缺席 / 空值 / 有值」抹平成默认值，三态由 DTO 的 `states` 承担；
 * 写权限由 CP 在端点级判定，UI 只按 capabilities 决定渲染哪一档。</p>
 */

/**
 * 三个资源段的相对路径（`request` 自带 `/api/v1` 前缀）。
 *
 * **导出**是为了让 `__tests__/instanceResources.contract.spec.ts` 能对着
 * `spec/protocol/http/openapi.yaml` 断言「每个段都在契约里」。写死路径 + 没人对账 = 真栈 404 的成因。
 */
export const BASE = {
    credentials: "/instance/credentials",
    // Agent principal 只有
    // `/api/v1/agent-principals` 这一个读写面；`/instance/agent-principals` 没有 controller。
    // 列表可带 workspaceId，但实例资源页本身不带工作区上下文。
    agents: "/agent-principals",
    // CP 已实现（InstanceMcpController）：GET/POST 集合 + PATCH/DELETE `{name}`
    // + POST `{name}/probe`，五个操作统一 `cap:instance:admin`。GET 也要管理员能力
    // （注册表带出口地址与凭据引用）⇒ 非管理员必须由调用方先判能力位，不能靠 403 兜底。
    mcp: "/instance/mcp",
} as const;

/** 依赖 id 的路径拼装统一走这里：`encodeURIComponent` 只写一次，避免某处漏转义。 */
export function withId(base: string, id: string): string {
    return `${base}/${encodeURIComponent(id)}`;
}

/* ------------------------------------------------------------------ */
/* credentials                                                         */
/* ------------------------------------------------------------------ */

/**
 * 实例凭据：`owner_type = INSTANCE`、**`owner_id` 为空**、只能被实例级资源使用。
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

export function asRecord(value: unknown): RawRecord {
    return value && typeof value === "object" ? (value as RawRecord) : {};
}

export function str(value: unknown, fallback = ""): string {
    return typeof value === "string" ? value : fallback;
}

export function nullableStr(value: unknown): string | null {
    return typeof value === "string" && value ? value : null;
}

export function num(value: unknown, fallback = 0): number {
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
