#!/usr/bin/env node
/**
 * i18n 常驻门禁（task-96 / PLAN-0752 T5.1）。**只读**：不改源码、不改 locale、不写任何文件。
 *
 * 为什么需要它：2026-11-10 的一次性扫描（task-95）抓到 `ApprovalModal.vue` 把
 * `workspace.approvalResolvedElsewhereDraftKept` 写成 `chat.*` —— 静态类型不报、单测不崩、页面照渲染，
 * 用户看到的是**一串裸 key**。这类缺陷只有把三件事都查一遍才发现：
 *
 *  1. **两侧键集合差集**：zh-CN / en-US 任一侧缺键 ⇒ 缺的那侧渲染裸 key（或回退到另一语言）；
 *  2. **同键 {placeholder} 漂移**：两侧参数集合不一致 ⇒ 运行时渲染出 "undefined" 或漏值；
 *  3. **源码里的静态 `t("…")` 引用**：键路径写错/前缀写错 ⇒ 运行时裸 key。第 3 条正是本次缺陷的类别，
 *     所以它点名 `file:line`，而不是只报一个键名。
 *
 * 判据：真实仓库 exit 0 且**零输出**；有问题 exit 1 并逐条点名；结构/IO 问题 exit 2（不是 1：脚本自己
 * 出问题不等于产品有问题）。
 *
 * 用法：
 *   node packages/xhkit/src/gates/i18n-scan.mts              # 扫本仓（脚本所在仓库根）
 *   node packages/xhkit/src/gates/i18n-scan.mts --json       # 结构化输出（CI/工具用）
 *   node packages/xhkit/src/gates/i18n-scan.mts --root <dir> # 扫另一个根（单测夹具用）
 *   node packages/xhkit/src/gates/i18n-scan.mts --help
 */
import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { join, relative, resolve, sep } from "node:path";
import { createRequire } from "node:module";

const DEFAULT_ROOT = resolve(import.meta.dirname, "../../../..");
const LOCALE_MODULE = "packages/ui/src/i18n/index.ts";
/** task-1027/1031 拆分后的真实文案落点：门必须按目录通配递归扫，禁止只认平铺 `*.ts`。 */
const MESSAGES_DIR = "packages/ui/src/i18n/messages";
const FLATTEN_KEYS_MODULE = "packages/ui/src/i18n/flatten-keys.ts";
const SOURCE_DIR = "packages/ui/src";
const SOURCE_EXTENSIONS = [".vue", ".ts"];
/** 期望存在的两个 locale（缺一个就不是"翻译没做全"而是"文件结构坏了"）。 */
const EXPECTED_LOCALES = ["zh-Hans", "en"];
const SKIP_DIRS = new Set(["node_modules", "__tests__", "dist", "preview"]);
const SKIP_FILE_SUFFIXES = [".spec.ts", ".test.ts", ".d.ts"];

class ScanError extends Error {}

/** 命令行解析（未知参数直接 usage 报错，别把拼错的参数当成"没传"）。 */
function parseArgs(argv) {
    const options = { root: DEFAULT_ROOT, json: false, help: false };
    for (let i = 0; i < argv.length; i++) {
        const arg = argv[i];
        if (arg === "--json") options.json = true;
        else if (arg === "--help" || arg === "-h") options.help = true;
        else if (arg === "--root") {
            const value = argv[++i];
            if (!value) throw new ScanError("--root 需要一个目录参数");
            options.root = resolve(value);
        } else throw new ScanError(`未知参数：${arg}`);
    }
    return options;
}

const USAGE = `用法：
  node packages/xhkit/src/gates/i18n-scan.mts [--json] [--root <dir>]

  --json        以 JSON 输出（含 findings 明细）
  --root <dir>  扫描指定根目录（默认：脚本所在仓库根）
  --help        打印本说明

检查项：两侧键集合差集 / 同键 {placeholder} 漂移 / 源码静态 t("…") 引用 / **键样字面量闭合**（task-93）/ 未闭合或字面花括号 / 漏译。
退出码：0 通过（无输出）；1 发现问题；2 脚本自身或仓库结构问题。`;

