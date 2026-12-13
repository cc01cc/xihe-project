/**
 * User-facing terminology SSOT for XH UI copy.
 *
 * Internal vocabulary may stay in code identifiers, API contracts, logs and the
 * collapsed technical-details area. User-visible copy uses the right-hand term.
 * The copy gate (`src/i18n/__tests__/no-internal-terms.spec.ts`) scans i18n values and error copy with these
 * families, so this table and the gate cannot drift into separate lists.
 */

export interface UserTerm {
    internal: string;
    zhHans: string;
    en: string;
}

export const USER_TERMS: readonly UserTerm[] = Object.freeze([
    { internal: "Agent principal / principal", zhHans: "智能体", en: "Agent" },
    { internal: "grant", zhHans: "权限", en: "permission / allow" },
    { internal: "Provider", zhHans: "模型服务", en: "model service" },
    { internal: "Runtime", zhHans: "执行服务", en: "execution service" },
    { internal: "control plane", zhHans: "服务", en: "service" },
    { internal: "MXC", zhHans: "受控沙箱", en: "controlled sandbox" },
    { internal: "slice (checkpoint)", zhHans: "快照", en: "snapshot" },
    { internal: "slice (knowledge chunk)", zhHans: "分段", en: "chunk" },
    { internal: "Working root", zhHans: "工作目录", en: "working directory" },
    { internal: "API Type / apiTypeId", zhHans: "连接类型", en: "connection type" },
    { internal: "幂等键 / idempotency key", zhHans: "请求编号", en: "request ID" },
    { internal: "wire shape", zhHans: "请求格式", en: "request format" },
    { internal: "代决 / 代读", zhHans: "代理决策 / 代理读取", en: "proxy decision / proxy read" },
    { internal: "收口", zhHans: "归档", en: "closed / recorded" },
    { internal: "孤儿", zhHans: "失联", en: "disconnected" },
    { internal: "对齐", zhHans: "同步", en: "sync" },
    { internal: "守卫 / guard", zhHans: "审核角色", en: "reviewer role" },
    { internal: "兜底", zhHans: "默认 / 备用", en: "default / fallback value" },
    { internal: "槽位", zhHans: "占位", en: "placeholder" },
    { internal: "写面", zhHans: "操作入口", en: "action surface" },
    { internal: "投递", zhHans: "收件方式", en: "delivery method" },
    { internal: "job", zhHans: "任务", en: "task" },
]);

export interface InternalTermFamily {
    id: string;
    pattern: RegExp;
}

