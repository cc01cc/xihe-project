/**
 * i18n 分片（shard）的 spec 解析、补丁应用、planSplit 与校验。
 *
 * <p>由 `split-i18n-messages.mjs` 拆分而来。
 */
import {
    LOCALES,
    MESSAGES_DIR,
    SHARD_MAX_LINES,
    SHARD_MIN_KEYS,
    findMessagesLiteral,
    propertyName,
    renderShardFile,
    ZH,
    EN,
} from "./core.mjs";
import fs from "node:fs";
import path from "node:path";
import ts from "typescript";

export function parseSplitSpec(spec) {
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

export function readShardSubtree(source, filePath, pathParts) {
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

export function applyPatches(source, patches) {
    const ordered = [...patches].sort((a, b) => b.at - a.at);
    let text = source;
    for (const patch of ordered) {
        text = text.slice(0, patch.at) + patch.text + text.slice(patch.end ?? patch.at);
    }
    return text;
}

export function applyRemovePatches(source, patches) {
    return applyPatches(source, patches);
}

export function removePatch(source, node) {
    let from = node.removeStart;
    while (from > 0 && /\s/.test(source[from - 1])) from -= 1;
    let to = node.removeEnd;
    while (to < source.length && /\s/.test(source[to])) to += 1;
    if (source[to] === ",") to += 1;
    return { at: from, end: to, text: "" };
}

export function planSplit(manifest, spec, messagesDir = MESSAGES_DIR) {
    const { targetFile, sourceFile, pathParts } = parseSplitSpec(spec);
    if (targetFile === sourceFile) {
        throw new Error("[split-i18n] 目标分片与源分片不能相同");
    }
    const declared = new Set(manifest.groups.map((group) => group.file));
    if (!declared.has(targetFile)) {
        throw new Error(`[split-i18n] 目标分片 ${targetFile} 未登记在清单里，无法回填`);
    }
    if (!declared.has(sourceFile)) {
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
    const targetAfter = applyInsertPatches({
        source: targetText,
        zhNode: targetLocales[ZH],
        enNode: targetLocales[EN],
        zhText: subtree[ZH].text,
        enText: subtree[EN].text,
    });
    return { sourcePath, targetPath, sourceAfter, targetAfter, pathParts };
}

export function applyInsertPatches({ source, zhNode, enNode, zhText, enText }) {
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
export function planShardGroups(manifest, extracted) {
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

export function countStringLeaves(node) {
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
export function readShardFile(filePath) {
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

export function checkShardFiles(manifest, messagesDir = MESSAGES_DIR) {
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
 * 把「分片文件里已有、清单没登记」的键补回所属组，并重算 expectedLeaves。
 *
 * <p>为什么不按语义重新分组：新键的归属已经由写入时的分片文件决定，脚本再猜一次
 * 只会制造第二次漂移。这里只做两件事——补齐清单、把叶子数从文件真值重算。
 * 反向保护：清单登记了但分片文件里没有 ⇒ 报错（那可能是真丢键，不许静默抹掉登记）。</p>
 */
