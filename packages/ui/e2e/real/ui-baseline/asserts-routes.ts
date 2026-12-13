/**
 * UI 基线断言的侧栏与工作区路由判据。
 *
 * <p>由 `asserts.ts` 拆分而来。
 */
import { expect } from "@playwright/test";
import {
    HIT_MIN_PX,
    fmt,
    fmtRect,
    ACTION_CLUSTER_MIN_PX,
    MENU_ROW_MIN_HEIGHT_PX,
    MENU_ROW_MIN_WIDTH_PX,
    NAV_YIELD_MAX_PX,
    type BaselineViewportContext,
} from "./contracts";
import { readNewChatAnchor, readSessionsCount } from "./readers";

export async function runSidebarAssertions(ctx: BaselineViewportContext): Promise<void> {
    const { page, layout, tag, testInfo } = ctx;
    // ⑥ 左栏：E1/E1a 命中区、E1' 三常驻动作、E2' new-chat 位置、E3 组头「+」、
    //    E4① 会话区头、E4② 会话/工作区次级动作常驻入口。
    //    「新建会话与搜索框纵向不重叠」不成立（该键是两项菜单触发器）。
    //    可见性一律用 count/isVisible 判（不按 rect 猜）。
    const { newChat } = layout.sidebar;
    // 让位态判据：侧栏盒宽 < 100 ⇒ rail 形态（展开态 336.39，让位态 57.03，见 NAV_YIELD_MAX_PX）。
    const navYielded = (layout.sidebarBox?.w ?? 0) < NAV_YIELD_MAX_PX;
    // sidebar-new-workspace 是**一步直达**的常驻动作
    // （点它直接开创建弹窗）；导入源改由紧邻的 sidebar-workspace-actions chevron 菜单承载。
    // 旧菜单项 sidebar-add-workspace 不得复活。菜单项未展开时不在 DOM ⇒ 展开 → 量 → 关闭。
    const trigger = page.locator('[data-testid="sidebar-new-workspace"]');
    const triggerCount = await trigger.count();
    expect
        .soft(
            triggerCount,
            `${tag} ⑥未找到 [data-testid=sidebar-new-workspace]（区头恒常动作触发器，Sidebar.vue:275）`,
        )
        .toBe(1);
    const triggerBox = triggerCount > 0 ? await trigger.first().boundingBox() : null;
    expect.soft(newChat, `${tag} ⑥未找到 [data-testid=sidebar-new-chat]`).not.toBeNull();

    // 一步直达后不再有「添加 Workspace」菜单行。
    expect
        .soft(
            await page.locator('[data-testid="sidebar-add-workspace"]').count(),
            `${tag} ⑥旧「添加 Workspace」菜单项仍在（task-1023 一步直达后应为 0）`,
        )
        .toBe(0);

    // E1 / E1a：区头动作簇 ≥32×32；导入源菜单行另按浮层口径量，断完即关。
    const menuItem = (testId: string) => page.locator(`[data-testid="${testId}"]`);
    let importSourceBox: { width: number; height: number } | null = null;
    let importSourceEnabled = false;
    const actionsTrigger = page.locator('[data-testid="sidebar-workspace-actions"]');
    if (triggerBox) {
        const triggerMin = Math.min(triggerBox.width, triggerBox.height);
        expect
            .soft(
                triggerMin,
                `${tag} ⑥E1 新建工作区命中区 ${fmt(triggerBox.width)}×${fmt(triggerBox.height)}（阈值 ≥${ACTION_CLUSTER_MIN_PX}×${ACTION_CLUSTER_MIN_PX}）`,
            )
            .toBeGreaterThanOrEqual(ACTION_CLUSTER_MIN_PX);
        const actionsBox = await actionsTrigger
            .first()
            .boundingBox()
            .catch(() => null);
        expect
            .soft(
                actionsBox ? Math.min(actionsBox.width, actionsBox.height) : 0,
                `${tag} ⑥E1 导入源菜单触发器命中区（阈值 ≥${ACTION_CLUSTER_MIN_PX}×${ACTION_CLUSTER_MIN_PX}）`,
            )
            .toBeGreaterThanOrEqual(ACTION_CLUSTER_MIN_PX);
        await actionsTrigger
            .first()
            .click({ timeout: 5000 })
            .catch(() => {});
        await menuItem("sidebar-import-source")
            .first()
            .waitFor({ state: "visible", timeout: 5000 })
            .catch(() => {});
        importSourceBox = await menuItem("sidebar-import-source")
            .first()
            .boundingBox()
            .catch(() => null);
        importSourceEnabled = await menuItem("sidebar-import-source")
            .first()
            .isEnabled()
            .catch(() => false);
        expect
            .soft(
                { importSourceBox: importSourceBox !== null },
                `${tag} ⑥E1 展开 sidebar-workspace-actions 菜单后仍取不到 sidebar-import-source（菜单内容未渲染，属空覆盖 ⇒ 必须红）`,
            )
            .toEqual({ importSourceBox: true });
        await page.keyboard.press("Escape").catch(() => {});
        await menuItem("sidebar-import-source")
            .first()
            .waitFor({ state: "detached", timeout: 5000 })
            .catch(() => {});
        const menuStillOpen = await menuItem("sidebar-import-source").count();
        expect
            .soft(
                menuStillOpen,
                `${tag} ⑥E1 区头动作菜单未关闭（实测菜单项计数 ${menuStillOpen}，阈值 0：开着的弹层会污染后续断言）`,
            )
            .toBe(0);
    }

    // ── ⑥ 判定表（类别 → 阈值 → 为什么）────────────────────────────────────────────────────────
    // 类别              | 例子                                            | 阈值
    // 常驻动作（chrome） | sidebar-new-chat / sidebar-new-workspace        | ≥28×28（E1a）；
    //                   |                                                 | 区头动作簇 ≥32×32（E1）
    // 浮层菜单行         | sidebar-import-source                           | 可见 + 可用 + 高 ≥20px + 宽 ≥120px
    // 为什么按类分开：28/32 是**常驻 chrome 的可点面积门**，防的是「图标退化成点不到」；下拉菜单行不是
    // 常驻动作，套同一阈值测的是另一件事（触摸目标尺寸），而本项目没有该 D 级口径 —— 菜单行 =
    // DropdownMenuContent（Sidebar.vue:283，class="w-56"）里的 DropdownMenuItem，shadcn/reka 默认
    // 行高 ~28px，真机实测 27.7px 属 border-box 级差。20px = 鼠标可稳定命中下限，120px 防窄条。
    // 菜单项在菜单未展开时不在 DOM（见上方展开/关闭流程），这里量的都是「真展开后」的盒子。
    // 让位态（navYielded，1440 档的既定形态）：面板被夹到 rail 宽、内容被裁掉，但**没有被销毁**，
    // 加宽窗口即原样恢复（渲染层让位，不改存储的 open）。
    // 这里钉的是「让位 ≠ 用户折叠」这条设计规则（Sidebar.vue:73-75）：
    // 让位态**不渲染** `sidebar-collapsed-strip`（那条只在用户手动折叠后出现，由 ⑥E2 判），
    // 但 `sidebar-panel` 必须仍在 DOM 里 —— 少了它，加宽窗口就恢复不回来。
    // 面板内动作（E1a / E1' / E3 / E4② / E2'）在让位态**没有对象可量**，见 NAV_YIELD_MAX_PX。
    if (navYielded) {
        const panelCount = await page.locator('[data-testid="sidebar-panel"]').count();
        const stripCount = await page.locator('[data-testid="sidebar-collapsed-strip"]').count();
        expect
            .soft(
                { panelCount, stripCount },
                `${tag} ⑥让位态 形态不符（panel=${panelCount} / 折叠条=${stripCount}；阈值 {panel:1, 折叠条:0}：D-1829 让位是渲染层夹宽、不销毁面板，且让位不是用户折叠 ⇒ 不得出现手动折叠的展开条）`,
            )
            .toEqual({ panelCount: 1, stripCount: 0 });
    }
    // 面板**展开态**才量面板内动作（让位态下它们不在 DOM，量了就是空覆盖）。
    if (!navYielded) {
        // E1a：常驻动作下限 28×28（sidebar-new-chat）
        if (newChat) {
            const newChatMin = Math.min(newChat.w, newChat.h);
            expect
                .soft(
                    newChatMin,
                    `${tag} ⑥E1a 新建会话命中区 ${fmtRect(newChat)}（实测 min=${fmt(newChatMin)}，阈值 ≥${HIT_MIN_PX}×${HIT_MIN_PX} 归属卡 task-73 E1a）`,
                )
                .toBeGreaterThanOrEqual(HIT_MIN_PX);
        }
        // E1（浮层菜单行口径，见判定表）：可见 + 可用 + 高 ≥20 + 宽 ≥120 —— **不再套** 28/32。
        // 这三项不套常驻动作的 28/32：旧写法取不到元素，等于**空覆盖**；
        // 修好展开流程后首次执行，暴露的是「27.7px < 28」这种跨类误判，故按类判定。
        // 新建工作区已是一步直达的常驻动作（上面按 32×32 量），浮层只剩导入源。
        const menuRows = [
            {
                testId: "sidebar-import-source",
                label: "导入源",
                box: importSourceBox,
                enabled: importSourceEnabled,
            },
        ];
        for (const row of menuRows) {
            const rowHeight = row.box?.height ?? 0;
            const rowWidth = row.box?.width ?? 0;
            expect
                .soft(
                    { visible: row.box !== null, enabled: row.enabled },
                    `${tag} ⑥E1 浮层菜单行 ${row.testId} 不可用（可见=${row.box !== null}，enabled=${row.enabled}；口径：浮层行须同时可见且可用）`,
                )
                .toEqual({ visible: true, enabled: true });
            expect
                .soft(
                    rowHeight,
                    `${tag} ⑥E1 浮层菜单行 ${row.testId}（${row.label}）高 ${fmt(rowHeight)}px（阈值 ≥${MENU_ROW_MIN_HEIGHT_PX}px：鼠标可稳定命中的下限；**不套**常驻动作的 ${HIT_MIN_PX}/${ACTION_CLUSTER_MIN_PX}，见判定表）`,
                )
                .toBeGreaterThanOrEqual(MENU_ROW_MIN_HEIGHT_PX);
            expect
                .soft(
                    rowWidth,
                    `${tag} ⑥E1 浮层菜单行 ${row.testId}（${row.label}）宽 ${fmt(rowWidth)}px（阈值 ≥${MENU_ROW_MIN_WIDTH_PX}px：菜单行不得退化成窄条）`,
                )
                .toBeGreaterThanOrEqual(MENU_ROW_MIN_WIDTH_PX);
        }

        // E2'：新建会话必须在首个会话行之上（Sidebar.vue:373-413 现状仍在搜索行 ⇒ 改前必红）
        //      判据/采样口径加固，红值来源与取样口径见 readNewChatAnchor 注释。
        //      A 判据（底边 − 顶边 ≤ 0）**不得单独使用** —— 只挪数字就能骗过它；必须与
        //      B（new-chat 底边 ≤ 列表容器顶边）和 C（首行落在容器可视区内）在同一帧、同一
        //      scrollTop 状态下同时成立。「0 条会话时 boundingBox 无限等待」
        //      由 querySelector 返回 null 天然规避（不再需要先 count）。
        const anchor = await readNewChatAnchor(page);
        testInfo.annotations.push({
            type: "newchat-anchor",
            description: `${tag} scrollTop ${fmt(anchor.scrollTopBefore)}→${fmt(anchor.scrollTop)} 容器 ${fmtRect(anchor.container)} newChat ${fmtRect(anchor.newChat)} firstRow ${fmtRect(anchor.firstRow)} frames=${anchor.frames} stable=${anchor.stable}`,
        });
        console.log(
            `[task-174] ${tag} ⑥E2' 锚点 container=${fmtRect(anchor.container)} newChat=${fmtRect(anchor.newChat)} firstRow=${fmtRect(anchor.firstRow)} scrollTop ${fmt(anchor.scrollTopBefore)}→${fmt(anchor.scrollTop)} frames=${anchor.frames} stable=${anchor.stable}`,
        );
        if (anchor.newChat && anchor.firstRow && anchor.container) {
            const newChatBottom = anchor.newChat.y + anchor.newChat.h;
            const containerTop = anchor.container.y;
            const containerBottom = containerTop + anchor.container.h;
            const firstRowBottom = anchor.firstRow.y + anchor.firstRow.h;
            const anchorMsg = `容器 ${fmtRect(anchor.container)}｜newChat ${fmtRect(anchor.newChat)}｜firstRow ${fmtRect(anchor.firstRow)}｜scrollTop ${fmt(anchor.scrollTopBefore)}→${fmt(anchor.scrollTop)}（容器=${'[data-testid="sidebar-workspace-groups"]'}）`;
            // A（原判据，保留但不单独使用）：new-chat 底边不得低于首个会话行顶边。
            expect
                .soft(
                    newChatBottom - anchor.firstRow.y,
                    `${tag} ⑥E2' A 新建会话底边 ${fmt(newChatBottom)} 未高于首个会话行顶边 ${fmt(anchor.firstRow.y)}（差值 ${fmt(newChatBottom - anchor.firstRow.y)}px，阈值 ≤0 归属卡 task-13 E2'）｜${anchorMsg}`,
                )
                .toBeLessThanOrEqual(0);
            // B（新增·结构性）：new-chat 行必须在列表容器**之上**，不能浮在列表内部。
            expect
                .soft(
                    newChatBottom - containerTop,
                    `${tag} ⑥E2' B 新建会话底边 ${fmt(newChatBottom)} 未落在列表容器顶边 ${fmt(containerTop)} 之上（差值 ${fmt(newChatBottom - containerTop)}px，阈值 ≤0 归属卡 task-13 E2'）｜${anchorMsg}`,
                )
                .toBeLessThanOrEqual(0);
            // C（新增·杀掉采样假象）：首行必须落在容器可视区内 —— 滚出容器的元素即使 y 更小也不算数。
            expect
                .soft(
                    anchor.firstRow.y - containerTop,
                    `${tag} ⑥E2' C 首个会话行顶边 ${fmt(anchor.firstRow.y)} 在列表容器顶边 ${fmt(containerTop)} 之上（越界 ${fmt(anchor.firstRow.y - containerTop)}px，阈值 ≥-0.5：首行必须落在容器可视区内，滚出容器的元素不算读数 归属卡 task-13 E2'）｜${anchorMsg}`,
                )
                .toBeGreaterThanOrEqual(-0.5);
            expect
                .soft(
                    firstRowBottom - containerBottom,
                    `${tag} ⑥E2' C 首个会话行底边 ${fmt(firstRowBottom)} 越出列表容器底边 ${fmt(containerBottom)}（越界 ${fmt(firstRowBottom - containerBottom)}px，阈值 ≤0.5 归属卡 task-13 E2'）｜${anchorMsg}`,
                )
                .toBeLessThanOrEqual(0.5);
            // 归零必须真的生效：读取时容器仍被滚走 ⇒ 上面的 rect 不可信（读数本身不作数）。
            expect
                .soft(
                    anchor.scrollTop,
                    `${tag} ⑥E2' 取样时列表容器 scrollTop ${fmt(anchor.scrollTop)} ≠ 0（归零未生效或取样期间被重新滚走，读数不可信 归属卡 task-13 E2'）｜${anchorMsg}`,
                )
                .toBe(0);
        } else {
            expect
                .soft(
                    {
                        container: anchor.container,
                        newChat: anchor.newChat,
                        firstRow: anchor.firstRow,
                        scrollTop: anchor.scrollTop,
                        stable: anchor.stable,
                    },
                    `${tag} ⑥E2' 同帧取样取不到列表容器 / 新建会话 / 首个会话行（不 skip，按 fail 暴露 归属卡 task-13 E2'；frames=${anchor.frames} stable=${anchor.stable}）`,
                )
                .toBeNull();
        }

        // E3 / E4① / E4②：常驻可见性用 count + isVisible 判据
        // `sidebar-group-add` 在 packages/ui/src 全仓 0 命中（git log -S 只命中 spec 提交
        // 153e83cdf）⇒ 旧写法是**空覆盖**：产品把「组头新建会话」实现在工作区分组
        // （WorkspaceSessionGroups.vue:484 `sidebar-workspace-group-new-<wsid>`，min-h-7 min-w-7 常驻）
        // 与独立会话区（:403 `sidebar-standalone-group-new`）上。判据仍是不 hover 也可见，未放宽。
        const groupAdd = page.locator(
            '[data-testid^="sidebar-workspace-group-new-"], [data-testid="sidebar-standalone-group-new"]',
        );
        const groupAddCount = await groupAdd.count();
        const groupAddVisible = groupAddCount > 0 ? await groupAdd.first().isVisible() : false;
        expect
            .soft(
                groupAddVisible,
                `${tag} ⑥E3 会话组头「+」不 hover 即不可见（实测 count=${groupAddCount} visible=${groupAddVisible}，阈值 可见=true 归属卡 task-73 E3）`,
            )
            .toBe(true);
        const sessionsHeaderCount = await page
            .locator('[data-testid="sidebar-sessions-header"]')
            .count();
        expect
            .soft(
                sessionsHeaderCount,
                `${tag} ⑥E4① 会话区头计数 ${sessionsHeaderCount}（实测 ${sessionsHeaderCount}，阈值 =1 归属卡 task-73 E4①）`,
            )
            .toBe(1);
        // ⑥E4① 读数一致性（口径①）：区头计数 = 列表**实际渲染**的会话行数，
        // 空态 0。上面那条只判「区头存在且唯一」，判不出「数字是不是真的」—— 数字写死 0 或
        // 只数当前工作区都能过。取样口径同 readNewChatAnchor（同帧、scrollTop 归零）。
        const counts = await readSessionsCount(page);
        testInfo.annotations.push({
            type: "sessions-count",
            description: `${tag} ⑥E4① 区头文本 "${counts.countText ?? "n/a"}" 解析 ${counts.countParsed ?? "n/a"} / 渲染行 ${counts.rows} ｜ container=${counts.containerPresent} scrollTop=${fmt(counts.scrollTop)} frames=${counts.frames} stable=${counts.stable}`,
        });
        console.log(
            `[task-52] ${tag} ⑥E4① 区头计数文本="${counts.countText ?? "n/a"}" 解析=${counts.countParsed ?? "n/a"} 渲染行=${counts.rows} container=${counts.containerPresent} scrollTop=${fmt(counts.scrollTop)} frames=${counts.frames} stable=${counts.stable}`,
        );
        expect
            .soft(
                counts.countParsed,
                `${tag} ⑥E4① 区头计数不是可解析的整数（原始文本="${counts.countText ?? "n/a"}"；计数必须是独立渲染的数字节点 归属卡 task-52 / DSD-1464 口径①）`,
            )
            .not.toBeNull();
        expect
            .soft(
                counts.countParsed,
                `${tag} ⑥E4① 区头计数 ${counts.countParsed ?? "n/a"} ≠ 列表实际渲染的会话行数 ${counts.rows}（口径 = 独立会话区 + 各已展开工作区分组的可见会话合计，空态写 0；归属卡 task-52 / DSD-1464 口径①）`,
            )
            .toBe(counts.rows);
        // 空态必须写 0（而不是留空 / 写「暂无」）：计数节点恒在，0 也得是数字。
        if (counts.rows === 0) {
            expect
                .soft(
                    counts.countText,
                    `${tag} ⑥E4① 空态计数文本应为 "0"（实测 "${counts.countText ?? "n/a"}"；归属卡 task-52 / DSD-1464 口径①）`,
                )
                .toBe("0");
        }
        // 取样可信度：区头与计数节点都必须真的在 DOM 里（容器缺失时 rows 恒 0，会假绿）。
        expect
            .soft(
                counts.containerPresent,
                `${tag} ⑥E4① 取不到 [data-testid="sidebar-workspace-groups"] 容器 ⇒ 行数读 0 不可信（归属卡 task-52 / DSD-1464 口径①）`,
            )
            .toBe(true);
        // 同一处空覆盖 —— 会话行「⋯」的真键是 SessionItem.vue:174 `session-item-more`
        // （h-7 w-7，opacity-70 常驻，hover 才 100），`sidebar-session-more` 产品从未有过。
        const sessionMoreVisible = await page
            .locator('[data-testid="session-item-more"]')
            .first()
            .isVisible()
            .catch(() => false);
        expect
            .soft(
                sessionMoreVisible,
                `${tag} ⑥E4② 会话次级动作 session-item-more 不常驻（实测 visible=${sessionMoreVisible}，阈值 true 归属卡 task-73 E4②）`,
            )
            .toBe(true);
        // 工作区行「⋯」真键带工作区 id：WorkspaceSessionGroups.vue:501 `sidebar-workspace-more-<wsid>`
        // （h-7 w-7，opacity-70 常驻），无 id 的 `sidebar-workspace-more` 不存在。
        const workspaceMoreVisible = await page
            .locator('[data-testid^="sidebar-workspace-more-"]')
            .first()
            .isVisible()
            .catch(() => false);
        expect
            .soft(
                workspaceMoreVisible,
                `${tag} ⑥E4② 工作区次级动作 sidebar-workspace-more-<wsid> 不常驻（实测 visible=${workspaceMoreVisible}，阈值 true 归属卡 task-73 E4②）`,
            )
            .toBe(true);

        // E1'：常驻动作（add-workspace / session-search）默认可见。
        // 左栏「工作区设置/成员」第二入口已删除（「不再渲染」由单测
        // `Sidebar.spec.ts` 的负向用例守住，e2e 侧不留该入口的 testid 字面）⇒ 设置/成员改由
        // 工作区页导航承载，可达性在同屏路由块里验（`workspace-nav-settings` / `-members`）。
        const sessionSearchVisible = await page
            .locator('[data-testid="sidebar-session-search"]')
            .first()
            .isVisible()
            .catch(() => false);
        expect
            .soft(
                sessionSearchVisible,
                `${tag} ⑥E1' 会话检索入口不常驻（实测 visible=${sessionSearchVisible}，阈值 true 归属卡 task-73 E1'）`,
            )
            .toBe(true);
    }

    // E2：rail（折叠）态仍要有检索入口（现状 rail 只剩 28×28 展开按钮 ⇒ 改前必红）。
    //     这一步会改左栏形态，所以放在 ⑥ 最末，并在末尾点展开按钮复原。
    const collapseBtn = page.locator('[data-testid="sidebar-collapse"]');
    const collapseHit = await collapseBtn.count();
    if (collapseHit > 0)
        await collapseBtn
            .first()
            .click({ timeout: 5000 })
            .catch(() => {});
    const railReached = (await page.locator('[data-testid="sidebar-collapsed-strip"]').count()) > 0;
    expect
        .soft(
            railReached,
            `${tag} ⑥E2 左栏未进入 rail 折叠态（collapse 命中 ${collapseHit}，sidebar-collapsed-strip 未出现）⇒ 检索断言无法验证（不 skip，按 fail 暴露 归属卡 task-73 E2）`,
        )
        .toBe(true);
    if (railReached) {
        const railSearchCount = await page
            .locator('[data-testid="sidebar-session-search"]')
            .count();
        expect
            .soft(
                railSearchCount,
                `${tag} ⑥E2 rail 态检索入口命中 ${railSearchCount} 个（实测 ${railSearchCount}，阈值 ≥1；rail 内只剩展开按钮 = 缺陷 归属卡 task-73 E2）`,
            )
            .toBeGreaterThanOrEqual(1);
        const expandVisible = await page
            .locator('[data-testid="sidebar-expand"]')
            .first()
            .isVisible()
            .catch(() => false);
        expect
            .soft(
                expandVisible,
                `${tag} ⑥E2 rail 态展开按钮不可见（实测 visible=${expandVisible}，阈值 true 归属卡 task-73 E2）`,
            )
            .toBe(true);
        await page
            .locator('[data-testid="sidebar-expand"]')
            .first()
            .click({ timeout: 5000 })
            .catch(() => {});
    }
}

