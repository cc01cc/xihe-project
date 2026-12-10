import type { Page, TestInfo } from "@playwright/test";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
/** packages/ui/e2e/real/ui-baseline → A03-xihe */
const PROJECT_ROOT = path.resolve(HERE, "../../../..");
/** A03-xihe → one */
const ONE_ROOT = path.resolve(PROJECT_ROOT, "..");

export const PASSWORD_FILE = path.join(PROJECT_ROOT, ".local", "dev", "admin-password");
export const ADMIN_IDENTIFIER = process.env.XIHE_E2E_ADMIN_IDENTIFIER ?? "admin@xihe.local";
export const OUT_FILE =
    process.env.UI_BASELINE_OUT ?? path.join(ONE_ROOT, ".tmp", "xh", "ui-gates", "red-before.json");
export const SHOT_DIR = path.join(ONE_ROOT, ".tmp", "xh", "ui-gates", "shots");
export const ONE_ROOT_PATH = ONE_ROOT;

// ── 判据常量（括号内为 2026-11-19 真机现状，改前应红） ────────────────────────────
/** ① 顶带层数上限。真机口径（2026-11-20 三档实测，读数与截图见
 *  internal/A03-xihe/evidence/2026-11-20-chrome-density/README.md）：会话页顶部 = **3 条带 / 96px**
 *  （container-tabs 0–32 + workspace-conversation 32–64 + settings-summary 64–96），contentTop=97；
 *  其中 settings-summary 属 chat 列内行（SessionSettingsPanel.vue:196，由 ChatPanel 挂载），按本 spec
 *  口径 **不计入**顶带 ⇒ 常驻顶带 **2 条 / 64px**（chromeHeight=64，探针与 spec 读数一致）。
 *  旧「4 条带 / 124px」含 task-118 移除的 workspace-secondary-nav 与 task-60 移除的 28px
 *  session-sandbox-enforcement 带；清单 v1 的「157px / 5 条带」是并入口径 —— 两者只作历史参考，
 *  不作断言值（常量仍取上限：≤3 条 / ≤104px）。 */
export const CHROME_MAX_BANDS = 3;
/** 行高基数：xs 行 32px；内容区起点允许 3 行 + 8px 边框内距 */
export const CHROME_ROW_HEIGHT_PX = 32;
export const CHROME_MAX_CONTENT_TOP = CHROME_MAX_BANDS * CHROME_ROW_HEIGHT_PX + 8; // 104
/** ② composer 块高 / 视口高。task-9（DSD-1465）收敛后现状 = **12.33%@1920×1080 / 14.80%@1440×900**（composer 133.2px；
 *  改前 206.4px = 19.11%@1080 / 22.93%@900，读数见 internal/A03-xihe/evidence/2026-11-20-composer-height/README.md）。
 *  900 档是本门的绑定档：0.15 × 900 = 135px。 */
export const COMPOSER_MAX_VIEWPORT_RATIO = 0.15;
/**
 * ③ composer 居中容差（**task-67 r5 口径**，Lead 2026-11-20 00:46 裁定；取代 rev0 的
 * `COMPOSER_MAX_RIGHT_DEAD_ZONE_PX = 40`）。
 *
 * <p><b>为什么废掉「右死区 ≤40px」</b>：那条门在 896 定宽下**数学不可达** —— 内盒
 * `InputArea.vue:1481` 是 `w-full max-w-4xl`（896），1920 展开态主列 1157.61 ⇒ 居中后最小死区恒
 * (1157.61 − 896) / 2 = **130.81**（task-67 实测 130.81 / 70.31 / 150.64，三个视口是「完全居中」的
 * 对称余量，不是偏左）。一条永远过不了的门只会逼下一个人去改设计宽度。</p>
 *
 * <p><b>现行两条判据（都只判「偏差」，不判绝对值）</b>：
 * ① ③a 居中：内盒中心 vs `workspace-main` 中心偏差 ≤ 2px；
 * ② ③b 死区平衡：右死区 vs (主列宽 − 内盒宽) / 2 偏差 ≤ 2px（左右余量相等）。
 * 两条都是「钉算法不钉结果」：`max-w-4xl` 或列宽变了，判据不用跟着改。</p>
 *
 * <p>「内盒 / 主列宽占比」仍不设断言：它的绝对值由 max-w-4xl 与列宽决定，真正表达「偏左」的
 * 是上面两条。</p>
 */
