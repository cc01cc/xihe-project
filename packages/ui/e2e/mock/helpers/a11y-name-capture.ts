/**
 * task-762 可访问名称抓取、漂移比对与基线落盘。
 *
 * <p>由 `a11y-name-snapshot.spec.ts` 拆分而来。
 */
import { mkdirSync, writeFileSync } from "node:fs";
import path from "node:path";
import { type Locator, type Page } from "@playwright/test";
import { expect } from "./mock-test";
import { LONG_TIMEOUT_MS } from "../../timeouts";
import {
    type Locale,
    CANDIDATE_SELECTOR,
    type NameEntry,
    type CapturedEntry,
    type Face,
} from "./a11y-name-fixtures";
import { EXPECTED_BASELINE_DELTAS } from "./a11y-name-expectations";

export function entryKey(entry: NameEntry): string {
    return `${entry.role}\u0000${entry.name}`;
}

/**
 * Applies the exact, reviewed baseline evolution before diffing. This keeps the baseline file
 * untouched while still failing on any unlisted addition, removal or rename.
 */
export function applyExpectedBaselineDeltas(
    faceId: string,
    localeKey: "zh-CN" | "en-US",
    baseline: NameEntry[],
): NameEntry[] {
    const adjusted = baseline.map((entry) => ({ ...entry }));
    for (const delta of EXPECTED_BASELINE_DELTAS[faceId]?.[localeKey] ?? []) {
        if (delta.from) {
            const index = adjusted.findIndex((entry) => entryKey(entry) === entryKey(delta.from!));
            if (index < 0) {
                throw new Error(
                    `${faceId}/${localeKey}: expected baseline entry is missing: ` +
                        `[${delta.from.role}] "${delta.from.name}"`,
                );
            }
            adjusted.splice(index, 1);
        }
        if (delta.to) adjusted.push({ ...delta.to });
    }
    return adjusted;
}

/** Playwright 的 ariaSnapshot 首行形如 `- button "Save"` / `- textbox "Name": value`。 */
export function parseFirstAriaLine(snapshot: string): NameEntry | null {
    let first = snapshot.split("\n", 1)[0] ?? "";
    // 名称含冒号时 Playwright 把整行写成 YAML 引号标量：`- 'button "New tab: choose …"'`。
    // 引号在**正则字面量**里写成 `\x27` / `\x22` 转义（语义等价）：`check-e2e-block-comments`
    // 的词法器不认 regex 里的裸引号，会被当成字符串边界而误报 UNTERMINATED；转义后没有裸引号。
    const quoted = /^- \x27(.*)\x27$/.exec(first);
    if (quoted) {
        const inner = quoted[1]
            .split(String.raw`\"`)
            .join('"')
            .split("''")
            .join("'");
        first = `- ${inner}`;
    }
    const match = /^- ([a-z]+)(?: \x22((?:[^\x22\\]|\\.)*)\x22)?/.exec(first);
    if (!match) return null;
    const raw = match[2];
    let name = raw ?? "";
    if (raw !== undefined) {
        try {
            name = JSON.parse(`"${raw}"`) as string;
        } catch {
            name = raw;
        }
    }
    return { role: match[1], name: name.replace(/\s+/g, " ").trim() };
}

export async function captureNames(page: Page): Promise<CapturedEntry[]> {
    const candidates = page.locator(CANDIDATE_SELECTOR);
    const total = await candidates.count();
    const entries: CapturedEntry[] = [];
    for (let index = 0; index < total; index += 1) {
        const element: Locator = candidates.nth(index);
        if (!(await element.isVisible())) continue;
        const snapshot = await element.ariaSnapshot();
        const parsed = parseFirstAriaLine(snapshot);
        const firstLine = JSON.stringify(snapshot.split("\n", 1)[0] ?? "");
        if (!parsed) {
            // ariaSnapshot 为空 = 元素不在 AX 树里（aria-hidden / 无 role）。用 DOM 标签兜底，
            // 让缺口在证据里可定位，而不是只剩一个 "unknown"。
            entries.push({
                role: await tagNameOf(element),
                name: "",
                detail: `${await describe(element)} :: snap=${firstLine}`,
            });
            continue;
        }
        entries.push(
            parsed.name
                ? parsed
                : { ...parsed, detail: `${await describe(element)} :: snap=${firstLine}` },
        );
    }
    return entries.sort((a, b) => a.role.localeCompare(b.role) || a.name.localeCompare(b.name));
}

export async function tagNameOf(element: Locator): Promise<string> {
    return element.evaluate((node) => node.tagName.toLowerCase());
}

export async function describe(element: Locator): Promise<string> {
    return element.evaluate((node) => {
        const el = node as HTMLElement;
        const attrs = ["aria-label", "title", "placeholder"]
            .map((name) => `${name}=${JSON.stringify(el.getAttribute(name))}`)
            .join(" ");
        const html = el.outerHTML.replace(/\s+/g, " ").slice(0, 220);
        return `${el.tagName.toLowerCase()} ${attrs} :: ${html}`;
    });
}

/**
 * 等两次连续抓取完全一致再定稿：mock 面仍有异步投影（成员/环境/审批），
 * 固定 sleep 被规则禁止，用 expect.poll 做 readiness probe。
 */
