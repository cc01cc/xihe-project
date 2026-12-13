#!/usr/bin/env node
/**
 * check-select-hygiene.mjs — 下拉/弹层一致性门。
 *
 * 为什么另起一门：已有 `check:select-contract` 只量「弹层默认怎么开」（popper / align /
 * 宽度跟触发器），不量「触发器自身能不能收缩」与「同组弹层方向是否只有一种」；
 * `check-dialog-shape` 只管对话框滚动。要拦的真实形态是「触发器内容撑破 flex 子项
 * ⇒ overflow-x 变 auto ⇒ 出现横向滚动条 / 选项被截成 `智…`」，静态门此前完全没覆盖。
 *
 * 规则（红 = exit 1）：
 *   SH1 基座：SelectTrigger 必须 `min-w-0` + `max-w-full` + value `truncate`；SelectValue 自身也必须
 *       `min-w-0` + `truncate`（只改调用点不算修好 —— 卡面要求「基座一次修好」）。
 *   SH2 弹层：SelectContent / ComboboxList 必须 `overflow-x-hidden`，且 Select 的最小宽度
 *       只能落在 Content（`min-w-(--reka-...-trigger-width)`），不得再回到「Content + viewport 各取一次
 *       触发器宽」——实测 534 vs 542，多出的 8px 就是横向滚动条。
 *   SH3 调用点：每个 SelectTrigger / ComboboxTrigger 必须有「可收缩或显式宽度」约束
 *       （`min-w-0` / `max-w-*` / `truncate` / `flex-1` / `w-full` / `w-max` / `w-<scale>` / `min-w-(…)` / `max-w-(…)`）。
 *       存量按「文件 × 规则计数」设基线，只减不增（形如 scripts/check-cp-baseline.mjs）。
 *   SH4 方向：SelectContent / ComboboxContent / DropdownMenuContent / PopoverContent 的默认
 *       `align` 必须是 `start`（用户原话：从图标右下方弹出，而不是左下方造成右对齐观感）；
 *       调用点写 `align="end"` / `align="center"` 一律红，保证同组不会两种方向并存。
 *   SH5：同一文件里 ≥2 个互斥单选被 `Checkbox`（或 `aria-pressed` 开关按钮）表达：
 *       `:model-value="mode === 'a'"` + `mode === 'b'` ⇒ 红（必须 radio / segmented）。
 *
 * 用法：
 *   node packages/ui/scripts/check-select-hygiene.mjs                 # 阻断：新违规 exit 1
 *   node packages/ui/scripts/check-select-hygiene.mjs --json
 *   node packages/ui/scripts/check-select-hygiene.mjs --path <dir>    # 换扫描根（夹具/子树）
 *   node packages/ui/scripts/check-select-hygiene.mjs --print-baseline
 *   node packages/ui/scripts/check-select-hygiene.mjs --selftest
 *
 * 退出码：0 通过（存量基线覆盖）/ 1 新违规或基线过期 / 2 用法或环境错误。
 */
import { existsSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import path from "node:path";
import process from "node:process";
import { fileURLToPath } from "node:url";
import { EXIT, DEFAULT_UI_ROOT, BASELINE } from "./lib/select-hygiene/rules.mjs";
import { scan, countBy, compareBaseline, format } from "./lib/select-hygiene/scan.mjs";

export {
    ALIGN_TAGS,
    BASELINE,
    DEFAULT_UI_ROOT,
    EXIT,
    HERE,
    SCAN_EXTS,
    SKIP_DIRS,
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
} from "./lib/select-hygiene/rules.mjs";
export { compareBaseline, countBy, format, scan } from "./lib/select-hygiene/scan.mjs";

const FIXTURES = {
    "src/components/ui/select/SelectTrigger.vue": `<template>
    <SelectTrigger :class="cn('flex w-fit min-w-0 max-w-full items-center *:data-[slot=select-value]:min-w-0 *:data-[slot=select-value]:truncate')">
        <slot />
    </SelectTrigger>
</template>`,
    "src/components/ui/select/SelectValue.vue": `<template><SelectValue class="min-w-0 flex-1 truncate text-left" /></template>`,
    "src/components/ui/select/SelectContent.vue": `<script setup lang="ts">
const props = withDefaults(defineProps(), { position: "popper", align: "start", sideOffset: 4 });
</script>
<template>
    <SelectContent :class="cn('bg-popover w-max min-w-(--reka-select-trigger-width) max-w-(--reka-select-content-available-width) overflow-x-hidden overflow-y-auto p-1')" />
</template>`,
    "src/components/ui/combobox/ComboboxList.vue": `<script setup lang="ts">
const props = withDefaults(defineProps(), { position: "popper", align: "start", sideOffset: 4 });
</script>
<template>
    <ComboboxContent :class="cn('w-(--reka-combobox-trigger-width) min-w-(--reka-combobox-trigger-width) overflow-x-hidden overflow-y-auto')" />
</template>`,
    "src/components/ui/dropdown-menu/DropdownMenuContent.vue": `<script setup lang="ts">
const props = withDefaults(defineProps(), { align: "start", sideOffset: 4 });
</script>
<template><DropdownMenuContent /></template>`,
    "src/components/ui/popover/PopoverContent.vue": `<script setup lang="ts">
const props = withDefaults(defineProps(), { align: "start", sideOffset: 4 });
</script>
<template><PopoverContent /></template>`,
    "src/features/demo/Clean.vue": `<template>
    <SelectTrigger class="min-w-0 w-full"><SelectValue /></SelectTrigger>
    <ComboboxTrigger class="min-w-0 flex-1"><slot /></ComboboxTrigger>
    <SelectContent align="start"><SelectItem value="a">A</SelectItem></SelectContent>
    <Checkbox :model-value="one" />
</template>`,
};

function writeFixture(root, rel, text) {
    const abs = path.join(root, rel);
    mkdirSync(path.dirname(abs), { recursive: true });
    writeFileSync(abs, text, "utf8");
}

function resetFixtures(root) {
    rmSync(root, { recursive: true, force: true });
    for (const [rel, text] of Object.entries(FIXTURES)) writeFixture(root, rel, text);
}

function hasRule(red, rule) {
    return red.some((hit) => hit.rule === rule);
}

export function selftest() {
    const root = path.resolve(DEFAULT_UI_ROOT, "..", "..", ".tmp", "task-926-selftest");
    resetFixtures(root);
    const cases = [];
    const clean = scan(root);
    cases.push({ name: "clean fixture", pass: clean.red.length === 0 });

    // SH1：基座丢 min-w-0
    writeFixture(
        root,
        "src/components/ui/select/SelectTrigger.vue",
        FIXTURES["src/components/ui/select/SelectTrigger.vue"].replace("min-w-0 ", ""),
    );
    cases.push({ name: "SH1 base trigger loses min-w-0", pass: hasRule(scan(root).red, "SH1") });

    // SH2：弹层回到「Content + viewport 各取一次触发器宽」
    resetFixtures(root);
    writeFixture(
        root,
        "src/components/ui/select/SelectContent.vue",
        FIXTURES["src/components/ui/select/SelectContent.vue"].replace("overflow-x-hidden ", ""),
    );
    cases.push({
        name: "SH2 content loses overflow-x-hidden",
        pass: hasRule(scan(root).red, "SH2"),
    });

    // SH3：调用点没有任何宽度约束
    resetFixtures(root);
    writeFixture(
        root,
        "src/features/demo/Bad.vue",
        `<template>\n    <SelectTrigger class="rounded border">\n        <SelectValue />\n    </SelectTrigger>\n</template>`,
    );
    cases.push({
        name: "SH3 call site without shrinkability",
        pass: hasRule(scan(root).red, "SH3"),
    });

    // SH3 反证：w-fit 不算可收缩
    writeFixture(
        root,
        "src/features/demo/Bad.vue",
        `<template>\n    <SelectTrigger class="w-fit">\n        <SelectValue />\n    </SelectTrigger>\n</template>`,
    );
    cases.push({
        name: "SH3 w-fit is not a shrink constraint",
        pass: hasRule(scan(root).red, "SH3"),
    });

    // SH4：调用点 align=end
    writeFixture(
        root,
        "src/features/demo/Bad.vue",
        `<template>\n    <SelectContent align="end" class="min-w-0" />\n</template>`,
    );
    cases.push({ name: "SH4 call site align=end", pass: hasRule(scan(root).red, "SH4") });

    // SH5：两个 Checkbox 表达互斥单选
    writeFixture(
        root,
        "src/features/demo/Bad.vue",
        `<template>\n    <Checkbox :model-value="mode === 'a'" />\n    <Checkbox :model-value="mode === 'b'" />\n</template>`,
    );
    cases.push({ name: "SH5 checkbox mutual exclusion", pass: hasRule(scan(root).red, "SH5") });

    // SH5 反证：单选已用 RadioGroup
    writeFixture(
        root,
        "src/features/demo/Bad.vue",
        `<template>\n    <RadioGroup v-model="mode">\n        <RadioGroupItem value="a" />\n        <RadioGroupItem value="b" />\n    </RadioGroup>\n</template>`,
    );
    cases.push({
        name: "SH5 Antipattern cleared by RadioGroup",
        pass: !hasRule(scan(root).red, "SH5"),
    });

    // ---- `missing` 与 `shrunk` 必须能分开判（反证，不碰真实树）----
    // 反证 ①：基线条目的 file 不在磁盘上 ⇒ E_BASELINE_FILE_MISSING + 红。
    // 这正是旧版的失明形态：ok 只看 added/expired，「文件被搬走」只进 shrunk 然后照样绿。
    const moved = compareBaseline({
        red: [],
        baseline: {
            reviewBy: "2099-01-01",
            entries: [{ rule: "SH3", file: "src/features/demo/Gone.vue", count: 2 }],
        },
        fileExists: () => false,
    });
    cases.push({
        name: "E_BASELINE_FILE_MISSING when baseline file is gone",
        pass:
            moved.code === EXIT.RED &&
            moved.error === "E_BASELINE_FILE_MISSING" &&
            moved.missing.length === 1 &&
            moved.shrunk.length === 0,
    });

    // 反证 ②：文件仍在、违规写法被清空 ⇒ 仍按 shrunk 放行（证明没把「真修好」也拦掉）。
    const fixed = compareBaseline({
        red: [],
        baseline: {
            reviewBy: "2099-01-01",
            entries: [{ rule: "SH3", file: "src/features/demo/Bad.vue", count: 1 }],
        },
        fileExists: (rel) => existsSync(path.join(root, rel)),
    });
    cases.push({
        name: "cleared violation on an existing file stays PASS as shrunk",
        pass:
            fixed.code === EXIT.PASS &&
            fixed.error === null &&
            fixed.missing.length === 0 &&
            fixed.shrunk.length === 1,
    });

    // 反证 ③：同一 file 计数上升仍算新增红（missing 档没有抢走 added 的判定）。
    const grown = compareBaseline({
        red: [
            { rule: "SH3", file: "src/features/demo/Bad.vue", line: 1 },
            { rule: "SH3", file: "src/features/demo/Bad.vue", line: 2 },
        ],
        baseline: {
            reviewBy: "2099-01-01",
            entries: [{ rule: "SH3", file: "src/features/demo/Bad.vue", count: 1 }],
        },
        fileExists: () => true,
    });
    cases.push({
        name: "count growth on an existing file still reports added",
        pass:
            grown.code === EXIT.RED &&
            grown.error === null &&
            grown.added.length === 1 &&
            grown.missing.length === 0,
    });

    rmSync(root, { recursive: true, force: true });

    const failed = cases.filter((item) => !item.pass);
    for (const item of cases) {
        process.stdout.write(`${item.pass ? "PASS" : "FAIL"} ${item.name}\n`);
    }
    process.stdout.write(
        `[select-hygiene] selftest ${cases.length - failed.length}/${cases.length}\n`,
    );
    return failed.length === 0;
}

const FLAGS = new Set(["--json", "--print-baseline", "--selftest"]);

/** 解析参数：未知参数一律报错（exit 2），不留任何静默降档开关。 */
function parseArgs(argv) {
    const opts = { json: false, printBaseline: false, selftest: false, scanRoot: null };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--path") {
            const value = argv[i + 1];
            if (value === undefined || value.startsWith("--")) {
                return { error: "--path 缺少目录参数" };
            }
            opts.scanRoot = value;
            i += 1;
        } else if (FLAGS.has(arg)) {
            if (arg === "--json") opts.json = true;
            else if (arg === "--print-baseline") opts.printBaseline = true;
            else opts.selftest = true;
        } else {
            return { error: `unknown argument: ${arg}` };
        }
    }
    return { opts };
}