export const COMPOSER_CENTER_TOLERANCE_PX = 2;
/** ⑤ D-1907 **rev5**（2026-11-19 Lead 改判，取代 rev3 的「唯一 + 可见 + 可开」三条）：
 *  - rev3：旧口径「折叠态留 40±2px rail 把手」作废，判据 = 开合图标唯一 + 折叠态可见 + 点已激活页签不关整列
 *    + 顶部不再有六面板图标；
 *  - rev4 更正：E2 不以「与搜索框重叠」立论，rail 内只剩 28px 展开按钮；
 *  - rev5：开合图标必须在**顶栏右侧常驻区**、**不得**放右栏内部 ⇒ 本文件额外判
 *    「dock-open 不落在 [data-container=right] 子树内」与「dock-open 垂直中心在顶带内」。
 *  故本文件不再有任何 rail 宽度常量。 */
/** ③a 改前基线（帧门后真机读数，见文件头注释；仅用于失败消息里的改前/改后对比） */
export const COMPOSER_CENTER_BASELINE: Record<string, number> = {
    "1920x1080": 130.8,
    "1440x900": 70.3,
    "1600x900": 150.6,
};
/** ① 首带必须是常驻 chrome 带。**task-118（D-1907 rev7）改了这里的口径**：会话页不再挂工作区级
 *  导航带（`workspace-secondary-nav` 只出现在工作区自己的页面），会话页 y=0 起就是容器页签行
 *  `workspace-container-tabs`。真机读数：`.tmp/xh/ui-gates/task-118/chrome-readings.json` —— 1920 会话页
 *  y=0 页签行 32px，同一工作区 /members 页 y=0 仍是导航带 32px（⇒ 会话页少一条 32px 带）。
 *  带名集合仍随断点变化，故只钉首带、不硬编码整条序列。 */
export const FIRST_CHROME_BAND_KEY = "workspace-container-tabs";
/** ④ 同层焦点环上限（现状 border 1px + ring 2px 双层） */
export const FOCUS_RING_MAX_LAYERS = 1;
/** ⑥ 左栏图标最小命中区（现状 28×28 恰好卡线，故比较用 <） */
export const HIT_MIN_PX = 28;
/** ① 顶带扫描里要排除的带：settings-summary 属 chat 列内行（Lead 复核口径），
 *  SSE limit 横幅是运行态提示而非常驻 chrome。两者都照原样记进 bands 供诊断，但不算顶带层数/高度。 */
export const CHROME_EXCLUDED_KEYS = ["session-settings-summary", "sse-subscriber-limit-notice"];
/**
 * ⑤F5'（task-9 建，task-24 复核）：桌面**历史**面板图标 testid 清单，六个 id **全部**由
 * 1407521e3（refactor(ui): 面板图标入口收敛到右栏「+」(task-137/D-1907)）一次性从 src 删除，
 * 现 src 内 0 命中 ⇒ 本清单是**墓碑**：期望计数恒 = 0，作用是「旧 id 不得复活」这条回归。
 * task-24 复核口径：不按 id 逐个裁撤（六个同属一个退役提交，只删其中一颗会让清单既不全也不一致），
 * 改为在 ⑤F5' 里**同时**补正向锚点「唯一开合入口 workspace-dock-toggle = 1」——
 * 墓碑门挡不住「换一套新图标簇回来」，正向锚点挡得住（见 :1394 附近断言）。
 * 判据只数这六个精确 id：前缀 workspace-toolbar-* 不能当口径 —— 它同时命中 3 个移动态控件
 * （WorkspaceToolbar.vue:121 files-mobile / :132 new-chat-mobile / :147 more-mobile，父容器 :100-103 带 md:hidden）
 * 与 FileTreePanel.vue:367 面板内折叠钮（workspace-toolbar-toggle-tree），DOM 恒 ≥4 个 ⇒ 前缀计数门恒红，
 * 红的是选择器口径而不是产品；:visible 过滤同样会红（file-tree 面板展开时折叠钮本来就可见，FileTreePanel.vue:365-375）。
 */
