#!/usr/bin/env node
/**
 * i18n 扁平键集合不变量门。
 *
 * <p>要防的具体形态：`src/i18n/flatten-keys.ts` 用 **按 locale 的浅合并**
 * （`Object.assign(merged[locale], subtree)`）——同一 locale 下的两个域文件若写了同一个顶层键，
 * 后者整棵覆盖前者，叶子**静默丢失**，而所有既有门照样 exit 0（同族假绿）。</p>
 *
 * <p>判据：把 `flattenI18nKeys()` 的产物（与真实消费方 `virtual:xihe-i18n-keys`、
 * `test-utils/i18nKeys.ts`、`vite.config.ts` 完全同一条求值路径，**不复制第二份实现**）
 * 归约成「扁平键 → 出现次数（locale 数）」的多重集合，与仓内基线
 * `scripts/i18n-key-baseline.json` **逐键比对**：少键 / 多键 / 计数变化 / locale 集合变化
 * 一律 exit 1 并逐条点名。**不用地板常量**（`MIN_I18N_LEAVES` 那种「丢 356 键照样绿」的形态）。</p>
 *
 * <p>为什么基线与多重集合：两个 locale 的键集合正常应一致。某个键从 2 变 1 表示「只在一个
 * locale 里丢了」，从 1 变 0 表示「两个 locale 都丢了」；两者都能被逐键点名。仅当同一键在
 * 两个 locale 间对调（总数不变、键名不变）这种直接编辑 locale 块的手工形态多重集合看不见——
 * 浅合并丢键不会产生该形态，已在证据里注明边界。</p>
 *
 * <p>额外一层（不依赖基线）：直接按域文件扫描**顶层键根归属**，同一 `locale::根键` 出现在
 * 两个域文件里 ⇒ `E_TOP_LEVEL_COLLISION` exit 1。这一层覆盖「新加的碰撞域文件排在前面、
 * 只丢自己那批新键」的情形——那些新键从未进过基线，多重集合比对看不见，但作者以为写进去的
 * 键实际上被整棵覆盖。</p>
 *
 * 用法：
 *   node scripts/check-i18n-key-invariant.mjs                    # 判定（lint gate 用）
 *   node scripts/check-i18n-key-invariant.mjs --json             # 机读
 *   node scripts/check-i18n-key-invariant.mjs --write-baseline   # 显式重建（丢键默认拒绝）
 *   node scripts/check-i18n-key-invariant.mjs --write-baseline --allow-key-loss
 *   options: --i18n-dir <dir> --baseline <file>
 *
 * 退出码：0 通过 ／ 1 判定失败 ／ 2 用法错误。
 * 空树、空基线、locale 数 0 一律 exit 1（`E_BASELINE_EMPTY`）——「什么都没扫到」不等于绿。
 */
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";
import {
    DEFAULT_I18N_DIR,
    DEFAULT_BASELINE,
    toPosix,
    computeInventory,
    buildBaseline,
    compareBaseline,
} from "./lib/i18n-key/baseline.mjs";

export {
    BASELINE_COMMENT,
    DEFAULT_BASELINE,
    DEFAULT_I18N_DIR,
    HERE,
    UI_ROOT,
    buildBaseline,
    byString,
    compareBaseline,
    computeInventory,
    detectLocales,
    scanDomains,
    toPosix,
    validateBaseline,
} from "./lib/i18n-key/baseline.mjs";

export function decideWriteBaseline(previous, inventory, { allowKeyLoss = false } = {}) {
    if (!previous) return { write: true, error: null, lost: [] };
    const diff = compareBaseline(previous, inventory);
    const keyLoss = diff.lost.length > 0;
    if (keyLoss && !allowKeyLoss) {
        return { write: false, error: "E_REFUSE_SILENT_OVERWRITE", lost: diff.lost };
    }
    return { write: true, error: null, lost: diff.lost };
}

function readBaseline(baselinePath) {
    if (!fs.existsSync(baselinePath))
        return { exists: false, baseline: null, error: "E_BASELINE_EMPTY" };
    try {
        const baseline = JSON.parse(fs.readFileSync(baselinePath, "utf8"));
        return { exists: true, baseline, error: null };
    } catch (error) {
        return { exists: true, baseline: null, error: "E_BASELINE_PARSE: " + error.message };
    }
}