function main(argv) {
    const parsed = parseArgs(argv);
    if (parsed.error) {
        process.stderr.write(`[select-hygiene] ${parsed.error}\n`);
        return EXIT.BAD_INPUT;
    }
    const { opts } = parsed;
    if (opts.selftest) return selftest() ? EXIT.PASS : EXIT.RED;
    const root = opts.scanRoot === null ? DEFAULT_UI_ROOT : path.resolve(opts.scanRoot);
    if (!existsSync(path.join(root, "src"))) {
        process.stderr.write(`[select-hygiene] 扫描根没有 src/: ${root}\n`);
        return EXIT.BAD_INPUT;
    }
    const result = scan(root);
    if (opts.printBaseline) {
        const entries = [...countBy(result.red)].map(([key, count]) => {
            const [rule, file] = key.split("\u0000");
            return { rule, file, count };
        });
        process.stdout.write(
            `${JSON.stringify({ reviewBy: BASELINE.reviewBy, entries }, null, 2)}\n`,
        );
        return EXIT.PASS;
    }
    const baselineResult = compareBaseline({
        red: result.red,
        fileExists: (rel) => existsSync(path.join(root, rel)),
    });
    process.stdout.write(format(result, baselineResult, opts.json));
    return baselineResult.code;
}

if (
    process.argv[1] &&
    path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url))
) {
    process.exitCode = main(process.argv.slice(2));
}
