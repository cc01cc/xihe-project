#!/usr/bin/env node
/**
 * 产出侧与判定侧共用合同 W2 目录。
 *
 * 反证覆盖：
 *   A 默认调用解析出的目录 == 合同 W2 目录；
 *   B 显式 --evidence-dir 指向非合同目录 ⇒ exit 2，消息同时打印两个目录；
 *   C 按产出侧目录落 faces.json 后，xh-mvp-verify 的 W2 判定命中同一目录。
 *
 * 本测试不启动浏览器、不起栈；用例 C 只写夹具 faces.json + 截图占位文件。
 */
import test from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import {
    CONTRACT_PATH,
    evidenceDirFor,
    parseArgs,
} from "../webui-face-audit.mjs";
import { checkW2, parseContract } from "../mvp-verify.mjs";

const HEAD = "f7514dd0455af98c4d10b6692dc8c6c5db7f6f54";
const OLD_DIR = "2026-11-22-webui-face-audit";
const W2_FACES = [
    "auth",
    "session-list",
    "chat",
    "to",
    "members",
    "settings",
    "approval",
    "run-status",
];

function manifest() {
    return {
        task: "w2-face-audit",
        a03Head: HEAD,
        worktreeDirty: false,
        capturedAt: "2026-11-23T00:00:00.000Z",
        faces: W2_FACES.map((face) => ({
            face,
            status: "PASS",
            shot1920: `shots/${face}-1920.png`,
            shot1366: `shots/${face}-1366.png`,
            assertion: `e2e/mock/${face}.spec.ts`,
            assertionExit: 0,
            checks: [],
        })),
    };
}

function writeFaces(root, evidenceDir) {
    const dir = evidenceDirFor(root, evidenceDir);
    const body = manifest();
    mkdirSync(join(dir, "shots"), { recursive: true });
    writeFileSync(join(dir, "faces.json"), JSON.stringify(body, null, 2) + "\n", "utf8");
    for (const face of body.faces) {
        writeFileSync(join(dir, face.shot1920), "png\n", "utf8");
        writeFileSync(join(dir, face.shot1366), "png\n", "utf8");
    }
    return dir;
}

function w2Row(contractText) {
    const row = parseContract(contractText).rows.find((item) => item.id === "W2");
    assert.ok(row, "合同 §2 必须含 W2 行");
    return row;
}

test("A: 默认调用解析出的证据目录等于合同 W2 目录", () => {
    const options = parseArgs([]);
    const contractText = readFileSync(CONTRACT_PATH, "utf8");
    assert.equal(options.evidenceDir, options.contractEvidenceDir);
    assert.equal(options.evidenceDir, w2Row(contractText).evidencePaths[0].split("/").pop());
    assert.notEqual(options.evidenceDir, OLD_DIR, "默认值不得回到判定器不读取的旧目录");
});

test("B: --evidence-dir 指向非合同目录 ⇒ fail-closed 且打印两个目录", () => {
    const script = join(dirname(fileURLToPath(import.meta.url)), "..", "webui-face-audit.mjs");
    const expected = readFileSync(CONTRACT_PATH, "utf8");
    const result = spawnSync(
        process.execPath,
        [script, "--dry-run", "--evidence-dir", OLD_DIR],
        { encoding: "utf8" },
    );
    assert.equal(result.status, 2, result.stderr);
    assert.ok(result.stderr.includes(OLD_DIR), result.stderr);
    const contractDir = w2Row(expected).evidencePaths[0].split("/").pop();
    assert.ok(result.stderr.includes(contractDir), result.stderr);
});

test("B2: --cp-target-dir 含控制/私用区字符 ⇒ 启动前 fail-closed，不进入 build-info 读取", () => {
    const script = join(dirname(fileURLToPath(import.meta.url)), "..", "webui-face-audit.mjs");
    const illegal = `H:${String.fromCodePoint(0x01)}/zeotmp/x`;
    const result = spawnSync(
        process.execPath,
        [script, "--dry-run", "--cp-target-dir", illegal],
        { encoding: "utf8" },
    );
    assert.equal(result.status, 2, result.stderr);
    assert.match(result.stderr, /cp-target-dir/u);
    assert.match(result.stderr, /control or private-use/u);
});

test("C: 产出目录中的 faces.json 正是 xh-mvp-verify W2 判定读取的目录", (t) => {
    const root = mkdtempSync(join(tmpdir(), "w2-evidence-dir-"));
    t.after(() => rmSync(root, { recursive: true, force: true }));
    const contractText = readFileSync(CONTRACT_PATH, "utf8");
    const outputDir = parseArgs([], CONTRACT_PATH).evidenceDir;
    writeFaces(root, outputDir);

    // checkW2 is HEAD-bound: without an injected headState it answers NO_HEAD ⇒ UNMEASURED.
    // This case proves the produced directory is the one W2 reads, so inject the same headState.
    const headState = { head: HEAD, error: null };
    const result = checkW2(w2Row(contractText), root, headState);
    assert.equal(result.result, "PASS", result.reason);
    assert.equal(result.evidence[0], evidenceDirFor(root, outputDir));

    // 反向：同一份 faces.json + 已前移的 HEAD ⇒ 必须判过期，而不是继续 PASS。
    const stale = checkW2(w2Row(contractText), root, {
        head: "0123456789abcdef0123456789abcdef01234567",
        error: null,
    });
    assert.notEqual(stale.result, "PASS", "a03Head 与现行 HEAD 不同时不得放行");

    const decoyRoot = mkdtempSync(join(tmpdir(), "w2-evidence-decoy-"));
    t.after(() => rmSync(decoyRoot, { recursive: true, force: true }));
    writeFaces(decoyRoot, OLD_DIR);
    const decoy = checkW2(w2Row(contractText), decoyRoot, headState);
    assert.equal(decoy.result, "UNMEASURED", "写进旧目录必须仍被判为无证据");
});
