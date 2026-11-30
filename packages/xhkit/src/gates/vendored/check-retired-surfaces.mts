#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-retired-surfaces.mjs
// sha256: fba0efc75b9eedbbb5ef488697642ce9f1fd3e769a794123fc2414731356cafd  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-retired-surfaces.mjs —— 退役面哨兵（task-145 / DSD-1511）
 *
 * 判据四条（都可红）：
 *   A 退役 testid 不得出现在产品面：packages/ui/src 下**非测试文件**里，剥掉注释后不得再出现
 *     这些 testid 字面量（注释里「已删除」的说明允许，测试里的负向反查也允许）。
 *   B 退役 i18n 键不得再现：workspaceLayerMoved* / settingsResourceMoved* 在
 *     src/i18n/index.ts **与 src/i18n/messages/*.ts** 里必须 0 命中（zh + en 同缺）。
 *     task-1035：拆分后 i18n 字面量都在域文件里，只扫 index.ts 等于 B 项半瞎。
 *   C 退役文件不得复活：packages/ui/src/components/settings/WorkspaceLayerMovedNotice.vue。
 *   D 现役替身必须仍在：真页签 / 真面板 / 缺口页文案的 testid 与 i18n 键至少各 1 处命中。
 *     i18n 键同样扫 index.ts + messages/*.ts（task-1035）。
 * 反向守卫（只有 --strict 才红）：
 *   S 每个退役 testid 必须仍有「负向反查」锚点（src 测试或 e2e 里出现该字面量），否则说明这条
 *     哨兵已经没人盯着 —— 删掉的节点再回来不会有任何东西变红。
 *
 * 为什么要有这个门（task-145 卡面 ⑤）：删除动作本身没有判据，截图只能证明「这一刻没写」。
 * 四条判据把「删干净」与「替身仍在」都变成可复跑的红线；S 防的是「哨兵变瞎」。
 *
 * 用法：
 *   node internal/A03-xihe/scripts/check-retired-surfaces.mjs            # 报告（恒 exit 0）
 *   node internal/A03-xihe/scripts/check-retired-surfaces.mjs --strict   # 有 findings / S 红 ⇒ exit 1
 *   node internal/A03-xihe/scripts/check-retired-surfaces.mjs --json
 *   node internal/A03-xihe/scripts/check-retired-surfaces.mjs --selftest # 6 例内存夹具，无栈可跑
 *   node internal/A03-xihe/scripts/check-retired-surfaces.mjs --root <A03-xihe 根>
 *
 * 退出码：0 = report-only 恒绿（findings 只打印）；1 = --strict 且有问题；2 = 用法错误或树不可读
 * （fail-closed：读不到树不当全绿）。
 * 接线：A03-xihe/mise.toml 的 check:retired-surfaces（report-only，不进 validate、不进 lint 数组）。
 */
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ONE_ROOT = resolve(HERE, "..", "..", "..");
const EXIT = { OK: 0, RED: 1, USAGE: 2 };
/** task-1035 抽取下限：真实树 i18n 叶子约 7,546（zh+en 各 3,773），取 3,500 作地板。 */
const MIN_I18N_LEAVES = 3500;

/** A 类：退役 testid（产品面剥注释后必须 0 命中）。 */
const RETIRED_TESTIDS = [
    "workspace-layer-moved",
    "workspace-layer-moved-action",
    "ws-resources-moved-hint",
    "ws-settings-resource-moved",
    "ws-settings-resource-moved-action",
];
/** A 类补充：带后缀的退役 testid 族（如 ws-resources-moved-link-mcp）。 */
const RETIRED_TESTID_PREFIXES = ["ws-resources-moved-link-"];
/** B 类：退役 i18n 键根（子键 workspaceLayerMovedTitle 等在同一个根下，命中根即命中族）。 */
const RETIRED_I18N_ROOTS = ["workspaceLayerMoved", "settingsResourceMoved"];
/** C 类：退役文件（相对 A03-xihe 仓根）。 */
const RETIRED_FILES = ["packages/ui/src/components/settings/WorkspaceLayerMovedNotice.vue"];
/** D 类：现役替身 testid（必须在产品面命中）。 */
const LIVE_TESTIDS = [
    "ws-settings-mcp",
    "ws-settings-skills",
    "ws-settings-general",
    "instance-mcp-panel",
];
/** D 类补充：现役**动态 testid 前缀**（页签 key 是变量，字面量只出现在前缀里）。 */
const LIVE_TESTID_PREFIXES = ["ws-settings-tab-", "ws-resources-tab-"];
/** D 类：现役替身 i18n 叶子键（必须在 i18n 文件命中；缺口页文案是 D7 裁定保留的那一面）。 */
const LIVE_I18N_LEAFS = ["knowledgeGap", "resourceCredentials"];

