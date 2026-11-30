#!/usr/bin/env node
/**
 * 文件长度 ratchet 门（task-1030；task-1043 抽成跨模块共享引擎）。
 *
 * 本文件现在是 **UI 兼容入口**：真正的判定逻辑在
 * `A03-xihe/scripts/file-size-shared.mjs`，这里只绑定 UI 的默认配置，
 * 保证 task-1030 的 CLI、导出与输出逐字节不变（现有 10 例测试与 lint 链零改动）。
 *
 * 为什么自研：oxlint 1.83.0 **不实现任何长度规则** —— `max-lines` /
 * `max-lines-per-function` / `max-statements` / `max-depth` / `complexity` /
 * `max-nested-callbacks` 在 `node_modules/oxlint/dist/plugins.js` 全部 grep 不到。
 *
 * 用法：
 *   node scripts/check-file-size.mjs                  # 只判（lint gate 用）
 *   node scripts/check-file-size.mjs --write-baseline --only <path>[,<path>…]
 *                                                     # 逐条吸收裁决过的条目（推荐；task-1068）
 *   node scripts/check-file-size.mjs --write-baseline --all --reason "<文本>" [--prune]
 *                                                     # 显式整批重写（必须写理由）
 *   node scripts/check-file-size.mjs --root <dir> [--root <dir> …]
 *   node scripts/check-file-size.mjs --baseline <path>
 *
 * 写盘口径（task-1068；判定与清单逻辑在 `A03-xihe/scripts/file-size-shared.mjs` 的 `planAbsorb`）：
 *   * 不给 `--only` / `--all` ⇒ **拒绝**并 exit 1（旧行为是一次吸收该树全部增长 ⇒ 门永久失明）。
 *   * 点名不存在的条目 ⇒ `E_ONLY_UNKNOWN` exit 1；实际改写 0 条 ⇒ `E_ABSORB_EMPTY` exit 1。
 *   * 吸收前先打印清单（旧值→新值 + 是否跨 warn/error 线）；**抬高/新增后仍超 error 阈值**
 *     的条目一律拒写（`E_ABSORB_OVER_ERROR` exit 1）——判据 3 由门强制，不再靠人判断。
 *
 * 基线只能由本脚本生成/收缩，勿手改。
 */
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import {
    buildBaseline as sharedBuildBaseline,
    evaluate as sharedEvaluate,
    isExcluded as sharedIsExcluded,
    isTypeDeclaration as sharedIsTypeDeclaration,
    runCli,
    scanRoot as sharedScanRoot,
    thresholdsFor as sharedThresholdsFor,
} from "../../xhkit/src/gates/file-size-shared.mts";

export { countLines, mergeScans, toPosix } from "../../xhkit/src/gates/file-size-shared.mts";

const ROOT = resolve(import.meta.dirname, "..");
const DEFAULT_BASELINE = join(ROOT, "file-size-baseline.json");

/** 扫 `src/` 时要整体跳过的目录名（判据见卡面：测试 / 预览 / e2e 不是产品源文件）。 */
export const EXCLUDED_DIRS = Object.freeze(["__tests__", "preview", "e2e"]);

/**
 * 阈值为首版取值（task-1030 要求 1）。行数是硬信号，字节兜住「一行几千字符」的极端文件；
 * `src/i18n/messages/**` 是文案密集区，按卡面放宽到 1200 行 error。
 */
export const THRESHOLDS = Object.freeze({
    default: Object.freeze({
        warnLines: 500,
        errorLines: 900,
        warnBytes: 24_000,
        errorBytes: 48_000,
    }),
    i18nMessages: Object.freeze({
        warnLines: 900,
        errorLines: 1_200,
        warnBytes: 90_000,
        errorBytes: 120_000,
    }),
});

const UI_CONFIG = Object.freeze({
    scanRoots: Object.freeze(["src"]),
    includeExtensions: Object.freeze([".ts", ".vue"]),
    excludeDirs: EXCLUDED_DIRS,
    defaultThresholds: THRESHOLDS.default,
    prefixThresholds: Object.freeze([
        Object.freeze({ prefix: "src/i18n/messages/", ...THRESHOLDS.i18nMessages }),
    ]),
    exemptExtensions: Object.freeze([".d.ts"]),
    scanNote: "跳过 __tests__/preview/e2e",
});

const BASELINE_COMMENT =
    "文件长度 ratchet 基线（task-1030）：行数 + 字节双阈值，存量只许变小。只能由 node scripts/check-file-size.mjs --write-baseline 生成/收缩，勿手改；新增超标文件或基线内变大都会被限制。";

export function isExcluded(relPath) {
    return sharedIsExcluded(relPath, UI_CONFIG.excludeDirs);
}

export function isTypeDeclaration(relPath) {
    return sharedIsTypeDeclaration(relPath, UI_CONFIG.exemptExtensions);
}

export function thresholdsFor(relPath) {
    return sharedThresholdsFor(relPath, UI_CONFIG);
}

export function scanRoot(root) {
    return sharedScanRoot(root, UI_CONFIG);
}

export function evaluate({ files, baseline, exemptions = {} }) {
    return sharedEvaluate({ files, baseline, exemptions, config: UI_CONFIG });
}

export function buildBaseline({ files, previous, prune = false }) {
    return sharedBuildBaseline({ files, previous, prune, config: UI_CONFIG });
}

function main() {
    return runCli(process.argv.slice(2), {
        config: UI_CONFIG,
        root: ROOT,
        baselinePath: DEFAULT_BASELINE,
        baselineComment: BASELINE_COMMENT,
    });
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(resolve(process.argv[1])).href;
if (invokedDirectly) process.exit(main());
