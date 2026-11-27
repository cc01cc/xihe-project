#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-a11y-name-snapshot.mjs
// sha256: 363387471890f054de7fc51de83703620b8107ef65151e198194baac7c7b749f  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 本副本另含 --root 覆写，正文与上游有差异
/**
 * task-762（W2 / P2-3）：可访问名称快照的独立校验入口。
 *
 * 快照只包含 role + accessible name（由 e2e/mock/a11y-name-snapshot.spec.ts 生成），
 * 不含像素/截图。本脚本做两件事：
 *   1. 基线健壮性（永远执行）：结构完整、可见交互元素名称非空、en-US 轮次不含 CJK；
 *   2. 漂移复算（给了 `--current` 时）：逐条列出新增 / 删除 / 改名。
 *
 * 用法（在 A03 单仓根下；one 布局下同样可用）：
 *   node internal/A03-xihe/scripts/check-a11y-name-snapshot.mjs --check
 *   node internal/A03-xihe/scripts/check-a11y-name-snapshot.mjs --check --current <dir>
 *
 * 退出码：0 = 通过；1 = 基线违规或快照漂移；2 = 参数/基线缺失/解析失败。
 * 缺基线时恒为 2（明确非 0，不允许「没有基线就算通过」）。
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_BASELINE = path.resolve(
  HERE,
  "../evidence/2026-11-22-w2-a11y-name-snapshot/baseline",
);
const DEFAULT_CURRENT = path.resolve(
  HERE,
  "../../../A03-xihe/packages/ui/test-results/a11y-name-snapshot",
);
const CJK = /[\u4e00-\u9fff]/;
const LOCALES = ["zh-CN", "en-US"];

function fail(message) {
  console.error(`[a11y-names] ${message}`);
  process.exit(2);
}

function parseArgs(argv) {
  const out = {
    check: false,
    root: null,
    baseline: DEFAULT_BASELINE,
    current: null,
    help: false,
  };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === "--check") out.check = true;
    else if (arg === "--root") out.root = path.resolve(argv[++i] ?? "");
    else if (arg === "--baseline") out.baseline = path.resolve(argv[++i] ?? "");
    else if (arg === "--current") out.current = path.resolve(argv[++i] ?? "");
    else if (arg === "--help" || arg === "-h") out.help = true;
    else fail(`unknown argument: ${arg}`);
  }
  return out;
}

function readSnapshots(dir) {
  if (!fs.existsSync(dir)) return null;
  const files = fs
    .readdirSync(dir)
    .filter((name) => /^a11y-names-.+\.json$/.test(name))
    .sort();
  if (files.length === 0) return null;
  const snapshots = new Map();
  for (const file of files) {
    const full = path.join(dir, file);
    let value;
    try {
      value = JSON.parse(fs.readFileSync(full, "utf8"));
    } catch (cause) {
      fail(`cannot parse ${full}: ${cause instanceof Error ? cause.message : String(cause)}`);
    }
    const faceId = file.slice("a11y-names-".length, -".json".length);
    if (!value || typeof value !== "object" || !value.locales || typeof value.locales !== "object") {
      fail(`${full}: missing locales object`);
    }
    for (const locale of LOCALES) {
      const entries = value.locales[locale];
      if (!Array.isArray(entries)) fail(`${full}: locales["${locale}"] must be an array`);
      entries.forEach((entry, index) => {
        if (!entry || typeof entry.role !== "string" || typeof entry.name !== "string") {
          fail(`${full}: locales["${locale}"][${index}] must be {role, name}`);
        }
      });
    }
    snapshots.set(faceId, value);
  }
  return snapshots;
}

function countByKey(entries) {
  const counts = new Map();
  for (const entry of entries) {
    const key = `${entry.role}\u0000${entry.name}`;
    counts.set(key, (counts.get(key) ?? 0) + 1);
  }
  return counts;
}

function diffEntries(baseline, current) {
  const baseCounts = countByKey(baseline);
  const currentCounts = countByKey(current);
  const removed = [];
  const added = [];
  for (const [key, count] of baseCounts) {
    const [role, name] = key.split("\u0000");
    const delta = count - (currentCounts.get(key) ?? 0);
    for (let i = 0; i < delta; i += 1) removed.push({ role, name });
  }
  for (const [key, count] of currentCounts) {
    const [role, name] = key.split("\u0000");
    const delta = count - (baseCounts.get(key) ?? 0);
    for (let i = 0; i < delta; i += 1) added.push({ role, name });
  }
  removed.sort((a, b) => a.role.localeCompare(b.role) || a.name.localeCompare(b.name));
  added.sort((a, b) => a.role.localeCompare(b.role) || a.name.localeCompare(b.name));

  const renamed = [];
  const removedByRole = new Map();
  for (const entry of removed) {
    const bucket = removedByRole.get(entry.role) ?? [];
    bucket.push(entry);
    removedByRole.set(entry.role, bucket);
  }
  const addedByRole = new Map();
  for (const entry of added) {
    const bucket = addedByRole.get(entry.role) ?? [];
    bucket.push(entry);
    addedByRole.set(entry.role, bucket);
  }
  for (const [role, olds] of removedByRole) {
    const news = addedByRole.get(role) ?? [];
    const pairs = Math.min(olds.length, news.length);
    for (let i = 0; i < pairs; i += 1) {
      renamed.push(`[${role}] "${olds[i].name}" -> "${news[i].name}"`);
    }
    if (pairs > 0) {
      removedByRole.set(role, olds.slice(pairs));
      addedByRole.set(role, news.slice(pairs));
    }
  }
  return {
    added: [...addedByRole.values()].flat(),
    removed: [...removedByRole.values()].flat(),
    renamed,
  };
}

function formatDrift(drift) {
  const lines = [];
  for (const item of drift.removed) lines.push(`- [${item.role}] "${item.name}"`);
  for (const item of drift.added) lines.push(`+ [${item.role}] "${item.name}"`);
  for (const item of drift.renamed) lines.push(`~ ${item}`);
  return lines;
}

function checkIntegrity(snapshots) {
  const findings = [];
  for (const [faceId, snapshot] of snapshots) {
    for (const locale of LOCALES) {
      const entries = snapshot.locales[locale];
      entries.forEach((entry, index) => {
        if (entry.name.trim() === "") {
          findings.push(`${faceId} ${locale}[${index}]: empty accessible name (${entry.role})`);
        }
        if (locale === "en-US" && CJK.test(entry.name)) {
          findings.push(`${faceId} en-US[${index}]: CJK in accessible name: [${entry.role}] "${entry.name}"`);
        }
      });
    }
  }
  return findings;
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) {
    console.log(
      "usage: node check-a11y-name-snapshot.mjs --check [--baseline <dir>] [--current <dir>]",
    );
    return;
  }
  if (!args.check) fail("missing --check");

  if (args.root) {
    // 基线随脚本一起 vendored（JSON 不能带头注释，故同目录复制）；current 仍指被测仓。
    const vendoredBaseline = path.join(HERE, "evidence/2026-11-22-w2-a11y-name-snapshot/baseline");
    args.baseline = vendoredBaseline;
    args.current = args.current ?? path.join(args.root, "packages/ui/test-results/a11y-name-snapshot");
  }

  const baseline = readSnapshots(args.baseline);
  if (!baseline) {
    fail(
      `baseline missing or empty: ${args.baseline} (run e2e with XIHE_A11Y_SNAPSHOT_UPDATE=1)`,
    );
  }

  const findings = checkIntegrity(baseline);
  const faceCount = baseline.size;
  const entryCount = [...baseline.values()].reduce(
    (sum, snapshot) =>
      sum +
      LOCALES.reduce((localeSum, locale) => localeSum + snapshot.locales[locale].length, 0),
    0,
  );

  let driftCount = 0;
  const current = args.current ? readSnapshots(args.current) : null;
  if (args.current && !current) {
    console.error(
      `[a11y-names] current snapshot missing or empty: ${args.current} (run the e2e spec first)`,
    );
    process.exit(2);
  }
  if (current) {
    for (const [faceId, snapshot] of baseline) {
      const fresh = current.get(faceId);
      if (!fresh) {
        findings.push(`${faceId}: missing from current snapshot`);
        continue;
      }
      for (const locale of LOCALES) {
        const lines = formatDrift(
          diffEntries(snapshot.locales[locale], fresh.locales[locale] ?? []),
        );
        if (lines.length > 0) {
          driftCount += lines.length;
          findings.push(`${faceId} ${locale} drift:\n${lines.map((line) => "  " + line).join("\n")}`);
        }
      }
    }
    for (const faceId of current.keys()) {
      if (!baseline.has(faceId)) findings.push(`${faceId}: unexpected face in current snapshot`);
    }
  }

  console.log(
    `[a11y-names] baseline faces=${faceCount} entries=${entryCount} locales=${LOCALES.join(",")}`,
  );
  if (current) {
    console.log(`[a11y-names] drift lines=${driftCount}`);
  } else {
    console.log("[a11y-names] current snapshot not provided; baseline integrity only");
  }

  if (findings.length > 0) {
    for (const finding of findings) console.error(`[a11y-names] ${finding}`);
    console.error(`[a11y-names] FAIL findings=${findings.length}`);
    process.exit(1);
  }
  console.log("[a11y-names] PASS");
}

main();
