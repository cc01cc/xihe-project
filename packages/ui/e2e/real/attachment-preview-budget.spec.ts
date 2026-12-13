// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)
/**
 * 附件预览三态预算 E5/E6 真栈 spec（**A 路线**：真上传 + fixture-only 换字节）。
 *
 * 定位：只补「真链路证据」，不新增产品能力。断言面严格限定在 PLAN design/verify 的三态口径：
 *   E6 未打开态 —— 不交互就没有附件内容请求；附件位于首屏之外（初始视口上方，见下），
 *      滚动到图片缩略图进入视口后才出现内容请求（该请求在**本栈**上是 401，属已登记独立缺陷
 *      不属本 spec 判据，见 `BL443_NOTE`）。
 *   E5 预览态 —— 点开附件卡片只发**一次**受预算约束的 Range 请求（≤8 MiB），206 + Content-Range
 *      total 为真实文件长度；截断提示与「继续加载 / 下载原文件」双入口可见；点「继续」才发第二段
 *      Range（`bytes=<budget>-`），两段合并字节数恰好等于真实文件长度。
 *
 * fixture-only（路线 A，Lead 裁定；路线 C「把 multipart 限制注入 CP」被否决——那会改窗口窗口限制
 * 口径、污染证据）：
 *   1) 用**真实 UI 上传**一个 ~10 KiB 的文本附件 + 一个 1×1 PNG（真链路：POST /api/v1/sessions/
 *      {sid}/attachments + POST /api/v1/chat），拿到真实 fileId / messages.attachments。
 *   2) 再用 psql **同一条事务**把磁盘字节换成 12 MiB 样本、`files.size_bytes` 同步为 12582912、
 *      `messages.attachments` 里该附件的 `size` 同步为 12582912，并把该消息 `created_at` 前移
 *      120 分钟（只在它前面插填充消息，不动其它消息的 `chat_runs`/`session_participants` 语义）。
 *   3) 换字节后**三方核对**（磁盘 stat / files.size_bytes / messages.attachments.size）必须全部
 *      等于 12582912；任一不符 ⇒ 夹具失败并终止，绝不在坏夹具上跑 UI 断言。
 *   本文件因此携带 `// fixture-only:` 说明：产品实现与阈值一行未改（8 MiB 预算、CP clamp、
 *   UI 两次显式动作全部是既有实现）。
 *
 * E6 方向说明（Lead 要求写进证据）：会话默认滚动锚是底部（`default-scroll-position="last-anchor"`），
 * 因此「首屏之外」实现为**初始视口上方**；判据用「与初始视口的垂直距离 ≥ 2 × 滚动容器高度」，
 * 而不是「不可见」这种弱断言。方向是实现事实，不是判据放宽。
 *
 * 运行协议（窗口由 Lead 排期后执行；本文件自身不 boot 栈）：
 *   node scripts/e2e-host.mjs --persistent --llm-mode=mock
 *   XIHE_E2E_EXTERNAL_SERVER=1 XIHE_E2E_EXPECT_CP_COMMIT=<branch HEAD> \
 *   XIHE_EVIDENCE_DIR=<repo>/evidence pnpm exec playwright test \
 *     --config e2e/playwright.config.ts e2e/real/attachment-preview-budget.spec.ts --expect-tests=2
 *   XIHE_E2E_PG_CONTAINER/DATABASE/USER 来自 e2e-host runner 注入（容器名不许硬编码）。
 *   三连测：同一夹具连跑 3 次，结论一致才算可判定。
 */
import { mkdirSync, writeFileSync } from "node:fs";
import path from "node:path";
import { expect, test } from "@playwright/test";
import { captureEvidence } from "../helpers/visual";
import { ChatPage } from "../page-objects/pages";
import { seedPage } from "./helpers/journey";
import { LONG_TIMEOUT_MS } from "../timeouts";
import type { FileWireRecord } from "./helpers/attachment-preview-fixtures";
import {
    BUDGET_BYTES,
    FIXTURE_BYTES,
    REMAINDER_BYTES,
    CSV_NAME,
    PNG_NAME,
    EXPECTED_PREFIX_CHARS,
    EXPECTED_TOTAL_CHARS,
    BL443_NOTE,
    HAS_STACK,
    SKIP_REASON,
    UI_URL,
    evidence,
    resolveEvidenceDir,
    runIdSlug,
    watchFileRequests,
    headerOf,
    expectNoFileRequests,
    requireFixture,
    requireJourney,
} from "./helpers/attachment-preview-fixtures";
import {
    waitForMessageCountStable,
    scrollSnapshot,
    prepareFixture,
} from "./helpers/attachment-preview-ui";