const posix = (value) => value.split(sep).join("/");

/**
 * 域文件加载（task-1047 互锁修正）：**不做私有求值**，用 Node 自己的 TS 加载器读模块命名空间，
 * 再交给 `shard-merge.ts` 的 `mergeMessages` 合并 —— 与 `flatten-keys.ts` / 运行时 `index.ts`
 * 共用同一份合并实现（同一实现只有一个，复制两份必在下次改判据时分叉）。
 *
 * <p>为什么不能只调 `flattenI18nKeys()`：它返回的是**扁平键数组**，没有值；而本门的三条判据
 * （`{placeholder}` 漂移 / 漏译逐字相同 / 字面花括号）必须比**值**。所以键集合用
 * `flattenI18nKeys()` 做权威并**逐项硬对齐**（见 `assertFlattenKeysParity`，分叉即 exit 2），
 * 值只用来跑那三条判据 —— 两边任何一侧漂移都会红。
 *
 * <p>旧实现写死 `new Function(... \nreturn messages;)`，task-1062 的分片导出
 * `i18nRoot` + `shardMessages` 后当场 exit 2（`messages is not defined`）。现在改成**显式契约**：
 * 普通域 = 只导出 `messages`；分片 = 导出 `i18nRoot` + `shardMessages`；两者都不像 ⇒ 点名文件报错
 * （不做「猜哪个导出是文案」的形状探测，那样把 `shardMessages` 改名也测不出来）。
 */
const SHARD_MERGE_MODULE = "packages/ui/src/i18n/shard-merge.ts";
const PLAIN_CONTRACT = ["messages"];
const SHARD_CONTRACT = ["i18nRoot", "shardMessages"];

/** 从 `--root` 树取 `mergeMessages`；夹具根没有该模块时回退到本仓实现（同一份代码，不复制）。 */
function loadMergeMessages(root) {
    const local = join(root, SHARD_MERGE_MODULE);
    const modulePath = existsSync(local) ? local : join(DEFAULT_ROOT, SHARD_MERGE_MODULE);
    let mod;
    try {
        mod = createRequire(import.meta.url)(modulePath);
    } catch (error) {
        throw new ScanError(`读不到共享合并实现 ${SHARD_MERGE_MODULE}：${error.message}`);
    }
    if (typeof mod.mergeMessages !== "function")
        throw new ScanError(`${SHARD_MERGE_MODULE} 不再导出 mergeMessages ⇒ 合并口径已分叉`);
    return mod.mergeMessages;
}

/** 校验域文件的导出契约，返回 `{root, payload}`；不合契约即点名文件报错。 */
function readDomainContract(absPath, rel) {
    let mod;
    try {
        mod = createRequire(import.meta.url)(absPath);
    } catch (error) {
        throw new ScanError(`加载域文件失败：${rel} —— ${error.message}`);
    }
    const names = Object.keys(mod).sort();
    const same = (a, b) => a.length === b.length && a.every((v, i) => v === b[i]);
    if (same(names, PLAIN_CONTRACT.slice().sort())) {
        const payload = mod.messages;
        if (!payload || typeof payload !== "object")
            throw new ScanError(`域文件 ${rel} 的 messages 不是对象`);
        return { root: undefined, payload };
    }
    if (same(names, SHARD_CONTRACT.slice().sort())) {
        const payload = mod.shardMessages;
        if (typeof mod.i18nRoot !== "string" || mod.i18nRoot === "")
            throw new ScanError(`分片 ${rel} 的 i18nRoot 必须是非空字符串`);
        if (!payload || typeof payload !== "object")
            throw new ScanError(`分片 ${rel} 的 shardMessages 不是对象`);
        return { root: mod.i18nRoot, payload };
    }
    throw new ScanError(
        `域文件导出契约不符：${rel} 实际导出 [${names.join(",")}]；` +
            `允许 {messages} 或 {i18nRoot, shardMessages}（改名/新增导出都必须同批更新本门）`,
    );
}