function writeBaselineFile(baselinePath, baseline) {
    const text = JSON.stringify(baseline, null, 4) + "\n";
    fs.writeFileSync(baselinePath, text, "utf8");
}

/** 打印丢失键（最多 limit 条，其余汇总），返回是否还有被截断的项。 */
function printLost(lost, limit = 30) {
    for (const item of lost.slice(0, limit)) {
        console.error(`  - ${item.key}  (baseline count=${item.expected}, now=${item.actual})`);
    }
    if (lost.length > limit) console.error(`  … 另有 ${lost.length - limit} 个键未逐条打印`);
}

/** 打印顶层键碰撞（locale::root <= 域文件列表）。 */
function printCollisions(collisions, limit = 30) {
    for (const item of collisions.slice(0, limit)) {
        const label = item.path ? item.locale + "::" + item.path : item.locale + "::" + item.root;
        const suffix = item.shape ? "（" + item.shape + "：普通域与分片两种形状共用同一根键）" : "";
        console.error(`  ! ${label}  <=  ${item.files.join(", ")}${suffix}`);
    }
    if (collisions.length > limit)
        console.error(`  … 另有 ${collisions.length - limit} 处碰撞未打印`);
}

export function parseArgs(argv) {
    const out = {
        i18nDir: DEFAULT_I18N_DIR,
        baselinePath: DEFAULT_BASELINE,
        json: false,
        writeBaseline: false,
        allowKeyLoss: false,
    };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--json") out.json = true;
        else if (arg === "--write-baseline") out.writeBaseline = true;
        else if (arg === "--allow-key-loss") out.allowKeyLoss = true;
        else if (arg === "--i18n-dir") out.i18nDir = path.resolve(argv[++i]);
        else if (arg === "--baseline") out.baselinePath = path.resolve(argv[++i]);
        else throw new Error("unknown argument: " + arg);
    }
    return out;
}