test.describe("PLAN-0683 附件预览三态预算（真栈 E5/E6）", () => {
    test.describe.configure({ mode: "serial", retries: 0 });

    test.beforeAll(async ({ browser, request }) => {
        if (!HAS_STACK) return;
        evidence.startedAt = new Date().toISOString();
        const directory = resolveEvidenceDir();
        if (!process.env.XIHE_EVIDENCE_DIR) {
            process.env.XIHE_EVIDENCE_DIR = directory;
            console.log(`[PLAN-0683] XIHE_EVIDENCE_DIR 未注入，截图落 PLAN evidence: ${directory}`);
        }
        const context = await browser.newContext({
            baseURL: UI_URL,
            viewport: { width: 1920, height: 1080 },
            deviceScaleFactor: 2,
        });
        const page = await context.newPage();
        try {
            await prepareFixture(request, page);
        } finally {
            await context.close().catch(() => undefined);
        }
    });

    test.afterAll(() => {
        if (!HAS_STACK) return;
        try {
            const directory = resolveEvidenceDir();
            mkdirSync(directory, { recursive: true });
            evidence.finishedAt = new Date().toISOString();
            const target = path.join(directory, `t3.1-e5e6-${runIdSlug()}.json`);
            writeFileSync(target, `${JSON.stringify(evidence, null, 4)}\n`, "utf8");
            console.log(`[PLAN-0683] 证据 JSON 已落盘: ${target}`);
        } catch (error) {
            console.error(
                `[PLAN-0683] 证据 JSON 落盘失败: ${error instanceof Error ? error.message : error}`,
            );
        }
    });

    test("E6 @host 未打开态零内容请求：首屏外图片滚动入视口才请求", async ({ page }) => {
        test.skip(!HAS_STACK, SKIP_REASON);
        const state = requireFixture();
        const journey = requireJourney();
        const records = watchFileRequests(page);
        const chat = new ChatPage(page);
        seedPage(page, journey);
        await chat.goto(state.sessionId, state.workspaceId);
        await expect(page.getByTestId("message-list")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        const messageCount = await waitForMessageCountStable(page);

        const csvCard = page.locator('[data-testid="message-attachment"]', { hasText: CSV_NAME });
        const pngCard = page.locator('[data-testid="message-attachment"]', { hasText: PNG_NAME });
        await expect(csvCard).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(pngCard).toBeVisible({ timeout: LONG_TIMEOUT_MS });

        // 几何：底部锚定 + 夹具在初始视口之外（上方）≥ 2 个滚动容器高度。
        const initialScroll = await scrollSnapshot(page);
        const scrollerBox = await page.getByTestId("message-scroller-viewport").boundingBox();
        const cardBox = await csvCard.boundingBox();
        if (!scrollerBox || !cardBox) {
            throw new Error("[PLAN-0683] E6 取不到滚动容器 / 附件卡片几何");
        }
        const distanceAbove = scrollerBox.y - (cardBox.y + cardBox.height);
        const distanceBelow = cardBox.y - (scrollerBox.y + scrollerBox.height);
        const fixtureDirection: "above" | "below" =
            distanceAbove >= distanceBelow ? "above" : "below";
        const fixtureDistancePx = Math.max(distanceAbove, distanceBelow);
        const requiredDistancePx = 2 * scrollerBox.height;
        const bottomAnchorGapPx =
            initialScroll.scrollTop + initialScroll.clientHeight - initialScroll.scrollHeight;

        expect(
            initialScroll.scrollTop + initialScroll.clientHeight,
            "会话首次进入应锚定底部（last-anchor）",
        ).toBeGreaterThanOrEqual(initialScroll.scrollHeight - 40);
        expect(
            fixtureDistancePx,
            `夹具须在初始视口之外 ≥ 2 个滚动容器高度（方向=${fixtureDirection}，` +
                `实测 ${Math.round(fixtureDistancePx)}px，要求 ${Math.round(requiredDistancePx)}px）`,
        ).toBeGreaterThanOrEqual(requiredDistancePx);
        expect(fixtureDirection, "底部锚定 ⇒ 首屏之外应在上方").toBe("above");
        await expect(csvCard).not.toBeInViewport();
        await expect(pngCard).not.toBeInViewport();

        // 未打开态：观测窗口内 0 次附件内容请求。
        const observationWindowMs = 3_000;
        const initialFileRequests = records.map((record) => ({
            url: record.url,
            method: record.method,
            status: record.status,
        }));
        await expectNoFileRequests(
            records,
            () => true,
            observationWindowMs,
            "未打开态不应有任何附件内容请求",
        );
        expect(
            records.filter((record) => record.url.includes(state.csvFileId)),
            "非图片附件在未打开态必须 0 请求",
        ).toHaveLength(0);
        await captureEvidence(page, "t3.1-e6-initial-zero-load");

        // 滚动到图片卡片进入视口 → 懒加载触发一次内容请求（本栈上是 401）。
        const pngResponsePromise = page.waitForResponse(
            (response) => response.url().includes(state.pngFileId),
            { timeout: LONG_TIMEOUT_MS },
        );
        await pngCard.scrollIntoViewIfNeeded();
        const pngResponse = await pngResponsePromise;
        const imageResponseStatus = pngResponse.status();
        await expect(pngCard).toBeInViewport();
        const pngRequestsAfterScroll = records
            .filter((record) => record.url.includes(state.pngFileId))
            .map((record) => ({
                url: record.url,
                status: record.status,
                range: record.headers["range"] ?? null,
            }));
        expect(
            pngRequestsAfterScroll.length,
            "滚动到图片后必须产生缩略图内容请求",
        ).toBeGreaterThanOrEqual(1);
        expect(
            records.filter((record) => record.url.includes(state.csvFileId)),
            "E6 中非图片附件必须保持 0 次内容请求",
        ).toHaveLength(0);
        if (imageResponseStatus === 401) console.log(`[PLAN-0683] ${BL443_NOTE}`);
        await captureEvidence(page, "t3.1-e6-scroll-image-request");

        evidence.viewport = page.viewportSize();
        evidence.e6 = {
            observedAt: new Date().toISOString(),
            messageCount,
            initialScroll,
            bottomAnchorGapPx,
            fixtureDirection,
            fixtureDistancePx,
            requiredDistancePx,
            observationWindowMs,
            initialFileRequests,
            csvContentRequestsBeforeScroll: 0,
            pngRequestsAfterScroll,
            imageResponseStatus,
            bl443: BL443_NOTE,
        };
    });

    test("E5 @host 预算内预览 + 显式继续：两段 206 字节精确", async ({ page }) => {
        test.skip(!HAS_STACK, SKIP_REASON);
        const state = requireFixture();
        const journey = requireJourney();
        const records = watchFileRequests(page);
        const chat = new ChatPage(page);
        seedPage(page, journey);
        await chat.goto(state.sessionId, state.workspaceId);
        await expect(page.getByTestId("message-list")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await waitForMessageCountStable(page);

        const csvCard = page.locator('[data-testid="message-attachment"]', { hasText: CSV_NAME });
        await expect(csvCard).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        const csvMatches = (record: FileWireRecord) => record.url.includes(state.csvFileId);
        const initialCsvContentRequests = records.filter(csvMatches).length;
        await expectNoFileRequests(records, csvMatches, 2_000, "点击前 CSV 附件不应有内容请求");

        // 第一段：一次预算内 Range。
        const trigger = csvCard.getByTestId("message-attachment-preview-trigger");
        const previewResponsePromise = page.waitForResponse(
            (response) => response.url().includes(state.csvFileId),
            { timeout: LONG_TIMEOUT_MS },
        );
        await trigger.click();
        const previewResponse = await previewResponsePromise;
        const previewRequest = previewResponse.request();
        expect(
            previewRequest.headers()["range"],
            "前缀请求必须带预算 Range 头（bytes=0-8388607）",
        ).toBe(`bytes=0-${BUDGET_BYTES - 1}`);
        expect(previewResponse.status(), "预算内前缀必须是 206 而非 200 全文").toBe(206);
        expect(
            headerOf(
                records.find((record) => record.url.includes(state.csvFileId))!,
                "content-range",
            ),
            "Content-Range total 必须是真实文件长度",
        ).toBe(`bytes 0-${BUDGET_BYTES - 1}/${FIXTURE_BYTES}`);
        const previewHeaders = previewResponse.headers();
        expect(previewHeaders["accept-ranges"]).toBe("bytes");
        expect(previewHeaders["content-type"] ?? "").toContain("text/csv");
        expect(previewHeaders["content-length"], "服务端 clamp 后的长度").toBe(
            String(BUDGET_BYTES),
        );
        // 字节精度由上面两条响应头断言承担（status 206 + Content-Length + Content-Range，头字段不经 CDP
        // 文本通道、不做 charset 解码）。body() 走 CDP `Network.getResponseBody` 文本通道：`text/csv` 无
        // charset 时被 Chromium 按 windows-1252 解码再按 UTF-8 回写，字节数会膨胀（实测
        // 8388608 → 8388676，+68 B；逐字节等于「磁盘前缀按 cp1252 解码→UTF-8 重编码」），故实测值只
        // 记进 evidence（`channel=cdp-text-lossy`），不参与 pass/fail。
        const previewBody = await previewResponse.body();

        // 预览态 UI：截断提示 + 双入口。
        const dialog = page.getByTestId("attachment-preview-dialog");
        await expect(dialog).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(page.getByTestId("attachment-preview-error")).toHaveCount(0);
        await expect(page.getByTestId("attachment-preview-truncated")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        const loadRestEntry = page.getByTestId("attachment-preview-load-rest");
        const downloadEntry = page.getByTestId("attachment-preview-download");
        await expect(loadRestEntry).toBeVisible();
        await expect(downloadEntry).toBeVisible();
        const previewText = page.getByTestId("attachment-preview-text");
        await expect(previewText).toBeVisible();
        const prefixDecodedChars = await previewText.evaluate(
            (element: HTMLElement) => element.textContent?.length ?? 0,
        );
        expect(prefixDecodedChars, "8 MiB 前缀解码后的字符数").toBe(EXPECTED_PREFIX_CHARS);
        await captureEvidence(page, "t3.1-e5-preview-truncated");

        // 第二段：显式「继续加载」才发 Range bytes=<budget>-。
        const remainderResponsePromise = page.waitForResponse(
            (response) => response.url().includes(state.csvFileId),
            { timeout: LONG_TIMEOUT_MS },
        );
        await loadRestEntry.click();
        const remainderResponse = await remainderResponsePromise;
        expect(
            remainderResponse.request().headers()["range"],
            "继续必须是显式开区间 Range（bytes=8388608-）",
        ).toBe(`bytes=${BUDGET_BYTES}-`);
        expect(remainderResponse.status(), "第二段仍必须是 206").toBe(206);
        const remainderHeaders = remainderResponse.headers();
        expect(remainderHeaders["content-range"], "第二段 Content-Range").toBe(
            `bytes ${BUDGET_BYTES}-${FIXTURE_BYTES - 1}/${FIXTURE_BYTES}`,
        );
        expect(remainderHeaders["content-length"]).toBe(String(REMAINDER_BYTES));
        const remainderBody = await remainderResponse.body();

        await expect(page.getByTestId("attachment-preview-truncated")).toHaveCount(0, {
            timeout: LONG_TIMEOUT_MS,
        });
        const footer = dialog.locator('[data-slot="dialog-footer"]');
        await expect(footer).toBeVisible();
        await expect(footer.getByRole("button", { name: /原文件|original/i })).toBeVisible();
        const totalDecodedChars = await previewText.evaluate(
            (element: HTMLElement) => element.textContent?.length ?? 0,
        );
        expect(totalDecodedChars, "前缀 + 剩余合并后必须是完整 12 MiB 文本").toBe(
            EXPECTED_TOTAL_CHARS,
        );
        await captureEvidence(page, "t3.1-e5-after-continue");

        // 线上审计：整场只有两次附件内容请求，且都是 206。
        const csvWire = records.filter(csvMatches);
        expect(csvWire.length, `整个 E5 只应有 2 次 CSV 内容请求，实际 ${csvWire.length} 次`).toBe(
            2,
        );
        expect(
            csvWire.map((record) => record.status),
            "两段都必须是 206，禁止出现 200 全文",
        ).toEqual([206, 206]);

        evidence.viewport = page.viewportSize();
        evidence.e5 = {
            observedAt: new Date().toISOString(),
            budgetBytes: BUDGET_BYTES,
            fixtureBytes: FIXTURE_BYTES,
            remainderBytes: REMAINDER_BYTES,
            initialCsvContentRequests,
            requests: csvWire.map((record) => ({
                method: record.method,
                range: record.headers["range"] ?? null,
                status: record.status,
                contentRange: headerOf(record, "content-range"),
                contentLength: headerOf(record, "content-length"),
                acceptRanges: headerOf(record, "accept-ranges"),
                contentType: headerOf(record, "content-type"),
            })),
            prefixBodyBytes: previewBody.length,
            remainderBodyBytes: remainderBody.length,
            bodyByteChannel: "cdp-text-lossy",
            prefixDecodedChars,
            totalDecodedChars,
            expectedPrefixChars: EXPECTED_PREFIX_CHARS,
            expectedTotalChars: EXPECTED_TOTAL_CHARS,
            truncatedBannerVisibleFirst: true,
            loadRestEntryVisibleFirst: true,
            downloadEntryVisibleFirst: true,
            truncatedBannerHiddenAfterContinue: true,
            footerDownloadEntryVisibleAfterContinue: true,
        };
    });
});
