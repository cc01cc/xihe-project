/**
 * Pre-bind guard for the isolated host-E2E services.
 *
 * Measured failure shape (2026-12-08): a rerun binds `xihe-runtime` to a port
 * the previous round still held, and the only signal is the OS message
 * "only one usage of each socket address is normally permitted" (os error
 * 10048). That is undiagnosable from the log alone and costs a whole
 * 10–25 minute stack boot.
 *
 * This module answers one question: is a TCP port bindable right now? The
 * caller passes the port; the module owns the probe and returns a typed
 * verdict so the runner can name the port and the owner (when known).
 */

import { connect as connectTcp } from "node:net";

export type PortBindState =
    | { state: "free" }
    | { state: "in-use"; port: number }
    | { state: "unknown"; port: number; reason: string };

/**
 * Probe one port by attempting a TCP connect. A successful connect means a
 * listener owns it. `ECONNREFUSED` is the positive "nobody is listening"
 * signal on both Windows and POSIX; anything else (timeout, ACL) is reported
 * as `unknown` rather than optimistically treated as free.
 */
export function probePortBindable(port: number, timeoutMs = 500): Promise<PortBindState> {
    return new Promise((resolve) => {
        if (!Number.isInteger(port) || port <= 0) {
            resolve({ state: "unknown", port, reason: "invalid port" });
            return;
        }
        const socket = connectTcp({ host: "127.0.0.1", port });
        let settled = false;
        const finish = (verdict: PortBindState) => {
            if (settled) return;
            settled = true;
            socket.destroy();
            resolve(verdict);
        };
        socket.setTimeout(timeoutMs, () => {
            finish({ state: "unknown", port, reason: `probe timeout after ${timeoutMs}ms` });
        });
        socket.once("connect", () => finish({ state: "in-use", port }));
        socket.once("error", (error: NodeJS.ErrnoException) => {
            if (error.code === "ECONNREFUSED") {
                finish({ state: "free" });
                return;
            }
            finish({
                state: "unknown",
                port,
                reason: `${error.code ?? "error"}: ${error.message}`,
            });
        });
    });
}

/**
 * Check a set of ports and return the ones already owned by a listener.
 * Intended for a fail-fast pre-bind gate: callers should refuse to start a
 * service whose port is not free instead of letting the child die with a
 * platform-specific bind error.
 */
export async function findPortsInUse(
    ports: Array<{ name: string; port: number }>,
    timeoutMs = 500,
): Promise<Array<{ name: string; port: number }>> {
    const verdicts = await Promise.all(
        ports.map(async (entry) => ({
            ...entry,
            verdict: await probePortBindable(entry.port, timeoutMs),
        })),
    );
    return verdicts
        .filter((entry) => entry.verdict.state === "in-use")
        .map(({ name, port }) => ({ name, port }));
}
