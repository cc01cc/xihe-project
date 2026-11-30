/**
 * check-delivery-receipt.test.mjs — task-874 门的正/负成对自测。
 *
 * 判据不落在「退出码为 0」，而是每种形态都用**它自己的错误码 + 点名的卡**证明拦截真的发生：
 *  - 新增欠账 ⇒ E_RECEIPT_MISSING + 卡 id
 *  - 基线该缩 ⇒ E_BASELINE_STALE + 卡 id
 *  - 坏指针   ⇒ E_RECEIPT_BROKEN
 *  - 输入不可读 ⇒ exit 2（fail-closed，不当全绿）
 * 反证成对：同一夹具里加一张假 delivered 卡 ⇒ exit 1；删掉它 ⇒ 恢复 exit 0。
 */

import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, unlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { after, test } from "node:test";
import assert from "node:assert/strict";
import { e2eScopeOf, isHostStepName } from "./check-delivery-receipt.mjs";

const HERE = dirname(fileURLToPath(import.meta.url));
const GATE = join(HERE, "check-delivery-receipt.mjs");

const roots = [];
after(() => {
  for (const r of roots) rmSync(r, { recursive: true, force: true });
});

function cardText({
  id,
  status = "delivered",
  executor = '"exec-1"',
  receipt,
  body = "",
  scopes = ["internal/A03-xihe/evidence/fixture"],
}) {
  const lines = [
    "---",
    `id: ${id}`,
    "lane: fixture",
    `executor: ${executor}`,
    `status: ${status}`,
    "write_scopes:",
    ...scopes.map((s) => `  - "${s}"`),
    ...(receipt ? [`receipt: "${receipt}"`] : []),
    "---",
    "",
    `# ${id}`,
    "",
    body,
    "",
  ];
  return lines.join("\n");
}

/** 造一个最小 one 根：cards/active + cards/archive（可选）与一个基线文件。 */
function fixture(cards, baselineLines = [], archivedCards = []) {
  const root = mkdtempSync(join(tmpdir(), "delivery-receipt-"));
  roots.push(root);
  const cardsRoot = join(root, "internal", "A03-xihe", "cards");
  const active = join(cardsRoot, "active");
  mkdirSync(active, { recursive: true });
  for (const c of cards) writeFileSync(join(active, `${c.id}.md`), cardText(c), "utf8");
  if (archivedCards.length) {
    const archive = join(cardsRoot, "archive");
    mkdirSync(archive, { recursive: true });
    for (const c of archivedCards) writeFileSync(join(archive, `${c.id}.md`), cardText(c), "utf8");
  }
  const baseline = join(root, "baseline.txt");
  writeFileSync(baseline, ["# fixture baseline", ...baselineLines, ""].join("\n"), "utf8");
  return { root, baseline, active };
}

function run(root, baseline, extra = []) {
  const r = spawnSync(process.execPath, [GATE, "--root", root, "--baseline", baseline, ...extra], {
    encoding: "utf8",
  });
  return { status: r.status, out: `${r.stdout ?? ""}${r.stderr ?? ""}` };
}

/** 在夹具根里写一份回执（steps 只给名字，门只读 steps[].name）。 */
function writeReceipt(root, steps) {
  mkdirSync(join(root, ".tmp"), { recursive: true });
  const file = join(root, ".tmp", "r.json");
  writeFileSync(file, JSON.stringify({ steps: steps.map((name) => ({ name })) }, null, 2), "utf8");
  return ".tmp/r.json";
}

test("已交付且有有效 receipt ⇒ PASS", () => {
  const { root, baseline } = fixture([{ id: "task-9001", receipt: ".tmp/r.json" }]);
  mkdirSync(join(root, ".tmp"), { recursive: true });
  writeFileSync(join(root, ".tmp", "r.json"), "{}", "utf8");
  const r = run(root, baseline);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /^PASS delivered=1 receipted=1/);
});

test("新增 delivered 无 receipt 且不在基线 ⇒ E_RECEIPT_MISSING + 点名", () => {
  const { root, baseline } = fixture([{ id: "task-9002" }]);
  const r = run(root, baseline);
  assert.equal(r.status, 1, r.out);
  assert.match(r.out, /E_RECEIPT_MISSING task-9002/);
});