/** 递归收 `messages` 下的全部 `.ts`（跳过 `.d.ts` / 测试文件），按 index.ts 的 import 顺序优先。 */
function collectDomainFiles(messagesDir, indexOrder) {
    const found = [];
    const walk = (dir) => {
        for (const entry of readdirSync(dir, { withFileTypes: true })) {
            const full = join(dir, entry.name);
            if (entry.isDirectory()) walk(full);
            else if (entry.name.endsWith(".ts") && !SKIP_FILE_SUFFIXES.some((s) => entry.name.endsWith(s)))
                found.push(full);
        }
    };
    walk(messagesDir);
    const rank = new Map(indexOrder.map((domain, i) => [posix(domain), i]));
    const keyed = found.map((full) => ({
        full,
        rel: posix(relative(messagesDir, full)).replace(/\.ts$/, ""),
    }));
    keyed.sort((a, b) => {
        const ra = rank.has(a.rel) ? rank.get(a.rel) : Number.MAX_SAFE_INTEGER;
        const rb = rank.has(b.rel) ? rank.get(b.rel) : Number.MAX_SAFE_INTEGER;
        return ra - rb || a.rel.localeCompare(b.rel);
    });
    return keyed;
}

function aggregateFromDomains(root, indexSource) {
    const messagesDir = join(root, MESSAGES_DIR);
    const indexOrder = [...indexSource.matchAll(/from\s+"\.\/messages\/([^"]+)"/g)].map((m) => m[1]);
    const domains = collectDomainFiles(messagesDir, indexOrder);
    if (domains.length === 0) {
        throw new ScanError(`${MESSAGES_DIR} 递归扫到 0 个域文件（根本没扫到东西，不等于没有文案）`);
    }
    const mergeMessages = loadMergeMessages(root);
    // 报错点名用「相对 root 的完整路径」（带 .ts），否则同域名的分片与旧域文件分不清
    const loaded = domains.map(({ full }) => {
        const display = posix(relative(root, full));
        return { rel: display, ...readDomainContract(full, display) };
    });
    // locale 顺序取并集（与 flatten-keys 的 `locales` 推导同法）
    const locales = [];
    for (const mod of loaded) {
        for (const locale of Object.keys(mod.payload)) {
            if (!locales.includes(locale)) locales.push(locale);
        }
    }
    // 逐 locale 深合并（分片按 i18nRoot 归位）—— 与 flatten-keys / 运行时 index.ts 同一实现
    const merged = {};
    for (const locale of locales) {
        merged[locale] = mergeMessages(
            loaded.map((mod) => ({ root: mod.root, messages: mod.payload[locale] ?? {} })),
        );
    }
    if (flatten(merged).size === 0)
        throw new ScanError(`${MESSAGES_DIR} 聚合后 0 个叶子键（空集必须红，不许当全绿）`);
    return { messages: merged, source: "messages/**", domainFiles: domains.map((d) => posix(relative(root, d.full))) };
}

