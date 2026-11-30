#!/usr/bin/env node
// width.mjs — A03 行宽门入口（task-1313 合并后只剩委派）
//
// 唯一算法 = `checks/markdown/vendored/check-md-width.mjs`（由 one 侧 sync-vendored
// 从 `.agents/skills/doc/scripts/check-md-width.mjs` 生成，禁止手改）。
// 默认扫描面仍是 `docs/api/inventory.md`；基线与本入口同目录。

import path from "node:path";
import { fileURLToPath } from "node:url";
import { main } from "./vendored/check-md-width.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, "../../../../..");
const BASELINE = path.join(HERE, "check-md-width.baseline.json");

const argv = process.argv.slice(2);
const hasRoots = argv.some((arg) => arg === "--roots" || arg.startsWith("--roots="));
const hasBaseline = argv.some((arg) => arg === "--baseline" || arg.startsWith("--baseline="));
const withBaseline = hasBaseline ? argv : [...argv, `--baseline=${BASELINE}`];
const withDefaults = hasRoots ? withBaseline : ["--roots=docs/api/inventory.md", ...withBaseline];

process.exitCode = main(withDefaults, ROOT);
