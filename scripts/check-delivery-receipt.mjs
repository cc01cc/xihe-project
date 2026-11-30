#!/usr/bin/env node
/**
 * check-delivery-receipt.mjs — XH「delivered 必须有可校验回执」的 only-shrink 门（task-874，D-1919）。
 *
 * ## 它解决的问题
 * `xh-cards.mjs check` 已能拦住**新**卡（delivered 无 receipt ⇒ E_DELIVERY_EVIDENCE_MISSING），
 * 但它没有存量口径：2026-11-23 普查时仍有 127 张 delivered 卡没有 receipt（其中 1 张是
 * task-733 那种「标完成、判据没落码」）。本门把「存量欠账」收成一份**只许缩小**的基线文件，
 * 并把「新增欠账」变成 exit 1 —— 没有基线，全量追溯会把 120+ 张历史卡判红，那不是治理是噪声。
 *
 * ## 判据（与 xh-cards.mjs 的 D-1919 规则同口径，避免两套）
 * 1. 只看 `status: delivered` 的卡，扫描 `cards/active/*.md` 与 `cards/archive/*.md`
 *    （task-1614 下沉后，终态卡不再只在 active；两处并集才是同一集合）。
 * 2. 视为**已有回执**：front-matter `receipt:` 非空、非字面量 `"null"`，且指针文件存在。
 * 3. **Lead 直办豁免**（D-1919 既有例外）：id 数字 ≥ 800 且 `executor: Lead` 且卡面有 `## 读数` 段
 *    —— 台账回写/状态同步/合并入账类卡片不产 receipt.json。
 * 4. 其余 delivered 卡必须在基线文件里，否则 `E_RECEIPT_MISSING`（exit 1）。
 * 5. `receipt:` 有值但指针文件不存在 ⇒ `E_RECEIPT_BROKEN`（exit 1，不受基线豁免）。
 * 6. 基线条目已不需要豁免（补上 receipt / 卡不存在 / 命中 Lead 直办豁免）⇒
 *    `E_BASELINE_STALE`（exit 1）：**条目转绿必须删**，否则基线三个月后就是永久豁免。
 * 7. 读不到 cards 目录或基线解析失败 ⇒ exit 2（fail-closed：「没读到」不许当「全绿」）。
 * 8. **验证层（task-885，D-1925）**：`delivered` 且 `write_scopes` 命中 `packages/ui/e2e/real/**`
 *    （或整目录 `packages/ui/e2e`，其下含 real 车道；**不含** `e2e/mock/**` —— mock 车道跑
 *    Vite mock server，本就不需要 host 栈）
 *    ⇒ `receipt.json` 的 `steps[]` 必须至少有一条真栈 host 步（步名含 `e2e-host`，或含独立 token
 *    `host`；含 `route-mocked` 的一律不算）；否则 `E_HOST_STEP_MISSING`（exit 1）。
 *    这条判据只查「回执里有没有 host 步」，**不规定跑哪个子集**（全量 / 单 spec / affected-subset
 *    由实施卡自定）—— 收严成「凡改 e2e 必须全量 host」会逼人绕门（BL-637 同族教训）。
 *    H 类存量与 R 类同构：写进同一份 only-shrink 基线（`<task-id>\tH1\t<原因>`），补上 host 步
 *    或已不再改 e2e ⇒ 该行必须删，否则 `E_BASELINE_STALE`。
 *
 * ## 为什么独立成门（不塞进 xh-cards.mjs check）
 * `xh-cards check` 的职责是「index 与卡面一致」；它现在**连一次**在收尾时跑。
 * 本门要能被 CI/合并前单独调用，且基线是独立文件（only-shrink 判据只在这里）。
 *
 * ## 基线文件
 * `scripts/delivery-receipt-baseline.txt`，格式 `<task-id>\t<R1|R3>\t<原因>`。
 * 生成方式（仅首次）：`census.mjs --baseline-out <path>`（拒绝覆盖已存在文件）。
 * 之后只许删行，不许加行。
 *
 * ## 用法
 * ```
 * node scripts/check-delivery-receipt.mjs
 * node scripts/check-delivery-receipt.mjs --json
 * node scripts/check-delivery-receipt.mjs --root <one> --baseline <path>
 * ```
 * 退出码：0 通过 / 1 有欠账或基线该缩 / 2 用法错误或读不到卡（fail-closed）。
 *
 * @module check-delivery-receipt
 */

