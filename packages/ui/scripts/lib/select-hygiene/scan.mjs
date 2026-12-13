import { readFileSync } from "node:fs";
import * as rules from "./rules.mjs";
/**
 * select/combobox 卫生扫描与基线比对。
 *
 * <p>由 `check-select-hygiene.mjs` 拆分而来。
 */
import path from "node:path";

const {
    ALIGN_TAGS,
    BASELINE,
    DEFAULT_UI_ROOT,
    EXIT,
    TRIGGER_TAGS,
    VENDOR_TAGS,
    exclusiveToggleGroups,
    lineAt,
    pushHit,
    readIfExists,
    relFile,
    stripComments,
    tagChunk,
    triggerWidthVerdict,
    walkFiles,
} = rules;
export function scan(root = DEFAULT_UI_ROOT) {
    const red = [];
    const weak = [];
    const dynamic = [];
    const inventory = [];
    const files = walkFiles(path.join(root, "src"));

    // SH1 / SH2：vendor 基座
    const selectTriggerAbs = path.join(root, "src/components/ui/select/SelectTrigger.vue");
    const selectValueAbs = path.join(root, "src/components/ui/select/SelectValue.vue");
    const selectContentAbs = path.join(root, "src/components/ui/select/SelectContent.vue");
    const comboListAbs = path.join(root, "src/components/ui/combobox/ComboboxList.vue");
    for (const [abs, required, rule] of [
        [selectTriggerAbs, ["min-w-0 max-w-full", "*:data-[slot=select-value]:truncate"], "SH1"],
        [selectValueAbs, ["min-w-0", "truncate"], "SH1"],
    ]) {
        const raw = readIfExists(abs);
        if (raw === null) {
            pushHit(red, {
                rule,
                file: relFile(root, abs),
                line: 1,
                message: "找不到 vendor 文件（扫描根错了？）",
            });
            continue;
        }
        for (const token of required) {
            if (!stripComments(raw).includes(token)) {
                pushHit(red, {
                    rule,
                    file: relFile(root, abs),
                    line: 1,
                    message: `基座缺少可收缩约束 ${token}（调用点逐个补 class 不算修好）`,
                });
            }
        }
    }
    for (const [abs, required, forbidden, rule] of [
        [
            selectContentAbs,
            ["overflow-x-hidden", "min-w-(--reka-select-trigger-width)"],
            /(?:^|[^a-z-])w-\(--reka-select-trigger-width\)/u,
            "SH2",
        ],
        [comboListAbs, ["overflow-x-hidden", "reka-combobox-trigger-width"], null, "SH2"],
    ]) {
        const raw = readIfExists(abs);
        if (raw === null) continue;
        const text = stripComments(raw);
        for (const token of required) {
            if (!text.includes(token)) {
                pushHit(red, {
                    rule,
                    file: relFile(root, abs),
                    line: 1,
                    message: `弹层缺少 ${token}（横向滚动条会从这层漏出）`,
                });
            }
        }
        if (forbidden && forbidden.test(text)) {
            pushHit(red, {
                rule,
                file: relFile(root, abs),
                line: 1,
                message:
                    "弹层仍写死 w-(--reka-…-trigger-width)（再加 p-1 必溢出 8px；最小宽度应只放在 Content）",
            });
        }
    }

    // SH4：vendor 默认方向
    for (const rel of [
        "src/components/ui/select/SelectContent.vue",
        "src/components/ui/combobox/ComboboxList.vue",
        "src/components/ui/dropdown-menu/DropdownMenuContent.vue",
        "src/components/ui/popover/PopoverContent.vue",
    ]) {
        const raw = readIfExists(path.join(root, rel));
        if (raw === null) continue;
        const match = /\balign:\s*(["'])([a-z-]+)\1/u.exec(stripComments(raw));
        if (!match || match[2] !== "start") {
            pushHit(red, {
                rule: "SH4",
                file: rel,
                line: match ? lineAt(stripComments(raw), match.index) : 1,
                message: `弹层默认 align 必须是 start（现值 ${match ? match[2] : "(缺失)"}）；同一组弹层不得 start/end/center 并存`,
            });
        }
    }

    // SH3 / SH4 / SH5：调用点
    for (const abs of files) {
        const rel = relFile(root, abs);
        if (VENDOR_TAGS.test(rel)) continue;
        const raw = readFileSync(abs, "utf8");
        const text = stripComments(raw);

        for (const tagName of TRIGGER_TAGS) {
            let cursor = 0;
            while (true) {
                const open = text.indexOf(`<${tagName}`, cursor);
                if (open === -1) break;
                cursor = open + 1;
                const chunk = tagChunk(text, open);
                const verdict = triggerWidthVerdict(chunk);
                const line = lineAt(text, open);
                if (verdict.dynamic) {
                    dynamic.push({
                        rule: "SH3",
                        file: rel,
                        line,
                        message: "动态 :class，无法静态判定宽度约束",
                    });
                    continue;
                }
                if (!verdict.ok) {
                    pushHit(red, {
                        rule: "SH3",
                        file: rel,
                        line,
                        message: `${tagName} 缺少可收缩约束（min-w-0 / max-w-* / truncate / flex-1 / 显式可伸缩 w-*），长文本会撑出横向滚动条`,
                    });
                }
                inventory.push({ rule: "SH3", file: rel, line, tag: tagName, cls: verdict.cls });
            }
        }

        for (const tagName of ALIGN_TAGS) {
            let cursor = 0;
            while (true) {
                const open = text.indexOf(`<${tagName}`, cursor);
                if (open === -1) break;
                cursor = open + 1;
                const chunk = tagChunk(text, open);
                const align = /\balign\s*=\s*["']([a-z-]+)["']/u.exec(chunk);
                if (align && align[1] !== "start") {
                    pushHit(red, {
                        rule: "SH4",
                        file: rel,
                        line: lineAt(text, open),
                        message: `${tagName} 显式 align="${align[1]}"，与全局 start 并存会造成「左下方弹出/右对齐」观感`,
                    });
                }
            }
        }

        for (const group of exclusiveToggleGroups(text)) {
            pushHit(red, {
                rule: "SH5",
                file: rel,
                line: group.lines[0],
                message: `互斥选项用 ${[...group.kinds].join(" + ")} 表达（变量 ${group.key} 的 ${group.lines.length} 个分支）⇒ 必须 radio / segmented`,
            });
        }
    }

    return { red, weak, dynamic, inventory, scannedFiles: files.length };
}

export function countBy(red) {
    const map = new Map();
    for (const hit of red) {
        const key = `${hit.rule}\u0000${hit.file}`;
        map.set(key, (map.get(key) ?? 0) + 1);
    }
    return map;
}

/**
 * 基线与现值对账：新增红、缩水 WARN、过期红、**基线文件失踪**。
 *
 * <p>旧版的 `ok = added.length === 0 && !expired` **不看 `shrunk`**，
 * 于是「代码被搬走」（拆分/改名后基线指向的对象已不在原地）与「问题被真修好」
 * 在门眼里同形，两者都只进 `shrunk` 然后照样 exit 0。门的「只减不增」设计
 * 天生看不见「对象没了」—— 基线对象消失必须与「真修好」分开判。</p>
 *
 * <p>现在按**磁盘事实**分档，判据可执行、不靠人记得改：</p>
 *   - 条目 `file` **在扫描根下不存在** ⇒ `missing`（记 `E_BASELINE_FILE_MISSING`）⇒ **红**，
 *     逐条点名并要求把 `file:` 重指向到新落点；
 *   - 条目 `file` **仍存在**但命中数下降 ⇒ 仍是 `shrunk`（真修好了），只 WARN 不红。
 *
 * <p>`fileExists` 由调用方注入（默认按 `root` 拼路径判在），夹具才能在不碰真实树的情况下
 * 跑反证。</p>
 */
export function compareBaseline({
    red,
    baseline = BASELINE,
    today = new Date().toLocaleDateString("sv-SE"),
    fileExists = () => true,
}) {
    const current = countBy(red);
    const entries = baseline.entries ?? [];
    const known = new Map(entries.map((entry) => [`${entry.rule}\u0000${entry.file}`, entry]));
    const added = [];
    const shrunk = [];
    const missing = [];
    const covered = [];
    for (const [key, count] of current) {
        const entry = known.get(key);
        const [rule, file] = key.split("\u0000");
        if (!entry) {
            added.push({ rule, file, count, baseline: 0 });
        } else if (count > entry.count) {
            added.push({ rule, file, count, baseline: entry.count });
        } else if (count < entry.count) {
            shrunk.push({ rule, file, count, baseline: entry.count });
        } else {
            covered.push({ rule, file, count });
        }
    }
    for (const entry of entries) {
        const key = `${entry.rule}\u0000${entry.file}`;
        if (current.has(key)) continue;
        // 命中归零有两种成因，必须分开：**文件还在** = 违规写法被清掉了（允许，收账）；
        // **文件没了** = 代码被搬走/删掉，门从此扫不到对象（不允许静默变绿）。
        if (!fileExists(entry.file)) {
            missing.push({ rule: entry.rule, file: entry.file, baseline: entry.count });
        } else {
            shrunk.push({ rule: entry.rule, file: entry.file, count: 0, baseline: entry.count });
        }
    }
    const expired = !baseline.reviewBy || baseline.reviewBy < today;
    const ok = added.length === 0 && missing.length === 0 && !expired;
    return {
        ok,
        code: ok ? EXIT.PASS : EXIT.RED,
        // 失踪条目单独给一个错误码，读数上必须与「新增红」「过期」可区分。
        error: missing.length > 0 ? "E_BASELINE_FILE_MISSING" : null,
        added,
        shrunk,
        missing,
        covered,
        expired,
        today,
    };
}

export function format(result, baselineResult, json) {
    if (json) {
        return `${JSON.stringify(
            {
                ok: baselineResult.ok,
                scannedFiles: result.scannedFiles,
                red: result.red,
                weak: result.weak,
                dynamic: result.dynamic,
                baseline: {
                    reviewBy: BASELINE.reviewBy,
                    added: baselineResult.added,
                    shrunk: baselineResult.shrunk,
                    missing: baselineResult.missing,
                    error: baselineResult.error,
                    covered: baselineResult.covered.length,
                    expired: baselineResult.expired,
                },
            },
            null,
            2,
        )}\n`;
    }
    const lines = [];
    lines.push(
        `[select-hygiene] scanned ${result.scannedFiles} files; red ${result.red.length} / new ${baselineResult.added.length}` +
            ` / baseline-covered ${baselineResult.covered.length} / dynamic ${result.dynamic.length}` +
            ` / missing ${baselineResult.missing.length}`,
    );
    // 失踪条目必须点名并给错误码：它和「新增红」「过期」是三种不同的红，读数上要能分开。
    for (const item of baselineResult.missing) {
        lines.push(
            `  RED ${baselineResult.error} ${item.rule} ${item.file} — 基线指向的文件已不在磁盘上` +
                `（存量 ${item.baseline} 条命中随文件一起消失）⇒ 把这条 file: 重指向到拆分后的新落点，` +
                `不要删条目掩盖`,
        );
    }
    for (const item of baselineResult.added) {
        lines.push(
            `  RED NEW ${item.rule} ${item.file} (now ${item.count}, baseline ${item.baseline})`,
        );
    }
    if (baselineResult.expired) {
        lines.push(
            `  RED EXPIRED baseline reviewBy=${BASELINE.reviewBy}（过期即失败，先复核再续期）`,
        );
    }
    for (const item of baselineResult.shrunk) {
        lines.push(
            `  WARN SHRINK ${item.rule} ${item.file} (now ${item.count}, baseline ${item.baseline}) — 删掉对应基线行`,
        );
    }
    const coveredKeys = new Set(
        baselineResult.covered.map((item) => `${item.rule}\u0000${item.file}`),
    );
    for (const item of baselineResult.covered) {
        lines.push(`  BASE ${item.rule} ${item.file} ×${item.count}`);
    }
    for (const hit of result.red) {
        if (coveredKeys.has(`${hit.rule}\u0000${hit.file}`)) continue;
        if (baselineResult.shrunk.some((item) => item.rule === hit.rule && item.file === hit.file))
            continue;
        lines.push(`  RED ${hit.rule} ${hit.file}:${hit.line} — ${hit.message}`);
    }
    for (const note of result.dynamic) {
        lines.push(`  NOTE ${note.rule} ${note.file}:${note.line} — ${note.message}`);
    }
    lines.push(
        `[select-hygiene] ${baselineResult.ok ? "PASS" : "FAIL"} (exit ${baselineResult.code})`,
    );
    return `${lines.join("\n")}\n`;
}

// ---------------------------------------------------------------------------
// selftest：在一次性夹具树上证明每条规则正例 + 反例（不碰真实树）
// ---------------------------------------------------------------------------
