/**
 * task-1534：空白页签选择器的**快捷键注册表**。
 *
 * <p>三条硬规则：</p>
 * <ol>
 *   <li>**一个键位只能属于一个面板**。注册时撞车 ⇒ 直接抛错（`PanelShortcutConflictError`），
 *       不做「后者覆盖前者」的静默合并 —— 静默覆盖的症状是「标注写着 F，按下开的是另一个面板」，
 *       用户没有任何线索可循（与 `containerTabNav` 那次「静默 no-op 与未实现不可区分」同源）。</li>
 *   <li>**已被别处占用的键位算冲突**。页签行的 `Ctrl+Alt+Arrow*`（`D-1600`）与编辑器的
 *       `Ctrl+Alt+ArrowUp/Down`（CodeMirror `addCursorAbove/Below`）在 `RESERVED_ACCELERATORS` 里登记，
 *       面板再去抢会在注册期就红。</li>
 *   <li>**标注即事实**。展示的字符串与匹配用的键位由同一个条目派生
 *       （`accelerator = 修饰键 + KeyboardEvent.code`，`label` 是它的人读形态），不手写第二份文案。</li>
 * </ol>
 *
 * <p>纯函数、零 DOM：匹配的是 `KeyboardEvent` 的最小字段切片，可在无浏览器环境下复算。</p>
 */
import { logger } from "../../../lib/logger";

/** 规范化的组合键描述：`code` 用 `KeyboardEvent.code`（与键盘布局无关）。 */
export interface PanelShortcut {
    readonly view: string;
    readonly code: string;
    readonly label: string;
}

export class PanelShortcutConflictError extends Error {
    constructor(message: string) {
        super(message);
        this.name = "PanelShortcutConflictError";
    }
}

/**
 * 别处已占用的 `Ctrl+Alt+*`（值只需与注册表可比对，不参与渲染）。
 * 这里宁可显式登记，也不要「两条路径抢同一个键、后注册者赢」。
 */
export const RESERVED_ACCELERATORS: readonly string[] = [
    // 容器页签行的跨组移动键（`lib/containerTabNav.ts` / `D-1600`）。
    "Ctrl+Alt+ArrowLeft",
    "Ctrl+Alt+ArrowRight",
    "Ctrl+Alt+ArrowDown",
    // CodeMirror defaultKeymap 的 addCursorAbove/Below（焦点在编辑器时归编辑器）。
    "Ctrl+Alt+ArrowUp",
];

const MODIFIER_ORDER = ["Ctrl", "Alt", "Shift", "Meta"] as const;

/** `code` → 人读键名（只覆盖本卡用到的值；未收录的原样回显，不猜）。 */
const KEY_LABELS: Readonly<Record<string, string>> = {
    ArrowLeft: "←",
    ArrowRight: "→",
    ArrowUp: "↑",
    ArrowDown: "↓",
};

function keyLabel(code: string): string {
    if (KEY_LABELS[code]) return KEY_LABELS[code];
    const letter = /^Key([A-Z])$/.exec(code);
    if (letter) return letter[1];
    const digit = /^Digit(\d)$/.exec(code);
    if (digit) return digit[1];
    return code;
}

/** `["Ctrl","Alt"] + "KeyF"` → `Ctrl+Alt+F`。 */
export function acceleratorLabel(modifiers: readonly string[], code: string): string {
    return [
        ...MODIFIER_ORDER.filter((modifier) => modifiers.includes(modifier)),
        keyLabel(code),
    ].join("+");
}

/**
 * 规范化的**比对键**：修饰键 + `KeyboardEvent.code`（`Ctrl+Alt+KeyF`）。
 *
 * <p>必须与展示用的 `acceleratorLabel`（`Ctrl+Alt+F`）分开：注册表若拿人读标签当索引，
 * 匹配端拼出来的 `Ctrl+Alt+KeyF` 永远查不到 —— 症状正是「标注在、按下没反应」，
 * 且控制台一片安静（`[实测]`：本卡第一次取证就在这里 10s 超时）。</p>
 */
export function acceleratorKey(modifiers: readonly string[], code: string): string {
    return [...MODIFIER_ORDER.filter((modifier) => modifiers.includes(modifier)), code].join("+");
}

export interface PanelShortcutDeclaration {
    readonly view: string;
    readonly modifiers: readonly string[];
    readonly code: string;
}

/**
 * 注册表：按声明顺序求值，任何重复（含与保留键位重复）⇒ 抛错。
 *
 * 返回的是 `Map<accelerator, shortcut>` + 面板 → 快捷键的双向索引，
 * 组件只读它，不再各写一份键位表。
 */
export interface PanelShortcutRegistry {
    readonly byView: ReadonlyMap<string, PanelShortcut>;
    readonly byAccelerator: ReadonlyMap<string, PanelShortcut>;
}

/** 与注册表同源的键位声明（唯一一份；组件与匹配函数都读它）。 */
export const PANEL_SHORTCUT_DECLARATIONS: readonly PanelShortcutDeclaration[] = [
    { view: "files", modifiers: ["Ctrl", "Alt"], code: "KeyF" },
    { view: "code", modifiers: ["Ctrl", "Alt"], code: "KeyE" },
    { view: "changes", modifiers: ["Ctrl", "Alt"], code: "KeyH" },
    { view: "monitor", modifiers: ["Ctrl", "Alt"], code: "KeyM" },
    { view: "members", modifiers: ["Ctrl", "Alt"], code: "KeyB" },
    { view: "delegation", modifiers: ["Ctrl", "Alt"], code: "KeyW" },
    { view: "session-config", modifiers: ["Ctrl", "Alt"], code: "KeyS" },
];

