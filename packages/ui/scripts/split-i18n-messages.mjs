#!/usr/bin/env node
// task-1027：把 `src/i18n/index.ts` 里 `messages` 的两个 locale 块按 32 个顶层域切成
// `src/i18n/messages/<域>.ts`，`index.ts` 只留聚合 import 与 createI18n。
//
// 纯结构搬移：用 TypeScript 编译器 API 取每个顶层属性的源码切片（含其前导注释），
// 逐字节写入域文件 —— 键名、值、locale 名一律不改。域文件里的属性顺序与缩进保持原样。
//
// 用法：
//   node scripts/split-i18n-messages.mjs                 # 只打印计划（不落盘）
//   node scripts/split-i18n-messages.mjs --write         # 执行拆分
//   node scripts/split-i18n-messages.mjs --write --evidence <dir>
//     → 额外写 keys-before.txt / keys-after.txt / keys-diff.txt，并断言逐字节相同
//   node scripts/split-i18n-messages.mjs --shard settings --write
//   node scripts/split-i18n-messages.mjs --shard settings --check
//     → task-1062：把单根大域（settings / workspace）按 `messages/<域>.shards.json` 的语义族
//       清单切成平铺兄弟分片；--check 校验分片与清单/源文件三向一致（不落盘）。
//   node scripts/split-i18n-messages.mjs --shard settings --write-manifest
//     → task-1500：分片文件里已存在、清单尚未登记的键，按文件顺序补进所属组，并重算
//       expectedLeaves。键只能跟着它已经在的分片走，不做语义猜测；清单里的键在分片里
//       消失则直接报错（丢键不是漂移）。
//   node scripts/split-i18n-messages.mjs --shard settings --drop <file>:<key,...> --write
//     → task-2167：从**清单**删掉指定分片的键并重算 expectedLeaves，再从该分片源文件里删掉
//       两 locale 的同名属性；每键都必须先在源文件里消失（删不存在/已删的键直接报错）。
//       「键在清单里消失」不是漂移，所以不走 --write-manifest（那条路径会把它回填）。
//   node scripts/split-i18n-messages.mjs --shard all --check
//     → 对 `messages/*.shards.json` 全部域逐个跑 --check；任一域 findings>0 即 exit 1。
//   node scripts/split-i18n-messages.mjs --shard settings --split settings-resources:settings-instance-data:instanceResources --write
//     → task-1972：从已落盘分片再拆一个子树到新分片。格式 `<目标文件>:<源文件>:<点路径>`；
//       目标必须已在清单里登记，源文件必须是清单里的既有分片，点路径必须在该分片的 zh/en
//       两个 locale 下都存在且形状相同。写入后源分片删除该子树、目标分片生成同根外壳；
//       之后仍需 `--shard <domain> --write-manifest` 重算叶子数。
//   node scripts/split-i18n-messages.mjs --selftest
//     → task-1498：正反夹具，钉住生成器只写规范 locale 根键（`zh-Hans` / `en`），
//       旧值 `zh-CN` / `en-US` 一律拒绝。1440 的根键规范化靠这里防复发。
//
// 可复跑：若 `index.ts` 已无域字面量（已是聚合入口），直接走「已拆分」校验，不重写文件。
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import ts from "typescript";

const UI = fileURLToPath(new URL("..", import.meta.url));
const I18N_DIR = path.join(UI, "src", "i18n");
const INDEX_PATH = path.join(I18N_DIR, "index.ts");
const MESSAGES_DIR = path.join(I18N_DIR, "messages");

/**
 * task-1498：locale 根键的单一来源。生成器与校验器都从这里取，不再各自硬写。
 * 1440 起 UI locale 规范值是 `zh-Hans` / `en`；`zh-CN` / `en-US` 只作为**被拒绝**的旧值出现。
 */
export const LOCALES = Object.freeze(["zh-Hans", "en"]);
const [ZH, EN] = LOCALES;

/** task-1062：单个分片的行数上限（file-size 门 i18nMessages error 阈值 1200 以内留余量）。 */
export const SHARD_MAX_LINES = 900;
/** 分片最少键数：单键文件等于「切碎」，1031 实测 81 桶里 46 个单键桶属回归。 */
export const SHARD_MIN_KEYS = 2;

/**
 * 拆分前的老口径（读整个 index.ts），只用于生成 before 快照。
 *
 * <p>task-1139：改为**纯 AST 遍历**（与 `extractDomains` 同一套 TS 编译器 API），不再
 * `new Function` 求值 —— 求值既触发 oxlint `no-new-func`，也把「拆前/拆后逐字节一致」的
 * 断言建立在动态执行上。遍历顺序与旧的 `Object.values` / `Object.entries` 一致：locale 顺序、
 * 域顺序、键顺序都按源码出现次序，所以 before/after 的 diff 口径不变。</p>
 */
export function flattenFromIndexSource(source) {
    const sourceFile = ts.createSourceFile(
        INDEX_PATH,
        source,
        ts.ScriptTarget.Latest,
        true,
        ts.ScriptKind.TS,
    );
    const literal = findMessagesLiteral(sourceFile);
    if (!literal) return [];
    const keys = [];
    /** 对象字面量的叶子键（字符串值）按源码顺序展开；只认属性赋值，其余形态直接报错。 */
    const walkLiteralKeys = (node, prefix, out) => {
        if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
            if (prefix) out.push(prefix);
            return;
        }
        if (!ts.isObjectLiteralExpression(node)) {
            throw new Error(
                `messages 里的值既不是字符串也不是对象字面量：${node.getText(sourceFile)}`,
            );
        }
        for (const prop of node.properties) {
            if (!ts.isPropertyAssignment(prop)) {
                throw new Error(`messages 里的对象含非属性赋值：${prop.getText(sourceFile)}`);
            }
            const key = propertyName(prop.name, sourceFile);
            walkLiteralKeys(prop.initializer, prefix ? `${prefix}.${key}` : key, out);
        }
    };
    for (const localeProp of literal.properties) {
        if (
            !ts.isPropertyAssignment(localeProp) ||
            !ts.isObjectLiteralExpression(localeProp.initializer)
        ) {
            throw new Error(
                `messages 下的 locale 不是对象字面量：${localeProp.getText(sourceFile)}`,
            );
        }
        walkLiteralKeys(localeProp.initializer, "", keys);
    }
    return keys;
}

function propertyName(node, sourceFile) {
    return ts.isIdentifier(node) || ts.isStringLiteral(node) ? node.text : node.getText(sourceFile);
}

function findMessagesLiteral(sourceFile, name = "messages") {
    for (const statement of sourceFile.statements) {
        if (!ts.isVariableStatement(statement)) continue;
        for (const declaration of statement.declarationList.declarations) {
            if (
                ts.isIdentifier(declaration.name) &&
                declaration.name.text === name &&
                declaration.initializer &&
                ts.isObjectLiteralExpression(declaration.initializer)
            ) {
                return declaration.initializer;
            }
        }
    }
    return null;
}

function assertKnownLocale(locale) {
    if (!LOCALES.includes(locale)) {
        throw new Error(
            `未知 locale：${locale}（生成器只认 ${LOCALES.join(" / ")}；` +
                "旧值 zh-CN / en-US 必须先按 task-1440 规范化，不在本脚本留兼容分支）",
        );
    }
}

