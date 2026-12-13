/**
 * ui-mock-shot 的视口/焦点步骤计划与应用。
 *
 * <p>由 `ui-mock-shot.mjs` 拆分而来。
 */
import process from "node:process";

export const findScroller = () => {
    const canvas = document.querySelector("[data-mock-canvas]");
    const found = [...canvas.querySelectorAll("*")].find(
        (el) => el.scrollHeight - el.clientHeight > 24 && el.clientHeight > 200,
    );
    if (!found) return null;
    const info = {
        gap: found.scrollHeight - found.clientHeight,
        scrollHeight: found.scrollHeight,
        clientHeight: found.clientHeight,
    };
    found.scrollTop = found.scrollHeight;
    return info;
};

/**
 * 焦点态镜头步骤（focus / tab / expectFocus）。
 *
 * 为什么必须有这一步：本执行器原先只有 click(expand)/hover ⇒ 任何「焦点环 / 键盘可达性」验收
 * **拍不出交付图**，只能靠 getComputedStyle 读数记账（此前的绕法：读数可信，
 * 但视觉证据缺失）。焦点态恰恰是"读数绿而画面错"最容易发生的地方，所以必须以图为准。
 *
 * **实测（Chrome Beta 159 headless，真 mock 车道）—— `:focus-visible` 取决于"之前有没有指针点击"**：
 *   | 前置 | 脚本 focus | :focus | :focus-visible | 图里有环 |
 *   | --- | --- | --- | --- | --- |
 *   | 打开页面后直接 focus | locator().focus() | true | **true** | 有 |
 *   | 先 page.click 一个按钮再 focus（= expand 步骤的真实时序） | locator().focus() | true | **false** | **没有** |
 * 同一元素、同一浏览器，只差"之前点没点过" ⇒ **脚本 focus 的环是不确定的**，而 `tab` 只要落点正确就恒为 true。
 * ⇒ 拍"键盘用户的焦点环"用 `tab`；`focus` 只用于目标排在几十个 tab stop 之后（实测本页某目标需 53 次 Tab），
 *   且**不得与 expand/hover 同镜头**（下面 focusPlan 直接把这种组合判红，因为那条路必然拍出"无环"图）。
 */
export const FOCUS_STEP_KEYS = ["focus", "tab", "expectFocus"];
/**
 * `--extra-shot` 允许的步骤字段（与 SHOTS 里的同名声明同义）。
 *
 * <p>为什么连 `expand` 也放进来：抽屉/Sheet 展开态必须先点触发器才能出现，而
 * `--extra-shot` 早先只能拍"页面初始态"。缺了它，拍一张展开态就只剩「临时改 SHOTS 再回退」这条路 ——
 * 那正是「比多一个正式参数危险得多」的做法（回退漏一步 = 留下一条假镜头）。</p>
 */
export const EXTRA_SHOT_FIELDS = FOCUS_STEP_KEYS.concat(["viewport", "expand"]);

/** `viewport=WxH` 的两维边界：320 是移动端最小可用宽，4096 是「再大就不是拍的这幅图」的上界。 */
export const VIEWPORT_MIN = 320;
export const VIEWPORT_MAX = 4096;

/** 解析 `<w>x<h>`；**非法形态必须在开拍前报错**（静默忽略等于把配置错误报成图错误）。 */
export function parseViewportSize(value) {
    const text = String(value).trim();
    const matched = /^(\d{2,5})[x×](\d{2,5})$/.exec(text);
    if (!matched) {
        throw new Error("viewport= 需要 <宽>x<高>（如 900x1400），收到: " + JSON.stringify(value));
    }
    const width = Number(matched[1]);
    const height = Number(matched[2]);
    const inRange = (n) => Number.isInteger(n) && n >= VIEWPORT_MIN && n <= VIEWPORT_MAX;
    if (!inRange(width) || !inRange(height)) {
        throw new Error(
            "viewport= 两维都必须是 " +
                VIEWPORT_MIN +
                ".." +
                VIEWPORT_MAX +
                " 的整数，收到: " +
                text,
        );
    }
    return { width, height };
}

