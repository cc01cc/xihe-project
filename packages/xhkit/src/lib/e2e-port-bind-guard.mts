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

import { connect as connectTcp, createServer } from "node:net";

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
 * Authoritative bindability probe.
 *
 * The TCP-connect probe above can report `free` while the port is still
 * unbindable: a listener can hold a wildcard/specific address family that a
 * loopback connect does not reach, and connect never observes a port that is
 * merely reserved without a listener. Twice on 2026-12-08 that gap produced
 * "probe says free, child dies with EADDRINUSE". This probe actually binds
 * the same wildcard address the fixtures/services use and immediately closes.
 *
 * On Windows, a socket in TIME_WAIT does not block a subsequent bind with
 * SO_REUSEADDR (Node default for servers), so a successful bind here is a
 * real green light.
 */
export function probePortBindByBinding(port: number, timeoutMs = 500): Promise<PortBindState> {
    return new Promise((resolve) => {
        if (!Number.isInteger(port) || port <= 0) {
            resolve({ state: "unknown", port, reason: "invalid port" });
            return;
        }
        const server = createServer();
        let settled = false;
        const finish = (verdict: PortBindState) => {
            if (settled) return;
            settled = true;
            server.close(() => resolve(verdict));
        };
        const timer = setTimeout(
            () => finish({ state: "unknown", port, reason: `bind timeout after ${timeoutMs}ms` }),
            timeoutMs,
        );
        server.once("error", (error: NodeJS.ErrnoException) => {
            clearTimeout(timer);
            if (error.code === "EADDRINUSE") {
                settled = true;
                resolve({ state: "in-use", port });
                return;
            }
            finish({
                state: "unknown",
                port,
                reason: `${error.code ?? "error"}: ${error.message}`,
            });
        });
        server.listen(port, "0.0.0.0", () => {
            clearTimeout(timer);
            finish({ state: "free" });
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

/**
 * Pick a port block that is fully bindable right now.
 *
 * The host lane derives every service port from one base (`base + 0..4`
 * and fixtures at `+10..12`). A single occupied port inside that block
 * poisons the whole run, and the failure only appears after the children
 * start (`os error 10048` / Vite `Port … already in use`). Walk deterministically
 * from the hashed base, testing every offset the lane uses, and return the
 * first block where all of them are free.
 */
export async function chooseBindablePortBase({
    seed,
    excluded = [],
    offsets,
    portMin,
    portMax,
    probe = probePortBindable,
    maxCandidates = Number.POSITIVE_INFINITY,
}: {
    seed: string;
    excluded?: number[];
    offsets: number[];
    portMin: number;
    portMax: number;
    probe?: (port: number, timeoutMs?: number) => Promise<PortBindState>;
    maxCandidates?: number;
}): Promise<number> {
    const excludedSet = new Set(excluded);
    const width = Math.max(...offsets) + 1;
    const span = portMax - width + 1 - portMin;
    if (span <= 0) throw new Error(`no room for a ${width}-port block in ${portMin}-${portMax}`);
    const first = portMin + (Math.abs(hash32(seed)) % (span + 1));
    const probeBlock = async (base: number): Promise<boolean> => {
        let usable = true;
        for (const offset of offsets) {
            const port = base + offset;
            if (excludedSet.has(port)) {
                usable = false;
                break;
            }
            const verdict = await probe(port);
            if (verdict.state !== "free") {
                usable = false;
                break;
            }
        }
        return usable;
    };
    // Pass 1: alternate around the hash origin. This keeps the common case cheap and
    // deterministic, and handles a handful of pinned blocks near the origin.
    for (let step = 0; step <= span && step < maxCandidates; step += 1) {
        const signed = step === 0 ? 0 : Math.ceil(step / 2) * (step % 2 === 1 ? 1 : -1);
        const base = portMin + ((first - portMin + signed + (span + 1)) % (span + 1));
        if (await probeBlock(base)) return base;
    }
    // Pass 2: a workstation can reserve one huge contiguous cluster that swallows every
    // candidate around the hash origin. Measured 2026-12-08: 879 of 2111 bases here were
    // reserved by proxy/virtual adapters and the cluster sat above the hash origin, so the
    // 256-candidate walk never reached the free low end. Sweep the whole range from portMin
    // before declaring the lane impossible; early-exit on the first usable block.
    for (let base = portMin; base <= portMin + span; base += 1) {
        if (await probeBlock(base)) return base;
    }
    throw new Error(`no fully bindable ${width}-port block in ${portMin}-${portMax}`);
}

/** Deterministic 32-bit hash, matching e2e-host's existing hashString semantics. */
function hash32(input: string): number {
    let hash = 0;
    for (let index = 0; index < input.length; index += 1) {
        hash = (hash * 31 + input.charCodeAt(index)) | 0;
    }
    return hash;
}
