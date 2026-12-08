import assert from "node:assert/strict";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { spawn } from "node:child_process";
import { once } from "node:events";
import test from "node:test";

import {
    CLEANUP_STEPS,
    SECOND_SIGNAL_EXIT_CODE,
    SIGNAL_EXIT_CODE,
    WATCHDOG_EXIT_CODE,
    cleanupSequence,
    createWatchdog,
    installSignalShutdown,
    parseWatchdogMinutes,
} from "../../src/l2/host-watchdog.mts";

const helperUrl = pathToFileURL(
    fileURLToPath(new URL("../../src/l2/host-watchdog.mts", import.meta.url)),
).href;

test("watchdog arms one timer, can be disarmed, and fires without sleeping", () => {
    let scheduled: (() => void) | null = null;
    let scheduledMs = 0;
    let cleared = 0;
    const fired: number[] = [];
    const watchdog = createWatchdog({
        timeoutMs: 60_000,
        onTimeout: ({ timeoutMs }) => fired.push(timeoutMs),
        setTimeoutFn: ((callback: () => void, ms: number) => {
            scheduled = callback;
            scheduledMs = ms;
            return { unref() {} } as unknown as ReturnType<typeof setTimeout>;
        }) as typeof setTimeout,
        clearTimeoutFn: (() => {
            cleared += 1;
        }) as typeof clearTimeout,
    });
    assert.equal(watchdog.arm(), true);
    assert.equal(watchdog.arm(), false);
    assert.equal(scheduledMs, 60_000);
    assert.ok(scheduled);
    (scheduled as () => void)();
    assert.deepEqual(fired, [60_000]);
    assert.equal(watchdog.fired, true);
    watchdog.disarm();
    assert.equal(cleared, 0);
});

test("watchdog minutes are validated and zero means off only when absent", () => {
    assert.equal(parseWatchdogMinutes(""), null);
    assert.equal(parseWatchdogMinutes("30"), 30);
    assert.throws(() => parseWatchdogMinutes("0"));
    assert.throws(() => parseWatchdogMinutes("-1"));
    assert.throws(() => parseWatchdogMinutes("241"));
});

test("watchdog timeout terminates a live child process", async () => {
    const child = spawn(process.execPath, ["-e", "setInterval(() => {}, 1000)"], {
        stdio: "ignore",
        windowsHide: true,
    });
    const exit = once(child, "exit");
    const watchdog = createWatchdog({
        timeoutMs: 50,
        onTimeout: () => child.kill("SIGKILL"),
    });
    assert.equal(watchdog.arm(), true);
    const [code, signal] = await exit;
    assert.ok(code !== null || signal !== null);
});

test("cleanup order reclaims PG before the data root and ends with state", () => {
    const sequence = cleanupSequence("watchdog");
    assert.deepEqual(sequence.slice(0, CLEANUP_STEPS.length), [...CLEANUP_STEPS]);
    assert.ok(sequence.includes("postgres-down-volumes"));
    assert.ok(sequence.includes("recycle-data-root"));
    assert.ok(sequence.indexOf("postgres-down-volumes") < sequence.indexOf("recycle-data-root"));
    assert.equal(sequence.at(-1), "reason:watchdog");
});

test("fake process receives SIGINT/SIGTERM once and a second signal is an escalation", async () => {
    const listeners = new Map<string, () => void>();
    const cleaned: string[] = [];
    const exits: number[] = [];
    const forced: number[] = [];
    installSignalShutdown({
        isPersistent: false,
        processRef: {
            once(event: string, listener: () => void) {
                listeners.set(event, listener);
                return this;
            },
            on() {
                return this;
            },
        } as never,
        cleanup: (reason) => {
            cleaned.push(reason);
        },
        exit: (code) => exits.push(code),
        forceExit: (code) => forced.push(code),
    });
    assert.ok(listeners.get("SIGINT"));
    assert.ok(listeners.get("SIGTERM"));
    listeners.get("SIGINT")?.();
    await Promise.resolve();
    await Promise.resolve();
    assert.deepEqual(cleaned, ["SIGINT"]);
    assert.deepEqual(exits, [SIGNAL_EXIT_CODE]);
    listeners.get("SIGTERM")?.();
    assert.deepEqual(forced, [SECOND_SIGNAL_EXIT_CODE]);
});

test("persistent stacks exit without cleanup", async () => {
    const listeners = new Map<string, () => void>();
    let cleaned = false;
    const exits: number[] = [];
    installSignalShutdown({
        isPersistent: true,
        processRef: {
            once(event: string, listener: () => void) {
                listeners.set(event, listener);
                return this;
            },
            on() {
                return this;
            },
        } as never,
        cleanup: () => {
            cleaned = true;
        },
        exit: (code) => exits.push(code),
    });
    listeners.get("SIGTERM")?.();
    assert.equal(cleaned, false);
    assert.deepEqual(exits, [SIGNAL_EXIT_CODE]);
});

test("a real child process runs the SIGINT and SIGTERM handler path", async () => {
    const dir = await mkdtemp(join(tmpdir(), "xh-watchdog-"));
    try {
        const fixture = join(dir, "signal-fixture.mjs");
        await writeFile(
            fixture,
            [
                "import { appendFileSync } from 'node:fs';",
                "const { installSignalShutdown } = await import(process.env.HELPER_URL);",
                "const marker = process.env.MARKER;",
                "const signal = process.env.SIGNAL;",
                "installSignalShutdown({",
                "  isPersistent: false,",
                "  cleanup: (reason) => appendFileSync(marker, reason + '\\n'),",
                "  exit: (code) => process.exit(code),",
                "});",
                "process.emit(signal);",
                "setInterval(() => {}, 1000);",
            ].join("\n"),
            "utf8",
        );
        for (const signal of ["SIGINT", "SIGTERM"]) {
            const marker = join(dir, `${signal}.txt`);
            const child = spawn(process.execPath, [fixture], {
                env: { ...process.env, HELPER_URL: helperUrl, MARKER: marker, SIGNAL: signal },
                stdio: "ignore",
                windowsHide: true,
            });
            const [code] = await once(child, "exit");
            assert.equal(code, SIGNAL_EXIT_CODE);
            assert.equal((await readFile(marker, "utf8")).trim(), signal);
        }
    } finally {
        await rm(dir, { recursive: true, force: true });
    }
});

test("watchdog exit code is distinct from signal exit codes", () => {
    assert.equal(WATCHDOG_EXIT_CODE, 124);
    assert.equal(SIGNAL_EXIT_CODE, 130);
    assert.equal(SECOND_SIGNAL_EXIT_CODE, 137);
});

