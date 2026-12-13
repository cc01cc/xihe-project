#!/usr/bin/env node
/**
 * 从 i18n 分片派生 `I18nKey` 联合类型（键集合唯一真值来自 `flattenI18nKeys()`）。
 *
 * <p>为什么生成：把"规范"变成编译器可执行的判据 —— `t()` 的键参数收窄成这个联合，
 * 写错键、拼错键、运行期拼键都会在 `vue-tsc` 里当场报 TS2322（模板表达式也在检查面内）。
 * 实测代价：6,055 成员联合让一次 app typecheck 的 Check time 从 0.47 s 变 0.36 s（噪声级），
 * memory +13 MB。</p>
 *
 * <p>为什么不用 `DefineLocaleMessage` 结构增强：那条路线实测 +12.0 s 且**不拒绝未知键**
 * （vue-i18n 的 `t` 签名是 `<Key extends string>(key: Key | ResourceKeys | number)`）。
 * 扁平联合便宜且能判，两者不是一回事。</p>
 *
 * 用法：
 *   node scripts/gen-i18n-key-type.mjs            # 生成/覆盖 src/i18n/generated/I18nKey.ts
 *   node scripts/gen-i18n-key-type.mjs --check    # 只校验是否过期（lint gate 用）
 *
 * 退出码：0 通过 / 1 过期或判定失败 / 2 结构错误。
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const PKG_ROOT = path.resolve(HERE, "..");
const I18N_DIR = path.join(PKG_ROOT, "src/i18n");
const OUT_FILE = path.join(I18N_DIR, "generated/I18nKey.ts");
const EXPECTED_LOCALE_COUNT = 2;
const HEADER = [
    "/**",
    " * 由 `node scripts/gen-i18n-key-type.mjs` 生成，禁止手改。",
    " *",
    " * <p>真值来自 i18n 分片（`flattenI18nKeys()`，与运行时 `virtual:xihe-i18n-keys` 同一条求值路径）。",
    " * `t()` 的键参数收窄成这个联合后，写错键/拼键在 `vue-tsc` 当场报 TS2322；",
    " * 新增文案后重跑生成脚本，`--check` 门会抓到期未同步。</p>",
    " */",
].join("\n");

/** 由键列表构造文件正文（导出给单测用，避免第二份实现）。 */
export function buildSource(keys) {
    const members = keys.map((key) => `    | ${JSON.stringify(key)}`).join("\n");
    return `${HEADER}\nexport type I18nKey =\n${members};\n`;
}

export function normalize(text) {
    return text.replace(/\r\n/g, "\n").replace(/\s+$/g, "");
}

async function deriveKeys() {
    const { flattenI18nKeys } = await import(
        pathToFileURL(path.join(I18N_DIR, "flatten-keys.ts")).href
    );
    const flat = flattenI18nKeys(I18N_DIR);
    if (!Array.isArray(flat) || flat.length === 0) {
        return { keys: null, error: "E_NOTHING_FLATTENED" };
    }
    const counts = new Map();
    for (const key of flat) counts.set(key, (counts.get(key) ?? 0) + 1);
    const lopsided = [...counts.entries()].filter(([, count]) => count !== EXPECTED_LOCALE_COUNT);
    if (lopsided.length > 0) {
        return {
            keys: null,
            error: `E_LOCALE_PARITY: ${lopsided
                .slice(0, 3)
                .map(([k, c]) => `${k}=${c}`)
                .join(", ")}`,
        };
    }
    return { keys: [...counts.keys()].sort(), error: null };
}

async function main() {
    const check = process.argv.includes("--check");
    const { keys, error } = await deriveKeys();
    if (!keys) {
        console.error(`[gen-i18n-key-type] FAIL ${error}`);
        return 1;
    }
    const next = buildSource(keys);
    const current = fs.existsSync(OUT_FILE) ? fs.readFileSync(OUT_FILE, "utf8") : null;
    if (check) {
        if (current === null) {
            console.error(
                "[gen-i18n-key-type] FAIL E_STALE: 生成物不存在，先跑 node scripts/gen-i18n-key-type.mjs",
            );
            return 1;
        }
        if (normalize(current) !== normalize(next)) {
            console.error("[gen-i18n-key-type] FAIL E_STALE: 生成物与分片不一致，重跑生成脚本");
            return 1;
        }
        console.log(
            `[gen-i18n-key-type] PASS keys=${keys.length} (${path.relative(PKG_ROOT, OUT_FILE)})`,
        );
        return 0;
    }
    fs.mkdirSync(path.dirname(OUT_FILE), { recursive: true });
    fs.writeFileSync(OUT_FILE, next);
    console.log(
        `[gen-i18n-key-type] wrote keys=${keys.length} -> ${path.relative(PKG_ROOT, OUT_FILE)}`,
    );
    return 0;
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
    process.exitCode = await main();
}