import { existsSync, readFileSync, readdirSync } from "node:fs";
import { dirname, isAbsolute, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const DEFAULT_ROOT = resolve(HERE, "..", "..");
const DEFAULT_BASELINE = join(HERE, "delivery-receipt-baseline.txt");

export const EXIT = Object.freeze({ OK: 0, RED: 1, USAGE: 2 });

const scalar = (v) => {
  if (v === undefined) return null;
  const t = v.trim().replace(/^"(.*)"$/, "$1");
  return t === "" || t === "null" ? null : t;
};

const idNum = (id) => Number((id.match(/^task-(\d+)$/) ?? [])[1] ?? Number.NaN);

/**
 * 命中「真栈 e2e 写域」的 scope：
 *   - `.../packages/ui/e2e`（整目录写域 —— task-833/843/873 就是这种粗粒度，必须命中）；
 *   - `.../packages/ui/e2e/real/**`（真栈 spec / helpers）。
 * 刻意**不含** `.../packages/ui/e2e/mock/**`：mock 车道跑 Vite mock server，本来就不需要
 * host 栈；把它们也收进来等于逼人为 mock spec 起真栈，是 BL-637 同族的过度收严。
 */
export const E2E_REAL_SCOPE_RE = /(?:^|\/)packages\/ui\/e2e\/real(?:$|\/)/;
/** 整目录写域 `packages/ui/e2e`（粗粒度卡，其下含 real 车道）。 */
export const E2E_DIR_SCOPE_RE = /(?:^|\/)packages\/ui\/e2e$/;

/** 归一化写域路径：反斜杠转正斜杠、去尾随 `/**` 与 `/`，便于逐条判据。 */
export function normalizeScope(scope) {
  return String(scope ?? "")
    .trim()
    .replace(/\\/g, "/")
    .replace(/\/\*\*?$/, "")
    .replace(/\/+$/, "");
}

/** 卡的哪一条写域命中了 e2e；没有 ⇒ null。 */
export function e2eScopeOf(card) {
  for (const scope of card?.writeScopes ?? []) {
    const norm = normalizeScope(scope);
    if (E2E_REAL_SCOPE_RE.test(norm) || E2E_DIR_SCOPE_RE.test(norm)) return scope;
  }
  return null;
}

const HOST_KIND_RE = /^H\d*$/i;
export const isHostKind = (kind) => HOST_KIND_RE.test(String(kind ?? "").trim());

/** 真栈 host 步：步名含 `e2e-host`，或含独立 token `host`；`route-mocked` 一律不算。 */
export function isHostStepName(name) {
  const text = String(name ?? "").toLowerCase();
  if (!text || text.includes("route-mocked")) return false;
  if (text.includes("e2e-host")) return true;
  return text.split(/[^a-z0-9]+/).some((token) => token === "host");
}

/** 回执里的 steps 名清单（读不到或畸形 ⇒ 空清单，由调用方按缺 host 步处理）。 */
function receiptStepNames(root, receipt) {
  const path = isAbsolute(receipt) ? receipt : join(root, receipt);
  try {
    const parsed = JSON.parse(readFileSync(path, "utf8").replace(/^\uFEFF/, ""));
    const steps = Array.isArray(parsed?.steps) ? parsed.steps : [];
    return steps.map((step) => (typeof step?.name === "string" ? step.name : "")).filter(Boolean);
  } catch {
    return [];
  }
}

export function parseArgs(argv) {
  const out = {
    root: DEFAULT_ROOT,
    baseline: DEFAULT_BASELINE,
    json: false,
    help: false,
  };
  const value = (i, flag) => {
    const v = argv[i + 1];
    if (v === undefined || v.startsWith("--")) throw new Error(`${flag} 缺值`);
    return v;
  };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === "--root") out.root = resolve(value(i, "--root")), (i += 1);
    else if (a.startsWith("--root=")) out.root = resolve(a.slice(7));
    else if (a === "--baseline") out.baseline = resolve(value(i, "--baseline")), (i += 1);
    else if (a.startsWith("--baseline=")) out.baseline = resolve(a.slice(11));
    else if (a === "--json") out.json = true;
    else if (a === "--help" || a === "-h") out.help = true;
    else throw new Error(`未知参数: ${a}`);
  }
  return out;
}

