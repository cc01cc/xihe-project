import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";

import { ROLE_CATALOG_SOURCES } from "../data/roleCatalog";

/**
 * 派生来源清单的**防腐门**。
 *
 * <p>为什么要这道门：`roleCatalog.ts` 的头注释与 `ROLE_CATALOG_SOURCES` 是「下一个读者去哪核对」的
 * 唯一入口，而注释不进编译、数字不进断言 ⇒ 没有任何门会因它过期而红。实测漂移就在眼前：
 * 注释写 `builtinActionClasses() :260-308`，现盘该方法体在 :402 起；`ACTION_ATOM_NAMES` 写
 * `:148-224`，现盘是 :148-246。**行号型引用一定会漂**，符号名不会。</p>
 *
 * <p>因此本门判两件事（都不依赖具体数字）：</p>
 * <ol>
 *   <li>来源清单每条**不得含 CP 行号**（`:数字` 形态），且必须以 `<文件名>.java:` 开头 ——
 *       后者是既有消费方 `roleCatalog.coverage.spec.ts` 用 `split(":")[0]` 取文件名的前提；</li>
 *   <li>每条点名的**符号**必须能在该 CP 文件里找到（大小写敏感的标识符匹配）——
 *       符号被改名/删除时这道门红，而不是让下一个人按死行号空跑。</li>
 * </ol>
 *
 * <p>反空集：CP 源码读不到时**抛**（不是 skip），与其它派生门同口径。</p>
 */

const CP_POLICY_DIR = resolve(
    process.cwd(),
    "../control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy",
);

/**
 * 每条来源里点名的符号（去掉文件名前缀后）：`fooBar()` 形态的方法名，以及
 * `SOME_CONSTANT` 形态的全大写常量。只认「带下划线的全大写」是有意的 ——
 * 它排除了 `en-US` / `zh-CN` 这类非符号词。
 */
function symbolsIn(entry: string): string[] {
    const afterFile = entry.slice(entry.indexOf(":") + 1);
    const found = [
        ...afterFile.matchAll(/\b([a-z][A-Za-z0-9]{3,})\s*\(\)/g),
        ...afterFile.matchAll(/\b([A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+)\b/g),
    ];
    return [...new Set(found.map((m) => m[1]))];
}

const cache = new Map<string, string>();
function cpFile(name: string): string {
    let text = cache.get(name);
    if (text === undefined) {
        const full = resolve(CP_POLICY_DIR, name);
        if (!existsSync(full)) {
            throw new Error(
                "task-1057 防腐门需要 CP 源码：" +
                    full +
                    " 不存在（请按仓库拓扑跑，不要改成 skip）",
            );
        }
        text = readFileSync(full, "utf8");
        cache.set(name, text);
    }
    return text;
}

describe("task-1057 · ROLE_CATALOG_SOURCES 防腐（不写行号 + 符号必须存在）", () => {
    it("清单非空且每条都以 <文件名>.java: 开头（消费方按 split(':') 取文件名）", () => {
        expect(ROLE_CATALOG_SOURCES.length).toBeGreaterThan(0);
        for (const entry of ROLE_CATALOG_SOURCES) {
            expect(entry, "来源条目必须以文件名开头：" + entry).toMatch(/^[A-Za-z0-9_]+\.java:/);
        }
    });

    it("清单条目里不得出现 CP 行号（`:数字` / `:数字-数字`）", () => {
        const offenders = ROLE_CATALOG_SOURCES.filter((entry) =>
            /:\d{2,4}(-\d{2,4})?\b/.test(entry),
        );
        expect(offenders, "行号会随 CP 演进过期，改用符号名：" + offenders.join(" | ")).toEqual([]);
    });

    it("每条点名的符号都能在对应 CP 文件里找到（改名/删除即红）", () => {
        for (const entry of ROLE_CATALOG_SOURCES) {
            const file = entry.split(":")[0];
            const source = cpFile(file);
            for (const symbol of symbolsIn(entry)) {
                const present = new RegExp(
                    String.raw`\b` +
                        symbol.replace(/[.*+?^${}()|[\]\\]/g, String.raw`\$&`) +
                        String.raw`\b`,
                ).test(source);
                expect(present, `${file} 里找不到 ${symbol}（来源清单已过期：${entry}）`).toBe(
                    true,
                );
            }
        }
    });

    it("roleCatalog.ts 的头注释不再残留裸 CP 行号（本卡清理成果的回溯锚）", () => {
        const source = readFileSync(
            resolve(process.cwd(), "src/preview/mock/data/roleCatalog.ts"),
            "utf8",
        );
        const header = source.slice(0, source.indexOf("const CP_POLICY_RELATIVE"));
        expect(header.length, "没切到头注释 ⇒ 下面的空集不可信").toBeGreaterThan(200);
        const lineRefs = [
            ...header.matchAll(/\.java[:：]\s*\d{2,4}|[:（(]:\d{2,4}(?:-\d{2,4})?/g),
        ].map((m) => m[0]);
        expect(lineRefs, "头注释应改为符号锚点：" + lineRefs.join(" | ")).toEqual([]);
    });
});