test("基线内欠账 ⇒ 放行但明确报 debt 数（不是静默豁免）", () => {
  const { root, baseline } = fixture([{ id: "task-9003" }], ["task-9003\tR3\tlegacy fixture"]);
  const r = run(root, baseline);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /baseline=1 debt_used=1/);
});

test("基线条目已补上 receipt ⇒ E_BASELINE_STALE（只许缩小）", () => {
  const { root, baseline } = fixture([{ id: "task-9004", receipt: ".tmp/r.json" }], [
    "task-9004\tR1\t补票 fixture",
  ]);
  mkdirSync(join(root, ".tmp"), { recursive: true });
  writeFileSync(join(root, ".tmp", "r.json"), "{}", "utf8");
  const r = run(root, baseline);
  assert.equal(r.status, 1, r.out);
  assert.match(r.out, /E_BASELINE_STALE task-9004/);
});

test("基线条目对应的卡已不存在 ⇒ E_BASELINE_STALE", () => {
  const { root, baseline } = fixture([], ["task-9005\tR3\tlegacy fixture"]);
  const r = run(root, baseline);
  assert.equal(r.status, 1, r.out);
  assert.match(r.out, /E_BASELINE_STALE task-9005/);
  assert.match(r.out, /卡在 active\/archive 均不存在/);
});

test("Lead 直办豁免（id>=800 + executor=Lead + 「## 读数」）⇒ 无需 receipt", () => {
  const { root, baseline } = fixture([
    { id: "task-9006", executor: '"Lead"', body: "## 读数\n\n- gate: PASS\n" },
  ]);
  const r = run(root, baseline);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /lead_direct=1/);
});

test("任意 delivered 卡可用「## 读数」作为轻量证明", () => {
  const { root, baseline } = fixture([
    { id: "task-9005", executor: '"exec-1"', body: "## 读数\n\n- gate: PASS\n- commit: abc1234\n" },
  ]);
  const r = run(root, baseline);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /card_reading=1/);
});

test("e2e 写域的卡面读数必须点名 host 步", () => {
  const { root, baseline } = fixture([
    {
      id: "task-9006",
      executor: '"exec-1"',
      body: "## 读数\n\n- 单测: PASS\n",
      scopes: ["A03-xihe/packages/ui/e2e/real"],
    },
  ]);
  const r = run(root, baseline);
  assert.equal(r.status, 1, r.out);
  assert.match(r.out, /E_HOST_STEP_MISSING task-9006/);
});

test("非 Lead 的 id>=800 卡也可用「## 读数」作为轻量证明", () => {
  const { root, baseline } = fixture([
    { id: "task-9007", executor: '"exec-1"', body: "## 读数\n\n- gate: PASS\n" },
  ]);
  const r = run(root, baseline);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /card_reading=1/);
});

test("receipt 指针指向不存在文件 ⇒ E_RECEIPT_BROKEN（基线也救不了）", () => {
  const { root, baseline } = fixture([{ id: "task-9008", receipt: ".tmp/missing.json" }], [
    "task-9008\tR1\t补票 fixture",
  ]);
  const r = run(root, baseline);
  assert.equal(r.status, 1, r.out);
  assert.match(r.out, /E_RECEIPT_BROKEN task-9008/);
});

test("非 delivered 卡不受门约束", () => {
  const { root, baseline } = fixture([{ id: "task-9009", status: "in_progress" }]);
  const r = run(root, baseline);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /delivered=0/);
});

test("task-1614 下沉：archive 里的 delivered 仍被扫描（不是「移走即豁免」）", () => {
  const { root, baseline } = fixture([], [], [
    { id: "task-9011", receipt: ".tmp/r.json" },
    { id: "task-9012" },
  ]);
  mkdirSync(join(root, ".tmp"), { recursive: true });
  writeFileSync(join(root, ".tmp", "r.json"), "{}", "utf8");
  const r = run(root, baseline);
  assert.equal(r.status, 1, r.out);
  assert.match(r.out, /E_RECEIPT_MISSING task-9012/);
  assert.match(r.out, /delivered=2 receipted=1/);
});

