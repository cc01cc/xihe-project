#!/usr/bin/env node
/**
 * task-1385：stack-5 陈旧 DB 一次性 e2e 的原始证据校验器（已退役）。
 *
 * RETIRED 2026-11-30：原始证据树已归档到 OneDrive
 * `Archives/one/2026-11-30-a03-evidence`，本脚本不再有仓内输入。
 * 保留文件仅为历史引用；需要复核时从归档恢复后另写一次性校验，
 * 不再把 evidence/ 作为默认落点。
 */
import path from "node:path";
import { fileURLToPath } from "node:url";

export function runArtifactCheck({ logError = console.error } = {}) {
  const message = "[artifacts] RETIRED task-1385：证据树已归档，本校验器不再执行";
  logError(message);
  return 2;
}

const invokedDirectly = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (invokedDirectly) process.exit(runArtifactCheck());