/**
 * 读 `cards/active/*.md` + `cards/archive/*.md` 的 front-matter。
 * 至少一个目录必须存在；两个都不存在 ⇒ 抛错（fail-closed）。
 * 同一卡号同时出现在两处 ⇒ 抛错（目录迁移期不允许双份）。
 */
export function loadCards(root) {
  const cardsDir = join(root, "internal", "A03-xihe", "cards");
  const dirs = ["active", "archive"].map((sub) => ({ sub, dir: join(cardsDir, sub) }));
  if (!dirs.some(({ dir }) => existsSync(dir))) throw new Error(`cards 目录不存在: ${cardsDir}`);
  const cards = [];
  const seen = new Set();
  for (const { sub, dir } of dirs) {
    if (!existsSync(dir)) continue;
    for (const f of readdirSync(dir).filter((n) => n.endsWith(".md"))) {
      const raw = readFileSync(join(dir, f), "utf8").replace(/\r\n/g, "\n");
      const fm = raw.match(/^---\n([\s\S]*?)\n---/);
      if (!fm) continue;
      const get = (k) => (fm[1].match(new RegExp(`^${k}:\\s*(.*)$`, "m")) ?? [])[1];
      const scopesBlock = (fm[1].match(/^write_scopes:\s*\n((?:[ \t]*-[^\n]*\n?)*)/m) ?? [])[1] ?? "";
      const writeScopes = [...scopesBlock.matchAll(/^[ \t]*-[ \t]*(.*)$/gm)]
        .map((m) => scalar(m[1]))
        .filter((s) => s !== null);
      const id = (get("id") || f.replace(/\.md$/, "")).trim();
      if (seen.has(id)) throw new Error(`卡号同时存在于 active 与 archive：${id}`);
      seen.add(id);
      cards.push({
        id,
        file: `${sub}/${f}`,
        archived: sub === "archive",
        status: (get("status") || "pending").trim(),
        lane: (get("lane") || "none").trim(),
        executor: scalar(get("executor")),
        receipt: scalar(get("receipt")),
        writeScopes,
        body: raw,
      });
    }
  }
  return cards;
}

/** 读 only-shrink 基线。`#` 注释与空行忽略；坏行 ⇒ 抛错（fail-closed）。 */
export function loadBaseline(path) {
  if (!existsSync(path)) throw new Error(`基线文件不存在: ${path}`);
  const entries = new Map();
  const lines = readFileSync(path, "utf8").replace(/\r\n/g, "\n").split("\n");
  for (let n = 0; n < lines.length; n += 1) {
    const line = lines[n];
    if (!line.trim() || line.trimStart().startsWith("#")) continue;
    const cols = line.split("\t");
    if (cols.length < 2 || !/^task-\d+$/.test(cols[0].trim())) {
      throw new Error(`基线第 ${n + 1} 行无法解析（期望 <task-id>\\t<R1|R3>\\t<原因>）: ${line}`);
    }
    const id = cols[0].trim();
    if (entries.has(id)) throw new Error(`基线重复条目: ${id}（第 ${n + 1} 行）`);
    entries.set(id, { kind: (cols[1] || "").trim(), reason: (cols[2] || "").trim() });
  }
  return entries;
}

/**
 * 纯判定。返回 { violations, broken, stale, debt, counts }；不读磁盘以外的事实（receipt 存在性由调用方传 root）。
 */