/** 与 `flatten-keys.ts`（虚拟模块 `virtual:xihe-i18n-keys` 的实现）逐项对齐叶子集合。 */
function assertFlattenKeysParity(root, messages) {
    const modulePath = join(root, FLATTEN_KEYS_MODULE);
    if (!existsSync(modulePath)) return { checked: false, reason: "flatten-keys.ts 不存在（夹具根）" };
    const mod = createRequire(import.meta.url)(modulePath);
    if (typeof mod.flattenI18nKeys !== "function")
        throw new ScanError(`${FLATTEN_KEYS_MODULE} 不再导出 flattenI18nKeys ⇒ 聚合口径已分叉`);
    let authoritative;
    try {
        authoritative = mod.flattenI18nKeys(join(root, "packages/ui/src/i18n"));
    } catch (error) {
        throw new ScanError(`flatten-keys 求值失败：${error.message}`);
    }
    // flatten(messages) 的键带 locale 前缀（`zh-CN.chat.hi`），flatten-keys 的口径是**剥掉 locale 根**
    // 后逐 locale 展开（所以 7564 = zh 3782 + en 3782）。两边归一到同一形态再逐项比。
    const mine = [...flatten(messages).keys()]
        .map((key) => key.slice(key.indexOf(".") + 1))
        .sort();
    const theirs = [...authoritative].sort();
    if (mine.length !== theirs.length || mine.some((k, i) => k !== theirs[i])) {
        const theirsSet = new Set(theirs);
        const mineSet = new Set(mine);
        const onlyMine = mine.filter((k) => !theirsSet.has(k)).slice(0, 5);
        const onlyTheirs = theirs.filter((k) => !mineSet.has(k)).slice(0, 5);
        throw new ScanError(
            `叶子键集合与 flatten-keys 不一致：本门 ${mine.length} 条 / flatten-keys ${theirs.length} 条` +
                `（仅本门有：${onlyMine.join(",") || "-"}；仅 flatten-keys 有：${onlyTheirs.join(",") || "-"}）`,
        );
    }
    return { checked: true, leaves: mine.length };
}

function readLocaleMessages(root) {
    const entry = join(root, LOCALE_MODULE);
    let source;
    try {
        source = readFileSync(entry, "utf8");
    } catch {
        throw new ScanError(`读不到 locale 文件：${posix(relative(root, entry))}（--root 指错了吗？）`);
    }
    // 拆分形态：按目录通配聚合（真树走这条）
    const messagesDir = join(root, MESSAGES_DIR);
    if (existsSync(messagesDir) && statSync(messagesDir).isDirectory()) {
        return aggregateFromDomains(root, source);
    }
    // 未拆分形态（单文件夹具 / 历史根）：保留 task-96 的求值口径
    if (!source.includes("export const i18n = createI18n(")) {
        throw new ScanError(`${LOCALE_MODULE} 结构变了：找不到 ` + '"export const i18n = createI18n("');
    }
    const body = source
        .replace(/^import[^\n]*\n/m, "")
        .replace("export const i18n = createI18n(", "const i18n = createI18n(");
    let messages;
    try {
        messages = new Function("createI18n", body + "\nreturn i18n.global.messages;")((options) => ({
            global: { messages: options.messages },
        }));
    } catch (error) {
        throw new ScanError(`解析 ${LOCALE_MODULE} 的 messages 失败：${error.message}`);
    }
    if (!messages || typeof messages !== "object") {
        throw new ScanError(`${LOCALE_MODULE} 没有导出可用的 messages 对象`);
    }
    const counted = flatten(messages);
    if (counted.size === 0) throw new ScanError(`${LOCALE_MODULE} 聚合后 0 个叶子键（空集必须红）`);
    return { messages, source: LOCALE_MODULE, domainFiles: [] };
}

function flatten(object, prefix = "", out = new Map()) {
    for (const [key, value] of Object.entries(object)) {
        const full = prefix ? `${prefix}.${key}` : key;
        if (value && typeof value === "object" && !Array.isArray(value)) flatten(value, full, out);
        else out.set(full, String(value));
    }
    return out;
}

/** `{name}` 形式的插值参数，两侧必须一致；`{...}` 这种字面花括号是文案错误（DEV-011 §8）。 */
function placeholders(value) {
    return new Set([...value.matchAll(/\{(\w+)\}/g)].map((match) => match[1]));
}
const countChar = (value, char) => value.split(char).length - 1;