export const RETIRED_PANEL_ICON_IDS = [
    "workspace-toolbar-files",
    "workspace-toolbar-code",
    "workspace-toolbar-changes",
    "workspace-toolbar-monitor",
    "workspace-toolbar-members",
    "workspace-toolbar-delegation",
];
/** 六 id 的 locator 选择器（⑤F5' 判据用；与 evaluate 里的 rect 读数同源，避免两处清单漂移）。 */
export const RETIRED_PANEL_ICON_SELECTOR = RETIRED_PANEL_ICON_IDS.map(
    (id) => `[data-testid="${id}"]`,
).join(",");

export const VIEWPORTS = [
    { name: "1920x1080", width: 1920, height: 1080 },
    { name: "1440x900", width: 1440, height: 900 },
    { name: "1600x900", width: 1600, height: 900 },
] as const;

/** 宽屏可选档（UI_BASELINE_WIDE=1 才注册）：2560 只验同一套 6 类断言，不进 D-1907 的 3 档默认门 */
export const WIDE_VIEWPORTS = [{ name: "2560x1440", width: 2560, height: 1440 }] as const;

/** D1/D2 统一口径 testid（D-1907 rev3 目标态；task-101 的 S1 落地前产品侧不存在 ⇒ 断言应红）。
 *  旧键 dock-open 本轮**不得删**：它是现状读数来源，删掉会同时失去改前/改后对比。 */
export const DOCK_TOGGLE_TESTID = "workspace-dock-toggle";
export const DOCK_TOGGLE_LEGACY_TESTID = "dock-open";
/** E1 区头动作簇最小命中区（D-1907 C：动作簇 ≥32×32；恒常动作下限仍是 HIT_MIN_PX = 28） */
export const ACTION_CLUSTER_MIN_PX = 32;
/**
 * ⑥ **浮层菜单行**（`role=menuitem`）命中区下限（task-149，Lead 2026-11-20 裁定）。
 *
 * <p><b>为什么不套上面那两条</b>：`HIT_MIN_PX` / `ACTION_CLUSTER_MIN_PX` 是**常驻 chrome 的
 * 可点面积门**（防图标退化成 1×1 点不到）；下拉菜单行不是常驻动作，套同一阈值测的是另一件事
 * （触摸目标尺寸），本项目没有该 D 级口径 —— shadcn/reka 菜单行默认行高 ~28px，真机实测
 * 27.7px 属 border-box 级差，不是产品缺口。20px = 鼠标可稳定命中的下限，120px 保证不是窄条。
 */
export const MENU_ROW_MIN_HEIGHT_PX = 20;
export const MENU_ROW_MIN_WIDTH_PX = 120;
/**
 * ⑥ 导航面板**让位门**（task-158 口径修正）。
 *
 * <p>D-1829 的舒适线（`useWorkspaceLayout.ts` `computeWorkbenchSqueeze`，MAIN_COMFORT_MIN_WIDTH = 720）
 * 在 **1440 档**会把导航面板收成 rail（56px + 1px 边框 ≈ 57.03；`WorkspaceWorkbench.vue:531` 记录了
 * 2026-11-17 ui-41 的同档实测 57.03）。这是产品既定行为，不是缺陷。</p>
 *
 * <p>面板收成 rail 之后 `sidebar-new-chat` / `sidebar-session-search` 等**面板内动作压根没渲染**
 * （boundingBox 全 0），于是「常驻可见」类断言在 1440 档量的是一个不存在的对象：2026-11-20 基线里
 * ⑥E1a ×2 / ⑥E1' ×2 全部**只红在 1440**，52 与 56 的跑间差（E1a 0→2）也是同一原因。</p>
 *
 * <p>判据因此分形态：**面板展开态**量面板内动作（原判据一条不删）；**让位态**只钉「让位形态本身」
 * （折叠条 + 展开按钮），形态切换另有 ⑥E2 专门判 rail。</p>
 */
