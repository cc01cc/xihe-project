import type { Page } from "@playwright/test";
import { setupMockAuth } from "./helpers/auth";
// 走 mock 车道的公共失败门禁（BL-318）：console error / pageerror / 非预期 >=400 自动断言。
import { expect, test } from "./helpers/mock-test";
import { EXPECT_TIMEOUT_MS } from "../timeouts";

/**
 * task-33（用户截图报障）：组织树层级缩进的**文字起点**判据。
 *
 * <p>为什么这条断言必须放在真浏览器、不能放进 jsdom 单测：</p>
 * <ul>
 * <li>缩进实现是 `padding-left`，它在盒**内部** ⇒ `label.getBoundingClientRect().left`
 *     三行**完全相同**（实测 464 / 464 / 464）。按盒左缘写断言，**修好之前也是绿的** ——
 *     那是假绿判据，比没有判据更糟（它让人以为已经被守住了）。</li>
 * <li>只有把"文字起点"量出来（DOM `Range`）才能证明**文字真的移动了**。
 *     而 jsdom 的 `Range` **没有** `getBoundingClientRect`（`[实测]` `TypeError: … is not a function`
 *     ——不是返回 0），所以这条断言没有第二次机会，只能放真浏览器。</li>
 * </ul>
 *
 * <p>夹具来自 mock 车道自己的 org-units 数据（`preview/mock/data/orgUnits.ts`）：
 * 研发部(0) → 平台组(1) → 存储组(2)，数据部(0) → 分析组(1)。</p>
 */

const ROOT_LABEL = '[data-testid^="org-tree-label-"]';
const ORG_TREE_EXPANDED_KEY = "xihe-org-tree-expanded";
const ANALYTICS_LABEL = '[data-testid="org-tree-label-ou-analytics"]';
const STORAGE_LABEL = '[data-testid="org-tree-label-ou-storage"]';

type OrgUnitStubNodes = Record<string, unknown[]>;

const DEFAULT_ORG_UNITS: OrgUnitStubNodes = {
    "": [
        { id: "ou-rd", name: "研发部", parentId: null, depth: 0, hasChildren: true },
        { id: "ou-data", name: "数据部", parentId: null, depth: 0, hasChildren: true },
    ],
    "ou-rd": [
        { id: "ou-platform", name: "平台组", parentId: "ou-rd", depth: 1, hasChildren: true },
        { id: "ou-fe", name: "前端组", parentId: "ou-rd", depth: 1, hasChildren: false },
    ],
    "ou-platform": [
        {
            id: "ou-storage",
            name: "存储组",
            parentId: "ou-platform",
            depth: 2,
            hasChildren: false,
        },
    ],
    "ou-data": [
        {
            id: "ou-analytics",
            name: "分析组",
            parentId: "ou-data",
            depth: 1,
            hasChildren: false,
        },
    ],
};

/**
 * 按行自身的 `aria-expanded` 判态后展开，不假设首访是折叠还是已展开。
 * reka 的 TreeItem 把展开态写到行上；点击只发生在收起态，因此不会把默认展开的根点成收起。
 */