test("task-1614 下沉：归档卡仍占基线条目，不得因移动变成 E_BASELINE_STALE", () => {
  const { root, baseline } = fixture([], ["task-9013\tR3\tlegacy archived fixture"], [
    { id: "task-9013" },
  ]);
  const r = run(root, baseline);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /baseline=1 debt_used=1/);
  assert.doesNotMatch(r.out, /E_BASELINE_STALE/);
});

test("task-1614 下沉：同一卡号同时出现在 active 与 archive ⇒ exit 2", () => {
  const { root, baseline } = fixture([{ id: "task-9014" }], [], [{ id: "task-9014" }]);
  const r = run(root, baseline);
  assert.equal(r.status, 2, r.out);
  assert.match(r.out, /E_INPUT 卡号同时存在于 active 与 archive：task-9014/);
});

test("cards 目录不存在 ⇒ exit 2（fail-closed，不当全绿）", () => {
  const root = mkdtempSync(join(tmpdir(), "delivery-receipt-empty-"));
  roots.push(root);
  const baseline = join(root, "baseline.txt");
  writeFileSync(baseline, "# empty\n", "utf8");
  const r = run(root, baseline);
  assert.equal(r.status, 2, r.out);
  assert.match(r.out, /E_INPUT .*cards 目录不存在/);
});

test("基线坏行 ⇒ exit 2（fail-closed）", () => {
  const { root, baseline } = fixture([]);
  writeFileSync(baseline, "this is not a baseline row\n", "utf8");
  const r = run(root, baseline);
  assert.equal(r.status, 2, r.out);
  assert.match(r.out, /E_INPUT 基线第 1 行无法解析/);
});

test("反证成对：造一张假 delivered 卡 ⇒ exit 1；删掉它 ⇒ 恢复 exit 0", () => {
  const { root, baseline, active } = fixture([{ id: "task-9010", receipt: ".tmp/r.json" }]);
  mkdirSync(join(root, ".tmp"), { recursive: true });
  writeFileSync(join(root, ".tmp", "r.json"), "{}", "utf8");
  const before = run(root, baseline);
  assert.equal(before.status, 0, before.out);

  const fake = join(active, "task-9999.md");
  writeFileSync(fake, cardText({ id: "task-9999" }), "utf8");
  const red = run(root, baseline);
  assert.equal(red.status, 1, red.out);
  assert.match(red.out, /E_RECEIPT_MISSING task-9999/);

  unlinkSync(fake);
  const afterDelete = run(root, baseline);
  assert.equal(afterDelete.status, 0, afterDelete.out);
});

// ── task-885：验证层（改 e2e/real 的卡必须在回执里给 host 步） ─────────────────────────

test("task-885 反证 ①：e2e/real 写域 + 回执只有 typecheck 步 ⇒ E_HOST_STEP_MISSING，且打印卡号/scope/步名清单", () => {
  const { root, baseline } = fixture([
    {
      id: "task-9101",
      receipt: ".tmp/r.json",
      scopes: ["A03-xihe/packages/ui/e2e/real/plan-0507-session-monitor.spec.ts"],
    },
  ]);
  writeReceipt(root, ["ui-typecheck"]);
  const r = run(root, baseline);
  assert.equal(r.status, 1, r.out);
  assert.match(r.out, /E_HOST_STEP_MISSING task-9101/);
  assert.match(r.out, /scope=A03-xihe\/packages\/ui\/e2e\/real\/plan-0507-session-monitor\.spec\.ts/);
  assert.match(r.out, /steps=\[ui-typecheck\]/);
  assert.match(r.out, /host_new=1/);
});

test("task-885 反证 ②：同一张卡补一条 e2e-host:affected-subset 步 ⇒ 转绿", () => {
  const { root, baseline } = fixture([
    {
      id: "task-9102",
      receipt: ".tmp/r.json",
      scopes: ["A03-xihe/packages/ui/e2e/real/session-branch.spec.ts"],
    },
  ]);
  const red = (() => {
    writeReceipt(root, ["typecheck-e2e"]);
    return run(root, baseline);
  })();
  assert.equal(red.status, 1, red.out);
  assert.match(red.out, /E_HOST_STEP_MISSING task-9102/);

  writeReceipt(root, ["typecheck-e2e", "e2e-host:affected-subset"]);
  const green = run(root, baseline);
  assert.equal(green.status, 0, green.out);
  assert.match(green.out, /host_new=0/);
});