/**
 * 该镜头的**有效视口**与**输出画布**。返回 `null` 表示没声明 `viewport`（走存量默认路径）。
 *
 * <p>`viewport=WxH` 同时决定**输出画布** ——
 * 抽屉/Sheet 的窄态图本来就该按窄幅交付，硬拉回 1920 只会得到「左边大片空白 + 面板被裁一半」，
 * 那种图既不能当证据也不能当基线。</p>
 *
 * <p>`app: false`（mock 画布镜头）声明 `viewport` **直接报错**：那种镜头的画布由 `SHOT_CSS` 钉死，
 * 声明了也不会生效 —— 静默忽略正是 `focus` 上修掉的那类缺陷，同一个脚本不许两种失败哲学。</p>
 */
export function viewportPlan(shot) {
    if (shot.viewport === undefined) return null;
    if (!shot.app) {
        throw new Error(
            shot.id +
                " 是 mock 画布镜头（app: false），画布由 SHOT_CSS 钉死，viewport= 不会生效 ⇒ 不许声明（要么改 app 镜头，要么删掉声明）",
        );
    }
    return parseViewportSize(shot.viewport);
}

/** focus / expectFocus 的标量或数组声明归一成选择器列表（顺序即执行顺序）。 */
export function selectorList(value, key) {
    if (value === undefined) return [];
    const list = Array.isArray(value) ? value : [value];
    list.forEach((item, index) => {
        if (typeof item !== "string" || item.trim() === "") {
            throw new Error(
                key + "[" + index + "] 必须是非空选择器字符串，收到: " + JSON.stringify(item),
            );
        }
    });
    return list;
}

/**
 * 焦点步骤的**开拍前**校验（纯函数；selftest 不开浏览器就能断言）。
 *
 * 为什么要在开拍前拦：选择器写错若只是运行时静默跳过，图会照常生成 ⇒「这张图里没有焦点环」
 * 与「这页本来就没有焦点环」事后无法区分。**门要咬住逻辑，不能只咬流程**。
 */
export function focusPlan(shot) {
    const plan = {
        focus: selectorList(shot.focus, "focus"),
        tab: 0,
        expectFocus: selectorList(shot.expectFocus, "expectFocus"),
    };
    if (shot.tab !== undefined) {
        if (!Number.isInteger(shot.tab) || shot.tab < 1 || shot.tab > 40) {
            throw new Error(
                "tab 必须是 1..40 的整数（按 Tab 次数），收到: " + JSON.stringify(shot.tab),
            );
        }
        plan.tab = shot.tab;
    }
    if (plan.focus.length > 0 && plan.tab > 0) {
        throw new Error(
            "focus 与 tab 是互斥的两条路径（脚本聚焦 vs 键盘聚焦），同一镜头只能选一条",
        );
    }
    // 实测：指针点击之后的脚本 focus 不点亮 :focus-visible ⇒ 这条组合必然拍出"没有焦点环"的图。
    // 让它开拍前红，而不是拍完让人对着图猜"是不是该元素本来就没有环"。
    if (plan.focus.length > 0 && (shot.expand !== undefined || shot.hover !== undefined)) {
        throw new Error(
            "该镜头同时声明了 expand/hover（指针点击）与 focus（脚本聚焦）：实测定位点击后 :focus-visible 不点亮 ⇒ 图里没有焦点环。改用 tab。",
        );
    }
    return plan;
}

/**
 * 有界等待目标挂载，超时抛**点名选择器**的错。`focus` 与 `expand` 共用同一套失败哲学：
 * 「来不及」用等待解决，「真的没有」用报错结束 —— 但两种都要**响亮**，绝不静默跳过。
 * （实测：`#app` 有子节点 ≠ 目标页已挂载，即时 `count()` 会误报"不存在"。）
 */
export async function waitForAttached({ page, selector, shotId, label }) {
    try {
        await page.locator(selector).first().waitFor({ state: "attached", timeout: 15000 });
    } catch {
        throw new Error(shotId + " " + label + " 目标不存在（等 15s 仍未挂载）: " + selector);
    }
}