export async function captureStable(page: Page): Promise<CapturedEntry[]> {
    let previous = "";
    let stable: CapturedEntry[] = [];
    await expect
        .poll(
            async () => {
                const current = await captureNames(page);
                const serialized = JSON.stringify(current);
                if (serialized === previous) {
                    stable = current;
                    return true;
                }
                previous = serialized;
                return false;
            },
            { timeout: LONG_TIMEOUT_MS, intervals: [100, 150, 200, 250, 300] },
        )
        .toBe(true);
    return stable;
}

export async function loadLocale(page: Page, face: Face, locale: Locale): Promise<CapturedEntry[]> {
    /**
     * The canonical runtime keys are `zh-Hans` / `en`. `addInitScript` accumulates across
     * passes and its relative order is not something this spec should depend on; hand the
     * requested locale to one one-shot consumer instead. The first init script that runs
     * applies the value and clears it, so later registered scripts are no-ops.
     */
    await page.addInitScript((value) => {
        // The mock lane is served by `preview-real.html`, whose inline bootstrap hard-codes
        // `xihe-language = zh-CN`. That is fine for static previews but makes the English pass
        // impossible to observe. Keep the override local to this snapshot lane: route only this
        // one key through the requested locale; every other storage write is untouched.
        const originalSetItem = Storage.prototype.setItem;
        Storage.prototype.setItem = function setItem(key, nextValue) {
            const effective = this === localStorage && key === "xihe-language" ? value : nextValue;
            return originalSetItem.call(this, key, effective);
        };
        localStorage.setItem("xihe-language", value);
    }, locale);
    await page.goto(face.url);
    await face.ready(page);
    console.log(
        "[a11y-locale] requested=" +
            locale +
            " stored=" +
            (await page.evaluate(() => localStorage.getItem("xihe-language"))) +
            " lang=" +
            (await page.evaluate(() => document.documentElement.lang)),
    );
    if (face.afterReady) await face.afterReady(page);
    return captureStable(page);
}

export function countByKey(entries: NameEntry[]): Map<string, number> {
    const counts = new Map<string, number>();
    for (const entry of entries) {
        const key = `${entry.role}\u0000${entry.name}`;
        counts.set(key, (counts.get(key) ?? 0) + 1);
    }
    return counts;
}

export interface Drift {
    added: NameEntry[];
    removed: NameEntry[];
    renamed: string[];
}

/** 新增/删除/改名：同名同 role 的多重集差分；剩余按 role 顺序配对视为改名。 */
export function diffEntries(baseline: NameEntry[], current: NameEntry[]): Drift {
    const baseCounts = countByKey(baseline);
    const currentCounts = countByKey(current);
    const removed: NameEntry[] = [];
    const added: NameEntry[] = [];
    for (const [key, count] of baseCounts) {
        const [role, name] = key.split("\u0000");
        const delta = count - (currentCounts.get(key) ?? 0);
        for (let i = 0; i < delta; i += 1) removed.push({ role, name });
    }
    for (const [key, count] of currentCounts) {
        const [role, name] = key.split("\u0000");
        const delta = count - (baseCounts.get(key) ?? 0);
        for (let i = 0; i < delta; i += 1) added.push({ role, name });
    }
    removed.sort((a, b) => a.role.localeCompare(b.role) || a.name.localeCompare(b.name));
    added.sort((a, b) => a.role.localeCompare(b.role) || a.name.localeCompare(b.name));

    const renamed: string[] = [];
    const removedByRole = new Map<string, NameEntry[]>();
    for (const entry of removed) {
        const bucket = removedByRole.get(entry.role) ?? [];
        bucket.push(entry);
        removedByRole.set(entry.role, bucket);
    }
    const addedByRole = new Map<string, NameEntry[]>();
    for (const entry of added) {
        const bucket = addedByRole.get(entry.role) ?? [];
        bucket.push(entry);
        addedByRole.set(entry.role, bucket);
    }
    for (const [role, olds] of removedByRole) {
        const news = addedByRole.get(role) ?? [];
        const pairs = Math.min(olds.length, news.length);
        for (let i = 0; i < pairs; i += 1) {
            renamed.push(`[${role}] "${olds[i].name}" -> "${news[i].name}"`);
        }
        if (pairs > 0) {
            removedByRole.set(role, olds.slice(pairs));
            addedByRole.set(role, news.slice(pairs));
        }
    }
    const remainingRemoved = [...removedByRole.values()].flat();
    const remainingAdded = [...addedByRole.values()].flat();
    return { added: remainingAdded, removed: remainingRemoved, renamed };
}

export function formatDrift(drift: Drift): string {
    const lines: string[] = [];
    for (const item of drift.removed) lines.push(`- [${item.role}] "${item.name}"`);
    for (const item of drift.added) lines.push(`+ [${item.role}] "${item.name}"`);
    for (const item of drift.renamed) lines.push(`~ ${item}`);
    return lines.join("\n");
}

export function snapshotPath(dir: string, face: Face): string {
    return path.join(dir, `a11y-names-${face.id}.json`);
}

export function writeJson(file: string, value: unknown): void {
    mkdirSync(path.dirname(file), { recursive: true });
    writeFileSync(file, `${JSON.stringify(value, null, 2)}\n`, "utf8");
}
