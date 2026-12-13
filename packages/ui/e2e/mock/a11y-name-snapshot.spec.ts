// timeout-exempt: 8 个核心面 × zh/en 两轮，逐元素取 ariaSnapshot（LONG_TIMEOUT_MS 25 s 预算）。
/**
 * 可访问名称快照门：只收 role + accessible name 这一层。
 *
 * 只收「role + accessible name」这一层，不收像素/截图：
 *   - 枚举页面内可见的 `button` / `a` / `input` / `[role=combobox]`；
 *   - 用 Playwright 的 `locator.ariaSnapshot()`（浏览器原生 AX 计算）取首行的 role/name；
 *   - 对结果按 role、name 排序后落 JSON，zh-CN / en-US 各一份。
 *
 * 覆盖合同列出的 8 个核心面（与视口矩阵门同口径）：
 *   ① 会话列表 ② 聊天/composer ③ TO 指派 ④ 成员面板
 *   ⑤ 设置（Provider/模型） ⑥ 审批浮层 ⑦ 运行状态/错误态 ⑧ 首装/登录
 *
 * 快照落点：
 *   baseline: packages/xhkit/src/gates/vendored/evidence/2026-11-22-w2-a11y-name-snapshot/baseline/
 *   current : A03-xihe/packages/ui/test-results/a11y-name-snapshot/（运行产物，不入库）
 *
 * 首轮基线：`XIHE_A11Y_SNAPSHOT_UPDATE=1` 跑本 spec。
 * 日常/CI：不设该变量 ⇒ 与基线比对，新增/删除/改名逐条失败。
 * 红线：空名与 en 轮次 CJK **永不因更新基线而变绿**（每次都单独断言）。
 */
import { existsSync, readFileSync } from "node:fs";
import { type Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import {
    collectPageFailures,
    expectNoPageFailures,
    type PageFailures,
} from "./helpers/page-failures";
import type { Locale, CapturedEntry, FaceSnapshot } from "./helpers/a11y-name-fixtures";
import {
    LOCALES,
    SNAPSHOT_LOCALE_KEY,
    UPDATE_BASELINE,
    BASELINE_DIR,
    CURRENT_DIR,
    CJK,
    FACES,
} from "./helpers/a11y-name-fixtures";
import {
    applyExpectedBaselineDeltas,
    loadLocale,
    diffEntries,
    formatDrift,
    snapshotPath,
    writeJson,
} from "./helpers/a11y-name-capture";

for (const face of FACES) {
    test(`task-762 ${face.label} 可访问名称快照`, async ({ page, mockAllow }) => {
        const extraPages: Page[] = [];
        const extraFailures: PageFailures[] = [];
        const captured = {} as Record<Locale, CapturedEntry[]>;
        try {
            for (const locale of LOCALES) {
                // Each locale gets a fresh document. Reusing one page makes the second locale
                // depend on init-script ordering and on refs hydrated by the first document.
                const target = locale === LOCALES[0] ? page : await page.context().newPage();
                if (target !== page) {
                    extraPages.push(target);
                    extraFailures.push(collectPageFailures(target));
                }
                if (face.prepare) await face.prepare(target);
                captured[locale] = await loadLocale(target, face, locale);
            }
        } finally {
            const allow = (Array.isArray(mockAllow) ? mockAllow : []).map(
                (pattern) => new RegExp(pattern),
            );
            for (const failures of extraFailures) expectNoPageFailures(failures, allow);
            for (const target of extraPages) await target.close();
        }

        const snapshot: FaceSnapshot = {
            task: "task-762",
            face: { id: face.id, label: face.label },
            locales: {
                "zh-CN": captured["zh-Hans"].map(({ role, name }) => ({ role, name })),
                "en-US": captured["en"].map(({ role, name }) => ({ role, name })),
            },
        };
        writeJson(snapshotPath(CURRENT_DIR, face), snapshot);
        if (UPDATE_BASELINE) writeJson(snapshotPath(BASELINE_DIR, face), snapshot);

        const emptyNames: string[] = [];
        for (const locale of LOCALES) {
            captured[locale].forEach((entry, index) => {
                if (!entry.name) {
                    emptyNames.push(
                        `${locale}[${index}] ${entry.role}${entry.detail ? ` :: ${entry.detail}` : ""}`,
                    );
                }
            });
        }
        const cjkNames = captured["en"]
            .filter((entry) => CJK.test(entry.name))
            .map((entry) => `[${entry.role}] "${entry.name}"`);
        // 两类缺口一次报全（先报空名会遮住 CJK，上一版实测把 23 条 CJK 藏掉了）。
        const gaps = [
            ...emptyNames.map((entry) => `empty-name ${entry}`),
            ...cjkNames.map((entry) => `en-US-cjk ${entry}`),
        ];
        expect(
            gaps,
            `${face.label}：可访问名称缺口（空名 / en-US CJK；红线，基线更新也不能掩盖）`,
        ).toEqual([]);

        const baselineFile = snapshotPath(BASELINE_DIR, face);
        if (UPDATE_BASELINE) return;
        expect(
            existsSync(baselineFile),
            `缺少基线 ${baselineFile}；先跑 XIHE_A11Y_SNAPSHOT_UPDATE=1 生成并提交`,
        ).toBeTruthy();

        const baseline = JSON.parse(readFileSync(baselineFile, "utf8")) as FaceSnapshot;
        const driftLines: string[] = [];
        for (const locale of LOCALES) {
            const expectedBaseline = applyExpectedBaselineDeltas(
                face.id,
                SNAPSHOT_LOCALE_KEY[locale],
                baseline.locales[SNAPSHOT_LOCALE_KEY[locale]] ?? [],
            );
            const drift = diffEntries(expectedBaseline, captured[locale]);
            const text = formatDrift(drift);
            if (text) driftLines.push(`${locale}:\n${text}`);
        }
        expect(
            driftLines.join("\n\n"),
            `${face.label}：可访问名称快照漂移（- 删除 / + 新增 / ~ 改名）`,
        ).toBe("");
    });
}
