#!/usr/bin/env node
// check-md-width.mjs — A03 入口（task-1313 合并后只剩委派）
//
// 唯一算法 = 本仓 `scripts/vendored/check-md-width.mjs`（由 scripts/sync-vendored.mjs
// 从 `.agents/skills/doc/scripts/check-md-width.mjs` 生成，禁止手改）。
// 默认扫描面仍是 `docs/api/inventory.md`；基线 `scripts/check-md-width.baseline.json`。

import path from "node:path";
import { fileURLToPath } from "node:url";
import { main } from "./vendored/check-md-width.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, "..");

const argv = process.argv.slice(2);
const hasRoots = argv.some((arg) => arg === "--roots" || arg.startsWith("--roots="));
const withDefaults = hasRoots ? argv : ["--roots=docs/api/inventory.md", ...argv];

process.exitCode = main(withDefaults, ROOT);