/** CLI 主流程；返回退出码（不调用 process.exit，便于单测直接调）。 */
export async function runCli(argv) {
    let options;
    try {
        options = parseArgs(argv);
    } catch (error) {
        console.error("[check-i18n-key-invariant] " + error.message);
        return 2;
    }

    const inventory = await computeInventory(options.i18nDir);
    // 结构碰撞优先于「空集」判定：两者都会红，但碰撞必须带结构化清单点名，
    // 否则「分片里写了重名键」会退化成一句 `E_BASELINE_EMPTY`。
    if (inventory.collisions.length > 0) {
        const payload = {
            ok: false,
            error: "E_TOP_LEVEL_COLLISION",
            counts: {
                locales: inventory.locales.length,
                total: inventory.total,
                unique: inventory.unique,
                domainFiles: inventory.domainFiles,
            },
            collisions: inventory.collisions,
        };
        if (options.json) console.log(JSON.stringify(payload, null, 4));
        else {
            console.error(
                "[check-i18n-key-invariant] E_TOP_LEVEL_COLLISION: " +
                    inventory.collisions.length +
                    " 处（同 locale 同一归属键被多个文件声明）",
            );
            printCollisions(inventory.collisions);
        }
        return 1;
    }
    if (inventory.locales.length === 0 || inventory.total === 0) {
        const payload = {
            ok: false,
            error: "E_BASELINE_EMPTY",
            counts: {
                locales: inventory.locales.length,
                total: inventory.total,
                unique: inventory.unique,
                domainFiles: inventory.domainFiles,
            },
        };
        if (options.json) console.log(JSON.stringify(payload, null, 4));
        else
            console.error(
                "[check-i18n-key-invariant] E_BASELINE_EMPTY: locale 数=" +
                    inventory.locales.length +
                    " 域文件=" +
                    inventory.domainFiles +
                    " 键总数=" +
                    inventory.total +
                    " —— 门什么都没扫到，不等于绿",
            );
        return 1;
    }

    const counts = {
        locales: inventory.locales.length,
        total: inventory.total,
        unique: inventory.unique,
        domainFiles: inventory.domainFiles,
    };

    if (options.writeBaseline) {
        if (inventory.collisions.length > 0) {
            const payload = {
                ok: false,
                error: "E_TOP_LEVEL_COLLISION",
                counts,
                collisions: inventory.collisions,
            };
            if (options.json) console.log(JSON.stringify(payload, null, 4));
            else {
                console.error(
                    "[check-i18n-key-invariant] E_TOP_LEVEL_COLLISION: 拒绝用碰撞树重建基线（先修域文件顶层键归属）",
                );
                printCollisions(inventory.collisions);
            }
            return 1;
        }
        const current = readBaseline(options.baselinePath);
        const decision = decideWriteBaseline(current.baseline, inventory, {
            allowKeyLoss: options.allowKeyLoss,
        });
        if (!decision.write) {
            const payload = { ok: false, error: decision.error, counts, lost: decision.lost };
            if (options.json) console.log(JSON.stringify(payload, null, 4));
            else {
                console.error(
                    "[check-i18n-key-invariant] " +
                        decision.error +
                        ": 新清单比基线少 " +
                        decision.lost.length +
                        " 个键，拒绝静默覆盖（确需删除加 --allow-key-loss）",
                );
                printLost(decision.lost);
            }
            return 1;
        }
        const baseline = buildBaseline(inventory);
        writeBaselineFile(options.baselinePath, baseline);
        const payload = {
            ok: true,
            written: toPosix(options.baselinePath),
            counts,
            lost: decision.lost,
        };
        if (options.json) console.log(JSON.stringify(payload, null, 4));
        else {
            console.log(
                "[check-i18n-key-invariant] WROTE baseline " +
                    toPosix(options.baselinePath) +
                    " locales=" +
                    counts.locales +
                    " total=" +
                    counts.total +
                    " unique=" +
                    counts.unique +
                    " lost=" +
                    decision.lost.length,
            );
            printLost(decision.lost);
        }
        return 0;
    }

    const current = readBaseline(options.baselinePath);
    if (current.error) {
        const payload = { ok: false, error: current.error, counts };
        if (options.json) console.log(JSON.stringify(payload, null, 4));
        else console.error("[check-i18n-key-invariant] " + current.error);
        return 1;
    }

    const diff = compareBaseline(current.baseline, inventory);
    const payload = {
        ok: diff.ok,
        error: diff.error,
        counts,
        collisions: diff.collisions,
        lost: diff.lost,
        added: diff.added,
        missingLocales: diff.missingLocales,
        extraLocales: diff.extraLocales,
        totalMismatch: diff.totalMismatch,
    };
    if (options.json) {
        console.log(JSON.stringify(payload, null, 4));
        return diff.ok ? 0 : 1;
    }

    if (!diff.ok) {
        console.error(
            "[check-i18n-key-invariant] " +
                diff.error +
                ": lost=" +
                diff.lost.length +
                " added=" +
                diff.added.length +
                " collisions=" +
                diff.collisions.length +
                " missingLocales=" +
                diff.missingLocales.length +
                " extraLocales=" +
                diff.extraLocales.length +
                " locales=" +
                counts.locales +
                " domains=" +
                counts.domainFiles +
                " total=" +
                counts.total +
                " unique=" +
                counts.unique,
        );
        if (diff.collisions.length > 0) {
            console.error("顶层键碰撞（同一 locale 下两个域文件写同一个根键，后者整棵覆盖前者）：");
            printCollisions(diff.collisions);
        }
        if (diff.lost.length > 0) {
            console.error(
                "丢失的键（i18n 扁平键集合比基线收缩，通常是域文件顶层键撞车导致浅合并覆盖）：",
            );
            printLost(diff.lost);
        }
        if (diff.added.length > 0) {
            console.error("新增的键（确认无误后跑 --write-baseline 显式更新基线）：");
            for (const item of diff.added.slice(0, 30)) {
                console.error(
                    `  + ${item.key}  (baseline count=${item.expected}, now=${item.actual})`,
                );
            }
        }
        for (const locale of diff.missingLocales) console.error("  - locale 消失: " + locale);
        for (const locale of diff.extraLocales) console.error("  + locale 新增: " + locale);
        if (diff.totalMismatch)
            console.error("  total/unique 漂移: " + JSON.stringify(diff.totalMismatch));
        return 1;
    }

    console.log(
        "[check-i18n-key-invariant] PASS locales=" +
            counts.locales +
            " domains=" +
            counts.domainFiles +
            " total=" +
            counts.total +
            " unique=" +
            counts.unique,
    );
    return 0;
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;
if (invokedDirectly) {
    runCli(process.argv.slice(2)).then((code) => process.exit(code));
}