async function ensureExpanded(page: Page, parentKey: string, childKey: string): Promise<void> {
    const row = page.locator(`[data-testid="org-tree-node-${parentKey}"]`);
    await expect(row).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await expect(row).toHaveAttribute("aria-expanded", /^(true|false)$/, {
        timeout: EXPECT_TIMEOUT_MS,
    });
    if ((await row.getAttribute("aria-expanded")) !== "true") {
        await page.locator(`[data-testid="org-tree-toggle-${parentKey}"]`).click();
        await expect(row).toHaveAttribute("aria-expanded", "true", {
            timeout: EXPECT_TIMEOUT_MS,
        });
    }
    await expect(page.locator(`[data-testid="org-tree-label-${childKey}"]`)).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

/** 展开三档深度所需的节点；每一步都先判当前状态。 */
async function expandThreeLevels(page: Page) {
    await ensureExpanded(page, "ou-data", "ou-analytics");
    await ensureExpanded(page, "ou-rd", "ou-platform");
    await ensureExpanded(page, "ou-platform", "ou-storage");
}

/**
 * task-135：行读数加两样 —— 引导线的**条数**与每条相对盒左缘的 x。
 * 引导线是绝对定位在 label 内的 1px 竖线（`[data-guide-line]`），因此它的位置也只有在
 * 真浏览器里才量得出来；jsdom 里 `getBoundingClientRect` 恒为 0，量了也是假绿。
 */
type RowReading = {
    key: string;
    boxLeft: number;
    textLeft: number;
    paddingLeft: string;
    guideCount: number;
    guideOffsets: number[];
};

/** 读一行：**盒左缘**、**文字起点**与**引导线**分开量（盒左缘不是判据，见头注释）。 */
async function readRow(page: Page, key: string): Promise<RowReading> {
    return page.evaluate((rowKey) => {
        const label = document.querySelector(`[data-testid="org-tree-label-${rowKey}"]`);
        if (!(label instanceof HTMLElement)) throw new Error(`缺少行 ${rowKey}`);
        const box = label.getBoundingClientRect();
        // 只量**文字节点**的起点：task-135 起 label 内还有绝对定位的引导线 span，
        // selectNodeContents(label) 会把它们的矩形并进 union，文字起点被引导线拉回左边（实测差 12 而非 24）。
        const textNode = Array.from(label.childNodes).find(
            (node) =>
                node.nodeType === Node.TEXT_NODE && (node.textContent ?? "").trim().length > 0,
        );
        if (!textNode) throw new Error("行 " + rowKey + " 里没有文字节点");
        const range = document.createRange();
        range.selectNodeContents(textNode);
        const textRect = range.getBoundingClientRect();
        const guides = Array.from(label.querySelectorAll("[data-guide-line]")).map(
            (el) => Math.round((el.getBoundingClientRect().left - box.left) * 100) / 100,
        );
        return {
            key: rowKey,
            boxLeft: Math.round(box.left * 100) / 100,
            textLeft: Math.round(textRect.left * 100) / 100,
            paddingLeft: getComputedStyle(label).paddingLeft,
            guideCount: guides.length,
            guideOffsets: guides,
        };
    }, key);
}

/**
 * 只种登录态，**不调用 `setupMockAuth`** —— 这条是本 spec 能跑通的前提，理由值得单独记：
 *
 * <p>`setupMockAuth` 挂了一条覆盖 `/api/v1/` 前缀的通配路由兜底（`helpers/auth.ts:487`），
 * 未桩的端点一律回 **`200 {}`**。于是 `GET /api/v1/org-units` 拿到的是空对象而不是数值数组
 * ⇒ 组织树为空 ⇒ 本 spec 的 `waitForSelector('[data-testid=org-tree-toggle-ou-rd]')` 只能等到
 * 30 s 超时（`[实测]` 三条用例全部红在 `beforeEach`）。</p>
 *
 * <p><b>空对象比 404 更难查</b>：页面不报错、只是"数据看起来是空的"，断言红在"元素不存在"上，
 * 排查会被引向产品代码。正因如此，本 spec **不经过那条兜底**：只种 localStorage 让请求真的打到
 * dev mock server（`preview/mock/api-server.ts` 有 `/org-units` 真数据），数据面由它负责。</p>
 *
 * <p><b>与夹具口径无关</b>：即便将来 `task-64` 把兜底改成"404 + 明确 body"（保留 `permissive`
 * 开关），本 spec 也不会受影响 —— 它压根不注册那条 blanket。若某天确实需要 `setupMockAuth`
 * （例如要会话投影夹具），**必须在本 spec 之后再给 `/org-units` 注册自己的 route**：
 * Playwright 的 route 是 **LIFO**（后注册的优先匹配），顺序写反就会被 `200 {}` 吃掉。</p>
 */
/**
 * 组织树自桩：在 setupMockAuth 之后注册 ⇒ 按 Playwright 的 LIFO 规则先匹配，
 * 盖过它那条回答 200 {}（空对象）的 /api/v1/** 兜底（helpers/auth.ts:487，注释 :891 自己写着）。
 *
 * <p>为什么两条都要：setupMockAuth 负责 /auth/me 与十来个 config 端点 —— 否则冷启动打真 dev
 * server，一旦它的代理 502，本 spec 会红在「控制台有错误」上（实测 2026-11-15 04:41 全车道三条
 * 用例 60 s 超时，根因就是 localhost:12750 全端点 502）；而 /org-units 必须由本文件提供，
 * 因为兜底的 200 {} 会让树变成空的 —— 空对象比 404 更难查：页面不报错，只是「数据看起来是空的」。</p>
 *
 * <p>形状对齐 composables/api.ts:253 的 ApiOrgUnitNode；hasChildren 是懒加载的唯一依据，
 * 所以子级必须真的按 parentId 请求才会出现 —— 这也是「展开才算真加载」的判据。</p>
 */
async function stubOrgUnits(page: Page, nodes: OrgUnitStubNodes = DEFAULT_ORG_UNITS) {
    await page.route(/\/api\/v1\/org-units(?:\?.*)?$/, async (route) => {
        const parentId = new URL(route.request().url()).searchParams.get("parentId") ?? "";
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ nodes: nodes[parentId] ?? [] }),
        });
    });
}

async function stubInstanceBindings(page: Page) {
    await page.route(/\/api\/v1\/bindings\?scope=instance$/, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ scopeType: "instance", scopeId: null, bindings: [] }),
        }),
    );
}

async function openOrgTree(
    page: Page,
    options: { nodes?: OrgUnitStubNodes; expandedPreference?: readonly string[] } = {},
): Promise<void> {
    await setupMockAuth(page);
    await stubOrgUnits(page, options.nodes); // 顺序不能反：LIFO，后注册的优先
    await stubInstanceBindings(page);
    if (options.expandedPreference !== undefined) {
        await page.addInitScript(({ key, value }) => localStorage.setItem(key, value), {
            key: ORG_TREE_EXPANDED_KEY,
            value: JSON.stringify(options.expandedPreference),
        });
    }
    await page.goto("/members");
    await page
        .locator(ROOT_LABEL)
        .first()
        .waitFor({ state: "visible", timeout: EXPECT_TIMEOUT_MS });
}