/** 解析出 { domains: string[], locales: { "zh-Hans": Map<domain, text>, "en": ... } }。 */
function extractDomains(source) {
    const sourceFile = ts.createSourceFile(
        INDEX_PATH,
        source,
        ts.ScriptTarget.Latest,
        true,
        ts.ScriptKind.TS,
    );
    const literal = findMessagesLiteral(sourceFile);
    if (!literal) return null;

    const locales = {};
    for (const localeProp of literal.properties) {
        if (!ts.isPropertyAssignment(localeProp)) {
            throw new Error(`messages 下的 locale 不是属性赋值：${localeProp.getText(sourceFile)}`);
        }
        const locale = propertyName(localeProp.name, sourceFile);
        assertKnownLocale(locale);
        if (!ts.isObjectLiteralExpression(localeProp.initializer)) {
            // 聚合入口形态（`"zh-Hans": localeMessages("zh-Hans")`，task-1062 的 mergeMessages 版）
            // ⇒ 已拆分，交给复跑分支；这里不是错误（旧实现只认 spread 形态，漏了这一种）。
            return null;
        }
        // 聚合入口形态（`"zh-Hans": { ...errorsMessages["zh-Hans"], ... }`）⇒ 已拆分，交给复跑分支。
        if (localeProp.initializer.properties.some((prop) => ts.isSpreadAssignment(prop))) {
            return null;
        }
        const byDomain = new Map();
        for (const domainProp of localeProp.initializer.properties) {
            if (!ts.isPropertyAssignment(domainProp)) {
                throw new Error(
                    `locale ${locale} 下存在非属性赋值：${domainProp.getText(sourceFile)}`,
                );
            }
            const domain = propertyName(domainProp.name, sourceFile);
            if (byDomain.has(domain)) throw new Error(`locale ${locale} 下域重复：${domain}`);
            // fullStart 纳入前导注释/缩进；end 不含后随逗号（由生成器补）。
            byDomain.set(domain, source.slice(domainProp.getFullStart(), domainProp.getEnd()));
        }
        locales[locale] = byDomain;
    }

    const zh = [...locales[ZH].keys()];
    const en = [...locales[EN].keys()];
    if (zh.join("\u0000") !== en.join("\u0000")) {
        throw new Error("两个 locale 的顶层域顺序/集合不一致，拒绝拆分（需人工确认）");
    }
    return { domains: zh, locales };
}

function renderDomainFile(zhText, enText) {
    return [
        "export const messages = {",
        `    "${ZH}": {${zhText}`,
        "    },",
        `    "${EN}": {${enText}`,
        "    },",
        "};",
        "",
    ].join("\n");
}

function renderIndex(source, domains) {
    const tailStart = source.indexOf("export const i18n = createI18n(");
    if (tailStart < 0) throw new Error("index.ts 里找不到 createI18n 段，拒绝改写");
    const tail = source.slice(tailStart);
    const imports = domains
        .map((domain) => `import { messages as ${domain}Messages } from "./messages/${domain}";`)
        .join("\n");
    const zh = domains.map((domain) => `        ...${domain}Messages["${ZH}"],`).join("\n");
    const en = domains.map((domain) => `        ...${domain}Messages["${EN}"],`).join("\n");
    return [
        'import { createI18n } from "vue-i18n";',
        imports,
        "",
        "export const messages = {",
        `    "${ZH}": {`,
        zh,
        "    },",
        `    "${EN}": {`,
        en,
        "    },",
        "};",
        "",
        tail,
    ].join("\n");
}

// ---------------------------------------------------------------------------
// task-1062：单根大域 → 平铺分片（清单驱动，不在本脚本里二次编排分组）
// ---------------------------------------------------------------------------

function shardManifestPath(domain, messagesDir = MESSAGES_DIR) {
    return path.join(messagesDir, `${domain}.shards.json`);
}

/** 全部有分片清单的域（`messages/*.shards.json` → 域名，排序稳定）。 */
export function listShardDomains(messagesDir = MESSAGES_DIR) {
    return fs
        .readdirSync(messagesDir)
        .filter((name) => name.endsWith(".shards.json"))
        .map((name) => name.slice(0, -".shards.json".length))
        .sort();
}

function readShardManifest(domain, messagesDir = MESSAGES_DIR) {
    const manifestPath = shardManifestPath(domain, messagesDir);
    if (!fs.existsSync(manifestPath)) {
        throw new Error(`[split-i18n] 找不到分片清单：${manifestPath}（清单是分组的单一来源）`);
    }
    const manifest = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
    if (
        !manifest ||
        manifest.domain !== domain ||
        typeof manifest.root !== "string" ||
        !Array.isArray(manifest.groups) ||
        manifest.groups.length < 2
    ) {
        throw new Error(`[split-i18n] 分片清单形状不合法：${manifestPath}`);
    }
    return manifest;
}

/** 取单根域源码里 `settings: { <key>: <text>, ... }` 的逐键源码切片（含前导注释）。 */
function extractShardSource(source, filePath) {
    const sourceFile = ts.createSourceFile(
        filePath,
        source,
        ts.ScriptTarget.Latest,
        true,
        ts.ScriptKind.TS,
    );
    const literal = findMessagesLiteral(sourceFile);
    if (!literal) return null;
    const locales = {};
    let root = null;
    for (const localeProp of literal.properties) {
        if (!ts.isPropertyAssignment(localeProp)) {
            throw new Error(`messages 下的 locale 不是属性赋值：${localeProp.getText(sourceFile)}`);
        }
        const locale = propertyName(localeProp.name, sourceFile);
        assertKnownLocale(locale);
        const init = localeProp.initializer;
        if (!ts.isObjectLiteralExpression(init)) {
            throw new Error(`locale ${locale} 不是对象字面量`);
        }
        // 聚合入口形态（已拆过）⇒ 交给调用方走「已拆分」分支。
        if (init.properties.some((prop) => ts.isSpreadAssignment(prop))) return null;
        if (init.properties.length !== 1) {
            throw new Error(`locale ${locale} 的顶层键不止一个，拒绝按域分片`);
        }
        const rootProp = init.properties[0];
        if (
            !ts.isPropertyAssignment(rootProp) ||
            !ts.isObjectLiteralExpression(rootProp.initializer)
        ) {
            throw new Error(`locale ${locale} 的域根不是对象字面量`);
        }
        root ??= propertyName(rootProp.name, sourceFile);
        const byKey = new Map();
        for (const prop of rootProp.initializer.properties) {
            if (!ts.isPropertyAssignment(prop)) {
                throw new Error(
                    `locale ${locale} 下存在非属性赋值：${prop.getText(sourceFile).slice(0, 60)}`,
                );
            }
            const key = propertyName(prop.name, sourceFile);
            if (byKey.has(key)) throw new Error(`locale ${locale} 下键重复：${key}`);
            byKey.set(key, source.slice(prop.getFullStart(), prop.getEnd()));
        }
        locales[locale] = byKey;
    }
    const zh = [...locales[ZH].keys()];
    const en = [...locales[EN].keys()];
    // 键**集合**必须一致；顺序不要求（workspace 域实测 zh/en 在同一语义块内顺序不同，
    // 逐字节比对会误拒，而顺序不影响取值）。
    const zhSorted = [...zh].sort();
    const enSorted = [...en].sort();
    if (zhSorted.join("\u0000") !== enSorted.join("\u0000")) {
        throw new Error("两个 locale 的键集合不一致，拒绝分片（需人工确认）");
    }
    return { root, keys: zh, locales };
}

/** 分片（`i18nRoot` + `shardMessages`）形态：取每个 locale 下「键 → 源码切片」的 Map。 */
function shardKeySlices(source, filePath) {
    const sourceFile = ts.createSourceFile(
        filePath,
        source,
        ts.ScriptTarget.Latest,
        true,
        ts.ScriptKind.TS,
    );
    const literal = findMessagesLiteral(sourceFile, "shardMessages");
    if (!literal) return null;
    const locales = {};
    for (const localeProp of literal.properties) {
        if (
            !ts.isPropertyAssignment(localeProp) ||
            !ts.isObjectLiteralExpression(localeProp.initializer)
        )
            continue;
        const byKey = new Map();
        for (const prop of localeProp.initializer.properties) {
            if (!ts.isPropertyAssignment(prop)) continue;
            byKey.set(
                propertyName(prop.name, sourceFile),
                source.slice(prop.getFullStart(), prop.getEnd()),
            );
        }
        locales[propertyName(localeProp.name, sourceFile)] = byKey;
    }
    return Object.keys(locales).length > 0 ? locales : null;
}