test("task-885 存量：H 类基线内放行（报 host_debt，不静默）", () => {
  const { root, baseline } = fixture(
    [{ id: "task-9103", receipt: ".tmp/r.json", scopes: ["A03-xihe/packages/ui/e2e"] }],
    ["task-9103\tH1\ttask-885 普查：delivered 回执无 host 步"],
  );
  writeReceipt(root, ["mvn-legacy-suite"]);
  const r = run(root, baseline);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /host_debt=1/);
});

test("task-885 存量还账：H 行加了 host 步 ⇒ E_BASELINE_STALE（only-shrink）", () => {
  const { root, baseline } = fixture(
    [{ id: "task-9104", receipt: ".tmp/r.json", scopes: ["A03-xihe/packages/ui/e2e/real/a.spec.ts"] }],
    ["task-9104\tH1\tlegacy host debt"],
  );
  writeReceipt(root, ["e2e-host:single-spec"]);
  const r = run(root, baseline);
  assert.equal(r.status, 1, r.out);
  assert.match(r.out, /E_BASELINE_STALE task-9104/);
});

test("task-885 边界：只改 e2e/mock 的卡不要求 host 步（mock 车道跑 Vite mock server）", () => {
  const { root, baseline } = fixture([
    { id: "task-9105", receipt: ".tmp/r.json", scopes: ["A03-xihe/packages/ui/e2e/mock/chat.spec.ts"] },
  ]);
  writeReceipt(root, ["e2e:mock:chat"]);
  const r = run(root, baseline);
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /host_new=0/);
});

test("task-885 边界：route-mocked 的 host 命名步不算真栈", () => {
  const { root, baseline } = fixture([
    { id: "task-9106", receipt: ".tmp/r.json", scopes: ["A03-xihe/packages/ui/e2e/real/b.spec.ts"] },
  ]);
  writeReceipt(root, ["host replay (route-mocked)"]);
  const r = run(root, baseline);
  assert.equal(r.status, 1, r.out);
  assert.match(r.out, /E_HOST_STEP_MISSING task-9106/);
});

test("task-885 边界：回执没有 steps[] ⇒ 按缺 host 步处理，步名清单写 (none)", () => {
  const { root, baseline } = fixture([
    { id: "task-9107", receipt: ".tmp/r.json", scopes: ["A03-xihe/packages/ui/e2e/real"] },
  ]);
  mkdirSync(join(root, ".tmp"), { recursive: true });
  writeFileSync(join(root, ".tmp", "r.json"), "{}", "utf8");
  const r = run(root, baseline);
  assert.equal(r.status, 1, r.out);
  assert.match(r.out, /E_HOST_STEP_MISSING task-9107/);
  assert.match(r.out, /steps=\[\(none\)\]/);
});

test("task-885 纯函数：e2e 写域识别（real/整目录命中，mock/相邻目录不命中）", () => {
  const cases = [
    ["A03-xihe/packages/ui/e2e/real/plan.spec.ts", true],
    ["A03-xihe/packages/ui/e2e/real/helpers", true],
    ["A03-xihe/packages/ui/e2e", true],
    ["A03-xihe/packages/ui/e2e/mock/chat.spec.ts", false],
    ["A03-xihe/packages/ui/e2e-mock", false],
    ["A03-xihe/packages/ui/src/features", false],
  ];
  for (const [scope, want] of cases) {
    const got = e2eScopeOf({ writeScopes: [scope] }) !== null;
    assert.equal(got, want, scope);
  }
  assert.equal(isHostStepName("e2e-host:affected-subset"), true);
  assert.equal(isHostStepName("ui-health.spec.ts 10x (host external persistent stack)"), true);
  assert.equal(isHostStepName("ghost-check"), false);
  assert.equal(isHostStepName("host replay (route-mocked)"), false);
  assert.equal(e2eScopeOf({ writeScopes: ["A03-xihe\\packages\\ui\\e2e\\real\\x.spec.ts"] }) !== null, true);
});