export function evaluate(cards, baseline, root) {
  const violations = [];
  const broken = [];
  const stale = [];
  const debt = [];
  const hostViolations = [];
  const hostDebt = [];
  const delivered = cards.filter((c) => c.status === "delivered");

  const receiptPath = (c) => (isAbsolute(c.receipt) ? c.receipt : join(root, c.receipt));
  const hasValidReceipt = (c) => Boolean(c.receipt) && existsSync(receiptPath(c));
  const cardReading = (c) => /^## 读数/m.test(c.body);
  const leadDirect = (c) =>
    idNum(c.id) >= 800 && c.executor === "Lead" && /^## 读数/m.test(c.body);

  const exempt = new Set();
  for (const c of delivered) {
    if (hasValidReceipt(c)) {
      exempt.add(c.id);
      const scope = e2eScopeOf(c);
      if (scope !== null) {
        const steps = receiptStepNames(root, c.receipt);
        const hasHost = steps.some(isHostStepName);
        if (hasHost) continue;
        const entry = baseline.get(c.id);
        if (entry && isHostKind(entry.kind)) {
          hostDebt.push({ id: c.id, scope, steps, kind: entry.kind });
        } else {
          hostViolations.push({ id: c.id, scope, steps, receipt: c.receipt });
        }
      }
      continue;
    }
    if (c.receipt) {
      broken.push({ id: c.id, receipt: c.receipt });
      continue;
    }
    if (cardReading(c)) {
      const scope = e2eScopeOf(c);
      if (scope !== null && !/e2e-host|(?:^|[^a-z])host(?:[^a-z]|$)/i.test(c.body)) {
        hostViolations.push({ id: c.id, scope, steps: [], receipt: "(card-reading)" });
        continue;
      }
      exempt.add(c.id);
      continue;
    }
    if (leadDirect(c)) {
      exempt.add(c.id);
      continue;
    }
    if (baseline.has(c.id)) {
      debt.push({ id: c.id, lane: c.lane, kind: baseline.get(c.id).kind });
      continue;
    }
    violations.push({ id: c.id, lane: c.lane, executor: c.executor });
  }

  const deliveredById = new Map(delivered.map((c) => [c.id, c]));
  for (const id of baseline.keys()) {
    const c = deliveredById.get(id);
    if (isHostKind(baseline.get(id).kind)) {
      const scope = c ? e2eScopeOf(c) : null;
      const steps = c && hasValidReceipt(c) ? receiptStepNames(root, c.receipt) : [];
      const stillNeeded = Boolean(c) && scope !== null && hasValidReceipt(c) && !steps.some(isHostStepName);
      if (!stillNeeded) {
        stale.push({
          id,
          why: !c
            ? "卡在 active/archive 均不存在"
            : scope === null
              ? "该卡写域已不再命中 packages/ui/e2e"
              : !hasValidReceipt(c)
                ? "已无有效 receipt（改为 E_RECEIPT_* 判定）"
                : "回执已有 host 步（H 类欠账已还）",
        });
      }
      continue;
    }
    const stillNeeded = c && !hasValidReceipt(c) && !c.receipt && !cardReading(c) && !leadDirect(c);
    if (!stillNeeded) {
      stale.push({
        id,
        why: !c ? "卡在 active/archive 均不存在" : hasValidReceipt(c) ? "已有有效 receipt" : c.receipt ? "receipt 指针已存在（改为 broken 判定）" : cardReading(c) ? "命中卡面读数" : "命中 Lead 直办豁免",
      });
    }
  }

  return {
    violations,
    broken,
    stale,
    debt,
    hostViolations,
    hostDebt,
    counts: {
      cards: cards.length,
      delivered: delivered.length,
      receipted: delivered.filter(hasValidReceipt).length,
      card_reading: delivered.filter((c) => !hasValidReceipt(c) && cardReading(c)).length,
      lead_direct: delivered.filter((c) => !hasValidReceipt(c) && !c.receipt && leadDirect(c)).length,
      baseline: baseline.size,
      debt: debt.length,
      host_debt: hostDebt.length,
    },
  };
}