export async function runWorkspaceRouteAssertions(ctx: BaselineViewportContext): Promise<void> {
    const { page, tag } = ctx;
    // ⑥E1'（路由可达性）：只在 1920 屏、且**截图之后**做 —— page.goto 会毁掉页面状态，
    // 放在截图前会把 1920 基线图拍成设置页。只验 router 已注册的两条目标路由能打开。
    const wsMatch = /\/workbench\/([^/?#]+)/.exec(page.url());
    const wsId = wsMatch?.[1] ?? null;
    if (!wsId) return;

    const settingsPath = `/workbench/${wsId}/settings?tab=config`;
    await page.goto(settingsPath, { waitUntil: "load" });
    expect
        .soft(
            page.url(),
            `${tag} ⑥E1' 配置工作区页不可达（实测 ${page.url()}，期望含 ${settingsPath} 归属卡 task-73 E1'）`,
        )
        .toContain(`/workbench/${wsId}/settings`);
    // 设置/成员只从**工作区页导航**进入 ⇒ 导航项必须在场。
    // 口径：整页 goto 后壳层要等工作区 hydrate 才挂导航，故用有界 waitFor（非即时 isVisible），
    // 与文件内其它「短步探针」同型；超时仍按 false 记账，不改变失败语义。
    const settingsNavVisible = await page
        .locator('[data-testid="workspace-nav-settings"]')
        .first()
        .waitFor({ state: "visible", timeout: 8000 })
        .then(() => true)
        .catch(() => false);
    expect
        .soft(
            settingsNavVisible,
            `${tag} ⑥E1' 工作区页导航缺「设置」项（实测 visible=${settingsNavVisible}；task-150 起设置页只能从工作区页导航进入）`,
        )
        .toBe(true);
    const membersPath = `/workbench/${wsId}/members`;
    await page.goto(membersPath, { waitUntil: "load" });
    expect
        .soft(
            page.url(),
            `${tag} ⑥E1' 成员页不可达（实测 ${page.url()}，期望含 ${membersPath} 归属卡 task-73 E1'）`,
        )
        .toContain(`/workbench/${wsId}/members`);
    const membersNavVisible = await page
        .locator('[data-testid="workspace-nav-members"]')
        .first()
        .waitFor({ state: "visible", timeout: 8000 })
        .then(() => true)
        .catch(() => false);
    expect
        .soft(
            membersNavVisible,
            `${tag} ⑥E1' 工作区页导航缺「成员」项（实测 visible=${membersNavVisible}；task-150 起成员页只能从工作区页导航进入）`,
        )
        .toBe(true);
    // 工作区配置入口从导航面板区头删除后不得再常驻。
    // 断言锚点就是下一句的开头。
    const configEntryCount = await page
        .locator('[data-testid^="sidebar-workspace-config"]')
        .count();
    expect
        .soft(
            configEntryCount,
            `${tag} ⑥E1' 工作区配置入口不常驻（实测 ${configEntryCount}，期望 0；DSD-1515 已删 sidebar-workspace-config，归属卡 task-150 / task-176）`,
        )
        .toBe(0);
}
