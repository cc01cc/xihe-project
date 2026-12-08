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

import { findPortsInUse, probePortBindable } from "./e2e-port-bind-guard.mts";

async function withListener<T>(fn: (port: number) => Promise<T>): Promise<T> {
    const server = createServer();
    await new Promise<void>((resolve, reject) => {
        server.once("error", reject);
        server.listen(0, "127.0.0.1", () => resolve());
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
