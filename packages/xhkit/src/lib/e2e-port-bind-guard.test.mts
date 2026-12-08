/**
 * e2e-port-bind-guard: prove the verdict table without booting a stack.
 *
 * The real defect is a bind collision that surfaces only as an OS error
 * (`os error 10048` on Windows) after the child process starts. These cases
 * pin the two states the runner acts on — free vs in-use — plus the refusal
 * to guess when the probe cannot decide.
 */
import assert from "node:assert/strict";
import { createServer } from "node:net";
import { test } from "node:test";

import {
    chooseBindablePortBase,
    findPortsInUse,
    probePortBindByBinding,
    probePortBindable,
} from "./e2e-port-bind-guard.mts";

async function withListener<T>(fn: (port: number) => Promise<T>): Promise<T> {
    const server = createServer();
    await new Promise<void>((resolve, reject) => {
        server.once("error", reject);
        // Bind the wildcard address: that is what the lane's services use, and
        // a loopback-only listener would not block them (nor this probe).
        server.listen(0, "0.0.0.0", () => resolve());
    });
    const address = server.address();
    assert.ok(address && typeof address === "object", "listener must expose a port");
    try {
        return await fn(address.port);
    } finally {
        await new Promise<void>((resolve) => server.close(() => resolve()));
    }
}

async function findFreePort(): Promise<number> {
    const server = createServer();
    await new Promise<void>((resolve, reject) => {
        server.once("error", reject);
        server.listen(0, "127.0.0.1", () => resolve());
    });
    const address = server.address();
    assert.ok(address && typeof address === "object");
    const port = address.port;
    await new Promise<void>((resolve) => server.close(() => resolve()));
    return port;
}

test("an owned listener is reported in-use", async () => {
    await withListener(async (port) => {
        const verdict = await probePortBindable(port);
        assert.deepEqual(verdict, { state: "in-use", port });
    });
});

test("a closed listener is reported free (ECONNREFUSED is the positive signal)", async () => {
    const port = await findFreePort();
    assert.deepEqual(await probePortBindable(port), { state: "free" });
});

test("bind probe matches a real listener (the connect probe can miss it)", async () => {
    await withListener(async (port) => {
        assert.deepEqual(await probePortBindByBinding(port), { state: "in-use", port });
    });
});

test("bind probe reports a closed port free", async () => {
    const port = await findFreePort();
    assert.deepEqual(await probePortBindByBinding(port), { state: "free" });
});

test("invalid ports are unknown, never silently free", async () => {
    assert.deepEqual(await probePortBindable(0), {
        state: "unknown",
        port: 0,
        reason: "invalid port",
    });
});

test("findPortsInUse names only the occupied ports", async () => {
    await withListener(async (occupied) => {
        const free = await findFreePort();
        const result = await findPortsInUse([
            { name: "runtime", port: occupied },
            { name: "ui", port: free },
        ]);
        assert.deepEqual(result, [{ name: "runtime", port: occupied }]);
    });
});

test("chooseBindablePortBase skips a block whose service offset is occupied", async () => {
    const base = await chooseBindablePortBase({
        seed: "deterministic",
        offsets: [0, 1, 2, 3, 4, 10, 11, 12],
        portMin: 30_000,
        portMax: 30_100,
        probe: async (port) => {
            if (port === 30_001) return { state: "in-use", port };
            return { state: "free" };
        },
    });
    assert.ok(base >= 30_000 && base <= 30_100);
    // The walker must not pick a block that contains the occupied offset.
    assert.ok(!(base === 30_000 || base === 30_001));
});

test("chooseBindablePortBase never returns an OS-excluded port", async () => {
    const seen: number[] = [];
    const base = await chooseBindablePortBase({
        seed: "excluded",
        excluded: [30_010],
        offsets: [0, 10],
        portMin: 30_000,
        portMax: 30_100,
        probe: async (port) => {
            seen.push(port);
            return { state: "free" };
        },
    });
    assert.ok(base >= 30_000 && base <= 30_100);
    assert.ok(!seen.includes(30_010), "excluded ports must never be probed");
    assert.notEqual(
        base,
        30_000,
        "block whose offset collides with an excluded port must be skipped",
    );
});

test("chooseBindablePortBase escapes a wide reserved range instead of giving up", async () => {
    // Measured shape (2026-12-08): a workstation had 879 of 2111 bases reserved
    // by proxy/virtual adapters that `netsh` does not list. The walk must keep
    // looking past a large pinned cluster rather than fail after a short cap.
    const reserved = new Set<number>();
    for (let port = 31_000; port <= 31_180; port += 1) reserved.add(port);
    const base = await chooseBindablePortBase({
        seed: "wide-reserved-cluster",
        offsets: [0, 1, 2, 3, 4, 10, 11, 12],
        portMin: 31_000,
        portMax: 31_400,
        maxCandidates: 256,
        probe: async (port) =>
            reserved.has(port) ? { state: "in-use", port } : { state: "free" },
    });
    assert.ok(base > 31_180, `walker stopped inside the reserved cluster: ${base}`);
    for (const offset of [0, 1, 2, 3, 4, 10, 11, 12]) {
        assert.ok(!reserved.has(base + offset), `block ${base} overlaps a reserved port`);
    }
});

test("chooseBindablePortBase sweeps the range when the hash neighbourhood is pinned", async () => {
    // Measured shape: the reserved cluster sat above the hash origin and covered every
    // candidate the capped alternating walk would try, while the low end was still free.
    const origin = 32_000 + (Math.abs(hash32("pinned-neighbourhood")) % 401);
    const reservedBelow = Math.max(32_000, origin - 200);
    const reserved = new Set<number>();
    for (let port = reservedBelow; port <= 32_400; port += 1) reserved.add(port);
    const base = await chooseBindablePortBase({
        seed: "pinned-neighbourhood",
        offsets: [0, 1, 2, 3, 4, 10, 11, 12],
        portMin: 32_000,
        portMax: 32_400,
        maxCandidates: 16,
        probe: async (port) =>
            reserved.has(port) ? { state: "in-use", port } : { state: "free" },
    });
    assert.ok(base < reservedBelow, `sweep must return the free low end, got ${base}`);
});

/** Mirror of the guard's hash so the case above pins the cluster around the same origin. */
function hash32(input: string): number {
    let hash = 0;
    for (let index = 0; index < input.length; index += 1) {
        hash = (hash * 31 + input.charCodeAt(index)) | 0;
    }
    return hash;
}
