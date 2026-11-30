#!/usr/bin/env node
/**
 * check-standalone.test.mjs — task-1321
 *
 * 只测第 4 闸的 parentRef 判据（`scanForbiddenPaths`），不跑 `git archive` 那条 20s 流程。
 * 门本体主动导出了 `scanForbiddenPaths` 就是为了这类隔离反证（task-1177 的原话）。
 *
 * 三组：
 *   1. `../internal/A03-xihe/scripts/x.mjs`（中间夹目录）⇒ 必须判红（task-1321 修的洞）
 *   2. `../scripts/x.mjs`（原形状）⇒ 保持原语义：目标不在仓内判红、在仓内放行
 *   3. 任意目录深度的 `../../.../scripts/x.mjs` ⇒ 同样只按「目标在不在仓内」判
 *
 * 跑法：node --test scripts/check-standalone.test.mjs
 */
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import test, { describe } from "node:test";

import { scanForbiddenPaths } from "./check-standalone.mts";

const HOST_DIR = "packages/ui";

/** 建一个最小 root：`<root>/packages/ui/probe.mjs` 里放一行引用。 */
function withTree({ line, targets = [] }, fn) {
  const root = mkdtempSync(join(tmpdir(), "standalone-test-"));
  try {
    mkdirSync(join(root, HOST_DIR), { recursive: true });
    for (const t of targets) {
      const p = join(root, t);
      mkdirSync(join(p, ".."), { recursive: true });
      writeFileSync(p, "// fixture\n");
    }
    writeFileSync(join(root, HOST_DIR, "probe.mjs"), `${line}\n`);
    return fn(root);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

const refLines = (found, target) => found.filter((v) => v.includes(target));

describe("task-1321：中间夹目录的跨仓引用必须判红", () => {
  test("`../internal/A03-xihe/scripts/x.mjs` ⇒ 1 violation", () => {
    const found = withTree(
      { line: 'run = "node ../internal/A03-xihe/scripts/check-retired-surfaces.mjs"' },
      (root) => scanForbiddenPaths(root),
    );

    assert.equal(found.length, 1, `实际: ${JSON.stringify(found)}`);
    // 从 packages/ui 出发，../internal/... 解析到仓外的 internal/，故目标不在仓内
    assert.match(found[0], /check-retired-surfaces\.mjs/);
  });

  test("更深的 `../../../internal/.../scripts/x.mjs` 同样判红", () => {
    const found = withTree(
      { line: 'x = "../../../internal/A03-xihe/scripts/check-hardcoded-aria.mjs"' },
      (root) => scanForbiddenPaths(root),
    );
    assert.equal(found.length, 1, `实际: ${JSON.stringify(found)}`);
    assert.match(found[0], /check-hardcoded-aria\.mjs/);
  });

  test("`../deferred/font-self-hosted/scripts/x.mjs`（多层目录）也判红", () => {
    const found = withTree(
      { line: 'run = "node ../internal/A03-xihe/deferred/font-self-hosted/scripts/run-font-gate.mjs"' },
      (root) => scanForbiddenPaths(root),
    );
    assert.equal(found.length, 1, `实际: ${JSON.stringify(found)}`);
    assert.match(found[0], /run-font-gate\.mjs/);
  });
});

describe("原语义不许被改坏", () => {
  test("`../scripts/x.mjs` 目标不在仓内 ⇒ 仍 1 violation", () => {
    const found = withTree(
      { line: 'run = "node ../scripts/definitely-absent.mjs"' },
      (root) => scanForbiddenPaths(root),
    );
    assert.equal(found.length, 1, `实际: ${JSON.stringify(found)}`);
    assert.match(found[0], /definitely-absent\.mjs/);
  });

  test("`../../scripts/x.mjs` 且目标在仓内 ⇒ 0 violation（仓内即放行）", () => {
    const found = withTree(
      {
        line: 'run = "node ../../scripts/file-size-shared.mjs"',
        // packages/ui 往上一层 = 仓根 ⇒ scripts/file-size-shared.mjs
        targets: ["scripts/file-size-shared.mjs"],
      },
      (root) => scanForbiddenPaths(root),
    );
    assert.deepEqual(found, []);
  });

  test("中间夹目录 + 目标其实在仓内 ⇒ 0 violation（不能一律判红）", () => {
    // 从 packages/ui 出发，`../../internal/...` 才回到仓根下的 internal/。
    // 判据只看「解析后的目标在不在仓内」，不看字面有几个 `../`。
    const found = withTree(
      {
        line: 'run = "node ../../internal/A03-xihe/scripts/spawn-hide-lint.mjs"',
        targets: ["internal/A03-xihe/scripts/spawn-hide-lint.mjs"],
      },
      (root) => scanForbiddenPaths(root),
    );
    assert.deepEqual(found, []);
  });
});

describe("不相关形状不误伤", () => {
  test("`../cp/` 这种非脚本目录引用 ⇒ 0 violation", () => {
    const found = withTree(
      { line: 'x = "../cp/README.md"' },
      (root) => scanForbiddenPaths(root),
    );
    assert.deepEqual(found, []);
  });

  test("没有 ../ 的普通脚本引用 ⇒ 0 violation", () => {
    const found = withTree(
      { line: 'run = "node scripts/lint-run.mjs"' },
      (root) => scanForbiddenPaths(root),
    );
    assert.deepEqual(found, []);
  });

  test("同一行两条坏引用 ⇒ 2 violations（不是只报一条）", () => {
    const found = withTree(
      {
        line: 'run = "node ../internal/A03-xihe/scripts/spawn-hide-lint.mjs && node ../internal/A03-xihe/scripts/check-retired-surfaces.mjs"',
      },
      (root) => scanForbiddenPaths(root),
    );
    assert.equal(found.length, 2, `实际: ${JSON.stringify(found)}`);
  });
});

describe("XIHE_ONE_ROOT 与旧文案仍在任何位置判红", () => {
  test("XIHE_ONE_ROOT 在注释里也算违规", () => {
    const found = withTree(
      { line: "# XIHE_ONE_ROOT fallback" },
      (root) => scanForbiddenPaths(root),
    );
    assert.equal(found.length, 1);
    assert.match(found[0], /XIHE_ONE_ROOT/);
  });

  test("legacy ONE-root 错误文案也算违规", () => {
    const found = withTree(
      { line: 'throw new Error("cannot locate the one workspace root")' },
      (root) => scanForbiddenPaths(root),
    );
    assert.equal(found.length, 1);
    assert.match(found[0], /legacy ONE-root/);
  });
});