const HELP = `check-delivery-receipt.mjs — delivered 卡回执 only-shrink 门（task-874 / D-1919）

用法：
  node check-delivery-receipt.mjs [--root <one 根>] [--baseline <文件>] [--json]

判据：delivered 卡（active + archive 并集）必须有有效 receipt 或「## 读数」卡面证明；
Lead 直办卡（id>=800 + executor=Lead + 「## 读数」）保留既有豁免；其余必须落在只许缩小的基线上。
基线里已不需要的条目 ⇒ E_BASELINE_STALE。

验证层（task-885）：delivered 且 write_scopes 命中 packages/ui/e2e/real/**（或整目录 packages/ui/e2e；
e2e/mock/** 不在判据内）⇒ 回执 steps[] 必须有一条真栈 host 步（含 e2e-host 或独立 token host，
且非 route-mocked），否则 E_HOST_STEP_MISSING；
存量走基线 H 类（only-shrink，补上 host 步即须删行）。

退出码：0 通过 / 1 有新增欠账、坏指针或基线该缩 / 2 用法错误或读不到卡（fail-closed）。
`;

export function main(argv = process.argv.slice(2)) {
  let opts;
  try {
    opts = parseArgs(argv);
  } catch (err) {
    process.stderr.write(`E_USAGE ${err.message}\n`);
    return EXIT.USAGE;
  }
  if (opts.help) {
    process.stdout.write(HELP);
    return EXIT.OK;
  }

  let cards;
  let baseline;
  try {
    cards = loadCards(opts.root);
    baseline = loadBaseline(opts.baseline);
  } catch (err) {
    process.stderr.write(`E_INPUT ${err.message}\n`);
    return EXIT.USAGE;
  }

  const result = evaluate(cards, baseline, opts.root);
  const problems = [];
  for (const v of result.violations) {
    problems.push(
      `E_RECEIPT_MISSING ${v.id} lane=${v.lane} executor=${v.executor ?? "null"} — status=delivered 但既无有效 receipt 也无「## 读数」：补门命令读数 + 提交 sha，或跑 xh-lane deliver 生成可复跑回执`,
    );
  }
  for (const b of result.broken) {
    problems.push(`E_RECEIPT_BROKEN ${b.id} — receipt 指向的文件不存在：${b.receipt}`);
  }
  for (const s of result.stale) {
    problems.push(`E_BASELINE_STALE ${s.id} — ${s.why} ⇒ 删除基线该行（only-shrink：只许缩小）`);
  }
  for (const h of result.hostViolations) {
    problems.push(
      `E_HOST_STEP_MISSING ${h.id} scope=${h.scope} steps=[${h.steps.length ? h.steps.join(", ") : "(none)"}] — ` +
        "该卡写域命中 packages/ui/e2e/real（或整目录 e2e），但回执里没有真栈 host 步（步名需含 e2e-host 或独立 token host，且非 route-mocked）：" +
        "补一条 e2e-host:* 步（跑哪个子集由卡自定）再 deliver",
    );
  }

  if (opts.json) {
    process.stdout.write(
      JSON.stringify(
        {
          ok: problems.length === 0,
          counts: result.counts,
          violations: result.violations,
          broken: result.broken,
          stale: result.stale,
          debt: result.debt,
          hostViolations: result.hostViolations,
          hostDebt: result.hostDebt,
        },
        null,
        2,
      ) + "\n",
    );
  } else {
    for (const p of problems) process.stderr.write(p + "\n");
    const c = result.counts;
    process.stdout.write(
      `${problems.length === 0 ? "PASS" : "FAIL"} delivered=${c.delivered} receipted=${c.receipted} ` +
        `card_reading=${c.card_reading} lead_direct=${c.lead_direct} baseline=${c.baseline} debt_used=${c.debt} ` +
        `new=${result.violations.length} broken=${result.broken.length} stale=${result.stale.length} ` +
        `host_new=${result.hostViolations.length} host_debt=${c.host_debt}\n`,
    );
  }

  return problems.length === 0 ? EXIT.OK : EXIT.RED;
}

const isEntry =
  process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === pathToFileURL(fileURLToPath(import.meta.url)).href;
if (isEntry) process.exit(main());