function renderShardFile(manifest, group, locales) {
    const block = (byKey) => group.keys.map((key) => byKey.get(key)).join(",");
    return [
        "/**",
        ` * task-1062 · ${manifest.domain} 域分片（根键 \`${manifest.root}\`），属 ${group.family}。`,
        " * 分组与键归属的唯一来源是 `" + manifest.domain + ".shards.json`；本文件由",
        " * `scripts/split-i18n-messages.mjs --shard " +
            manifest.domain +
            " --write` 生成，勿手改。",
        " */",
        `export const i18nRoot = ${JSON.stringify(manifest.root)};`,
        "",
        "export const shardMessages = {",
        `    "${ZH}": {${block(locales[ZH])},`,
        "    },",
        `    "${EN}": {${block(locales[EN])},`,
        "    },",
        "};",
        "",
    ].join("\n");
}

/**
 * task-1972：已落盘分片的子树拆分。
 *
 * <p>输入 `<目标文件>:<源文件>:<点路径>`。点路径从分片 `i18nRoot` 下的顶层键开始，
 * 如 `instanceResources` 或 `instanceResources.mcpBudget`。源文件必须是清单已有的分片；
 * 目标文件也必须已登记（否则 `--write-manifest` 找不到回填组）。生成后的目标文件仍带
 * 同一个 `i18nRoot`，由 manifest 回填把新键登记进目标组。</p>
 *
 * <p>这里只做结构搬移：源码切片按 TypeScript AST 的原位置提取，键名/值/前导注释
 * 不自造。删源与插目标都使用同一段原文本；插入目标时按目标 locale 的节点位置生成
 * 合法逗号/缩进，不产生 `i18nRoot: "..."` 之外的额外包装。</p>
 */
function parseSplitSpec(spec) {
    const parts = spec.split(":");
    if (parts.length !== 3 || parts.some((part) => part.trim() === "")) {
        throw new Error(
            "[split-i18n] --split 需要 <目标文件>:<源文件>:<点路径>（例如 " +
                "settings-resources:settings-instance-data:instanceResources）",
        );
    }
    const [targetFile, sourceFile, dottedPath] = parts.map((part) => part.trim());
    const pathParts = dottedPath.split(".");
    if (pathParts.some((part) => part === "")) {
        throw new Error(`[split-i18n] --split 路径不合法：${dottedPath}`);
    }
    return { targetFile, sourceFile, pathParts };
}

function readShardSubtree(source, filePath, pathParts) {
    const sourceFile = ts.createSourceFile(
        filePath,
        source,
        ts.ScriptTarget.Latest,
        true,
        ts.ScriptKind.TS,
    );
    const literal = findMessagesLiteral(sourceFile, "shardMessages");
    if (!literal) throw new Error(`[split-i18n] ${filePath} 没有 shardMessages 对象`);
    const byLocale = {};
    for (const localeProp of literal.properties) {
        if (
            !ts.isPropertyAssignment(localeProp) ||
            !ts.isObjectLiteralExpression(localeProp.initializer)
        ) {
            throw new Error(`[split-i18n] ${filePath} 的 locale 不是对象字面量`);
        }
        const locale = propertyName(localeProp.name, sourceFile);
        let current = localeProp.initializer;
        let node = null;
        for (const part of pathParts) {
            const prop = current.properties.find(
                (item) =>
                    ts.isPropertyAssignment(item) && propertyName(item.name, sourceFile) === part,
            );
            if (!prop) {
                throw new Error(
                    `[split-i18n] ${filePath} 的 ${locale} 下找不到 ${pathParts.join(".")}`,
                );
            }
            node = prop;
            if (!ts.isObjectLiteralExpression(prop.initializer)) {
                throw new Error(
                    `[split-i18n] ${filePath} 的 ${locale} 下 ${pathParts.join(".")} 不是对象`,
                );
            }
            current = prop.initializer;
        }
        byLocale[locale] = {
            text: source.slice(node.getFullStart(), node.getEnd()),
            removeStart: node.getFullStart(),
            removeEnd: node.getEnd(),
        };
    }
    return byLocale;
}

function applyPatches(source, patches) {
    const ordered = [...patches].sort((a, b) => b.at - a.at);
    let text = source;
    for (const patch of ordered) {
        text = text.slice(0, patch.at) + patch.text + text.slice(patch.end ?? patch.at);
    }
    return text;
}

function applyRemovePatches(source, patches) {
    return applyPatches(source, patches);
}

function removePatch(source, node) {
    let from = node.removeStart;
    while (from > 0 && /\s/.test(source[from - 1])) from -= 1;
    let to = node.removeEnd;
    while (to < source.length && /\s/.test(source[to])) to += 1;
    if (source[to] === ",") to += 1;
    return { at: from, end: to, text: "" };
}

function planSplit(manifest, spec, messagesDir = MESSAGES_DIR) {
    const { targetFile, sourceFile, pathParts } = parseSplitSpec(spec);
    if (targetFile === sourceFile) {
        throw new Error("[split-i18n] 目标分片与源分片不能相同");
    }
    const declared = manifest.groups.map((group) => group.file);
    if (!declared.includes(targetFile)) {
        throw new Error(`[split-i18n] 目标分片 ${targetFile} 未登记在清单里，无法回填`);
    }
    if (!declared.includes(sourceFile)) {
        throw new Error(`[split-i18n] 源分片 ${sourceFile} 未登记在清单里`);
    }
    const sourcePath = path.join(messagesDir, `${sourceFile}.ts`);
    const targetPath = path.join(messagesDir, `${targetFile}.ts`);
    const sourceText = fs.readFileSync(sourcePath, "utf8");
    const targetText = fs.existsSync(targetPath)
        ? fs.readFileSync(targetPath, "utf8")
        : renderShardFile(
              manifest,
              manifest.groups.find((group) => group.file === targetFile),
              { [ZH]: new Map(), [EN]: new Map() },
          );
    const subtree = readShardSubtree(sourceText, sourcePath, pathParts);
    if (!subtree[ZH] || !subtree[EN]) {
        throw new Error(`[split-i18n] ${sourceFile} 缺一个 locale 的 ${pathParts.join(".")}`);
    }
    const sourceAfter = applyRemovePatches(sourceText, [
        removePatch(sourceText, subtree[ZH]),
        removePatch(sourceText, subtree[EN]),
    ]);
    const targetFileSource = ts.createSourceFile(
        targetPath,
        targetText,
        ts.ScriptTarget.Latest,
        true,
        ts.ScriptKind.TS,
    );
    const targetLiteral = findMessagesLiteral(targetFileSource, "shardMessages");
    if (!targetLiteral) throw new Error(`[split-i18n] ${targetFile} 没有 shardMessages 对象`);
    const targetLocales = {};
    for (const localeProp of targetLiteral.properties) {
        if (ts.isPropertyAssignment(localeProp)) {
            targetLocales[propertyName(localeProp.name, targetFileSource)] = localeProp.initializer;
        }
    }
    const targetAfter = applyInsertPatches(
        targetText,
        targetLocales[ZH],
        targetLocales[EN],
        subtree[ZH].text,
        subtree[EN].text,
    );
    return { sourcePath, targetPath, sourceAfter, targetAfter, pathParts };
}

