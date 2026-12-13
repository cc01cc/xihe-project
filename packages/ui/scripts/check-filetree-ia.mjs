#!/usr/bin/env node
/**
 * check-filetree-ia.mjs — 文件面板信息架构门。
 *
 * 为什么需要静态门：这批缺陷全是「**某个块挂在错误的容器里**」—— vitest 能测组件行为，
 * 但「文件页签里不该有 git 状态块 / 不该有整块声明卡片」是跨文件的位置契约
 * （FileTreePanel + TreeNodeList + i18n 文案），只有源码能表达。
 *
 * 规则（红 = exit 1）：
 *   FT1 文件面板不得再渲染仓库状态块：`workspace-git-readface*` 与
 *       `getWorkspaceGitStatus` 都不得出现在 FileTreePanel.vue
 *       （待提交读数的权威宿主是 dock「变更」面板 WorkspaceChangesPanel 的「待提交」tab）。
 *   FT2 文件面板不得再渲染嵌套声明卡片块：`nested-repos-panel` / `nested-repo-row` 不得出现。
 *   FT3 树行展开控件必须是 `aria-expanded`，且 `▼`/`▶` 字形不得再出现在 TreeNodeList.vue。
 *   FT4 声明动作必须在树行内（TreeNodeList 带 `nested-repo-declare`），
 *       且不得由面板顶部整块承载（与 FT2 互证：入口存在的位置必须是行内组件）。
 *   FT5 内部术语不得出屏：`声明为根` / `嵌套仓` / `Declare as root` / `Nested repo`
 *       在 zh/en 两侧的用户可见文案里都必须为 0 命中；本门拥有的键必须两侧同时存在。
 *       取数面**跟随聚合入口** `src/i18n/index.ts`（见下方 I18N_INDEX），并且**输出两侧叶子键数**：
 *       任一 locale 取到 0 个键 ⇒ 红（「抽取为空」不等于绿）。
 *   FT6 布局读数口径（`--ax`）：文件树可见高度 ≥ 面板高度 60%（改前实测 13.5% / 9.3%）。
 *       —— 「文件树可见高度」= **树的滚动容器**与面板的相交高度（不是树的内容高：内容只有
 *       三行时恒等于 92px，量不出顶部块被挤掉的那部分）。改前该容器被 git 状态块 +
 *       两张声明卡片压到 ~59%（面板 680px − 头 32 − git 51.4 − 搜索 33 − 卡片 160.9）。
 *   FT7 迁回判据（`--ax`）：文件面板里删掉的待提交读数必须**仍可用** —— dock「变更」页签的
 *       「待提交」tab 里能看到同一个读数（计数或「不是 Git 仓库」），否则「拆 IA」就变成了「删功能」。
 *
 * 用法：
 *   node scripts/check-filetree-ia.mjs                # 静态门（FT1-FT5）
 *   node scripts/check-filetree-ia.mjs --json         # 机器读
 *   node scripts/check-filetree-ia.mjs --selftest     # 反证：把违规写回内存源码必须 FAIL
 *   node scripts/check-filetree-ia.mjs --ax <workspaceUrl>
 *       # 真浏览器读数（FT6 + FT3/FT5 的 DOM 侧实证）
 *       # 口令只从 XIHE_ADMIN_PASSWORD_FILE 或 .local/dev/admin-password 读入，绝不打印
 *
 * 退出码：0 PASS / 1 FAIL / 2 用法或环境错误（含聚合入口读不到）。
 */
import path from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

import {
    EXIT,
    UI_ROOT,
    collectRootLeaves,
    evaluate,
    loadSources,
    report,
} from "./lib/filetree-ia/core.mjs";
import { runAx } from "./lib/filetree-ia/ax.mjs";

