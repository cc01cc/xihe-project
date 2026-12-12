/**
 * 工作台列宽几何。
 *
 * 这里只放无 Vue 依赖的常量与纯函数：右栏宽度 clamp、主列底线、防挤压求值。
 * 持久化、响应式状态与 DOM 测量仍归 `useWorkspaceLayout` / `WorkspaceWorkbench`。
 */

/**
 * Right dock (default closed, 320 min, 360 default).
 *
 * 右栏没有写死的 480 产品上限。实际上限由
 * `dockWidthLimit()` 按工作台行宽求值（行宽 = 容器宽 − 左导航宽）。
 * `DOCK_WIDTH_ABSOLUTE_MAX` 只用于读写持久键：容器变窄时渲染层 clamp，不能把用户的宽值写丢。
 * `DOCK_WIDTH_MAX` 保留为「没有容器测量时的兜底上限」符号（等于绝对上限），产品路径不再读它。
 */
export const DOCK_WIDTH_DEFAULT = 360;
export const DOCK_WIDTH_MIN = 320;
export const DOCK_WIDTH_ABSOLUTE_MAX = 4096;
export const DOCK_WIDTH_MAX = DOCK_WIDTH_ABSOLUTE_MAX;
export const DOCK_WIDTH_KEYBOARD_STEP = 16;

export function clampDockWidth(width: number, max: number = DOCK_WIDTH_ABSOLUTE_MAX): number {
    if (!Number.isFinite(width)) return DOCK_WIDTH_DEFAULT;
    const upper = Math.max(
        DOCK_WIDTH_MIN,
        Number.isFinite(max) ? Math.round(max) : DOCK_WIDTH_ABSOLUTE_MAX,
    );
    return Math.min(upper, Math.max(DOCK_WIDTH_MIN, Math.round(width)));
}

/**
 * 防挤压求值的不变式。
 *
 * <p>有序规则：① `MAIN_MIN_WIDTH`(640) 只是**度量与提示线**，不是硬底线 —— 会话列让尽之后
 * 主列可以**破 640**（返回真实的 <640 的 `mainWidth`）；② pinned 右栏让**会话列**先让位
 * （舒适级 720 / 底线 640 两级）；③ 右栏永不被关。首次破线由工作台层给**一次性提示**
 * （`wasMainFloorHintShown`/`markMainFloorHintShown`，不是每次）。</p>
 *
 * <p>三条不成立的做法（写在此处防复活）：**「右栏先让文件树让位」** —— 树已是右栏的一个
 * 面板，它不占行宽，把 `treeWidth` 再扣一次就是把右栏宽里已经含着的
 * 那份树宽扣第二遍（实测 1600 档：DOM 主列 1157 / 该模型算 597）。**「让尽就转 floating」**
 * —— 禁用浮窗。**「让尽就走单栏」（`forceSingleColumn`）**
 * ——「主列允许破 640 + 一次提示」优先于 640 底线：禁浮窗是明确的产品约束（「我们现在没有设计
 * 浮窗的」），640 只是布局底线，两者冲突时允许破线；桌面形态恒两栏，
 * 移动壳的单栏（`isMobile` ⇒ `containerMode="single"`）是独立机制，不受影响。</p>
 *
 * <p>纯函数，断点表可无 DOM 单测。</p>
 */
export const MAIN_MIN_WIDTH = 640;
export const MAIN_COMFORT_MIN_WIDTH = 720;
/**
 * 右栏扩张时中栏保有的**最小可用宽**（中栏最小可用宽 ≥320），
 * 因此右栏上限 = 工作台行宽 − 320；640/720 仍然是 squeeze 的提示线，不再是右栏上限的预算。
 */
export const MAIN_USABLE_MIN_WIDTH = 320;

/**
 * 右栏上限按容器可用宽度求值，不固定 480。
 *
 * - 上限 = `行宽 − MAIN_USABLE_MIN_WIDTH(320)`，保证拖到上限时中栏仍有最小可用宽；
 * - `rowWidth` 是**左导航已扣除**的工作台行宽；等价于
 *   `容器宽 − 左导航宽 − 中栏最小可用宽`；
 * - 右栏扩张只吃中栏，**不再把导航列算进容量**（用户 2026-11-28 硬约束：
 *   中栏/右栏只在自己的页面区域内调宽，不能挤压外层导航）；
 * - 下限恒 `DOCK_WIDTH_MIN`：容器再窄也先保右栏可用性，中栏是否破线由 squeeze 提示。
 *
 * focus（放大/最大化）态由 CSS `flex-1` 直接占满行宽，不走宽度 clamp ⇒ 这里不需要
 * `mainCollapsed` 分支；把折叠态也算进上限反而会让 squeeze 在 focus 时误报破线。
 */
export function dockWidthLimit(input: { rowWidth: number }): number {
    const row = Number.isFinite(input.rowWidth) ? Math.max(0, input.rowWidth) : 0;
    // 向下取整：右栏是整数 px，向上取整会把中栏压到 320 以下（实测 1280 档 319.5）。
    return Math.max(DOCK_WIDTH_MIN, Math.floor(row - MAIN_USABLE_MIN_WIDTH));
}

