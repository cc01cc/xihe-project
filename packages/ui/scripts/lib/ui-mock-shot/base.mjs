/**
 * ui-mock-shot 的脚本根/UI 根与 Playwright 运行时依赖装载。
 *
 * <p>由 `ui-mock-shot.mjs` 拆分而来。
 */
import path from "node:path";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";

export const scriptDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
export const uiRoot = path.resolve(scriptDir, "..");
export const require = createRequire(path.join(uiRoot, "package.json"));
export const { chromium } = require("@playwright/test");