/**
 * 花括号体检。**只报真·漏替换**，两类合法写法必须放行（否则门禁会被噪音喂到没人看）：
 *  - vue-i18n 字面量插值 `{'@'}`（本仓 `chat.delivery.mentioned` 用它显示 @ 符号）；
 *  - JSON 样板文案：本仓 `settings.jsonPlaceholder` 是 textarea 的 mcpServers 样例，花括号是内容本身。
 * 真正的漏替换形态是 `{...}`、`{ … }`、`${x}` 这类**非标识符**花括号。
 */
function braceFindings(locale, key, value) {
  if (/\{[^{}]*"/.test(value)) return []; // JSON 样板：花括号里有引号
  const findings = [];
  for (const match of value.matchAll(/\{[^{}]*\}/g)) {
    const inner = match[0].slice(1, -1);
    if (/^[A-Za-z_]\w*$/.test(inner)) continue; // 插值参数（两侧一致性由 placeholder-drift 管）
    if (/^'.*'$/.test(inner)) continue; // vue-i18n 字面量
    findings.push({
      kind: "literal-brace",
      locale,
      key,
      detail: `含未替换花括号 ${match[0]}（应改成插值参数或去掉）`,
    });
  }
  if (countChar(value, "{") !== countChar(value, "}")) {
    findings.push({ kind: "unbalanced-brace", locale, key, detail: "花括号不配对" });
  }
  return findings;
}
const hasCjk = (value) => /[\u4e00-\u9fff]/.test(value);

function collectSourceFiles(dir, files = []) {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
        const full = join(dir, entry.name);
        if (entry.isDirectory()) {
            if (!SKIP_DIRS.has(entry.name)) collectSourceFiles(full, files);
            continue;
        }
        if (!SOURCE_EXTENSIONS.some((ext) => entry.name.endsWith(ext))) continue;
        if (SKIP_FILE_SUFFIXES.some((suffix) => entry.name.endsWith(suffix))) continue;
        files.push(full);
    }
    return files;
}

/** `t("a.b.c")` 静态引用；模板字符串/变量拼接无法静态判定，不计入（也不假报）。 */
const STATIC_CALL = /\bt\(\s*(["'`])([\w.-]+)\1/g;

/**
 * 键样字面量（task-93）：`["']` 包起来的、形如 `root.a.b` 的字符串。
 *
 * <p>为什么要有这一条：`t()` 的实参常常不是字面量而是**变量**（`t(item.labelKey)`、`t(TABLE[x])`、
 * `t(helper(code))`），`STATIC_CALL` 看不见它们。但那些变量的**取值几乎总是以字面量形式写在同一份
 * 源码里**（常量数组、查表、helper 的 `return`、三元分支）—— 所以换个方向查：**长得像键的字面量
 * 必须两侧都存在**。这样漏写 i18n 键时，红的是"字面量"，不必去追调用链。</p>
 */
const KEY_LITERAL = /(["'`])((?:[a-z][\w]*)(?:\.[\w-]+)+)\1/g;

/**
 * 去注释：块注释、`<!-- -->`、行注释。行注释规则要求 `//` 前面不是引号/冒号，
 * 免得把 `https://…` 当成注释切掉（本仓源码里有 URL 与 JSON 样板）。
 */
function stripComments(text) {
    return text
        .replace(/<!--[\s\S]*?-->/g, "")
        .replace(/\/\*[\s\S]*?\*\//g, "")
        .replace(/(^|[^:"'`])\/\/[^\n]*/g, "$1");
}

function lineOf(text, index) {
    let line = 1;
    for (let i = 0; i < index; i++) if (text[i] === "\n") line++;
    return line;
}

function scan(root) {
    const bundle = readLocaleMessages(root);
    const messages = bundle.messages;
    const localeIds = Object.keys(messages);
    const findings = [];
    // 与 flatten-keys（`virtual:xihe-i18n-keys` 的实现）逐项对齐；口径分叉 ⇒ 结构问题（exit 2）
    const parity = assertFlattenKeysParity(root, messages);
    for (const locale of EXPECTED_LOCALES) {
        if (!localeIds.includes(locale)) {
            findings.push({ kind: "missing-locale", locale, detail: `messages 里没有 ${locale}` });
        }
    }
    const [primary, secondary] = EXPECTED_LOCALES;
    if (findings.length > 0) {
        return { root, localeIds, counts: null, localeSource: bundle.source, parity, findings };
    }

    const primaryKeys = flatten(messages[primary]);
    const secondaryKeys = flatten(messages[secondary]);
    const missingInSecondary = [...primaryKeys.keys()].filter((key) => !secondaryKeys.has(key)).sort();
    const missingInPrimary = [...secondaryKeys.keys()].filter((key) => !primaryKeys.has(key)).sort();
    for (const key of missingInSecondary) {
        findings.push({ kind: "missing-key", locale: secondary, key, detail: `${primary} 有、${secondary} 缺` });
    }
    for (const key of missingInPrimary) {
        findings.push({ kind: "missing-key", locale: primary, key, detail: `${secondary} 有、${primary} 缺` });
    }

    for (const key of [...primaryKeys.keys()].filter((key) => secondaryKeys.has(key))) {
        const left = [...placeholders(primaryKeys.get(key))].sort();
        const right = [...placeholders(secondaryKeys.get(key))].sort();
        if (left.join(",") !== right.join(",")) {
            findings.push({
                kind: "placeholder-drift",
                key,
                detail: `${primary}={${left.join(",")}} / ${secondary}={${right.join(",")}}`,
            });
        }
        // 漏译：两侧逐字相同且原文含中文 —— 英文侧留中文就是没翻
        if (secondaryKeys.get(key) === primaryKeys.get(key) && hasCjk(primaryKeys.get(key))) {
            findings.push({ kind: "untranslated", key, detail: `${secondary} 与 ${primary} 逐字相同` });
        }
        for (const [locale, table] of [
            [primary, primaryKeys],
            [secondary, secondaryKeys],
        ]) {
            findings.push(...braceFindings(locale, key, table.get(key)));
        }
    }

    const files = collectSourceFiles(join(root, SOURCE_DIR));
    for (const file of files) {
        const text = readFileSync(file, "utf8");
        const seen = new Set();
        for (const match of text.matchAll(STATIC_CALL)) {
            const key = match[2];
            const missing = [primary, secondary].filter((locale) =>
                locale === primary ? !primaryKeys.has(key) : !secondaryKeys.has(key),
            );
            if (missing.length === 0) continue;
            const rel = posix(relative(root, file));
            const line = lineOf(text, match.index ?? 0);
            const id = `${rel}:${line}:${key}`;
            if (seen.has(id)) continue;
            seen.add(id);
            findings.push({
                kind: "unresolved-t",
                file: rel,
                line,
                key,
                detail: `t("${key}") 在 ${missing.join(" / ")} 里都不存在`,
                missingIn: missing,
            });
        }
    }

    // 检查 4（task-93）：键样字面量闭合。母集 = 两侧 locale 的顶层命名空间（`settings` / `chat` / …），
    // 只有 root 命中的字面量才进判据，其它带点的字符串（文件名、日志、JSON 路径）不参与。
    const localeRoots = new Set([...primaryKeys.keys()].map((key) => key.split(".")[0]));
    let keyLiterals = 0;
    for (const file of files) {
        const text = stripComments(readFileSync(file, "utf8"));
        const rel = posix(relative(root, file));
        const seen = new Set();
        for (const match of text.matchAll(KEY_LITERAL)) {
            const key = match[2];
            if (!localeRoots.has(key.split(".")[0])) continue;
            // 模板属性绑定 `:key="workspace.id"` / 内联 `="a.b"`：引号**紧跟** `=` 表示这是表达式字符串，
            // 不是键。只按「引号前一个字符是 =」判，不按「行里有 =」判 —— 否则 `labelKey: "…"` 会被误放行。
            const prev = text[match.index - 1] ?? "";
            if (prev === "=") continue;
            keyLiterals += 1;
            const missing = [primary, secondary].filter((locale) =>
                locale === primary ? !primaryKeys.has(key) : !secondaryKeys.has(key),
            );
            if (missing.length === 0) continue;
            const line = lineOf(text, match.index ?? 0);
            const id = `${rel}:${line}:${key}`;
            if (seen.has(id)) continue;
            seen.add(id);
            findings.push({
                kind: "unresolved-key-literal",
                file: rel,
                line,
                key,
                detail: `字面量 ${key} 在 ${missing.join(" / ")} 里不存在`,
                missingIn: missing,
            });
        }
    }

    return {
        root,
        localeIds,
        counts: {
            primary: primaryKeys.size,
            secondary: secondaryKeys.size,
            uniqueKeys: new Set([...primaryKeys.keys(), ...secondaryKeys.keys()]).size,
            sourceFiles: files.length,
            keyLiterals,
        },
        localeSource: bundle.source,
        domainFiles: bundle.domainFiles,
        parity,
        findings,
    };
}

function formatFinding(finding) {
    if (finding.kind === "unresolved-t") {
        return `  unresolved-t     ${finding.file}:${finding.line}  ${finding.key}（${finding.detail}）`;
    }
    if (finding.kind === "unresolved-key-literal") {
        return `  unresolved-key   ${finding.file}:${finding.line}  ${finding.key}（${finding.detail}）`;
    }
    if (finding.kind === "missing-key") {
        return `  missing-key      ${finding.locale}  ${finding.key}（${finding.detail}）`;
    }
    if (finding.kind === "placeholder-drift") {
        return `  placeholder-drift ${finding.key}  ${finding.detail}`;
    }
    if (finding.kind === "missing-locale") {
        return `  missing-locale   ${finding.locale}  ${finding.detail}`;
    }
    return `  ${finding.kind.padEnd(17)}${finding.locale ?? ""} ${finding.key ?? ""}  ${finding.detail}`;
}

function main() {
    let options;
    try {
        options = parseArgs(process.argv.slice(2));
    } catch (error) {
        process.stderr.write(`i18n-scan: ${error.message}\n\n${USAGE}\n`);
        return 2;
    }
    if (options.help) {
        process.stdout.write(USAGE + "\n");
        return 0;
    }
    let result;
    try {
        if (!statSync(options.root).isDirectory()) throw new ScanError(`--root 不是目录：${options.root}`);
        result = scan(options.root);
    } catch (error) {
        process.stderr.write(`i18n-scan: ${error instanceof ScanError ? error.message : error.stack}\n`);
        return 2;
    }

    const ok = result.findings.length === 0;
    if (options.json) {
        process.stdout.write(
            JSON.stringify(
                {
                    schema: 1,
                    ok,
                    root: posix(result.root),
                    locales: result.localeIds,
                    counts: result.counts,
                    localeSource: result.localeSource,
                    flattenKeysParity: result.parity,
                    findings: result.findings,
                },
                null,
                2,
            ) + "\n",
        );
        return ok ? 0 : 1;
    }
    // 通过时**不输出**：门禁的默认形态是"没话就是好话"，输出越多越容易被当噪音过滤掉
    if (!ok) {
        process.stdout.write(`i18n-scan: ${result.findings.length} 项问题\n`);
        for (const finding of result.findings) process.stdout.write(formatFinding(finding) + "\n");
        process.stdout.write(
            `\n口径：两侧键集合必须相等；同键 {placeholder} 集合必须相等；源码 t("…") 的键必须两侧都存在；` +
                `源码里**长得像键的字面量**（root 命中 locale 顶层命名空间）也必须两侧都存在 —— ` +
                `后者覆盖 t(变量)/t(查表)/t(helper()) 这类动态实参的取值。\n`,
        );
    }
    return ok ? 0 : 1;
}

process.exitCode = main();