/** 剥掉 HTML 注释、块注释与行注释（行注释要求前面不是冒号，避免误伤 https:// 这类串）。 */
export function stripComments(text) {
    let out = text.replace(/<!--[\s\S]*?-->/g, "");
    out = out.replace(/\/\*[\s\S]*?\*\//g, "");
    out = out.replace(/(^|[^:])\/\/[^\n]*/g, "$1");
    return out;
}

/** 测试文件判定：__tests__ 目录、*.spec.ts、*.test.ts、e2e 树。 */
export function isTestPath(rel) {
    const p = rel.replace(/\\/g, "/");
    if (p.startsWith("packages/ui/e2e/")) return true;
    if (p.includes("/__tests__/")) return true;
    if (p.endsWith(".spec.ts") || p.endsWith(".spec.mjs") || p.endsWith(".test.ts")) return true;
    return false;
}

const backtick = String.fromCharCode(96);
const QUOTES = ['"', "'", backtick];

/**
 * 一条源码行里数「值位上的字符串字面量」：`key: "…"` / `key: '…'` / `key: \`…\``。
 *
 * 逐字符扫描并跟踪**字符串状态**，而不是正则 —— 否则像
 * `'{\n  \"mcpServers\": {…}'` 这种把 JSON 当字符串值的条目里，内层 `"…":` 会被当成新键。
 * 规则（构建期生成值仍是同一个口径）：
 *   - 遇到字符串内部 ⇒ 整段跳过（转义 `\\X` 占两格）；
 *   - 遇到冒号 ⇒ 若其后（跳空白）紧跟引号，则记一条叶子，并把该串整段跳过。
 *
 * 注意用 `lines[i]` 的**多行累加**而不是逐行重建状态：域文件里跨行字符串只在很有限的
 * 几个位置出现（模板串/长文案），此处按 `rowSpan` 简化 —— 见 countI18nLeaves 的跨行处理。
 */
export function countStringLeavesInLine(line) {
    let count = 0;
    let index = 0;
    while (index < line.length) {
        const char = line[index];
        const quoteIndex = QUOTES.indexOf(char);
        if (quoteIndex >= 0) {
            // 字符串起点：看它之前（跳空白）是不是 `:`
            let before = index - 1;
            while (before >= 0 && (line[before] === " " || line[before] === "\t")) before -= 1;
            if (line[before] === ":") count += 1;
            let cursor = index + 1;
            while (cursor < line.length) {
                if (line[cursor] === "\\") {
                    cursor += 2;
                    continue;
                }
                if (line[cursor] === char) break;
                cursor += 1;
            }
            index = cursor + 1;
            continue;
        }
        index += 1;
    }
    return count;
}

const KEY_ONLY_LINE = /^\s*(?:[A-Za-z_$][\w$-]*|"[^"]*"|'[^']*')\s*:\s*$/;

/**
 * task-1035 本质判据：i18n 面「到底扫到了多少条文案」。
 *
 * 按物理行解析「键: 字面量值」（同行为 `key: "文案"`，跨行为 `key:` + 下一行起引号），
 * 只认**行首的键**，所以值里内嵌的转义 JSON（`'{\n \"mcpServers\": {…}'`）不会被误计。
 * 拆分后的 `index.ts` 只有 import + `...spread` ⇒ 贡献 0，全部计数来自域文件；
 * 域文件全空 ⇒ 结果 0 ⇒ 下面的自检必须 exit 1。
 * 不吃 typescript 依赖（本门原本就不需要 parser）；先剥注释避免注释里的 `: "…"` 误计。
 */
export function countI18nLeaves(files) {
    let count = 0;
    for (const file of files) {
        const lines = stripComments(file.text).split("\n");
        for (let index = 0; index < lines.length; index += 1) {
            const line = lines[index].replace(/\r$/, "");
            count += countStringLeavesInLine(line);
            // 跨行形态：`key:` 单独一行、下一行以引号开口。下一行自身的前一字符是空白，
            // 上面的行内扫描不会计到它，所以这里补一次。
            if (!KEY_ONLY_LINE.test(line)) continue;
            const next = lines[index + 1] ?? "";
            if (new RegExp("^\\s*(?:\"|'|" + backtick + ")").test(next)) count += 1;
        }
    }
    return count;
}

/**
 * 文案叶子口径：拆分后 `index.ts` 只剩 `import` + `...spread` + `createI18n` 配置
 * （`locale: "zh-CN"` / `fallbackLocale: "en-US"` 也会被行扫描计到），所以**聚合入口不计入**
 * 文案数；只有单文件树（没有域文件）才把 index.ts 自己算进去。
 */
export function leafCountFiles(files) {
    const domains = files.filter((file) => !file.path.endsWith("/i18n/index.ts"));
    return domains.length > 0 ? domains : files;
}

/**
 * 纯判据：接一棵内存树，返回 { criteria, stale }。
 * tree = { prodFiles: [{path,text}], testFiles: [{path,text}], i18nFiles: [{path,text}],
 *          existing: Set<relPath> }
 * `i18nFiles` 是 i18n 字面量扫描面（index.ts + messages/*.ts）。
 * 这个形状让 --selftest 能完全脱栈地跑正反例（不依赖真实仓库、不需要 Playwright、不需要栈）。
 */
export function judge(tree) {
    const criteria = [];
    /** i18n 扫描面：优先用 i18nFiles（index + messages/*），缺失时回退老形状的 i18nText。 */
    const i18nFiles = tree.i18nFiles ?? [{ path: "packages/ui/src/i18n/index.ts", text: tree.i18nText ?? "" }];

    // A 退役 testid 不得出现在产品面
    const aFindings = [];
    for (const file of tree.prodFiles) {
        const stripped = stripComments(file.text);
        for (const tid of RETIRED_TESTIDS) {
            if (stripped.includes(tid)) aFindings.push({ id: tid, path: file.path });
        }
        for (const prefix of RETIRED_TESTID_PREFIXES) {
            if (stripped.includes(prefix)) aFindings.push({ id: prefix + "*", path: file.path });
        }
    }
    criteria.push({
        id: "A",
        name: "退役 testid 不得出现在产品面（剥注释后 0 命中）",
        pass: aFindings.length === 0,
        findings: aFindings,
    });

    // B 退役 i18n 键不得再现
    const bFindings = [];
    for (const file of i18nFiles) {
        for (const root of RETIRED_I18N_ROOTS) {
            if (file.text.includes(root)) bFindings.push({ id: root, path: file.path });
        }
    }
    criteria.push({
        id: "B",
        name: "退役 i18n 键不得再现（zh + en 同缺；index.ts + messages/*.ts）",
        pass: bFindings.length === 0,
        findings: bFindings,
    });

    // C 退役文件不得复活
    const cFindings = [];
    for (const rel of RETIRED_FILES) {
        if (tree.existing.has(rel)) cFindings.push({ id: rel, path: rel });
    }
    criteria.push({
        id: "C",
        name: "退役文件不得复活",
        pass: cFindings.length === 0,
        findings: cFindings,
    });

    // D 现役替身必须仍在
    const dFindings = [];
    for (const tid of LIVE_TESTIDS) {
        const hit = tree.prodFiles.some((file) => file.text.includes(tid));
        if (!hit) dFindings.push({ id: tid, path: "(not found in packages/ui/src)" });
    }
    for (const prefix of LIVE_TESTID_PREFIXES) {
        const hit = tree.prodFiles.some((file) => file.text.includes(prefix));
        if (!hit) dFindings.push({ id: prefix + "*", path: "(not found in packages/ui/src)" });
    }
    for (const leaf of LIVE_I18N_LEAFS) {
        const hits = i18nFiles.filter((file) => file.text.includes(leaf)).map((file) => file.path);
        if (hits.length === 0) dFindings.push({ id: leaf, path: "(not found in i18n index.ts or messages/*.ts)" });
    }
    criteria.push({
        id: "D",
        name: "现役替身必须仍在（真页签 / 真面板 / 缺口页文案）",
        pass: dFindings.length === 0,
        findings: dFindings,
    });

    // S 反向守卫：每个退役 testid 必须仍有负向反查锚点
    const stale = [];
    for (const tid of RETIRED_TESTIDS) {
        const anchored = tree.testFiles.some((file) => file.text.includes(tid));
        if (!anchored) stale.push({ id: tid, path: "(no negative anchor in tests/e2e)" });
    }

    return { criteria, stale };
}

/** 递归收集 .ts/.vue/.mjs 文件（跳过 node_modules/dist/.git）；只读，不跟随软链。 */
export function walkFiles(root) {
    const out = [];
    const stack = [root];
    while (stack.length > 0) {
        const dir = stack.pop();
        let entries;
        try {
            entries = readdirSync(dir, { withFileTypes: true });
        } catch {
            continue;
        }
        for (const entry of entries) {
            const full = join(dir, entry.name);
            if (entry.isDirectory()) {
                if (entry.name === "node_modules" || entry.name === "dist" || entry.name === ".git") continue;
                stack.push(full);
            } else if (entry.isFile()) {
                if (full.endsWith(".ts") || full.endsWith(".vue") || full.endsWith(".mjs")) out.push(full);
            }
        }
    }
    return out;
}

/** 读真树：产品面 = packages/ui/src 非测试文件，测试面 = src/__tests__ + e2e。树读不到 ⇒ 抛（调用方 exit 2）。 */
export function readTree(a03Root) {
    const ui = join(a03Root, "packages", "ui");
    const i18nPath = join(ui, "src", "i18n", "index.ts");
    if (!existsSync(i18nPath)) throw new Error("E_TREE: missing " + i18nPath);
    const i18nText = readFileSync(i18nPath, "utf8");
    // task-1035：i18n 字面量面 = index.ts + messages/<域>.ts（拆分后字面量全在域文件里）。
    const i18nFiles = [{ path: relative(a03Root, i18nPath).replace(/\\/g, "/"), text: i18nText }];
    const domainDir = join(ui, "src", "i18n", "messages");
    if (existsSync(domainDir)) {
        for (const entry of readdirSync(domainDir, { withFileTypes: true })) {
            if (!entry.isFile() || !entry.name.endsWith(".ts")) continue;
            const full = join(domainDir, entry.name);
            i18nFiles.push({ path: relative(a03Root, full).replace(/\\/g, "/"), text: readFileSync(full, "utf8") });
        }
    }
    const prodFiles = [];
    const testFiles = [];
    const existing = new Set();
    for (const full of walkFiles(join(ui, "src"))) {
        const rel = relative(a03Root, full).replace(/\\/g, "/");
        existing.add(rel);
        const text = readFileSync(full, "utf8");
        (isTestPath(rel) ? testFiles : prodFiles).push({ path: rel, text });
    }
    for (const full of walkFiles(join(ui, "e2e"))) {
        const rel = relative(a03Root, full).replace(/\\/g, "/");
        existing.add(rel);
        testFiles.push({ path: rel, text: readFileSync(full, "utf8") });
    }
    for (const rel of RETIRED_FILES) {
        if (existsSync(join(a03Root, rel))) existing.add(rel);
    }
    return {
        prodFiles: prodFiles,
        testFiles: testFiles,
        i18nText: i18nText,
        i18nFiles: i18nFiles,
        existing: existing,
    };
}

/** 夹具基座：干净树（退役面全无、现役替身齐全、负向锚点齐全）。 */
function baseTree() {
    const prodFiles = [
        {
            path: "packages/ui/src/views/resources/McpResourceView.vue",
            text: '<template><InstanceMcpPanel data-testid="instance-mcp-panel" /></template>',
        },
        {
            path: "packages/ui/src/features/workspace/pages/WorkspaceSettingsView.vue",
            text: '<div data-testid="ws-settings-mcp" />' + '<div data-testid="ws-settings-skills" />' + '<div data-testid="ws-settings-tab-general" />' + '<div data-testid="ws-settings-general" />',
        },
        {
            path: "packages/ui/src/features/workspace/pages/WorkspaceResourcesView.vue",
            text: '<div data-testid="ws-resources-tab-credentials" />',
        },
        {
            path: "packages/ui/src/views/resources/McpResourceView.doc.vue",
            text: '/** 以前的指路卡（workspace-layer-moved）已删。 */\nexport const x = 1;',
        },
    ];
    const anchorText = RETIRED_TESTIDS.map((tid) => '<div data-testid="' + tid + '" />').join("");
    const testFiles = [
        { path: "packages/ui/src/views/resources/__tests__/McpResourceView.spec.ts", text: 'expect(w.find("' + 'workspace-layer-moved' + '").exists()).toBe(false);' },
        { path: "packages/ui/e2e/mock/plan-0752-settings-ia.spec.ts", text: 'await expect(page.getByTestId("ws-settings-resource-moved")).toHaveCount(0);' },
        { path: "packages/ui/e2e/mock/config-settings.spec.ts", text: 'await expect(page.getByTestId("workspace-layer-moved-action")).toHaveCount(0);' },
        { path: "packages/ui/e2e/mock/anchors.spec.ts", text: anchorText },
    ];
    return {
        prodFiles: prodFiles,
        testFiles: testFiles,
        i18nText: 'settings: { ia: { resourceCredentials: "凭据" } }, resources: { knowledgeGap: { title: "知识库暂不可用" } }',
        existing: new Set(),
    };
}

/** 自检：6 组用例（正例 + 五条反例），断言判据逻辑本身；逻辑坏返回非 0 ⇒ main 以 exit 2 收。 */
export function selftest() {
    const results = [];
    const check = (label, ok, detail) => results.push({ label: label, ok: ok, detail: String(detail) });
    const passIds = (res) => res.criteria.filter((c) => c.pass).map((c) => c.id).join(",");

    const clean = judge(baseTree());
    check("case1 干净树 A–D 全绿", passIds(clean) === "A,B,C,D", passIds(clean));
    check("case2 干净树无 stale", clean.stale.length === 0, clean.stale.length);

    const tNote = baseTree();
    const rNote = judge(tNote);
    check("case3 注释里提到退役 testid 仍绿（注释面不误报）", rNote.criteria[0].pass, rNote.criteria[0].findings.length);

    const tCode = baseTree();
    tCode.prodFiles.push({ path: "packages/ui/src/bad.vue", text: '<div data-testid="workspace-layer-moved" />' });
    const rCode = judge(tCode);
    check("case4 产品面出现退役 testid ⇒ A 红", !rCode.criteria[0].pass, rCode.criteria[0].findings.length + " findings");

    const tI18n = baseTree();
    tI18n.i18nText = tI18n.i18nText + '\nworkspaceLayerMoved: { title: "旧" },';
    check("case5 退役 i18n 键再现 ⇒ B 红", !judge(tI18n).criteria[1].pass, "B");

    const tFile = baseTree();
    tFile.existing.add(RETIRED_FILES[0]);
    check("case6 退役文件复活 ⇒ C 红", !judge(tFile).criteria[2].pass, "C");

    const tLive = baseTree();
    for (const file of tLive.prodFiles) file.text = file.text.split("ws-settings-mcp").join("ws-other-tab");
    check("case7 现役替身消失 ⇒ D 红", !judge(tLive).criteria[3].pass, "D");

    const tBlind = baseTree();
    tBlind.testFiles = [];
    check("case8 负向锚点全丢 ⇒ stale 5 条（--strict 才红）", judge(tBlind).stale.length === RETIRED_TESTIDS.length, judge(tBlind).stale.length);

    // task-1035：B/D 的扫描面扩到域文件 + 「抽空即红」计数口径。
    const tDomainB = baseTree();
    tDomainB.i18nFiles = [
        { path: "packages/ui/src/i18n/index.ts", text: 'import { messages as s } from "./messages/settings";' },
        { path: "packages/ui/src/i18n/messages/settings.ts", text: 'workspaceLayerMoved: { title: "旧" },' },
    ];
    check("case9 退役键藏在域文件 ⇒ B 红（不只看 index.ts）", !judge(tDomainB).criteria[1].pass, judge(tDomainB).criteria[1].findings.length);

    const tDomainD = baseTree();
    tDomainD.i18nFiles = [
        { path: "packages/ui/src/i18n/index.ts", text: 'import { messages as s } from "./messages/settings";' },
        {
            path: "packages/ui/src/i18n/messages/settings.ts",
            text: 'resourceCredentials: "凭据",\n',
        },
        {
            path: "packages/ui/src/i18n/messages/resources.ts",
            text: 'knowledgeGap: { title: "知识库暂不可用" },',
        },
    ];
    check("case10 现役替身在域文件 ⇒ D 绿（D 项也看域文件）", judge(tDomainD).criteria[3].pass, judge(tDomainD).criteria[3].findings.length);

    const emptyFiles = [
        { path: "packages/ui/src/i18n/index.ts", text: 'import { messages as s } from "./messages/settings";' },
        { path: "packages/ui/src/i18n/messages/settings.ts", text: "export const messages = {};" },
    ];
    check("case11 域文件全空 ⇒ 文案计数 0（空抽取自检据此 exit 1）", countI18nLeaves(leafCountFiles(emptyFiles)) === 0, countI18nLeaves(leafCountFiles(emptyFiles)));

    const dottedFiles = [
        { path: "packages/ui/src/i18n/messages/settings.ts", text: 'a: "x", b: \'{ "k": 1 }\', c: "y",' },
    ];
    check("case12 值里内嵌转义 JSON 不虚增（三条真文案）", countI18nLeaves(dottedFiles) === 3, countI18nLeaves(dottedFiles));

    const failed = results.filter((item) => !item.ok);
    for (const item of results) console.log((item.ok ? "  PASS " : "  FAIL ") + item.label + "  [" + item.detail + "]");
    console.log("[selftest] " + (results.length - failed.length) + "/" + results.length + " cases as expected");
    return failed.length === 0 ? EXIT.OK : EXIT.USAGE;
}

function parseArgs(argv) {
    const opts = { json: false, strict: false, selftest: false, root: "", help: false, minI18n: null };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--json") opts.json = true;
        else if (arg === "--strict") opts.strict = true;
        else if (arg === "--selftest") opts.selftest = true;
        else if (arg === "--help" || arg === "-h") opts.help = true;
        else if (arg === "--root") {
            opts.root = argv[i + 1] || "";
            i += 1;
        } else if (arg.indexOf("--root=") === 0) opts.root = arg.slice(7);
        else if (arg === "--min-i18n-leaves") {
            opts.minI18n = Number(argv[i + 1]);
            i += 1;
        } else if (arg.indexOf("--min-i18n-leaves=") === 0) opts.minI18n = Number(arg.slice(17));
        else return { error: "unknown argument: " + arg };
    }
    return opts;
}