export const NAV_YIELD_MAX_PX = 100;
/** A2 带层扫描容差：Σ(chromeBands.h) 与 chromeHeight 之差超此值即视为扫描被截断 */
export const BAND_SCAN_TOLERANCE_PX = 1;

/**
 * 首屏就位探针预算（task-19）。
 *
 * <p>真栈冷启首屏 P95≈12s，超过 Playwright 单 action 10s 上限（scripts/check-e2e-timeouts.mjs 的
 * ACTION_CAP_MS），所以这里**不抬 `timeout:` 字面量**，而是把等待拆成「短步探针 + 显式 deadline」：
 * 每步 ≤5s，命中即返回（稳态 1–2 帧就出现），到 deadline 才判未就位。</p>
 */
export const READY_PROBE_STEP_MS = 5_000;
export const SESSION_SURFACE_DEADLINE_MS = 20_000;
export const CHAT_INPUT_DEADLINE_MS = 15_000;

export const THEMES = ["light", "dark"] as const;
export type Theme = (typeof THEMES)[number];

export interface Rect {
    x: number;
    y: number;
    w: number;
    h: number;
}

export interface Band {
    key: string;
    fromY: number;
    h: number;
}

export interface ComposerRow {
    tid: string | null;
    h: number;
    w: number;
}

export interface LayoutReading {
    viewport: { w: number; h: number };
    theme: string;
    themeStorage: string | null;
    contentTop: number | null;
    content: Rect | null;
    bands: Band[];
    /** 顶带（已排除 chat 列内行与运行态横幅） */
    chromeBands: Band[];
    chromeEnd: number;
    chromeHeight: number;
    chromeNotice: number;
    /** ①A2 口径（task-120）：chrome 区内**有主像素**（命中 data-testid / role=tablist 的 raw 段，含 ≤4px 碎片）的覆盖和，按 chromeEnd 截断后扣掉运行态横幅 */
    chromeCoverage: number;
    /** 被 `to - from > 4` 判据丢弃的 ≤4px 碎片（只统计 chrome 区内、非排除键），供诊断 */
    chromeSlivers: Band[];
    /** chrome 区内只命中裸标签（无 data-testid / role）的段：它们不计入 chromeCoverage，红时用来指出「哪一段没有主」 */
    chromeUnattributed: Band[];
    composer: Rect | null;
    /** composer 与视口求交后的可见高度：「横幅不得压缩 composer 可视高度」的观测值 */
    composerVisibleH: number | null;
    /** 内层内容盒（max-w-4xl = 896）：外框是主列全宽，居中/死区只能用这一层算（B3） */
    composerInner: Rect | null;
    composerRows: ComposerRow[];
    column: Rect | null;
    /** 主列（workspace-main）：B3 居中断言的参照（audit-1 采样有 0 值异常，用前必须校验 w>0） */
    main: Rect | null;
    input: Rect | null;
    dockOpen: number;
    /** 首个 dock-open 的矩形（rev5：要在顶栏右侧常驻区） */
    dockOpenRect: Rect | null;
    /** 首个 dock-open 是否落在右栏 DOM 子树内（rev5 要求 false；无控件时为 null） */
    dockOpenInRightPanel: boolean | null;
    rightTabs: number;
    /** 展开态判据之二：页面上 aria-pressed=true 的控件数（D-1907 rev3 的唯一开合图标） */
    ariaPressedTrue: number;
    /** 顶部仍可见的六面板图标 testid（D-1907 rev3 要求为 0） */
    visiblePanelIcons: string[];
    sidebarBox: Rect | null;
    sidebar: { newChat: Rect | null; search: Rect | null; addWs: Rect | null };
    /** 帧门结果：settled=false 表示 8s 未收敛、已强制定格（读数必须标注） */
    frameGate: { settled: boolean; forcedShots: number; finishedByForce: number };
}

