/**
 * 隔离 Postgres 查询/UUID 夹具的唯一实现。
 *
 * <p>由 agent-spawn-caller / workspace-agent-management 两个 spec 家族共用；
 * 两边原本各抄一份 `UUID_PATTERN`、`requireUuid`、`queryIsolatedPostgres`、`scalarCount`。
 * 错误文案保持逐字不变：默认值为 host 栈那份，另一份由调用方经可选参数传入。</p>
 */
import { execFileSync } from "node:child_process";
import { LONG_TIMEOUT_MS } from "../timeouts";

export const UUID_PATTERN =
    /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

export function requireUuid(
    value: string,
    message = "Expected a UUID from the isolated host stack",
): string {
    if (!UUID_PATTERN.test(value)) throw new Error(message);
    return value;
}

export function queryIsolatedPostgres(sql: string): string {
    const container = process.env.XIHE_E2E_PG_CONTAINER,
        database = process.env.XIHE_E2E_PG_DATABASE;
    const user = process.env.XIHE_E2E_PG_USER;
    if (!container || !database || !user) {
        throw new Error(
            "isolated Postgres fixture metadata is unavailable; run through scripts/e2e-host.mjs",
        );
    }
    return execFileSync(
        process.platform === "win32" ? "docker.exe" : "docker",
        ["exec", container, "psql", "-X", "-A", "-t", "-U", user, "-d", database, "-c", sql],
        { encoding: "utf8", timeout: LONG_TIMEOUT_MS, windowsHide: true },
    ).trim();
}

export function scalarCount(sql: string, expected = "Expected an isolated Postgres count"): number {
    const value = queryIsolatedPostgres(sql);
    if (!/^\d+$/.test(value)) throw new Error(`${expected}, received: ${value}`);
    return Number(value);
}
