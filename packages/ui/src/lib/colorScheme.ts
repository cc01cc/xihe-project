/**
 * 配色方案开关（**统一用 shadcn-vue 官方 5 个
 * base color，禁止自行调色**）。
 *
 * 五个方案 = 官方 `components.json → tailwind.baseColor` 的全集
 * （`neutral / gray / slate / stone / zinc`），取值来自
 * `https://www.shadcn-vue.com/r/colors/<base>.json` 的 `cssVarsV4`，原样落在
 * `styles/themes/color-shadcn-<base>.css`；唯一偏离官方值的是 `--ring` / `--sidebar-ring`
 * （官方值对 `--background` 实测 2.58–2.63:1 < WCAG 3:1，改用 `--primary`，见各文件内注释）。
 *
 * 与 `visualVariant.ts`（A/C 视觉语言覆盖：密度/圆角/字号）是**两条正交的轴**：
 * 本文件只管颜色 token，不碰字号与几何；两者可同时生效（`?variant=a&color=slate`）。
 *
 * 状态存在哪里：
 * - 生效面 = `<html data-xh-color="<scheme>">`（**恒被设置**，包括默认方案 —— 属性即当前值，
 *   便于 devtools 与 E2E 直接读，不再有"没有属性 = 默认"的隐式态）；
 * - 持久面 = localStorage `xihe-color-scheme`（**只存 5 值裸字符串**）；
 * - 明暗仍由 `useTheme` 的 `xihe-theme` 独占（`<html class="dark">`），本文件不读不写。
 *
 * 读侧口径（与 `stores/settings.ts#sanitizeStoredTheme` 同族）：合法值（忽略大小写与首尾空白）
 * 原样生效；其余 —— 历史候选值 `c1` / `c2` / `c2′` / `c3`、清除值 `default` / `off` / `none`、
 * 其它未知串 —— 一律回落 {@link DEFAULT_COLOR_SCHEME}。不报错、不抛异常、
 * **不迁移也不回写旧键**：未知值就是没选过。
 */

export const COLOR_SCHEME_STORAGE_KEY = "xihe-color-scheme";
export const COLOR_SCHEME_ATTRIBUTE = "data-xh-color";

/** 官方 5 个 base color（`components.json → tailwind.baseColor` 的全集，顺序即选择器顺序）。 */
export const COLOR_SCHEMES = ["neutral", "gray", "slate", "stone", "zinc"] as const;
export type ColorScheme = (typeof COLOR_SCHEMES)[number];

/**
 * 默认方案 —— **单一常量**：用户看完五个方案后圈定哪个，只改这一行（以及
 * `components.json` 的 `tailwind.baseColor`，二者必须一致）。别在组件里另写默认值。
 */
export const DEFAULT_COLOR_SCHEME: ColorScheme = "gray";

export function isColorScheme(value: string | null | undefined): value is ColorScheme {
    return typeof value === "string" && (COLOR_SCHEMES as readonly string[]).includes(value);
}

/**
 * 把任意持久化/URL 串归一化成 5 个方案之一。纯函数：不读全局、不写存储。
 * 合法值（忽略大小写与首尾空白）原样返回，其余一律回落 {@link DEFAULT_COLOR_SCHEME}。
 */
export function normalizeColorScheme(raw: string | null | undefined): ColorScheme {
    const value = (raw ?? "").trim().toLowerCase();
    return isColorScheme(value) ? value : DEFAULT_COLOR_SCHEME;
}

/**
 * 解析 URL `?color=` 一次性覆盖（截图/对比入口，不持久化）。`search` 传 `location.search`。
 * 未知值返回 `null`（= 忽略参数、用持久化值），旧候选值同样返回 `null`：旧链接不该把界面
 * 拉回已下线的调色板。
 */
export function resolveColorScheme(search: string): ColorScheme | null {
    const fromQuery = new URLSearchParams(search).get("color")?.trim().toLowerCase() ?? "";
    return isColorScheme(fromQuery) ? fromQuery : null;
}

/** 把方案投影到 `<html data-xh-color>`。传 `null` 即移除属性（= 落 `:root` 的 neutral token；
 *  产品默认由 {@link DEFAULT_COLOR_SCHEME} 显式设置，不依赖移除属性）。 */
export function applyColorScheme(scheme: ColorScheme | null): void {
    if (typeof document === "undefined") return;
    const root = document.documentElement;
    if (scheme) root.setAttribute(COLOR_SCHEME_ATTRIBUTE, scheme);
    else root.removeAttribute(COLOR_SCHEME_ATTRIBUTE);
}

function readStorage(): string | null {
    try {
        if (typeof localStorage === "undefined") return null;
        return localStorage.getItem(COLOR_SCHEME_STORAGE_KEY);
    } catch {
        // Storage 可能抛（隐私模式/配额/策略）：读不到就当没存过，不影响本次渲染。
        return null;
    }
}

function writeStorage(scheme: ColorScheme): void {
    try {
        if (typeof localStorage === "undefined") return;
        localStorage.setItem(COLOR_SCHEME_STORAGE_KEY, scheme);
    } catch {
        // 写失败不阻断交互：本次会话仍生效（属性已设置），只是下次启动回默认。
    }
}

/** 读持久化方案（已归一化，但不回写、不投影 —— 纯读，便于测试）。 */
export function getStoredColorScheme(): ColorScheme {
    return normalizeColorScheme(readStorage());
}

/**
 * 用户在设置里选了方案：持久化 + 立即生效。返回归一化后的值（供调用方回显）。
 * 传非 5 值不会报错：未知值回落默认后照常落库（写侧只允许 5 值裸字符串）。
 */
export function setStoredColorScheme(value: string): ColorScheme {
    const scheme = normalizeColorScheme(value);
    writeStorage(scheme);
    applyColorScheme(scheme);
    return scheme;
}

/**
 * 启动钩子：`main.ts` 在挂载前调用，保证首屏就是最终配色（无闪烁）。优先级：
 * 1. URL `?color=<5 值>`（一次性、不持久化）；
 * 2. localStorage（只认 5 值；未知值回落默认，**不回写**）；
 * 3. `DEFAULT_COLOR_SCHEME`。
 * 返回实际生效的方案，便于诊断日志与测试断言。
 */
export function initColorScheme(): ColorScheme {
    const search = typeof location === "undefined" ? "" : location.search;
    const fromQuery = resolveColorScheme(search);
    if (fromQuery) {
        applyColorScheme(fromQuery);
        return fromQuery;
    }

    const scheme = normalizeColorScheme(readStorage());
    applyColorScheme(scheme);
    return scheme;
}
