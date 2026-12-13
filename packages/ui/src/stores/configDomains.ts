/**
 * 配置**域与层**的常量与类型（含 key 元数据、导入报告与模型缓存常量）。
 *
 * <p>从 `stores/config.ts` 上移：这一层没有 store 依赖，`stores/config` 原样再导出，
 * 消费方的 import 路径与名字都不变。</p>
 */
import type { ChatModelSourceKind } from "../features/workspace/chat/modelDisplay";

export type ConfigLayer = "instance" | "workspace-default" | "workspace" | "user";

/**
 * 配置值的**来源**（GET /config/{domain}/meta 回填的 provenance），与上面的层**不是同一个轴**：
 * workspace 层仍在 CP（每工作区的覆盖层），只是全局设置不写它；CP 仍可能报
 * source=workspace（该层的行为、历史行或 CP 侧其它写入口），UI 只负责如实显示它。
 * 所以这里保留 "workspace" 这个取值，不随 ConfigLayer 一起收窄。
 */
export type ConfigSource =
    | "env"
    | "workspace"
    | "workspace-default"
    | "user"
    | "instance"
    | "code"
    | "none";

/**
 * One declared bound of a config meta row, as projected by
 * `GET /config/{domain}/meta`. `leaf` is the declaration key without its domain prefix —
 * the spelling the settings field keys use — so a field is matched to its bounds by name.
 *
 * The UI renders these values and never infers a limit: a null `min`/`max` means that side
 * is unbounded, and a null `unit` means no unit label is shown (it must not be derived from
 * the key name). On an array-typed key `max` is the item-count limit, not a value range.
 */
export interface ConfigKeyBounds {
    key: string;
    leaf: string;
    min?: number | null;
    max?: number | null;
    unit?: string | null;
}

/** Per-key provenance returned by GET /config/{domain}/meta. */
export interface ConfigKeyMeta {
    key: string;
    source: ConfigSource;
    locked: boolean;
    writable: boolean;
    reason: string | null;
    instanceEligible: boolean;
    defaultPresent: boolean;
    overridable: boolean;
    /** Administrator lock; the instance value is pinned above workspace/user. */
    adminLocked?: boolean;
    lockReason?: string | null;
    /** Declared bounds of this storage row, one entry per nested declaration. */
    bounds?: ConfigKeyBounds[];
}

/**
 * Target domain set. Instance layer only.
 *
 * 域宇宙是 10 个域：模型 3 域并为 `model-config`，智能体 2 域并为 `agent-config`。
 * 其中**实例层设置页只有 9 个域** = 域宇宙 10 减掉没有设置页路由的 `agent-profile`
 * （见下方 `SETTINGS_INSTANCE_DOMAINS`）；两个数字不是同一件事，别拿后者当域宇宙长度。
 */
export const INSTANCE_DOMAINS = [
    "model-config",
    "embedding",
    "rag",
    "agent-config",
    "agent-profile",
    "user-preference",
    "logging",
    "approval-policy",
    "job-policy",
    "provider-egress",
] as const;

export type ConfigDomain = (typeof INSTANCE_DOMAINS)[number];

/** 合并读面域：`model-config` / `agent-config` 都可 layer-less 读，无排除项。 */
export const CONFIG_DOMAINS: readonly ConfigDomain[] = [...INSTANCE_DOMAINS];

/**
 * Domains a non-admin session may read via the merged
 * `GET /config/{domain}` view. Mirror of the CP semantics
 * (ConfigService.java:90-96,137-141: USER_WRITABLE ∪ WORKSPACE_WRITABLE ∪
 * EXPLICIT_ONLY; today only `logging` falls outside). CP stays authoritative —
 * the UI merely avoids issuing requests it knows will be rejected with 403.
 * 非管理员可读 8 域（`logging` 是唯一不在白名单里的 UI 域）。
 */
const NON_ADMIN_READABLE_DOMAINS: ReadonlySet<ConfigDomain> = new Set<ConfigDomain>([
    "model-config",
    "embedding",
    "rag",
    "agent-config",
    "agent-profile",
    "user-preference",
    "approval-policy",
    "job-policy",
]);