function runSelftest(root) {
    const base = loadSources(root).sources;
    // 反证要改 locale，但 `loadSources` 只跑一次；直接改 base.locales 会让上一个反证的
    // 写回污染下一个反证（甚至让「基线不干净」检查失去意义），所以每支都要一份全新的取数。
    const freshLocales = (r) => collectRootLeaves(r).byLocale;
    const clean = evaluate(base);
    if (clean.length > 0) {
        process.stderr.write("[filetree-ia] SELFTEST FAIL 基线不干净：\n");
        for (const problem of clean) process.stderr.write(`  - ${problem}\n`);
        return EXIT.RED;
    }
    const expectFail = (name, mutate, needle) => {
        const sources = { ...base };
        mutate(sources);
        const problems = evaluate(sources);
        if (!problems.some((problem) => problem.includes(needle))) {
            process.stderr.write(`[filetree-ia] SELFTEST FAIL ${name}: 未命中 ${needle}\n`);
            return false;
        }
        process.stdout.write(`[filetree-ia] selftest ok: ${name}\n`);
        return true;
    };

    const cases = [
        // FT1：把状态块塞回文件面板（DOM 侧）。
        expectFail(
            "把仓库状态块塞回文件面板",
            (s) => {
                s.panel = s.panel.replace(
                    '<div v-if="creatingFile"',
                    '<div data-testid="workspace-git-readface"></div>\n        <div v-if="creatingFile"',
                );
            },
            "FT1",
        ),
        // FT1 反证 B：只藏块、仍取数 ⇒ 也必须红（否则「v-if=false」能骗过门）。
        expectFail(
            "藏块但保留取数通道",
            (s) => {
                s.panel = `${s.panel}\n// const gitRead = getWorkspaceGitStatus();\n`;
                // 注释不算 ⇒ 用真 import 再判一次。
                s.panel = s.panel.replace(
                    'import FileTree from "./FileTree.vue";',
                    'import FileTree from "./FileTree.vue";\nimport { getWorkspaceGitStatus } from "../../../composables/api";',
                );
            },
            "FT1",
        ),
        // FT2：声明卡片块回到顶部。
        expectFail(
            "把声明卡片放回面板顶部",
            (s) => {
                s.panel = s.panel.replace(
                    '<div v-if="creatingFile"',
                    '<div data-testid="nested-repos-panel"></div>\n        <div v-if="creatingFile"',
                );
            },
            "FT2",
        ),
        // FT3：箭头字形回到行内 + aria-expanded 撤掉。
        expectFail(
            "展开控件退回文本箭头",
            (s) => {
                s.row = s.row.replace(
                    ":aria-expanded=\"node.type === 'directory' ? isExpanded : undefined\"",
                    "",
                );
                s.row = s.row.replace(
                    "</button>",
                    '{{ isExpanded ? "▼" : "▶" }}\n                        </button>',
                );
            },
            "FT3",
        ),
        // FT4：行内入口消失（挪回面板 ⇒ FT2 也会红，但 FT4 单独钉一次位置契约）。
        expectFail(
            "树行内不再有声明入口",
            (s) => {
                s.row = s.row.replace(/nested-repo-declare/g, "row-action-removed");
            },
            "FT4",
        ),
        // FT5：内部术语回到 zh 文案。
        expectFail(
            "zh 文案写回「声明为根」",
            (s) => {
                s.locales = freshLocales(root);
                s.locales.get("zh-CN").set("workspace.nestedRepoDeclare", "声明为根");
            },
            "FT5",
        ),
        // FT5 反证 B：只改一侧（en 漏改）⇒ 双语同批也必须红。
        expectFail(
            "只改中文不改英文",
            (s) => {
                s.locales = freshLocales(root);
                s.locales.get("en-US").set("workspace.nestedRepoDeclare", "Declare as root");
            },
            "FT5",
        ),
        // FT5 反证 C：卡片标题键复活。
        expectFail(
            "卡片标题键复活",
            (s) => {
                s.locales = freshLocales(root);
                s.locales.get("zh-CN").set("workspace.nestedReposTitle", "未声明的嵌套 Git 仓库");
            },
            "FT5",
        ),
        // FT5 反证 D（实测的原始故障形态）：取数面读到 0 个键。
        // 旧写法在这种情况下只会报「缺 6 个键」，而如果 OWNED_KEYS 哪天也空了，
        // 旧门就**全绿**通过 —— 抽取为空必须独立判红。
        expectFail(
            "locale 取到 0 个叶子键（抽取为空必红）",
            (s) => {
                s.locales = new Map([
                    ["zh-CN", new Map()],
                    ["en-US", new Map()],
                ]);
            },
            "取到 0 个",
        ),
        // FT5 反证 E：整个取数面失效（一条 locale 都没有）⇒ 同样必须红。
        expectFail(
            "取数面读到 0 个 locale",
            (s) => {
                s.locales = new Map();
            },
            "FT5",
        ),
        // FT5 反证 F：本门取数面与真实消费方（`flattenI18nKeys`）键集合分叉
        // ⇒ 必须红。这条钉的是「注释说同源」不可信 —— 只有每次都真的对拍才不会悄悄分叉。
        expectFail(
            "取数面与 flattenI18nKeys 口径分叉",
            (s) => {
                s.parity = {
                    ok: false,
                    flattenCount: 920,
                    mineCount: 919,
                    missing: ["workspace.nestedRepoDeclare"],
                    extra: [],
                };
            },
            "口径分叉",
        ),
    ];

    if (!cases.every(Boolean)) return EXIT.RED;
    process.stdout.write(`[filetree-ia] selftest PASS（${cases.length} 组反证全部命中）\n`);
    return EXIT.PASS;
}

