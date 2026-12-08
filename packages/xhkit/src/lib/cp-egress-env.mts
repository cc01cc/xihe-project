/**
 * The CP provider egress allowlist an isolated host-E2E run must carry.
 *
 * Why this exists: the e2e profile opens `cp.egress.allow-loopback`, but
 * `cp.egress.allowed-hosts` still defaults to empty. OutboundUrlPolicy then
 * rejects every provider connection — including the fake LLM origin the
 * harness itself creates — with `host:port is not in the configured
 * allowlist`. Deriving the list from the run's own ports keeps the gate
 * fail-closed in production while making the fixture lane self-consistent.
 *
 * The caller passes explicit values; this module reads no process.env and
 * resolves no DNS, so it stays unit-testable without a stack.
 */

export interface CpEgressOptions {
    fakeLlmPort?: number | string;
    realApiBase?: string;
    extraOrigins?: string[];
}

export function cpEgressAllowedHosts({
    fakeLlmPort = undefined,
    realApiBase = undefined,
    extraOrigins = [],
}: CpEgressOptions = {}): string {
    const entries = [];
    const port = Number(fakeLlmPort);
    if (Number.isInteger(port) && port > 0) {
        entries.push(`http://127.0.0.1:${port}`);
        entries.push(`http://localhost:${port}`);
    }
    const realOrigin = originOf(realApiBase);
    if (realOrigin) entries.push(realOrigin);
    for (const value of extraOrigins ?? []) {
        const origin = originOf(value);
        if (origin && !entries.includes(origin)) entries.push(origin);
    }
    return [...new Set(entries)].join(",");
}

/**
 * Lane-level wrapper: which endpoints this run will actually reach.
 *
 * A real-key lane skips the fake fixtures entirely, so it must advertise the
 * real provider origin only. Every other lane still goes through the fake LLM
 * origin — `mock` included, which is the case that shipped broken: the earlier
 * `missing|mock` exclusion left the mock lane's own fake connection outside
 * the allowlist.
 */
export function cpEgressAllowedHostsForLane({
    realKey = "",
    fakeLlmPort = undefined,
    realApiBase = undefined,
    extraOrigins = [],
}: CpEgressOptions & { realKey?: string } = {}): string {
    return cpEgressAllowedHosts({
        fakeLlmPort: realKey ? undefined : fakeLlmPort,
        realApiBase: realKey ? realApiBase : undefined,
        extraOrigins,
    });
}

/**
 * Reduce an absolute http(s) URL to its origin. Anything else (blank,
 * relative, unsupported scheme, credentials in the URL) is rejected rather
 * than guessed: a malformed entry would abort CP startup in
 * OutboundUrlPolicy.parseEndpointRules.
 */
function originOf(value: string | undefined): string | null {
    const text = typeof value === "string" ? value.trim() : "";
    if (!text) return null;
    let url;
    try {
        url = new URL(text);
    } catch {
        return null;
    }
    if (url.protocol !== "http:" && url.protocol !== "https:") return null;
    if (!url.hostname || url.username || url.password) return null;
    const port = url.port || (url.protocol === "https:" ? "443" : "80");
    return `${url.protocol}//${url.hostname}:${port}`;
}
