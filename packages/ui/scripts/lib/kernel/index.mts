/**
 * UI 侧门脚本的共享原语（退出码 + JSON I/O）。
 *
 * <p>这个模块是**故意**留在 UI 包内的：`scripts/lib/ratchet/` 只需要三个符号，
 * 而 kernel 的实现宿主在 `packages/xhkit`。把 UI 的门脚本挂在另一个包的源码树上，
 * 会让「UI 的 lint 能不能跑起来」取决于 xhkit 的目录布局 —— 2026-12 的那次搬家
 * 就是把 `../kernel/index.mts` 搬去 xhkit 却没改 import，导致 atom-display 与
 * write-invalidate 两道门直接 ERR_MODULE_NOT_FOUND。</p>
 *
 * <p>代价是这里与 xhkit 的 kernel 有一份约 40 行的重复。接受这个重复：内容是
 * 退出码常量与 JSON I/O，语义冻结、不随业务演进；跨包的相对路径比这段重复更脆。
 * 若哪天 UI 需要 kernel 的其余能力（argv / proc），先评估再加，不要顺手扩成第二套壳。</p>
 */

import fs from "node:fs";
import path from "node:path";

export const OK = 0;
export const FAIL = 1;
export const STRUCTURAL = 2;
export const REFUSED = 3;
export const USAGE = 4;

const NAMES: ReadonlyMap<number, string> = new Map<number, string>([
    [OK, "OK"],
    [FAIL, "FAIL"],
    [STRUCTURAL, "STRUCTURAL"],
    [REFUSED, "REFUSED"],
    [USAGE, "USAGE"],
]);

export function describe(code: number): string {
    return NAMES.get(code) ?? "UNKNOWN";
}

export interface ExitCodeMap {
    readonly OK: 0;
    readonly FAIL: 1;
    readonly STRUCTURAL: 2;
    readonly REFUSED: 3;
    readonly USAGE: 4;
}

export const EXIT_CODES: ExitCodeMap = Object.freeze({ OK, FAIL, STRUCTURAL, REFUSED, USAGE });

export function toLf(value: string): string {
    return String(value).replace(/\r\n?/g, "\n");
}

/** 读 JSON；BOM 先剥（Windows 编辑器常给），否则 `JSON.parse` 在 0xFEFF 处报错。 */
export function readJson(file: string): unknown {
    const text = fs.readFileSync(file, "utf8");
    return JSON.parse(text.charCodeAt(0) === 0xfeff ? text.slice(1) : text);
}

export interface WriteJsonOptions {
    indent?: number;
    trailingNewline?: boolean;
}

/** 写 JSON：恒为 LF 结尾（CRLF 会把整文件 diff 变成全改），父目录按需创建。 */
export function writeJson(file: string, value: unknown, options: WriteJsonOptions = {}): string {
    const indent = options.indent ?? 2;
    const trailingNewline = options.trailingNewline ?? true;
    const text = `${toLf(JSON.stringify(value, null, indent))}${trailingNewline ? "\n" : ""}`;
    fs.mkdirSync(path.dirname(path.resolve(file)), { recursive: true });
    fs.writeFileSync(file, text, "utf8");
    return text;
}