function applyInsertPatches(source, zhNode, enNode, zhText, enText) {
    const ordered = [
        { node: zhNode, text: zhText },
        { node: enNode, text: enText },
    ].sort((a, b) => b.node.getEnd() - a.node.getEnd());
    let target = source;
    for (const item of ordered) {
        const close = item.node.getEnd() - 1;
        const head = target.slice(0, close);
        const trimmed = head.trimEnd();
        const contentEnd = trimmed.endsWith(",") ? trimmed.length - 1 : trimmed.length;
        const hasContent = /[}\w"']$/.test(trimmed.slice(0, contentEnd));
        const insert = (hasContent ? ",\n" : "\n") + "        " + item.text.trim() + "\n    ";
        target = target.slice(0, close) + insert + target.slice(close);
    }
    return target;
}

/** 清单 ↔ 源文件三向覆盖：每个源键恰好归一个组；组内键不少于 SHARD_MIN_KEYS。 */
function planShardGroups(manifest, extracted) {
    const grouped = manifest.groups.flatMap((group) => group.keys);
    const duplicates = grouped.filter((key, index) => grouped.indexOf(key) !== index);
    if (duplicates.length > 0) {
        throw new Error(`[split-i18n] 清单里重复登记的键：${[...new Set(duplicates)].join(", ")}`);
    }
    const missing = extracted.keys.filter((key) => !grouped.includes(key));
    const extra = grouped.filter((key) => !extracted.keys.includes(key));
    if (missing.length > 0 || extra.length > 0) {
        throw new Error(
            `[split-i18n] 清单与源文件不一致：源有未登记 ${missing.length} 个（${missing.slice(0, 5).join(", ")}），` +
                `清单有源里不存在的 ${extra.length} 个（${extra.slice(0, 5).join(", ")}）。` +
                "拒绝分片——丢键就是 1031 报的静默损失形态。",
        );
    }
    for (const group of manifest.groups) {
        if (group.keys.length < SHARD_MIN_KEYS) {
            throw new Error(
                `[split-i18n] 分片 ${group.file} 只有 ${group.keys.length} 个键（下限 ${SHARD_MIN_KEYS}）`,
            );
        }
    }
    return manifest.groups.map((group) => {
        const content = renderShardFile(manifest, group, extracted.locales);
        const lines = content.split("\n").length - 1;
        return { file: group.file, keys: group.keys.length, lines, content };
    });
}

function countStringLeaves(node) {
    if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) return 1;
    let total = 0;
    if (ts.isObjectLiteralExpression(node)) {
        for (const prop of node.properties) {
            if (ts.isPropertyAssignment(prop)) total += countStringLeaves(prop.initializer);
        }
    }
    return total;
}

/** 读一个已落盘分片：根键、每个 locale 的键顺序、每 locale 叶子数。 */
function readShardFile(filePath) {
    const source = fs.readFileSync(filePath, "utf8");
    const sourceFile = ts.createSourceFile(
        filePath,
        source,
        ts.ScriptTarget.Latest,
        true,
        ts.ScriptKind.TS,
    );
    let root = null;
    const literal =
        findMessagesLiteral(sourceFile) ?? findMessagesLiteral(sourceFile, "shardMessages");
    for (const statement of sourceFile.statements) {
        if (!ts.isVariableStatement(statement)) continue;
        for (const declaration of statement.declarationList.declarations) {
            if (
                ts.isIdentifier(declaration.name) &&
                declaration.name.text === "i18nRoot" &&
                declaration.initializer &&
                ts.isStringLiteral(declaration.initializer)
            ) {
                root = declaration.initializer.text;
            }
        }
    }
    const perLocale = {};
    if (literal) {
        for (const prop of literal.properties) {
            if (!ts.isPropertyAssignment(prop) || !ts.isObjectLiteralExpression(prop.initializer)) {
                continue;
            }
            perLocale[propertyName(prop.name, sourceFile)] = {
                keys: prop.initializer.properties
                    .filter((item) => ts.isPropertyAssignment(item))
                    .map((item) => propertyName(item.name, sourceFile)),
                leaves: countStringLeaves(prop.initializer),
            };
        }
    }
    return { root, perLocale, lines: source.split("\n").length - 1 };
}

function checkShardFiles(manifest, messagesDir = MESSAGES_DIR) {
    const findings = [];
    const leaves = Object.fromEntries(LOCALES.map((locale) => [locale, 0]));
    const groupsByFile = new Map();
    for (const group of manifest.groups) {
        if (!groupsByFile.has(group.file)) groupsByFile.set(group.file, []);
        groupsByFile.get(group.file).push(group);
    }
    for (const [file, groups] of groupsByFile.entries()) {
        const filePath = path.join(messagesDir, `${file}.ts`);
        if (!fs.existsSync(filePath)) {
            findings.push(`E_MISSING_SHARD ${file}.ts`);
            continue;
        }
        const actual = readShardFile(filePath);
        if (actual.root !== manifest.root) {
            findings.push(
                `E_SHARD_ROOT ${file}.ts i18nRoot=${String(actual.root)} != ${manifest.root}`,
            );
        }
        const expectedKeys = groups.flatMap((g) => g.keys);
        for (const locale of LOCALES) {
            const keys = actual.perLocale[locale]?.keys ?? [];
            if ([...keys].sort().join("\u0000") !== [...expectedKeys].sort().join("\u0000")) {
                findings.push(
                    `E_SHARD_KEYS ${file}.ts ${locale} 键集合与清单不一致（实际 ${keys.length} / 清单 ${expectedKeys.length}）`,
                );
            }
            leaves[locale] += actual.perLocale[locale]?.leaves ?? 0;
        }
        if (actual.lines > SHARD_MAX_LINES) {
            findings.push(`E_SHARD_TOO_LONG ${file}.ts ${actual.lines} 行 > ${SHARD_MAX_LINES}`);
        }
    }
    for (const locale of Object.keys(leaves)) {
        if (leaves[locale] !== manifest.expectedLeaves) {
            findings.push(
                `E_SHARD_LEAVES ${locale} 叶子 ${leaves[locale]} != 清单 expectedLeaves ${manifest.expectedLeaves}`,
            );
        }
    }
    const legacy = path.join(messagesDir, `${manifest.domain}.ts`);
    if (fs.existsSync(legacy) && !groupsByFile.has(manifest.domain)) {
        findings.push(`W_SOURCE_STILL_PRESENT ${manifest.domain}.ts 仍存在（分片落地后应删除）`);
    }
    return { findings, leaves };
}

/**
 * task-1500：把「分片文件里已有、清单没登记」的键补回所属组，并重算 expectedLeaves。
 *
 * <p>为什么不按语义重新分组：新键的归属已经由 1460 写进哪个分片文件决定，脚本再猜一次
 * 只会制造第二次漂移。这里只做两件事——补齐清单、把叶子数从文件真值重算。
 * 反向保护：清单登记了但分片文件里没有 ⇒ 报错（那可能是真丢键，不许静默抹掉登记）。</p>
 */
