import assert from "node:assert/strict";
import test from "node:test";
import { spawnSync } from "node:child_process";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";

import {
    GATE_STAGES,
    HOST_STAGES,
    L2_COMMANDS,
    STAGE_COMMANDS,
    STAGE_ORDER,
} from "../../src/l2.mts";

test("l2 stages is exposed as a package-owned command", () => {
    assert.equal(L2_COMMANDS.stages?.script, "l2/stages.mts");
});

test("stage order, gates, host stages, and commands share one definition", () => {
    assert.deepEqual(
        Object.keys(STAGE_COMMANDS).sort(),
        [...STAGE_ORDER].sort(),
    );
    assert.deepEqual([...STAGE_ORDER], [...GATE_STAGES, ...HOST_STAGES]);
    for (const name of STAGE_ORDER) {
        const argv = STAGE_COMMANDS[name];
        assert.ok(argv.length > 0, `${name} 缺少命令`);
        assert.equal(argv[0], "mise");
        assert.equal(argv[1], "run");
    }
});

test("consumers read the executable entry and get the same six stages", () => {
    const root = resolve(fileURLToPath(new URL(".", import.meta.url)), "../../../..");
    const result = spawnSync(
        process.execPath,
        ["packages/xhkit/src/cli.mts", "l2", "stages", "--json"],
        { cwd: root, encoding: "utf8", windowsHide: true },
    );
    assert.equal(result.status, 0, result.stderr);
    const payload = JSON.parse(result.stdout);
    assert.deepEqual(payload.order, [...STAGE_ORDER]);
    assert.deepEqual(payload.host, [...HOST_STAGES]);
    assert.deepEqual(payload.gates, [...GATE_STAGES]);
});