function printReport(result, opts) {
    const reds = result.criteria.filter((item) => !item.pass);
    console.log("[check-retired-surfaces] 退役面哨兵（task-145 / DSD-1511）—— report-only，不需要栈");
    console.log("树口径：" + opts.root);
    for (const criterion of result.criteria) {
        console.log((criterion.pass ? " PASS " : " FAIL ") + criterion.id + " " + criterion.name);
        for (const finding of criterion.findings) {
            console.log("        - " + finding.id + "  @ " + finding.path);
        }
    }
    if (result.stale.length > 0) {
        console.log(" WARN S 反向守卫：以下退役 testid 已无负向锚点（--strict 下转红）");
        for (const item of result.stale) console.log("        - " + item.id + "  @ " + item.path);
    } else {
        console.log(" PASS S 反向守卫：5 个退役 testid 都还有负向反查锚点");
    }
    console.log("[check-retired-surfaces] 红项 " + reds.length + " / 4；stale " + result.stale.length + " 条");
    if (opts.strict) {
        const bad = reds.length > 0 || result.stale.length > 0;
        console.log("[check-retired-surfaces] --strict ⇒ " + (bad ? "exit 1" : "exit 0"));
    } else {
        console.log("[check-retired-surfaces] report-only ⇒ exit 0（加 --strict 才阻断）");
    }
}

