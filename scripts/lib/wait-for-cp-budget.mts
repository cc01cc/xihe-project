
export const WAIT_TIMEOUT_ENV = "XIHE_WAIT_FOR_CP_TIMEOUT";

export const REBUILD_TIMEOUT_ENV = "XIHE_WAIT_FOR_CP_REBUILD_TIMEOUT";

export const REUSE_BUDGET_SECONDS = 60;

export const DEFAULT_REBUILD_BUDGET_SECONDS = 240;

const REBUILD_VERDICTS = new Set(["stale", "missing", "dirty"]);

export function classifyBuildPath(freshness) {
    const status = typeof freshness?.status === "string" ? freshness.status : "";
    if (status === "fresh") return "reuse";
    if (REBUILD_VERDICTS.has(status)) return "rebuild";
    if (status === "unverified") return "reuse";
    return "rebuild";
}

function positiveSeconds(raw, name) {
    if (raw === undefined || raw === null || String(raw).trim() === "") return null;
    const text = String(raw).trim();
    if (!/^[0-9]*\.[0-9]+$|^[0-9]+(\.0*)?$/u.test(text)) {
        throw new Error(`invalid ${name}=${JSON.stringify(text)}: expected a positive number of seconds`);
    }
    const seconds = Number(text);
    if (!Number.isFinite(seconds) || seconds <= 0) {
        throw new Error(`invalid ${name}=${JSON.stringify(text)}: expected a positive number of seconds`);
    }
    return seconds;
}

export function selectWaitBudget({ env = process.env, freshness = null } = {}) {
    const path = classifyBuildPath(freshness);
    const common = positiveSeconds(env[WAIT_TIMEOUT_ENV], WAIT_TIMEOUT_ENV);
    const rebuildOnly = positiveSeconds(env[REBUILD_TIMEOUT_ENV], REBUILD_TIMEOUT_ENV);
    if (common !== null) {
        return { timeoutMs: common * 1000, seconds: common, path, source: `${WAIT_TIMEOUT_ENV} (both paths)` };
    }
    if (path === "reuse") {
        return { timeoutMs: REUSE_BUDGET_SECONDS * 1000, seconds: REUSE_BUDGET_SECONDS, path, source: "default reuse budget" };
    }
    if (rebuildOnly !== null) {
        return { timeoutMs: rebuildOnly * 1000, seconds: rebuildOnly, path, source: REBUILD_TIMEOUT_ENV };
    }
    return {
        timeoutMs: DEFAULT_REBUILD_BUDGET_SECONDS * 1000,
        seconds: DEFAULT_REBUILD_BUDGET_SECONDS,
        path,
        source: "default rebuild budget",
    };
}

export function describeBudget(budget, freshness) {
    const status = typeof freshness?.status === "string" ? freshness.status : "unknown";
    const reason = typeof freshness?.reason === "string" && freshness.reason ? freshness.reason : "no freshness verdict";
    return `build path ${budget.path} → budget ${budget.seconds.toFixed(1)}s`
        + ` (source: ${budget.source}; freshness: ${status} — ${reason})`;
}
