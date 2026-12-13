/**
 * locale 规范化判据 —— `check-i18n-key-invariant.mjs` 的 locale 段实现。
 *
 * <p>三条：① 运行层不得出现 region-based 旧 locale 字面量（`zh-CN` / `en-US`，大小写敏感，
 * 历史读取只许走 `locale.ts#normalizeLocale` 的小写别名 switch，故该文件豁免）；
 * ② `index.html` 静态 `<html lang>` 必须是 `zh-Hans`；③ 每个 messages 分片必须有 `"zh-Hans"` 根键。</p>
 *
 * <p><b>为什么单独成文件</b>：键门本体已有 400+ 行，行数上限 500 是硬门；把 locale 段抽出来既守住上限，
 * 又让「扫哪些文件」由调用方传进来 —— 键门与 locale 段共用同一份 `listSourceFiles` 结果，
 * 不会出现两套排除规则各自漂移。</p>
 */
import fs from "node:fs";
import path from "node:path";

/** region-based 旧 locale 字面量；小写别名（`zh-cn`）是 normalizeLocale 的合法输入，故不命中。 */
const OLD_LOCALE_LITERAL = /\b(?:zh-CN|en-US)\b/g;

/** 返回旧 locale 字面量的行号与原文（纯函数，自检直接用它）。 */
export function findOldLocaleLiterals(text) {
    const hits = [];
    for (const match of text.matchAll(OLD_LOCALE_LITERAL)) {
        const line = text.slice(0, match.index).split("\n").length;
        hits.push({ line, token: match[0] });
    }
    return hits;
}

/**
 * @param {{ uiRoot: string, files: readonly string[], allowedFile: string }} input
 *   `files` 由调用方给出（键门用 listSourceFiles 收集，保证与键面同一批文件）；`allowedFile` 是唯一豁免文件。
 * @returns {{ problems: string[], scanned: number, messageFiles: number }}
 */
export function checkLocaleNormalization({ uiRoot, files, allowedFile }) {
    const problems = [];
    const allowed = path.resolve(allowedFile);
    let scanned = 0;
    for (const file of files) {
        if (path.resolve(file) === allowed) continue;
        let text;
        try {
            text = fs.readFileSync(file, "utf8");
        } catch {
            continue;
        }
        scanned += 1;
        for (const hit of findOldLocaleLiterals(text)) {
            problems.push(
                `${path.relative(uiRoot, file)}:${hit.line} 旧 locale 字面量 "${hit.token}"`,
            );
        }
    }
    // 真空保护：文件一个都没读到，就不是「没有旧字面量」。
    if (scanned === 0) problems.push("locale 扫面为空（一个文件都没读到，不能当作通过）");

    const html = fs.readFileSync(path.join(uiRoot, "index.html"), "utf8");
    if (!/<html[^>]*\blang="zh-Hans"/.test(html)) {
        problems.push('E_HTML_LANG: index.html 的 <html lang> 不是 "zh-Hans"');
    }

    const messagesDir = path.join(uiRoot, "src/i18n/messages");
    let messageFiles = 0;
    for (const name of fs.readdirSync(messagesDir)) {
        if (!name.endsWith(".ts")) continue;
        messageFiles += 1;
        const text = fs.readFileSync(path.join(messagesDir, name), "utf8");
        if (!text.includes('"zh-Hans":')) {
            problems.push(`E_MESSAGE_ROOT_KEY: src/i18n/messages/${name} 缺 "zh-Hans" 根键`);
        }
    }
    if (messageFiles === 0) problems.push("messages 目录里没有 .ts 文件（真空面不能当作通过）");

    return { problems, scanned, messageFiles };
}