function main(argv) {
    const opts = parseArgs(argv);
    if (opts.error) {
        console.error("[check-retired-surfaces] " + opts.error);
        console.error("用法：node check-retired-surfaces.mjs [--json] [--strict] [--selftest] [--root <A03-xihe 根>]");
        return EXIT.USAGE;
    }
    if (opts.help) {
        console.log("用法：node check-retired-surfaces.mjs [--json] [--strict] [--selftest] [--root <A03-xihe 根>]");
        return EXIT.OK;
    }
    if (opts.selftest) return selftest();
    const a03Root = opts.root ? resolve(opts.root) : join(ONE_ROOT, "A03-xihe");
    if (!existsSync(a03Root)) {
        console.error("[check-retired-surfaces] E_TREE: 根不存在 " + a03Root);
        return EXIT.USAGE;
    }
    opts.root = a03Root;
    let tree;
    try {
        tree = readTree(a03Root);
    } catch (error) {
        console.error("[check-retired-surfaces] E_TREE: " + (error instanceof Error ? error.message : String(error)));
        return EXIT.USAGE;
    }
    const result = judge(tree);
    // task-1035 本质判据：i18n 面抽空 ⇒ fail-closed（report-only 也不放行）。
    // 门绿只能证明「扫到了文案且没有退役键」，不能证明「什么也没扫到」。
    const i18nLeaves = countI18nLeaves(leafCountFiles(tree.i18nFiles));
    // 默认地板对**所有树**生效（--root 是隔离副本，不是「放行空树」的开关）；
    // 只有显式 --min-i18n-leaves 0 才关掉，供夹具树使用。
    const minI18n = opts.minI18n === null ? MIN_I18N_LEAVES : opts.minI18n;
    if (i18nLeaves === 0 || i18nLeaves < minI18n) {
        console.error(
            "[check-retired-surfaces] E_EMPTY_EXTRACTION: i18n 面扫到 " + i18nLeaves + " 条文案"
                + "（文件 " + tree.i18nFiles.length + " 个，min-i18n-leaves=" + minI18n + "）。"
                + "B/D 项的判定不可信：先修读取源。",
        );
        if (opts.json) {
            console.log(JSON.stringify({ error: "E_EMPTY_EXTRACTION", i18nLeaves: i18nLeaves, files: tree.i18nFiles.map((f) => f.path) }, null, 2));
        }
        return EXIT.RED;
    }
    if (opts.json) {
        console.log(JSON.stringify({
            root: a03Root,
            prodFiles: tree.prodFiles.length,
            testFiles: tree.testFiles.length,
            i18nFiles: tree.i18nFiles.length,
            i18nLeaves: i18nLeaves,
            criteria: result.criteria.map((criterion) => ({ id: criterion.id, name: criterion.name, pass: criterion.pass, findings: criterion.findings })),
            stale: result.stale,
        }, null, 2));
    } else {
        console.log("[check-retired-surfaces] 扫描 " + tree.prodFiles.length + " 个产品文件 / " + tree.testFiles.length + " 个测试文件");
        printReport(result, opts);
    }
    if (!opts.strict) return EXIT.OK;
    const bad = result.criteria.some((criterion) => !criterion.pass) || result.stale.length > 0;
    return bad ? EXIT.RED : EXIT.OK;
}

const invokedDirectly = process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (invokedDirectly) process.exit(main(process.argv.slice(2)));