/** 拍前断言 document.activeElement 命中选择器；没命中就把实际焦点报出来。 */
export async function assertActiveElement(page, selector, shotId) {
    const matched = await page.evaluate((sel) => {
        const el = document.querySelector(sel);
        return el !== null && document.activeElement === el;
    }, selector);
    if (matched) return;
    const actual = await page.evaluate(() => {
        const el = document.activeElement;
        if (!el || el === document.body) return "(body)";
        const id = el.id ? "#" + el.id : "";
        const testId = el.getAttribute("data-testid");
        return el.tagName.toLowerCase() + id + (testId ? " [data-testid=" + testId + "]" : "");
    });
    throw new Error(
        shotId + " expectFocus 未命中: " + selector + "（实际 activeElement = " + actual + "）",
    );
}

/** 执行焦点步骤；每一步失败都抛错（**绝不静默跳过**），由 main 的 catch 转成非 0 退出。 */
export async function applyFocusSteps(page, shot) {
    const plan = focusPlan(shot);
    for (const selector of plan.focus) {
        // 实测：`#app` 有子节点 ≠ 目标页已挂载 —— 直接 `count()` 判存在
        // 会在首帧就报「目标不存在」（实测 /settings 与 /workspace/…/session/… 两条都是这样，
        // 而探针显示那两个选择器明明在页面上）。所以这里**有界等待**它挂载，超时才判不存在：
        // 判据仍是"不许沉默"，只是把"来不及"和"真的没有"分开 —— 前者等，后者报。
        await waitForAttached({ page, selector, shotId: shot.id, label: "focus" });
        await page.locator(selector).first().focus({ timeout: 10000 });
        const focused = await page.evaluate((sel) => {
            const el = document.querySelector(sel);
            return el !== null && document.activeElement === el;
        }, selector);
        if (!focused) {
            throw new Error(
                shot.id +
                    " focus 目标不可聚焦（focus() 未被接受，检查 tabindex/disabled）: " +
                    selector,
            );
        }
    }
    if (plan.tab > 0) {
        // 起点必须是页面默认态：否则焦点从上一张镜头的残留位置继续走，n 次 Tab 的落点不可复现。
        await page.evaluate(() => {
            if (document.activeElement instanceof HTMLElement) document.activeElement.blur();
        });
        for (let index = 0; index < plan.tab; index += 1) await page.keyboard.press("Tab");
        const landed = await page.evaluate(() => {
            const el = document.activeElement;
            if (!el || el === document.body) return "";
            const testId = el.getAttribute("data-testid");
            return el.tagName.toLowerCase() + (testId ? " [data-testid=" + testId + "]" : "");
        });
        if (landed === "") {
            throw new Error(
                shot.id +
                    " tab: " +
                    plan.tab +
                    " 次后焦点仍在 body —— 页面里没有可聚焦项，或次数越界",
            );
        }
        process.stdout.write(
            "[ui-mock-shot] " + shot.id + " tab x" + plan.tab + " 落点: " + landed + "\n",
        );
    }
    // 焦点环到底有没有被点亮，必须在开拍时就记下来：`:focus` 为 true 而 `:focus-visible` 为 false
    // 的画面是「有焦点、没有环」，只有读数能区分它是"该页没有环"还是"这条路径拍不出环"。
    const ring = await page.evaluate(
        (sel) => {
            const el = sel ? document.querySelector(sel) : document.activeElement;
            return el ? el.matches(":focus-visible") : false;
        },
        plan.focus.length > 0 ? plan.focus[plan.focus.length - 1] : null,
    );
    process.stdout.write(
        "[ui-mock-shot] " +
            shot.id +
            " 焦点路径=" +
            (plan.tab > 0 ? "tab×" + plan.tab : "脚本 focus") +
            " :focus-visible=" +
            (ring ? "true" : "false") +
            (ring ? "" : "  ⚠ 图里不会有焦点环：改用 tab，或确认该控件本来就不该有环") +
            "\n",
    );
    for (const selector of plan.expectFocus) await assertActiveElement(page, selector, shot.id);
    return plan;
}

// 在途 fetch 追踪（忽略 SSE 长连接）。app 页的 /user-events 走
// @microsoft/fetch-event-source（resourceType=fetch 但永不 finish）⇒ 必须按 URL 排除，
// 否则「无在途」永不归零。waitFor 只保证某选择器出现，其后仍可能有 fetch 落地推布局
// （实测 15/18 在第一张稳定后仍漂移）⇒ 连拍前先等所有非 SSE fetch 静置。
export const SSE_URL_RE = /\/user-events(\?|$)/;