export function syncShardManifest(domain, messagesDir = MESSAGES_DIR) {
    const manifestPath = shardManifestPath(domain, messagesDir);
    const raw = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
    readShardManifest(domain, messagesDir);
    const assigned = new Set(raw.groups.flatMap((group) => group.keys));
    const fileKeysRegistered = new Map();
    for (const group of raw.groups) {
        if (!fileKeysRegistered.has(group.file)) fileKeysRegistered.set(group.file, new Set());
        for (const k of group.keys) fileKeysRegistered.get(group.file).add(k);
    }
    const appended = [];
    const leavesByLocale = Object.fromEntries(LOCALES.map((locale) => [locale, 0]));
    const countedFiles = new Set();
    for (const group of raw.groups) {
        const filePath = path.join(messagesDir, `${group.file}.ts`);
        if (!fs.existsSync(filePath)) {
            throw new Error(`E_MISSING_SHARD ${group.file}.ts（无法回填清单）`);
        }
        const actual = readShardFile(filePath);
        const fileKeys = actual.perLocale[ZH]?.keys ?? [];
        const lost = group.keys.filter((key) => !fileKeys.includes(key));
        if (lost.length > 0) {
            throw new Error(
                `E_MANIFEST_KEY_LOST ${group.file}.ts 清单登记但分片文件里没有：${lost.join(", ")}` +
                    "（这可能是真丢键，先人工确认再回填）",
            );
        }
        const siblingKeys = fileKeysRegistered.get(group.file);
        for (const key of fileKeys) {
            if (siblingKeys.has(key)) continue;
            if (assigned.has(key)) {
                throw new Error(`E_KEY_ALREADY_ASSIGNED ${key} 已在别的分片组里（清单形状坏了）`);
            }
            group.keys.push(key);
            siblingKeys.add(key);
            assigned.add(key);
            appended.push({ file: group.file, key });
        }
        const zhKeys = actual.perLocale[ZH]?.keys ?? [];
        const enKeys = actual.perLocale[EN]?.keys ?? [];
        if ([...zhKeys].sort().join("\u0000") !== [...enKeys].sort().join("\u0000")) {
            throw new Error(`E_SHARD_KEY_SET ${group.file}.ts zh/en 键集合不一致，拒绝回填`);
        }
        const zhLeaves = actual.perLocale[ZH]?.leaves ?? 0;
        const enLeaves = actual.perLocale[EN]?.leaves ?? 0;
        if (zhLeaves !== enLeaves) {
            throw new Error(
                `E_SHARD_LEAF_UNBALANCED ${group.file}.ts zh=${zhLeaves} en=${enLeaves}`,
            );
        }
        if (!countedFiles.has(group.file)) {
            countedFiles.add(group.file);
            leavesByLocale[ZH] += zhLeaves;
            leavesByLocale[EN] += enLeaves;
        }
    }
    if (leavesByLocale[ZH] !== leavesByLocale[EN]) {
        throw new Error(
            `E_LEAF_TOTAL_UNBALANCED ${domain} zh=${leavesByLocale[ZH]} en=${leavesByLocale[EN]}`,
        );
    }
    const beforeLeaves = raw.expectedLeaves;
    raw.expectedLeaves = leavesByLocale[ZH];
    raw.$comment = String(raw.$comment ?? "").replace(
        /--write 消费[^；。]*/,
        "--write 消费、--write-manifest 回填、--drop 删除",
    );
    fs.writeFileSync(manifestPath, JSON.stringify(raw, null, 4) + "\n", "utf8");
    return { domain, beforeLeaves, afterLeaves: raw.expectedLeaves, appended };
}

/**
 * task-2167：死页删除后的逐键收口。
 *
 * <p>`--write-manifest` 只会**追加**（键在分片里消失属于「真丢键」直接报错）；死页专属键要删，
 * 清单也得同步收缩 ⇒ 单独一条 `--drop <file>:<key,...>`。三道前置，缺一直接停：</p>
 * - 键必须登记在该分片组里（键只能跟着它已经在的分片走）；
 * - 键必须**已经不在**分片源文件里（先手删两 locale 属性，生成器负责重排/重算）；
 * - 键不得在扫描面（排除分片对与已退役死页）还有任何引用（残余消费者 = 删了会静默失效）。
 */
function dropShardKeys(options, messagesDir = MESSAGES_DIR) {
    const [targetFile, keyList] = String(options.drop).split(":");
    const keys = String(keyList ?? "")
        .split(",")
        .map((key) => key.trim())
        .filter(Boolean);
    if (!targetFile || keys.length === 0) {
        throw new Error("[split-i18n] --drop 需要 <分片文件名>:<键,...>");
    }
    const manifestPath = shardManifestPath(options.shard, messagesDir);
    const raw = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
    const target = raw.groups.find((group) => group.file === targetFile);
    if (!target) throw new Error(`[split-i18n] ${targetFile} 不在 ${options.shard} 清单里`);

    const sourcePath = path.join(messagesDir, `${targetFile}.ts`);
    const source = fs.readFileSync(sourcePath, "utf8");
    const actual = readShardFile(sourcePath);
    const srcKeys = actual.perLocale[ZH]?.keys ?? [];
    const stillPresent = keys.filter((key) => srcKeys.includes(key));
    if (stillPresent.length > 0) {
        throw new Error(
            `[split-i18n] 先从分片源文件删掉两 locale 属性再 --drop：${stillPresent.join(", ")}`,
        );
    }
    const unregistered = keys.filter((key) => !target.keys.includes(key));
    if (unregistered.length > 0) {
        throw new Error(`[split-i18n] 这些键不登记在 ${targetFile}：${unregistered.join(", ")}`);
    }

    const uiRoot = path.resolve(messagesDir, "..", "..");
    const evidence = path.join(
        uiRoot,
        "..",
        "..",
        "..",
        "internal",
        "A03-xihe",
        "evidence",
        "2026-12-09-legacy-sweep",
        "ui",
        "retired",
    );
    const scanRoots = ["src", "e2e", "scripts"].map((dir) => path.join(uiRoot, dir));
    const exempt = new Set(
        [path.join(messagesDir, `${targetFile}.ts`), manifestPath].map((file) =>
            path.resolve(file),
        ),
    );
    // 已退役死页的**归档副本**不算消费者：它们只存在于 retired/ 证据目录，不是产品源码。
    const retiredExempt = ["retired/", "legacy-sweep-evidence"];
    const accept = (name) => name === "node_modules" || name === ".git" || name === "retired";
    const files = [];
    const walk = (dir) => {
        let entries;
        try {
            entries = fs.readdirSync(dir, { withFileTypes: true });
        } catch {
            return;
        }
        for (const entry of entries) {
            if (accept(entry.name)) continue;
            const full = path.join(dir, entry.name);
            if (entry.isDirectory()) walk(full);
            else if (/\.(?:ts|vue|mjs|json)$/.test(entry.name)) files.push(full);
        }
    };
    for (const root of scanRoots) walk(root);

    const escapes = new Map();
    for (const key of keys) {
        escapes.set(key, []);
    }
    for (const file of files) {
        if (exempt.has(path.resolve(file))) continue;
        // 已退役、只存在于 evidence 归档里的死页/死页 spec 不算消费者（它们的副本留在 retired/）。
        const relToEvidence = path.relative(evidence, path.resolve(file)).replaceAll("\\", "/");
        if (!relToEvidence.startsWith("..") && !path.isAbsolute(relToEvidence)) continue;
        if (retiredExempt.some((name) => file.includes(name))) continue;
        let text;
        try {
            text = fs.readFileSync(file, "utf8");
        } catch {
            continue;
        }
        for (const key of keys) {
            if (
                text.includes(`settings.${key}`) ||
                (file.endsWith(".ts") && new RegExp(`\\b${key}:`).test(text))
            ) {
                escapes.get(key).push(path.relative(uiRoot, file));
            }
        }
    }
    const referenced = [...escapes.entries()].filter(([, hits]) => hits.length > 0);
    if (referenced.length > 0) {
        throw new Error(
            "[split-i18n] 仍有引用，拒绝删键：" +
                referenced.map(([key, hits]) => `${key} -> ${hits.join(", ")}`).join(" | "),
        );
    }

    const before = target.keys.length;
    target.keys = target.keys.filter((key) => !keys.includes(key));
    // renderShardFile 要的是「locale → 键的源码切片」(Map)，不是 readShardFile 的键列表。
    const slices = shardKeySlices(source, sourcePath);
    if (!slices) throw new Error(`[split-i18n] 无法从 ${targetFile}.ts 取键源码切片`);
    const updated = renderShardFile(raw, target, slices);
    // 被清空的分片不再保留空壳（清单要求每组 ≥ SHARD_MIN_KEYS；空组直接移除）。
    raw.groups = raw.groups.filter((group) => group.keys.length > 0);
    // expectedLeaves 用与 --write-manifest 同一读数（逐分片 countStringLeaves 求和），
    // 被 drop 的分片改用**删除后**的文本重解析，避免拿旧叶子数。
    let leaves = 0;
    for (const group of raw.groups) {
        if (group.file === targetFile) {
            const updatedFile = ts.createSourceFile(
                sourcePath,
                updated,
                ts.ScriptTarget.Latest,
                true,
                ts.ScriptKind.TS,
            );
            const literal = findMessagesLiteral(updatedFile, "shardMessages");
            for (const prop of literal?.properties ?? []) {
                if (
                    !ts.isPropertyAssignment(prop) ||
                    !ts.isObjectLiteralExpression(prop.initializer)
                )
                    continue;
                if (propertyName(prop.name, updatedFile) === ZH)
                    leaves += countStringLeaves(prop.initializer);
            }
            continue;
        }
        const filePath = path.join(messagesDir, `${group.file}.ts`);
        if (!fs.existsSync(filePath)) continue;
        leaves += readShardFile(filePath).perLocale[ZH]?.leaves ?? 0;
    }
    raw.expectedLeaves = leaves;
    fs.writeFileSync(manifestPath, JSON.stringify(raw, null, 4) + "\n", "utf8");
    fs.writeFileSync(sourcePath, updated, "utf8");
    return {
        file: targetFile,
        dropped: keys,
        before,
        after: target.keys.length,
        leaves: raw.expectedLeaves,
    };
}