/**
 * 工作台行宽（导航列占位之后、右栏扣除之前）。
 *
 * `useWindowSize` 给的是含滚动条的 viewport；这里优先用 `body.clientWidth`，
 * 否则上限会多出一个滚动条（1920 实测 11px），拖到上限时主列会被压到 640 以下。
 * 隔离环境没有 DOM 时退回 viewport。
 */
export function computeWorkbenchRowWidth(input: {
    viewportWidth: number;
    bodyWidth?: number;
    /** 导航占位（rail + 展开面板；移动壳为 0）。 */
    offset: number;
    overhead?: number;
}): number {
    const overhead =
        Number.isFinite(input.overhead) && (input.overhead ?? 0) > 0
            ? Math.round(input.overhead as number)
            : 0;
    const layoutWidth =
        Number.isFinite(input.bodyWidth) && (input.bodyWidth ?? 0) > 0
            ? (input.bodyWidth as number)
            : input.viewportWidth;
    return Math.max(0, (layoutWidth || 0) - input.offset - overhead);
}

export interface WorkbenchSqueezeInput {
    /** Measured width of the workbench row (rail+panel already excluded). */
    workbenchWidth: number;
    dockWidth: number;
    dockOpen: boolean;
    /** Rendered width of the navigation panel that could yield (0 when closed). */
    navPanelWidth?: number;
    /**
     * **实测**工作台行宽。
     *
     * 省掉它会引入实测偏差：`squeeze` 若用 `viewportWidth − (rail + navPanel)` 当行宽，
     * 而真实行宽还要再减 body 而非 viewport 的差值、以及工作台外壳的 gutter（1024 档实测差 ~67px）
     * ⇒ 模型认为 main 688（≥640，不让位），DOM 里只有 621（<640，本该让位）。
     * 提供时一律以实测为准；未提供（无 DOM 的测试环境）才回落派生值。
     */
    workbenchWidthMeasured?: number;
    /**
     * **防反馈环**：实测「外壳开销」= body 内容宽 − 导航渲染宽 − 工作台渲染宽。
     *
     * 为什么不直接喂工作台宽：工作台宽 **依赖导航宽**，而导航宽又是本模型的输出 ⇒ 直接喂会振荡
     * （实测：`waitForFunction` 等稳定 20s 超时）。开销只含滚动条 + 外壳 gutter，与导航宽无关。
     */
    chromeOverheadMeasured?: number;
    /**
     * S3b-style runtime override: `false` when the navigation panel is an outer fixed
     * column that the workbench must not squeeze (dock width changes must
     * leave the nav width untouched). Suppresses **both** the comfort and the 640
     * hard-floor yield; the main column is then allowed to report below the floor.
     */
    allowNavYield?: boolean;
}

export interface WorkbenchSqueezeResult {
    /**
     * 主列宽（会话列让尽之后）。**可以低于 `MAIN_MIN_WIDTH`** —— 主列允许破
     * 640 底线（禁浮窗优先于 640 底线），调用方据此给首次破线的一次性提示。
     */
    mainWidth: number;
    /** The navigation panel has to collapse to its rail so the floor is reachable. */
    navYielded: boolean;
}

/**
 * Pure anti-squeeze evaluation. Inputs are the **rendered** state (feeding the persisted
 * state made the toast lie whenever the user had expanded the tree manually) and the
 * output is the row allocation only — the 640 floor is reported, never enforced.
 */
export function computeWorkbenchSqueeze(input: WorkbenchSqueezeInput): WorkbenchSqueezeResult {
    const workbenchWidth = Number.isFinite(input.workbenchWidth) ? input.workbenchWidth : 0;
    const allowNavYield = input.allowNavYield !== false;
    const navPanelWidth = Number.isFinite(input.navPanelWidth)
        ? Math.max(0, input.navPanelWidth ?? 0)
        : 0;
    // 右栏恒为行内列（没有 floating）⇒ 开着就占行宽；**树不是行内列**
    // （它已是右栏的一个页签，树宽含在 dockWidth 里）⇒ 行宽里不再有树项。
    const dockTakesSpace = input.dockOpen;
    let mainWidth = workbenchWidth - (dockTakesSpace ? input.dockWidth : 0);
    let navYielded = false;

    // ── comfort floor (720), spec §1.5-C rule 2：树让位退场后只剩会话列这一个舒适级杠杆 ──
    if (
        dockTakesSpace &&
        mainWidth < MAIN_COMFORT_MIN_WIDTH &&
        navPanelWidth > 0 &&
        allowNavYield
    ) {
        mainWidth += navPanelWidth;
        navYielded = true;
    }

    // ── hard floor (640)：会话列是最后一个杠杆（连手动重开也要让 —— 底线优先于偏好）──
    if (mainWidth < MAIN_MIN_WIDTH && navPanelWidth > 0 && !navYielded && allowNavYield) {
        mainWidth += navPanelWidth;
        navYielded = true;
    }

    /**
     * **没有「让尽之后的第二出口」**。会话列让尽之后主列 <640 ⇒ 原样返回这个 <640 的
     * 宽度（主列允许破底线，两栏仍同行），首次破线的一次性提示是 UI 层的职责
     * （`wasMainFloorHintShown`/`markMainFloorHintShown`），不进纯函数。
     */
    return { mainWidth, navYielded };
}
