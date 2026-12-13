/**
 * 分片 manifest 同步、--drop 收账与 shard 模式编排。
 *
 * <p>由 `split-i18n-messages.mjs` 拆分而来。
 */
import {
    LOCALES,
    MESSAGES_DIR,
    extractShardSource,
    findMessagesLiteral,
    listShardDomains,
    propertyName,
    readShardManifest,
    renderShardFile,
    shardKeySlices,
    shardManifestPath,
    ZH,
    EN,
} from "./core.mjs";
import {
    checkShardFiles,
    countStringLeaves,
    planShardGroups,
    planSplit,
    readShardFile,
} from "./shard.mjs";
import fs from "node:fs";
import path from "node:path";
import ts from "typescript";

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
 * 死页删除后的逐键收口。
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

export function runShardMode(options) {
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
 * <p>改为 AST 计数（原来 `new Function` 求值）—— 求值只为了数叶子，
 * 却把「这个脚本能不能跑」绑在动态执行上。计数口径与旧 `countLeaves` 相同：
 * 只有字符串值算叶子，对象逐层展开，键名不计。</p>
 */
export function countLeavesInObjectText(text) {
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

export function countPerDomain(zhText, enText) {
    return {
        zh: countLeavesInObjectText(zhText),
        en: countLeavesInObjectText(enText),
    };
}

/**
 * 生成器自检（正反两向，不落盘）。
 *
 * 正向：三个 renderer 都只写 `LOCALES` 里的根键；
 * 反向：喂旧根键（`zh-CN` / `en-US`）的源 ⇒ 必须抛错，不许再生成旧值。
 */