export const INTERNAL_TERM_FAMILIES: readonly InternalTermFamily[] = Object.freeze([
    { id: "slice", pattern: /切片|\bslices?\b/i },
    { id: "proxy_decision_read", pattern: /代决|代读/ },
    { id: "closure", pattern: /收口/ },
    { id: "orphan", pattern: /孤儿/ },
    { id: "alignment", pattern: /对齐/ },
    { id: "guard", pattern: /守卫|\bguards?\b/i },
    { id: "fallback", pattern: /兜底/ },
    { id: "slot", pattern: /槽位/ },
    { id: "delivery", pattern: /投递/ },
    { id: "write_face", pattern: /写面/ },
    { id: "principal", pattern: /\bprincipals?\b/i },
    { id: "job", pattern: /\bjobs?\b/i },
    { id: "grant", pattern: /\bgrant(?:s|ed|ing)?\b/i },
    { id: "provider", pattern: /\bproviders?\b/i },
    { id: "runtime", pattern: /运行时|\bruntime\b/i },
    // `CP` alone is an established operator abbreviation on instance-level admin pages (like
    // "API"), so it is not globally banned; the tests below pin the primary user surfaces.
    { id: "control_plane", pattern: /\bcontrol[\s-]?plane\b/i },
    { id: "working_root", pattern: /\bworking[\s_-]?root\b/i },
    { id: "wire_shape", pattern: /\bwire\b/i },
    { id: "api_type", pattern: /\bAPI[\s_-]?type\b|apiTypeId/ },
    { id: "idempotency", pattern: /幂等键(?:冲突)?|\bidempotency(?:[\s_-]?key)?\b/i },
    { id: "mxc", pattern: /\bMXC\b/ },
    { id: "mention_only", pattern: /\b(?:mention_only|PRIMARY|MEMBER|GUARD)\b/ },
    { id: "read_face", pattern: /读面|\bread[- ]face\b/i },
    { id: "contract", pattern: /契约|\bcontracts?\b/i },
    { id: "source_of_truth", pattern: /真源|\bsource of truth\b/i },
    { id: "derived_value", pattern: /派生值|\bderived value\b/i },
    { id: "raw_display", pattern: /照显/ },
    // 下面五类原先只写在单测的 BANNED 表里（普查脚本没扫），现在并进同一张表，
    // 免得「门守一套词、测试守另一套词」各自漂移。
    { id: "task_id", pattern: /task-\d+/ },
    { id: "http_endpoint", pattern: /\b(GET|POST|PUT|PATCH|DELETE)\s+\/api\// },
    {
        id: "uuid_key",
        pattern: /\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b/i,
    },
    { id: "wire_enum_none", pattern: /\bnone\b/i },
    { id: "wire_bool_true", pattern: /\btrue\s*[（(]/ },
]);

export interface InternalTermHit {
    family: string;
    match: string;
}

/** Placeholder names are identifiers, not rendered copy. */
export function maskPlaceholders(text: string): string {
    return text.replace(/{[^{}]*}/g, " ");
}

export function findInternalTerms(text: string): InternalTermHit[] {
    const visible = maskPlaceholders(text);
    const hits: InternalTermHit[] = [];
    for (const family of INTERNAL_TERM_FAMILIES) {
        const match = visible.match(family.pattern);
        if (match?.[0]) hits.push({ family: family.id, match: match[0] });
    }
    return hits;
}

export interface InternalTermWhitelistEntry {
    path: string;
    family: string;
    location: "technical-details";
    reason: string;
    ownerTask: string;
}

/** Value is zero by design: primary copy is fully cleaned. */
export const INTERNAL_TERM_WHITELIST: readonly InternalTermWhitelistEntry[] = Object.freeze([]);

export const FOLD_COPY_PATH_PATTERN = /(?:technical|diagnostic|raw)/i;

/**
 * Exact primary-copy exceptions. These are deliberately narrower than the diagnostic whitelist:
 * a path + family + matched token must all agree, so a broad regex can never exempt a whole file.
 */
export interface InternalTermCopyException {
    path: string;
    family: string;
    match: string;
    reason: string;
    ownerTask: string;
}

export const INTERNAL_TERM_COPY_EXCEPTIONS: readonly InternalTermCopyException[] = Object.freeze([
    {
        path: "onboarding.providerWizardMcpRuntimeChecking",
        family: "runtime",
        match: "运行时",
        reason: "Node.js 运行时 is the product component name in this Node.js status/install flow.",
        ownerTask: "task-2285",
    },
    {
        path: "onboarding.providerWizardMcpRuntimeLoadFailed",
        family: "runtime",
        match: "运行时",
        reason: "Node.js 运行时 names the managed component whose status could not be read.",
        ownerTask: "task-2285",
    },
    {
        path: "onboarding.providerWizardMcpRuntimeInstallTitle",
        family: "runtime",
        match: "运行时",
        reason: "Install title for the managed Node.js 运行时; it is not XH's execution service.",
        ownerTask: "task-2285",
    },
]);

/** Whitelists are valid only for explicitly folded diagnostic copy. */
export function validateWhitelist(entries: readonly InternalTermWhitelistEntry[]): string[] {
    const errors: string[] = [];
    const families = new Set(INTERNAL_TERM_FAMILIES.map((family) => family.id));
    for (const entry of entries) {
        if (!entry.path || !entry.reason || !entry.ownerTask) {
            errors.push(
                `whitelist entry is missing path/reason/ownerTask: ${entry.path || "<empty>"}`,
            );
        }
        if (entry.location !== "technical-details") {
            errors.push(`whitelist entry is not in technical details: ${entry.path}`);
        }
        if (!FOLD_COPY_PATH_PATTERN.test(entry.path)) {
            errors.push(`whitelist path is not a folded diagnostic key: ${entry.path}`);
        }
        if (!families.has(entry.family)) {
            errors.push(`whitelist family is unknown: ${entry.family}`);
        }
    }
    return errors;
}

export function validateCopyExceptions(entries: readonly InternalTermCopyException[]): string[] {
    const errors: string[] = [];
    const families = new Set(INTERNAL_TERM_FAMILIES.map((family) => family.id));
    const seen = new Set<string>();
    for (const entry of entries) {
        if (!entry.path || !entry.family || !entry.match || !entry.reason || !entry.ownerTask) {
            errors.push(
                `copy exception is missing path/family/match/reason/ownerTask: ${entry.path || "<empty>"}`,
            );
        }
        if (!families.has(entry.family)) {
            errors.push(`copy exception family is unknown: ${entry.family}`);
        }
        if (FOLD_COPY_PATH_PATTERN.test(entry.path)) {
            errors.push(
                `copy exception path is folded diagnostic; use the technical-details whitelist: ${entry.path}`,
            );
        }
        const key = `${entry.path}::${entry.family}::${entry.match}`;
        if (seen.has(key)) errors.push(`copy exception is duplicated: ${key}`);
        seen.add(key);
    }
    return errors;
}