function runShardMode(options) {
    const messagesDir = options.i18nDir ? path.join(options.i18nDir, "messages") : MESSAGES_DIR;
    if (options.shard === "all") {
        if (!options.check && !options.writeManifest) {
            throw new Error(
                "--shard all 只支持 --check 或 --write-manifest（整域重切分片没有单一目标文件）",
            );
        }
        const domains = listShardDomains(messagesDir);
        if (domains.length === 0) throw new Error("[split-i18n] 找不到任何 *.shards.json");
        let totalFindings = 0;
        for (const domain of domains) {
            if (options.writeManifest) {
                const synced = syncShardManifest(domain, messagesDir);
                console.log(
                    `[split-i18n] manifest=${domain} leaves ${synced.beforeLeaves}→${synced.afterLeaves} ` +
                        `appended=${synced.appended.length}` +
                        (synced.appended.length > 0
                            ? `（${synced.appended.map((item) => item.file + ":" + item.key).join(", ")}）`
                            : ""),
                );
            }
            const manifest = readShardManifest(domain, messagesDir);
            const { findings, leaves } = checkShardFiles(manifest, messagesDir);
            for (const item of findings) console.log(`[${domain}] ${item}`);
            const blocking = findings.filter((item) => !item.startsWith("W_"));
            totalFindings += blocking.length;
            console.log(
                `[split-i18n] shard=${domain} groups=${manifest.groups.length} ` +
                    `leaves ${ZH}=${leaves[ZH]} ${EN}=${leaves[EN]} ` +
                    `expected=${manifest.expectedLeaves} findings=${blocking.length}`,
            );
        }
        console.log(
            `[split-i18n] domains=${domains.length} findings=${totalFindings}` +
                (options.writeManifest ? "（已回填清单）" : ""),
        );
        if (totalFindings > 0) process.exitCode = 1;
        return;
    }
    let manifest = readShardManifest(options.shard, messagesDir);
    if (options.drop) {
        if (options.writeManifest || options.split) {
            throw new Error("[split-i18n] --drop 不能与 --write-manifest / --split 同批");
        }
        const dropped = dropShardKeys(options, messagesDir);
        console.log(
            `[split-i18n] dropped ${dropped.file}: ${dropped.dropped.join(", ")} ` +
                `keys ${dropped.before}→${dropped.after} leaves=${dropped.leaves}`,
        );
        if (!options.write) {
            console.log("[split-i18n] --drop 已是写操作：先手删分片属性，再 --drop 收口清单。");
        }
        return;
    }
    if (options.writeManifest) {
        const synced = syncShardManifest(options.shard, messagesDir);
        console.log(
            `[split-i18n] manifest=${options.shard} leaves ${synced.beforeLeaves}→${synced.afterLeaves} ` +
                `appended=${synced.appended.length}` +
                (synced.appended.length > 0
                    ? `（${synced.appended.map((item) => item.file + ":" + item.key).join(", ")}）`
                    : ""),
        );
        manifest = readShardManifest(options.shard, messagesDir);
        if (!options.check && !options.write) return;
    }
    if (options.split) {
        const planned = planSplit(manifest, options.split, messagesDir);
        console.log(
            `[split-i18n] split=${planned.pathParts.join(".")} ` +
                `source=${path.basename(planned.sourcePath)} target=${path.basename(planned.targetPath)}`,
        );
        if (!options.write) {
            console.log("[split-i18n] 未传 --write，只打印拆分计划。");
            return;
        }
        fs.writeFileSync(planned.sourcePath, planned.sourceAfter, "utf8");
        fs.writeFileSync(planned.targetPath, planned.targetAfter, "utf8");
        console.log(
            "[split-i18n] 已写子树拆分；下一步跑 --shard " + options.shard + " --write-manifest",
        );
        return;
    }
    if (options.normalizeShard) {
        const filePath = path.join(messagesDir, `${options.normalizeShard}.ts`);
        const group = manifest.groups.find((item) => item.file === options.normalizeShard);
        if (!group) throw new Error(`[split-i18n] ${options.normalizeShard} 不在清单里`);
        if (!fs.existsSync(filePath))
            throw new Error(`E_MISSING_SHARD ${options.normalizeShard}.ts`);
        const source = fs.readFileSync(filePath, "utf8");
        const sourceFile = ts.createSourceFile(
            filePath,
            source,
            ts.ScriptTarget.Latest,
            true,
            ts.ScriptKind.TS,
        );
        const literal = findMessagesLiteral(sourceFile, "shardMessages");
        if (!literal) throw new Error(`[split-i18n] ${options.normalizeShard} 没有 shardMessages`);
        const extractedLocales = {};
        for (const localeProp of literal.properties) {
            if (
                !ts.isPropertyAssignment(localeProp) ||
                !ts.isObjectLiteralExpression(localeProp.initializer)
            ) {
                throw new Error(`[split-i18n] ${options.normalizeShard} 的 locale 不是对象字面量`);
            }
            const locale = propertyName(localeProp.name, sourceFile);
            const byKey = new Map();
            for (const prop of localeProp.initializer.properties) {
                if (!ts.isPropertyAssignment(prop)) continue;
                const key = propertyName(prop.name, sourceFile);
                byKey.set(key, source.slice(prop.getFullStart(), prop.getEnd()));
            }
            extractedLocales[locale] = byKey;
        }
        const content = renderShardFile(manifest, group, extractedLocales);
        console.log(
            `[split-i18n] normalize=${options.normalizeShard} keys=${group.keys.length} ` +
                `lines=${content.split("\n").length - 1}`,
        );
        if (!options.write) {
            console.log("[split-i18n] 未传 --write，只打印规范化结果。");
            return;
        }
        fs.writeFileSync(filePath, content, "utf8");
        console.log("[split-i18n] 已规范化分片");
        return;
    }
    if (options.check) {
        const { findings, leaves } = checkShardFiles(manifest, messagesDir);
        const blocking = findings.filter((item) => !item.startsWith("W_"));
        for (const item of findings) console.log(item);
        console.log(
            `[split-i18n] shard=${manifest.domain} groups=${manifest.groups.length} ` +
                `leaves ${ZH}=${leaves[ZH]} ${EN}=${leaves[EN]} ` +
                `expected=${manifest.expectedLeaves} findings=${blocking.length}`,
        );
        if (blocking.length > 0) process.exitCode = 1;
        return;
    }
    const sourcePath = path.join(messagesDir, `${options.shard}.ts`);
    if (!fs.existsSync(sourcePath)) {
        throw new Error(
            `[split-i18n] 源文件不存在：${sourcePath}（已分片请改用 --shard ${options.shard} --check）`,
        );
    }
    const extracted = extractShardSource(fs.readFileSync(sourcePath, "utf8"), sourcePath);
    if (!extracted) {
        throw new Error(`[split-i18n] ${options.shard}.ts 已是聚合入口形态，无法再按域分片`);
    }
    if (extracted.root !== manifest.root) {
        throw new Error(`[split-i18n] 源文件根键 ${extracted.root} 与清单 ${manifest.root} 不一致`);
    }
    const planned = planShardGroups(manifest, extracted);
    const totalLines = planned.reduce((sum, item) => sum + item.lines, 0);
    console.log(
        `[split-i18n] shard=${manifest.domain} root=${manifest.root} groups=${planned.length} ` +
            `sourceKeys=${extracted.keys.length} leaves=${manifest.expectedLeaves} lines=${totalLines}`,
    );
    for (const item of planned) {
        console.log(`  ${item.file}: keys=${item.keys} lines=${item.lines}`);
    }
    if (!options.write) {
        console.log("[split-i18n] 未传 --write，只打印分片计划。");
        return;
    }
    for (const item of planned) {
        fs.writeFileSync(path.join(messagesDir, `${item.file}.ts`), item.content, "utf8");
    }
    console.log(
        `[split-i18n] 已写 ${planned.length} 个分片；源文件 ${options.shard}.ts 未删除（删除走回收站，由调用方执行）`,
    );
}

