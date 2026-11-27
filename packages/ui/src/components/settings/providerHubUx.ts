import type { ProviderConnection } from "../../types/providerConnection";
import type { CredentialSummary } from "../../types";
import { presentCauseError, problemDetailText } from "../../lib/errorMessages";

/** vue-i18n 的 `t` 与本模块只需要的最窄签名（避免把 Composer 的整套重载带进来）。 */
export type Translate = (key: string, named?: Record<string, unknown>) => string;

/**
 * task-1024：连接列表/详情的展示词表。
 *
 * <p>从 `ProviderHub.vue`（2844 行的存量热点）迁出，避免本卡新增行为继续把该文件涨大；
 * 函数签名与返回值逐项不变，模板调用点无需改写。</p>
 */
export function createProviderHubLabels(t: Translate) {
    function statusLabel(status: ProviderConnection["status"]): string {
        return {
            READY: t("settings.providerHub.statusReady"),
            VERIFYING: t("settings.providerHub.statusVerifying"),
            INVALID_CREDENTIALS: t("settings.providerHub.statusInvalidCredentials"),
            UNREACHABLE: t("settings.providerHub.statusUnreachable"),
            DISABLED: t("settings.providerHub.statusDisabled"),
            UNVERIFIED: t("settings.providerHub.statusUnverified"),
        }[status];
    }

    /* READY 用 -700 而非 -600：-600 对 --background 达不到正文 4.5:1（读数见证据包
       internal/A03-xihe/evidence/2026-11-17-ui-contrast-probe/，本注释不复制读数 D-1767）。
       本状态值落在纯 --background/--card 面（详情 dd 与其外的卡面 chip 同底），不是自身 tint，
       故按 WorkspaceView.vue:603 同口径取 -700；深色侧 -400 不变。 */
    function statusClass(status: ProviderConnection["status"]): string {
        if (status === "READY") return "text-emerald-700 dark:text-emerald-400";
        if (status === "VERIFYING") return "text-amber-600 dark:text-amber-400";
        if (status === "INVALID_CREDENTIALS" || status === "UNREACHABLE")
            return "text-red-600 dark:text-red-400";
        return "text-muted-foreground";
    }

    function formatVerifiedAt(value?: string | null): string {
        if (!value) return t("settings.providerHub.neverVerified");
        const time = new Date(value);
        if (Number.isNaN(time.getTime())) return t("settings.providerHub.neverVerified");
        const diff = Date.now() - time.getTime();
        if (diff < 60_000) return t("settings.providerHub.justVerified");
        if (diff < 3_600_000)
            return t("settings.providerHub.minutesAgo", { count: Math.floor(diff / 60_000) });
        if (diff < 86_400_000)
            return t("settings.providerHub.hoursAgo", { count: Math.floor(diff / 3_600_000) });
        return t("settings.providerHub.daysAgo", { count: Math.floor(diff / 86_400_000) });
    }

    function shortFingerprint(value: string): string {
        const trimmed = value.trim();
        return trimmed.length > 12 ? trimmed.slice(0, 12) + "…" : trimmed;
    }

    /** 下拉行文案：label · 指纹前段 · revision（卡面 A-① 要求三项都看得见）。 */
    function credentialOptionLabel(credential: CredentialSummary): string {
        const parts = [credential.label];
        if (credential.fingerprint) parts.push(shortFingerprint(credential.fingerprint));
        parts.push("rev " + credential.revision);
        return parts.join(" · ");
    }

    return { statusLabel, statusClass, formatVerifiedAt, credentialOptionLabel };
}

/** 同 Provider 的连接数：只有 ≥2 条时才需要在列表行里加判别信息，单条不加噪。 */
export function sameProviderConnectionCount(
    connections: ProviderConnection[],
    providerId: string,
): number {
    return connections.filter((connection) => connection.providerId === providerId).length;
}