/**
 * 建表结果：`registry` 可用于绑定，`conflicts` 是**被拒绝的声明**（含原因）。
 *
 * <p>为什么不直接让冲突冒到模块顶层：那会让一次键位撞车白屏整个工作台，代价和缺陷不成比例。
 * 但也**绝不静默覆盖**：冲突的那条声明被丢掉（先到先得），并把错误打到控制台/日志，
 * 同时由选择器把「未绑定的键位」显示成空而不是显示一个按下去没反应的假标注。</p>
 */
export interface PanelShortcutBuild {
    readonly registry: PanelShortcutRegistry;
    readonly conflicts: readonly string[];
}

export function buildPanelShortcutRegistry(
    declarations: readonly PanelShortcutDeclaration[],
): PanelShortcutBuild {
    const reserved = new Set(RESERVED_ACCELERATORS);
    const conflicts: string[] = [];
    const byView = new Map<string, PanelShortcut>();
    const byAccelerator = new Map<string, PanelShortcut>();
    for (const declaration of declarations) {
        const accelerator = acceleratorKey(declaration.modifiers, declaration.code);
        // 占用判定直接用两张索引表（不再有第二份 used* 集合可与之走神）。
        const clash = byAccelerator.get(accelerator);
        const reason = reserved.has(accelerator)
            ? `E_PANEL_SHORTCUT_RESERVED ${declaration.view} 抢了别处占用的 ${accelerator}`
            : clash
              ? `E_PANEL_SHORTCUT_CONFLICT ${accelerator}：${clash.view} 已占用，丢弃 ${declaration.view}`
              : byView.has(declaration.view)
                ? `E_PANEL_SHORTCUT_DUPLICATE_VIEW ${declaration.view} 被登记了两次`
                : null;
        if (reason !== null) {
            conflicts.push(reason);
            logger.error("Panel keyboard shortcut conflict", reason);
            continue;
        }
        const shortcut: PanelShortcut = {
            view: declaration.view,
            code: declaration.code,
            // 标签是同一份声明的另一面（不是第二处键位来源）。
            label: acceleratorLabel(declaration.modifiers, declaration.code),
        };
        byAccelerator.set(accelerator, shortcut);
        byView.set(declaration.view, shortcut);
    }
    return { registry: { byView, byAccelerator }, conflicts };
}

/**
 * 严格建表：任何冲突直接抛 `PanelShortcutConflictError`。
 * 供选型期/断言用（应用启动走容错版，不让一次撞车白屏整个工作台）。
 */
export function createPanelShortcutRegistry(
    declarations: readonly PanelShortcutDeclaration[],
): PanelShortcutRegistry {
    const { registry, conflicts } = buildPanelShortcutRegistry(declarations);
    if (conflicts.length > 0) throw new PanelShortcutConflictError(conflicts[0]);
    return registry;
}

/**
 * 应用级唯一注册表。未登记的 view ⇒ 没有快捷键（磁贴与列表行都不显示键位，
 * 而不是显示一个按下去没反应的假标注）。
 */
export const PANEL_SHORTCUT_BUILD: PanelShortcutBuild = buildPanelShortcutRegistry(
    PANEL_SHORTCUT_DECLARATIONS,
);

export const PANEL_SHORTCUTS: PanelShortcutRegistry = PANEL_SHORTCUT_BUILD.registry;

/** 冲突清单（供诊断/证据读取；正常恒空）。 */
export const PANEL_SHORTCUT_CONFLICTS: readonly string[] = PANEL_SHORTCUT_BUILD.conflicts;

export function panelShortcutOf(view: string): PanelShortcut | null {
    return PANEL_SHORTCUTS.byView.get(view) ?? null;
}

export interface PanelShortcutKeyEvent {
    readonly code: string;
    readonly ctrlKey: boolean;
    readonly altKey: boolean;
    readonly shiftKey: boolean;
    readonly metaKey: boolean;
}

/** 命中判定：本注册表只用「Ctrl+Alt+键」这一族，其余修饰键组合一律不抢。 */
export function matchPanelShortcut(event: PanelShortcutKeyEvent): PanelShortcut | null {
    if (!event.ctrlKey || !event.altKey || event.shiftKey || event.metaKey) return null;
    return PANEL_SHORTCUTS.byAccelerator.get(`Ctrl+Alt+${event.code}`) ?? null;
}

/**
 * 装上全局键位监听（工作台挂载期间有效）。
 *
 * 只在**命中且调用方真的打开了面板**时 `preventDefault`：没打开（容器满、移动壳没有 dock）
 * 就不该吞掉按键，否则浏览器/别处的绑定会被一个 no-op 抢走。
 */
export function installPanelShortcuts(onOpen: (view: string) => boolean): () => void {
    if (typeof window === "undefined") return () => {};
    const onKeydown = (event: KeyboardEvent): void => {
        if (event.defaultPrevented) return;
        const shortcut = matchPanelShortcut(event);
        if (shortcut === null) return;
        if (!onOpen(shortcut.view)) return;
        event.preventDefault();
    };
    window.addEventListener("keydown", onKeydown);
    return () => window.removeEventListener("keydown", onKeydown);
}