/**
 * 数一段对象字面量文本里的叶子（字符串值）个数。
 *
 * <p>task-1139：改为 AST 计数（原来 `new Function` 求值）—— 求值只为了数叶子，
 * 却把「这个脚本能不能跑」绑在动态执行上。计数口径与旧 `countLeaves` 相同：
 * 只有字符串值算叶子，对象逐层展开，键名不计。</p>
 */
function countLeavesInObjectText(text) {
    const sourceFile = ts.createSourceFile(
        "snippet.ts",
        `const x = {${text}};`,
        ts.ScriptTarget.Latest,
        true,
        ts.ScriptKind.TS,
    );
    let count = 0;
    const visit = (node) => {
        if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
            count += 1;
            return;
        }
        if (ts.isPropertyAssignment(node)) visit(node.initializer);
        else if (ts.isObjectLiteralExpression(node) || ts.isArrayLiteralExpression(node))
            node.forEachChild(visit);
    };
    const statement = sourceFile.statements[0];
    const initializer =
        statement && ts.isVariableStatement(statement)
            ? statement.declarationList.declarations[0]?.initializer
            : undefined;
    if (!initializer) throw new Error(`对象字面量片段解析失败：${text.slice(0, 80)}`);
    visit(initializer);
    return count;
}

function countPerDomain(zhText, enText) {
    return {
        zh: countLeavesInObjectText(zhText),
        en: countLeavesInObjectText(enText),
    };
}

/**
 * task-1498：生成器自检（正反两向，不落盘）。
 *
 * 正向：三个 renderer 都只写 `LOCALES` 里的根键；
 * 反向：喂旧根键（`zh-CN` / `en-US`）的源 ⇒ 必须抛错，不许再生成旧值。
 */
export function selftest() {
    const bad = [];
    const expect = (name, ok, detail) => {
        if (!ok) bad.push(name + (detail ? "：" + detail : ""));
    };
    const legacyKey = /"(?:zh-CN|en-US)"\s*:/;

    const domainFile = renderDomainFile(' a: "x",', ' a: "x",');
    expect("renderDomainFile 不写旧根键", !legacyKey.test(domainFile), domainFile);
    expect("renderDomainFile 写 zh-Hans", domainFile.includes(`"${ZH}": {`), domainFile);
    expect("renderDomainFile 写 en", domainFile.includes(`"${EN}": {`), domainFile);

    const indexFile = renderIndex('export const i18n = createI18n({ locale: "zh-Hans" });\n', [
        "errors",
    ]);
    expect("renderIndex 不写旧根键", !legacyKey.test(indexFile), indexFile);
    expect(
        "renderIndex 合并读新键",
        indexFile.includes(`errorsMessages["${ZH}"]`) &&
            indexFile.includes(`errorsMessages["${EN}"]`),
        indexFile,
    );

    const shard = renderShardFile(
        { domain: "settings", root: "settings" },
        { file: "settings-overview", family: "overview", keys: ["a"] },
        { [ZH]: new Map([["a", ' a: "x",']]), [EN]: new Map([["a", ' a: "x",']]) },
    );
    expect("renderShardFile 不写旧根键", !legacyKey.test(shard), shard);
    expect("renderShardFile 写 zh-Hans", shard.includes(`"${ZH}": {`), shard);
    expect("renderShardFile 写 en", shard.includes(`"${EN}": {`), shard);

    let rejected = false;
    try {
        extractDomains('const messages = { "zh-CN": { a: "x" }, "en-US": { a: "x" } };');
    } catch {
        rejected = true;
    }
    expect("旧根键源必须被拒绝（不留双向兼容）", rejected);

    /* task-1972：子树拆分的正反夹具（临时目录，不碰产品树）。 */
    const splitTmp = fs.mkdtempSync(path.join(os.tmpdir(), "xh-shard-split-"));
    try {
        const dir = path.join(splitTmp, "messages");
        fs.mkdirSync(dir);
        const manifestPath = path.join(dir, "settings.shards.json");
        const manifest = {
            $comment: "fixture",
            domain: "settings",
            root: "settings",
            expectedLeaves: 2,
            groups: [
                { file: "settings-a", family: "a", keys: ["a"] },
                { file: "settings-b", family: "b", keys: ["b"] },
            ],
        };
        const sourceText =
            'export const i18nRoot = "settings";\n' +
            "export const shardMessages = {\n" +
            `    "${ZH}": {\n        a: { x: "甲" },\n        b: { y: "乙" },\n    },\n` +
            `    "${EN}": {\n        a: { x: "A" },\n        b: { y: "B" },\n    },\n` +
            "};\n";
        const targetText =
            'export const i18nRoot = "settings";\n' +
            "export const shardMessages = {\n" +
            `    "${ZH}": {\n    },\n` +
            `    "${EN}": {\n    },\n` +
            "};\n";
        fs.writeFileSync(manifestPath, JSON.stringify(manifest, null, 4) + "\n", "utf8");
        fs.writeFileSync(path.join(dir, "settings-a.ts"), sourceText, "utf8");
        fs.writeFileSync(path.join(dir, "settings-b.ts"), targetText, "utf8");
        const planned = planSplit(manifest, "settings-b:settings-a:b", dir);
        expect("拆出后源分片不再声明 b", !planned.sourceAfter.includes("b:"), planned.sourceAfter);
        expect(
            "拆出后目标分片同根保留 b",
            planned.targetAfter.includes("b:") && planned.targetAfter.includes("i18nRoot"),
            planned.targetAfter,
        );
        expect(
            "拆出后目标分片可解析",
            ts.createSourceFile("x.ts", planned.targetAfter, ts.ScriptTarget.Latest, true)
                .parseDiagnostics.length === 0,
            planned.targetAfter,
        );
    } finally {
        fs.rmSync(splitTmp, { recursive: true, force: true });
    }

    /* task-1500：清单回填正反两向（临时目录，不碰产品树）。 */
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "xh-shard-manifest-"));
    try {
        const dir = path.join(tmp, "messages");
        fs.mkdirSync(dir);
        const manifestPath = path.join(dir, "settings.shards.json");
        const manifest = {
            $comment: "fixture",
            domain: "settings",
            root: "settings",
            expectedLeaves: 2,
            groups: [
                { file: "settings-a", family: "a", keys: ["a"] },
                { file: "settings-b", family: "b", keys: ["c"] },
            ],
        };
        const shardText = (keys) =>
            "export const shardMessages = {\n" +
            `    "${ZH}": {${keys.map((key) => ` ${key}: "x",`).join("")}\n    },\n` +
            `    "${EN}": {${keys.map((key) => ` ${key}: "x",`).join("")}\n    },\n};\n`;
        fs.writeFileSync(manifestPath, JSON.stringify(manifest, null, 4) + "\n", "utf8");
        fs.writeFileSync(path.join(dir, "settings-a.ts"), shardText(["a", "b"]), "utf8");
        fs.writeFileSync(path.join(dir, "settings-b.ts"), shardText(["c"]), "utf8");

        const synced = syncShardManifest("settings", dir);
        expect("回填只补缺失键", synced.appended.length === 1, JSON.stringify(synced.appended));
        expect(
            "回填键落在它已存在的分片组",
            synced.appended[0]?.file === "settings-a" && synced.appended[0]?.key === "b",
            JSON.stringify(synced.appended),
        );
        expect("回填重算 expectedLeaves", synced.afterLeaves === 3, String(synced.afterLeaves));
        const written = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
        expect(
            "回填后清单键序稳定（新键追加在组尾）",
            JSON.stringify(written.groups[0].keys) === JSON.stringify(["a", "b"]),
            JSON.stringify(written.groups[0].keys),
        );
        expect(
            "回填后清单 expectedLeaves",
            written.expectedLeaves === 3,
            String(written.expectedLeaves),
        );

        written.groups[0].keys = ["a", "b", "ghost"];
        fs.writeFileSync(manifestPath, JSON.stringify(written, null, 4) + "\n", "utf8");
        let lostRejected = false;
        try {
            syncShardManifest("settings", dir);
        } catch {
            lostRejected = true;
        }
        expect("清单登记但分片缺失的键必须报错（真丢键不静默抹登记）", lostRejected);
    } finally {
        fs.rmSync(tmp, { recursive: true, force: true });
    }

    return bad;
}