/**
 * FT6 真浏览器读数：文件树可见高度 / 面板高度 ≥ 60%，并顺带实证 FT3（无箭头字形、
 * 有 aria-expanded）与 FT5（面板文本里没有内部术语）。
 */
function parseArgs(argv) {
    const out = {};
    for (let i = 0; i < argv.length; i += 1) {
        const token = argv[i];
        if (!token.startsWith("--")) {
            process.stderr.write(`[filetree-ia] 多余参数 ${token}\n`);
            process.exit(EXIT.BAD_INPUT);
        }
        const name = token.slice(2);
        if (["json", "selftest"].includes(name)) {
            out[name] = true;
            continue;
        }
        if (name === "ax" || name === "root") {
            const value = argv[i + 1];
            if (!value || value.startsWith("--")) {
                process.stderr.write(`[filetree-ia] --${name} 缺取值\n`);
                process.exit(EXIT.BAD_INPUT);
            }
            out[name] = value;
            i += 1;
            continue;
        }
        process.stderr.write(`[filetree-ia] 未知参数 --${name}\n`);
        process.exit(EXIT.BAD_INPUT);
    }
    return out;
}

async function main() {
    const args = parseArgs(process.argv.slice(2));
    const root = args.root ? path.resolve(args.root) : UI_ROOT;
    if (args.selftest) {
        process.exit(runSelftest(root));
    }
    if (args.ax) {
        try {
            process.exit(await runAx(args.ax));
        } catch (error) {
            process.stderr.write(`[filetree-ia] AX FAIL ${error?.message ?? error}\n`);
            process.exit(EXIT.RED);
        }
    }
    let sources;
    let reading;
    try {
        ({ sources, reading } = loadSources(root));
    } catch (error) {
        process.stderr.write(`[filetree-ia] 读文件失败：${error?.message ?? error}\n`);
        process.exit(EXIT.BAD_INPUT);
    }
    process.exit(report(evaluate(sources), Boolean(args.json), reading));
}

// `collectRootLeaves` / `compareWithFlattenKeys` 现在是**导出**判据，反证夹具
// 需要 import 本模块而不触发真浏览器探针（`--ax`）与 `process.exit`。旧写法一 import 就
// 跑 `main()`，判据无法被复用测试 —— 这正是本轮踩到 `check-i18n-key-invariant` 时的形态。
const invokedDirectly =
    process.argv[1] !== undefined &&
    pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url;
if (invokedDirectly) await main();
