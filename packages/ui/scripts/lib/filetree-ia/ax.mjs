/**
 * filetree IA 的 axe 可达性巡检。
 *
 * <p>由 `check-filetree-ia.mjs` 拆分而来。
 */
import { EXIT, TREE_MIN_RATIO, UI_ROOT, assert } from "./core.mjs";
import path from "node:path";
import process from "node:process";
import { readFileSync } from "node:fs";

export async function runAx(workspaceUrl) {
    const { chromium } = await import("@playwright/test");
    const chrome =
        process.env.CHROME_BETA_PATH ??
        "C:/Program Files/Google/Chrome Beta/Application/chrome.exe";
    const passwordFile =
        process.env.XIHE_ADMIN_PASSWORD_FILE ??
        path.resolve(UI_ROOT, "../../.local/dev/admin-password");
    const password = readFileSync(passwordFile, "utf8").trim();
    const url = new URL(workspaceUrl);
    const browser = await chromium.launch({ executablePath: chrome, headless: true });
    try {
        const context = await browser.newContext({ viewport: { width: 1366, height: 768 } });
        const page = await context.newPage();
        await page.goto(`${url.origin}/login`, { waitUntil: "domcontentloaded" });
        await page.locator("#identifier").fill(process.env.XIHE_ADMIN_EMAIL ?? "admin@xihe.local");
        await page.locator("#password").fill(password);
        await page.locator('button[type="submit"]').first().click();
        await page.waitForFunction(() => localStorage.getItem("xihe-token") !== null, undefined, {
            timeout: 30000,
        });
        // 读数对象是「文件面板」，所以必须保证 files 面板真的开着（用户的持久布局可能
        // 把它关掉或停在别的页签）。写死一份布局只影响本视口，不改产品行为。
        await page.addInitScript(
            (wsId) => {
                localStorage.setItem(
                    `xihe-layout-ws:${wsId}`,
                    JSON.stringify({
                        treeCollapsed: false,
                        dockTabs: ["files", "monitor", "changes"],
                        activeDockTab: "files",
                        activeDockTabs: { main: null, right: "files" },
                        dockWidth: 360,
                        dockCollapsed: false,
                        dockFocus: false,
                    }),
                );
            },
            url.pathname.split("/").filter(Boolean)[1] ?? "",
        );
        await page.goto(workspaceUrl, { waitUntil: "domcontentloaded" });
        const panel = page.getByTestId("workspace-file-tree");
        await panel.waitFor({ state: "visible", timeout: 60000 });
        await page
            .locator('[data-testid="workspace-file-tree"] [role="treeitem"]')
            .first()
            .waitFor({ state: "visible", timeout: 60000 });
        // 等有限次动画结束再量（无限循环动画不参与）。
        await page.evaluate(async () => {
            const finite = document
                .getAnimations()
                .filter((a) => a.effect?.getTiming().iterations !== Infinity);
            await Promise.race([
                Promise.allSettled(finite.map((a) => a.finished)),
                new Promise((resolve) => setTimeout(resolve, 3000)),
            ]);
        });

        const reading = await page.evaluate(() => {
            const panelEl = document.querySelector('[data-testid="workspace-file-tree"]');
            // 树的**滚动容器**（flex-1 overflow-y-auto 那一层），不是内容高。
            const scroller = document
                .querySelector('[data-testid="workspace-file-tree"] [role="tree"]')
                ?.closest(".overflow-y-auto");
            const clip = (a, b) =>
                Math.max(0, Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top));
            const panelBox = panelEl?.getBoundingClientRect();
            const scrollerBox = scroller?.getBoundingClientRect();
            const rows = Array.from(
                document.querySelectorAll('[data-testid="workspace-file-tree"] [role="treeitem"]'),
            );
            const rowButtons = rows.map((row) => row.querySelector("button")).filter(Boolean);
            const text = panelEl ? (panelEl.textContent ?? "") : "";
            return {
                panelHeight: panelBox ? panelBox.height : null,
                treeVisibleHeight: panelBox && scrollerBox ? clip(scrollerBox, panelBox) : null,
                scrollerFound: Boolean(scrollerBox),
                readfaceNodes: document.querySelectorAll('[data-testid="workspace-git-readface"]')
                    .length,
                cardNodes: document.querySelectorAll(
                    '[data-testid="nested-repos-panel"], [data-testid="nested-repo-row"]',
                ).length,
                rowButtons: rowButtons.length,
                rowsWithAriaExpanded: rowButtons.filter((b) => b.hasAttribute("aria-expanded"))
                    .length,
                glyphRows: rowButtons.filter((b) => /[▼▶]/.test(b.textContent ?? "")).length,
                declareEntries: document.querySelectorAll(
                    '[data-testid="workspace-file-tree"] [data-testid="nested-repo-declare"]',
                ).length,
                jargonHits: [
                    "声明为根",
                    "嵌套仓",
                    "仓库状态（待提交）",
                    "当前工作区不是 Git 仓库",
                ].filter((term) => text.includes(term)),
            };
        });

        assert(reading.panelHeight && reading.panelHeight > 0, "读不到文件面板高度");
        const ratio = reading.treeVisibleHeight / reading.panelHeight;
        assert(
            ratio >= TREE_MIN_RATIO,
            `FT6 文件树可见高度 ${(reading.treeVisibleHeight ?? 0).toFixed(1)}px / 面板 ${reading.panelHeight.toFixed(1)}px = ${(ratio * 100).toFixed(1)}% < ${TREE_MIN_RATIO * 100}%`,
        );
        assert(reading.readfaceNodes === 0, `FT1 文件面板仍有 ${reading.readfaceNodes} 个状态块`);
        assert(reading.cardNodes === 0, `FT2 文件面板仍有 ${reading.cardNodes} 个声明卡片`);
        assert(reading.glyphRows === 0, `FT3 仍有 ${reading.glyphRows} 行把箭头字形念出来`);
        assert(reading.rowsWithAriaExpanded > 0, "FT3 没有任何行带 aria-expanded（展开态不可读）");
        assert(
            reading.jargonHits.length === 0,
            `FT5 出屏内部术语：${reading.jargonHits.join(", ")}`,
        );

        // FT7：被移出文件面板的读数必须在 dock「变更」页签里仍然可用（否则就是删功能）。
        await page.getByTestId("dock-tab-changes").click();
        const pendingTab = page.getByTestId("workspace-diff-tab-pending");
        await pendingTab.waitFor({ state: "visible", timeout: 20000 });
        await pendingTab.click();
        const pendingCount = page.getByTestId("workspace-diff-pending-count");
        const pendingNoRepo = page.getByTestId("workspace-diff-pending-no-repo");
        await Promise.race([
            pendingCount.waitFor({ state: "visible", timeout: 20000 }).catch(() => {}),
            pendingNoRepo.waitFor({ state: "visible", timeout: 20000 }).catch(() => {}),
        ]);
        const movedFace = await page.evaluate(() => ({
            count:
                document
                    .querySelector('[data-testid="workspace-diff-pending-count"]')
                    ?.textContent?.trim() ?? null,
            noRepo:
                document
                    .querySelector('[data-testid="workspace-diff-pending-no-repo"]')
                    ?.textContent?.trim() ?? null,
            listEntries: document.querySelectorAll('[data-testid="workspace-diff-pending-entry"]')
                .length,
            error:
                document
                    .querySelector('[data-testid="workspace-diff-pending-error"]')
                    ?.textContent?.trim() ?? null,
        }));
        assert(
            movedFace.count !== null || movedFace.noRepo !== null || movedFace.listEntries > 0,
            `FT7 「变更」页签的待提交读数不可用（count/noRepo/list 全空，error=${movedFace.error ?? ""}）`,
        );

        const roundedRatio = Number(ratio.toFixed(4));
        const payload = JSON.stringify({
            ...reading,
            ratio: roundedRatio,
            changesPanel: movedFace,
        });
        process.stdout.write(
            `[filetree-ia] AX PASS ratio=${(ratio * 100).toFixed(1)}% ${payload}\n`,
        );
        return EXIT.PASS;
    } finally {
        await browser.close();
    }
}