function parseArgs(argv) {
    const options = {
        write: false,
        evidence: null,
        source: null,
        shard: null,
        check: false,
        i18nDir: null,
        selftest: false,
        writeManifest: false,
        drop: null,
        split: null,
        normalizeShard: null,
    };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--write") options.write = true;
        else if (arg === "--write-manifest") options.writeManifest = true;
        else if (arg === "--split") options.split = argv[++i];
        else if (arg === "--normalize-shard") options.normalizeShard = argv[++i];
        else if (arg === "--drop") options.drop = argv[++i];
        else if (arg === "--check") options.check = true;
        else if (arg === "--selftest") options.selftest = true;
        else if (arg === "--shard") options.shard = argv[++i];
        else if (arg === "--i18n-dir") options.i18nDir = path.resolve(argv[++i]);
        else if (arg === "--evidence") options.evidence = path.resolve(argv[++i]);
        else if (arg === "--source") options.source = path.resolve(argv[++i]);
        else if (arg === "--help" || arg === "-h") options.help = true;
        else throw new Error(`未知参数：${arg}`);
    }
    return options;
}

async function loadAfterKeys() {
    const mod = await import(pathToFileURL(path.join(I18N_DIR, "flatten-keys.ts")).href);
    return mod.flattenI18nKeys(I18N_DIR);
}

async function main() {
    const options = parseArgs(process.argv.slice(2));
    if (options.selftest) {
        const bad = selftest();
        for (const item of bad) console.error("[split-i18n] 夹具不符：" + item);
        console.log(
            bad.length === 0
                ? `[split-i18n] selftest OK（根键 ${LOCALES.join(" / ")}）`
                : `[split-i18n] selftest FAIL ${bad.length}`,
        );
        if (bad.length > 0) process.exitCode = 1;
        return;
    }
    if (options.help) {
        console.log(
            "用法：node scripts/split-i18n-messages.mjs [--write] [--evidence <dir>]\n" +
                "      node scripts/split-i18n-messages.mjs --shard <domain> [--write|--check]\n" +
                "      node scripts/split-i18n-messages.mjs --shard <domain> --split <target:source:path> [--write]\n" +
                "      node scripts/split-i18n-messages.mjs --shard <domain> --normalize-shard <file> [--write]\n" +
                "      node scripts/split-i18n-messages.mjs --selftest",
        );
        return;
    }
    if (options.shard) {
        runShardMode(options);
        return;
    }

    const sourcePath = options.source ?? INDEX_PATH;
    const source = fs.readFileSync(sourcePath, "utf8");
    const extracted = extractDomains(source);

    if (!extracted) {
        const after = await loadAfterKeys();
        console.log(
            `[split-i18n] 已拆分：index.ts 无域字面量，扁平键 ${after.length} 条（跳过写入）`,
        );
        return;
    }

    const { domains, locales } = extracted;
    const rows = domains.map((domain) => ({
        domain,
        ...countPerDomain(locales[ZH].get(domain), locales[EN].get(domain)),
    }));
    for (const row of rows) {
        if (row.zh !== row.en) {
            throw new Error(`域 ${row.domain} 的 zh/en 叶子数不一致：${row.zh} vs ${row.en}`);
        }
    }
    const total = rows.reduce((sum, row) => sum + row.zh, 0);
    console.log(`[split-i18n] 域 ${domains.length} 个，zh 叶子 ${total} 条（每域 en 同数）`);
    for (const row of rows) {
        console.log(`  ${row.domain}: ${row.zh}`);
    }

    if (!options.write) {
        console.log("[split-i18n] 未传 --write，只打印计划。");
        return;
    }

    const before = flattenFromIndexSource(source);
    const beforeText = `${before.join("\n")}\n`;

    fs.mkdirSync(MESSAGES_DIR, { recursive: true });
    for (const domain of domains) {
        const content = renderDomainFile(locales[ZH].get(domain), locales[EN].get(domain));
        fs.writeFileSync(path.join(MESSAGES_DIR, `${domain}.ts`), content, "utf8");
    }
    fs.writeFileSync(INDEX_PATH, renderIndex(source, domains), "utf8");

    const after = await loadAfterKeys();
    const afterText = `${after.join("\n")}\n`;
    if (beforeText !== afterText) {
        throw new Error("拆分前后 flattenI18nKeys 输出不一致，停止（请检查生成器）");
    }
    console.log(
        `[split-i18n] 已写 ${domains.length} 个域文件；键清单逐字节一致（${after.length} 条）`,
    );

    if (options.evidence) {
        fs.mkdirSync(options.evidence, { recursive: true });
        fs.writeFileSync(path.join(options.evidence, "keys-before.txt"), beforeText, "utf8");
        fs.writeFileSync(path.join(options.evidence, "keys-after.txt"), afterText, "utf8");
        fs.writeFileSync(
            path.join(options.evidence, "keys-diff.txt"),
            beforeText === afterText ? "" : "DIFF\n",
            "utf8",
        );
        console.log(`[split-i18n] 证据：${options.evidence}`);
    }
}

// task-1139：只在作为 CLI 直接执行时跑 main —— 被 `import` 时不产生副作用，
// 否则导出的 `flattenFromIndexSource` 等纯函数无法在测试/反证脚本里复用。
if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
    await main();
}