/** True when the merged view of this domain is readable without the ADMIN bypass. */
export function isDomainReadableWithoutAdmin(domain: ConfigDomain): boolean {
    return NON_ADMIN_READABLE_DOMAINS.has(domain);
}

/** 工作区面只暴露 agent-config / approval-policy / job-policy 三个行为域。 */
const GENERIC_WORKSPACE_DOMAINS = ["agent-config", "approval-policy", "job-policy"] as const;

/** 实例层设置页域集；agent-profile 仍在 CP 域宇宙，但没有设置页路由。 */
const SETTINGS_INSTANCE_DOMAINS: readonly ConfigDomain[] = INSTANCE_DOMAINS.filter(
    (domain) => domain !== "agent-profile",
);

/** 用户层域集：并域后 5 域；不为凑数补 logging/approval-policy/job-policy。 */
const SETTINGS_USER_DOMAINS: readonly ConfigDomain[] = [
    "model-config",
    "embedding",
    "rag",
    "agent-config",
    "user-preference",
];

export const LAYER_DOMAINS: Record<ConfigLayer, readonly ConfigDomain[]> = {
    // `agent-profile` 不在设置区；实例层设置页 9 域
    // （域宇宙 10 域见 `INSTANCE_DOMAINS`，见 `SETTINGS_INSTANCE_DOMAINS`）。
    instance: SETTINGS_INSTANCE_DOMAINS,
    // 工作区层（workspace-default 与 per-workspace 共用）
    // 是 **3 域**（`agent-config` 不在其中；规则是「工作区没有
    // 智能体模板与角色，只有能用的智能体」）。CP 侧 `WORKSPACE_WRITABLE_DOMAINS` 仍是 5 域
    // （含 service-only 的 `context-templates`），本数组是「UI 可服务 ∩ 矩阵允许」的交集。
    // 刻意不列 context-templates：列了就是左栏出现一个点进去必然失败的入口。
    "workspace-default": GENERIC_WORKSPACE_DOMAINS,
    // **per-workspace 层**与 `workspace-default` 用**同一张矩阵**（3 域），
    // 且共用同一个数组常量 —— 不是巧合，是同一个 CP 常量 `WORKSPACE_WRITABLE_DOMAINS` 的两个落库面：
    // 一个写"某一工作区自己的行"，一个写"没显式覆盖时的部署级默认行"。分成两份数组等于
    // 允许两层的可写域集漂移（今天相同、明天有人只改一处），而契约里它们是**同一个集合**。
    workspace: GENERIC_WORKSPACE_DOMAINS,
    // `agent-profile` 不在其中；用户层 5 域（见 `SETTINGS_USER_DOMAINS`）。
    user: SETTINGS_USER_DOMAINS,
};

export interface ConfigImportReport {
    status: string;
    imported: number;
    skipped: number;
    warnings: string[];
}

export const MODEL_CACHE_KEY = "xihe-model-cache",
    SESSION_MODELS_KEY = "xihe-session-models",
    MODEL_FAVORITES_KEY = "xihe-model-favorites",
    MERGED_CONFIG_KEY = "xihe-config-merged";

/**
 * 模型来源判定的结果。`loading`、`unavailable` 与 `none` 必须分开 ——
 * `loading` 是"数据还没到，不确定"，`unavailable` 是"该读的读失败了，仍然不确定"
 * （名册 403/失败、工作区主体默认读失败），`none` 才是"链路上确实没有来源"。
 * 把前两者渲染成 `none` 会让用户看到"未绑定模型"的告警态 —— 那是假否定：
 * CP 侧同一会话仍可能从主体默认/profile 解析出模型并发送成功。
 *
 * `unavailable` 是第三态。它**不猜来源**：
 * provider/model 置 null、source 保持 `none`，由展示层画「来源未知」并指向 explain 面
 * （命名以状态串 `unavailable` 为准，别另造）。
 */
export type ChatModelSourceStatus = "loading" | "ready" | "unavailable";

export interface ChatModelSourceResolution {
    status: ChatModelSourceStatus;
    provider: string | null;
    model: string | null;
    source: ChatModelSourceKind;
    inDiscoveredList: boolean | null;
}