/** ⑤ 读数的落盘形态（record 与断言共用，加字段只改这一处） */
export interface DockReading {
    collapsed: boolean;
    openControlHit: number;
    opened: boolean;
    inRightPanel?: boolean | null;
    inTopBar?: boolean | null;
    toggleCount?: number;
    togglePressedCount?: number;
    pressedBefore?: string | null;
    pressedAfter?: string | null;
    railCount?: number;
    panelIconCount?: number;
    staysOpen?: boolean;
}

export interface FocusLayer {
    tid: string | null;
    tag: string;
    borderTop: string;
    borderWidthPx: number;
    outline: string;
    focusWithin: boolean;
    boxShadow: string;
    ringLayers: number;
}

export interface FocusReading {
    presses: number;
    activeTid: string | null;
    activeTag: string | null;
    chain: (FocusLayer | null)[];
}

export interface NewChatAnchorReading {
    scrollTopBefore: number;
    scrollTop: number;
    frames: number;
    stable: boolean;
    container: Rect | null;
    newChat: Rect | null;
    firstRow: Rect | null;
}

export interface SessionsCountReading {
    headerCount: number;
    countText: string | null;
    countParsed: number | null;
    rows: number;
    containerPresent: boolean;
    scrollTop: number;
    frames: number;
    stable: boolean;
}

export interface BaselineRecord {
    viewport: string;
    theme: Theme;
    layout: LayoutReading;
    focus: FocusReading | null;
    dock: DockReading | null;
}

export interface BaselineViewport {
    name: string;
    width: number;
    height: number;
}

export interface BaselineViewportContext {
    page: Page;
    theme: Theme;
    testInfo: TestInfo;
    vp: BaselineViewport;
    tag: string;
    layout: LayoutReading;
}

/**
 * 把 computed backgroundColor 解析成 alpha。
 * 兼容四种真实取值：`rgb(…)`（α=1）、`rgba(r,g,b,a)`、`oklab(… / 0.3)` / `oklch(… / 0.3)`（斜杠后是 α）、
 * `transparent`（α=0）。Tailwind 的 `bg-muted/30` 编译成 oklab 斜杠形态，只认 rgb 会读成 null；
 * 解析失败一律返回 null（断言侧按「读不到 α」处理，不当作 1）。
 */
export function alphaOf(color: string | null): number | null {
    if (!color) return null;
    if (color === "transparent") return 0;
    const open = color.indexOf("(");
    const close = color.lastIndexOf(")");
    if (open < 0 || close <= open) return null;
    const body = color.slice(open + 1, close);
    const slash = body.indexOf("/");
    if (slash >= 0) {
        const alpha = Number.parseFloat(body.slice(slash + 1));
        return Number.isFinite(alpha) ? alpha : null;
    }
    const parts = body
        .split(",")
        .map((part) => part.trim())
        .filter((part) => part.length > 0);
    if (parts.length === 0) return null;
    if (parts.length < 4) return 1;
    const alpha = Number.parseFloat(parts[3]);
    return Number.isFinite(alpha) ? alpha : null;
}

export function unique(values: string[]): string[] {
    return Array.from(new Set(values));
}

export function fmt(value: number | null | undefined, digits = 1): string {
    if (value === null || value === undefined) return "n/a";
    return value.toFixed(digits);
}

export function fmtRect(rect: Rect | null): string {
    if (!rect) return "n/a";
    return `${fmt(rect.w)}×${fmt(rect.h)} @(${fmt(rect.x)},${fmt(rect.y)})`;
}

export function describeBands(bands: Band[]): string {
    return bands.map((band) => `${band.key}@${band.fromY}+${band.h}`).join(" / ");
}