/**
 * task-1024（F19）：同 Provider 多连接时，列表行除 label 外必须再给一项可判别信息。
 * 优先用 baseUrl 主机（用户真正用来区分连接的东西），取不到再退回凭据来源。
 */
export function connectionDiscriminator(t: Translate, connection: ProviderConnection): string {
    const raw = connection.baseUrl?.trim() ?? "";
    if (raw) {
        try {
            const host = new URL(raw).host;
            if (host) return host;
        } catch {
            // 非绝对 URL：退回原文，仍比 label 多一项可判别信息
            return raw;
        }
        return raw;
    }
    if (connection.credentialId) return t("settings.providerHub.credentialBindMode");
    return connection.hasKey
        ? t("settings.providerHub.credentialInlineMode")
        : t("settings.providerHub.credentialMissing");
}

const VERIFY_DETAIL_MAX_LENGTH = 120;

/**
 * task-1024：验证失败 toast 的**唯一**取文案方式。
 *
 * <p>本地化文案仍走 `lib/errorMessages` 的 `presentCauseError`（未知码回退本面文案，
 * 不把英文码当主文案）；另把运维定位必需的两件东西补在括号里：HTTP 状态 + 稳定 code。
 * 后端 `detail` 只取首行并截到 120 字符，避免把整段英文堆进瞬时 toast。</p>
 */
export function verifyFailureText(t: Translate, cause: unknown, fallback: string): string {
    const presentation = presentCauseError(t, cause, fallback);
    const copy = presentation.copy === t("errors.unknownCode") ? fallback : presentation.copy;
    const problem = (cause as { problem?: { status?: unknown; code?: unknown } } | null | undefined)
        ?.problem;
    const status = typeof problem?.status === "number" ? problem.status : null;
    const code =
        typeof problem?.code === "string" && problem.code.trim()
            ? problem.code.trim()
            : presentation.code;
    const meta = [code, status === null ? null : `HTTP ${status}`].filter(Boolean).join(" · ");
    // 「只取首行」：先把 detail 截到第一行，再交给统一的单行化/120 字符截断。
    const rawDetail = (cause as { problem?: { detail?: unknown } } | null | undefined)?.problem
        ?.detail;
    const firstLine = typeof rawDetail === "string" ? rawDetail.split(/\r?\n/, 1)[0] : "";
    const detail = firstLine
        ? problemDetailText({ problem: { detail: firstLine } }, "", VERIFY_DETAIL_MAX_LENGTH)
        : "";
    const head = meta ? `${copy}（${meta}）` : copy;
    return detail ? `${head}：${detail}` : head;
}

export interface VerifyTimeoutWatcher {
    clear(connectionId: string): void;
    clearAll(): void;
    watch(
        connectionId: string,
        statusOf: (connectionId: string) => ProviderConnection["status"] | undefined,
        onTimeout: (connectionId: string) => void,
    ): void;
}

/**
 * task-1024：验证进入 VERIFYING 后必须有终态 —— 超时仍未落 READY/失败即回调。
 * 定时器按连接 id 管理，重试与卸载都要清掉。
 */
export function createVerifyTimeoutWatcher(timeoutMs = 15_000): VerifyTimeoutWatcher {
    const handles = new Map<string, ReturnType<typeof setTimeout>>();

    function clear(connectionId: string) {
        const handle = handles.get(connectionId);
        if (handle === undefined) return;
        clearTimeout(handle);
        handles.delete(connectionId);
    }

    return {
        clear,
        clearAll() {
            for (const connectionId of handles.keys()) clear(connectionId);
        },
        watch(connectionId, statusOf, onTimeout) {
            clear(connectionId);
            if (statusOf(connectionId) !== "VERIFYING") return;
            handles.set(
                connectionId,
                setTimeout(() => {
                    handles.delete(connectionId);
                    onTimeout(connectionId);
                }, timeoutMs),
            );
        },
    };
}
