/**
 * i18n 语言包拆分的常量、index 解析、domain 抽取与渲染。
 *
 * <p>由 `split-i18n-messages.mjs` 拆分而来。
 */
import { fileURLToPath } from "node:url";
import fs from "node:fs";
import path from "node:path";
import ts from "typescript";

export const UI = fileURLToPath(new URL("../../..", import.meta.url));
export const I18N_DIR = path.join(UI, "src", "i18n");
export const INDEX_PATH = path.join(I18N_DIR, "index.ts");
export const MESSAGES_DIR = path.join(I18N_DIR, "messages");

/**
 * locale 根键的单一来源。生成器与校验器都从这里取，不再各自硬写。
 * UI locale 规范值是 `zh-Hans` / `en`；`zh-CN` / `en-US` 只作为**被拒绝**的旧值出现。
 */
export const LOCALES = Object.freeze(["zh-Hans", "en"]);
export const [ZH, EN] = LOCALES;

/** 单个分片的行数上限（file-size 门 i18nMessages error 阈值 1200 以内留余量）。 */
export const SHARD_MAX_LINES = 900;
/** 分片最少键数：单键文件等于「切碎」，实测 81 桶里 46 个单键桶属回归。 */
export const SHARD_MIN_KEYS = 2;

/**
 * 拆分前的老口径（读整个 index.ts），只用于生成 before 快照。
 *
 * <p>改为**纯 AST 遍历**（与 `extractDomains` 同一套 TS 编译器 API），不再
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

export function propertyName(node, sourceFile) {
    return ts.isIdentifier(node) || ts.isStringLiteral(node) ? node.text : node.getText(sourceFile);
}

export function findMessagesLiteral(sourceFile, name = "messages") {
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

export function assertKnownLocale(locale) {
    if (!LOCALES.includes(locale)) {
        throw new Error(
            `未知 locale：${locale}（生成器只认 ${LOCALES.join(" / ")}；` +
                "旧值 zh-CN / en-US 必须先按 task-1440 规范化，不在本脚本留兼容分支）",
        );
    }
}

/** 解析出 { domains: string[], locales: { "zh-Hans": Map<domain, text>, "en": ... } }。 */
export function extractDomains(source) {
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
            // 聚合入口形态（`"zh-Hans": localeMessages("zh-Hans")` 的 mergeMessages 版）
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

export function renderDomainFile(zhText, enText) {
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

export function renderIndex(source, domains) {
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
// 单根大域 → 平铺分片（清单驱动，不在本脚本里二次编排分组）
// ---------------------------------------------------------------------------

export function shardManifestPath(domain, messagesDir = MESSAGES_DIR) {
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

export function readShardManifest(domain, messagesDir = MESSAGES_DIR) {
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
export function extractShardSource(source, filePath) {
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
export function shardKeySlices(source, filePath) {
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

export function renderShardFile(manifest, group, locales) {
    const block = (byKey) => group.keys.map((key) => byKey.get(key)).join(",");
    return [
        "/**",
        ` * ${manifest.domain} 域分片（根键 \`${manifest.root}\`），属 ${group.family}。`,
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
 * 已落盘分片的子树拆分。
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