async function openFirstVisitTree(page: Page, options: { nodes?: OrgUnitStubNodes } = {}) {
    await openOrgTree(page, options);
    await expect(page.locator(ANALYTICS_LABEL)).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
}

test.describe("task-33 组织树层级缩进（真浏览器）", () => {
    test("文字起点相邻差 = 24；盒左缘也随缩进步长 24 递进", async ({ page }) => {
        await openFirstVisitTree(page);
        await expandThreeLevels(page);

        const depth0 = await readRow(page, "ou-rd");
        const depth1 = await readRow(page, "ou-analytics");
        const depth2 = await readRow(page, "ou-storage");

        // ① task-922 B / task-1410 后缩进挂在**整行**（TreeItem 的 paddingLeft），
        //    label 的盒左缘因此跟着每层 +24。判据随之改成「盒左缘按同一步长递进」；
        //    文字起点的 24 步长仍是主判据（②）。
        expect([depth0.boxLeft, depth1.boxLeft, depth2.boxLeft]).toEqual([
            depth0.boxLeft,
            depth0.boxLeft + 24,
            depth0.boxLeft + 48,
        ]);
        // ② 文字起点：基准 8 + 深度 × 24（见 OrgUnitTreePanel 的 INDENT_BASE / INDENT_STEP）。
        //    task-135 把步长 16 → 24：真数据只有 2 个 org 单元（默认组织 + task42probe，深度 0/1），
        //    一档 16px 在 px-2 行容器 + 固定 28px chevron 列的稀释下肉眼几乎看不出缩进，卡面判据是 ≥20。
        expect(depth1.textLeft - depth0.textLeft).toBe(24);
        expect(depth2.textLeft - depth1.textLeft).toBe(24);
        // ③ task-922 B 后缩进挂在整行（label 的祖先），label 自身 padding = 0；
        //    缩进的绝对位置由 ①（盒左缘）与 ②（文字起点）承担，不再从 label padding 读取。
        expect([depth0.paddingLeft, depth1.paddingLeft, depth2.paddingLeft]).toEqual([
            "0px",
            "0px",
            "0px",
        ]);
        // ④ task-922 B 后缩进改挂在整行，原先绝对定位的 1px 引导线 span 已随实现删除。
        //    这里正面钉住「没有引导线」，避免有人复活第二条视觉缩进通道。
        expect([depth0.guideCount, depth1.guideCount, depth2.guideCount]).toEqual([0, 0, 0]);
    });

    test("aria-level = 1 / 2 / 3（reka 由 level 派生，页面只钉不覆盖）", async ({ page }) => {
        await openFirstVisitTree(page);
        await expandThreeLevels(page);

        for (const [key, expected] of [
            ["ou-rd", "1"],
            ["ou-analytics", "2"],
            ["ou-storage", "3"],
        ] as const) {
            const node = page.locator(`[data-testid="org-tree-node-${key}"]`);
            await expect(node).toHaveCount(1);
            await expect(node).toHaveAttribute("aria-level", expected);
        }
    });

    test("org-tree-node-* 真的进了 DOM（vendor TreeItem 的 $attrs 出口）", async ({ page }) => {
        await openFirstVisitTree(page);
        // 旧账：模板里写了 `:data-testid="'org-tree-node-' + key"`，但 vendor `TreeItem`
        // 声明 `inheritAttrs: false` 且只传声明 props ⇒ `$attrs` 被静默丢弃，这个 testid
        // 从来没进过 DOM，也没人断言过。这条用例是它复活的**唯一**守护。
        for (const key of ["ou-rd", "ou-data"]) {
            await expect(page.locator(`[data-testid="org-tree-node-${key}"]`)).toHaveCount(1);
        }
    });

    test("显式空展开集（全折叠）仍能按需展开三档", async ({ page }) => {
        await openOrgTree(page, { expandedPreference: [] });
        await expect(page.locator('[data-testid="org-tree-node-ou-data"]')).toHaveAttribute(
            "aria-expanded",
            "false",
        );
        await expect(page.locator(ANALYTICS_LABEL)).toBeHidden();

        await expandThreeLevels(page);

        await expect(page.locator(ANALYTICS_LABEL)).toBeVisible();
        await expect(page.locator(STORAGE_LABEL)).toBeVisible();
    });

    test("大组织首访只展开根并显示说明文案", async ({ page }) => {
        const roots = Array.from({ length: 41 }, (_, index) => ({
            id: `ou-root-${index + 1}`,
            name: `组织 ${index + 1}`,
            parentId: null,
            depth: 0,
            hasChildren: true,
        }));
        await openOrgTree(page, { nodes: { "": roots } });

        await expect(page.locator('[data-testid="org-tree-first-visit-hint"]')).toHaveText(
            "节点过多，本次只展开根节点；点击展开箭头可查看下级。",
            { timeout: EXPECT_TIMEOUT_MS },
        );
        await expect(page.locator('[data-testid="org-tree-node-ou-root-1"]')).toHaveAttribute(
            "aria-expanded",
            "false",
        );
    });
});
