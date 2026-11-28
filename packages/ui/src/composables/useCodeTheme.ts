import { readonly, ref, type Ref } from "vue";
import { NAMED_CODE_THEME_IDS, type NamedCodeThemeId } from "./codeThemes";

/**
 * task-1448：代码配色偏好（跟随主题 + 多个命名主题）。
 *
 * <p>存储是**客户端偏好**，与 `theme`（明暗）和 `color-scheme`（5 套 base color）正交；
 * 沿用 `xihe-*` 前缀的裸字符串键（与 `xihe-theme` 同族），不写 CP 配置。CodeMirror 的
 * 装载点只有一个（`useCodeMirror`），所以读取函数必须从模块级单例取值，保证设置页切换后
 * 新挂载的编辑器与设置页选项同源。</p>
 */
export const CODE_THEME_STORAGE_KEY = "xihe-code-theme";
export const CODE_FONT_STORAGE_KEY = "xihe-code-font";

export type CodeThemePreference = "follow" | NamedCodeThemeId;
export const CODE_THEME_IDS = ["follow", ...NAMED_CODE_THEME_IDS] as const;

const DEFAULTS: CodeThemePreference = "follow";

export type CodeFontPreference = "system" | "cascadia" | "jetbrains" | "consolas";
export const CODE_FONT_IDS = ["system", "cascadia", "jetbrains", "consolas"] as const;

const DEFAULT_CODE_FONT: CodeFontPreference = "system";

/**
 * 代码字体栈。每个预设都把「已安装才命中」的字族排在前面，最后一定落到 monospace；
 * `system` 按用户要求依次尝试 Cascadia Code → JetBrains Mono → Consolas → Menlo。
 */
export const CODE_FONT_STACKS: Record<CodeFontPreference, string> = {
    system: '"Cascadia Code", "JetBrains Mono", Consolas, Menlo, ui-monospace, SFMono-Regular, monospace',
    cascadia:
        '"Cascadia Code", "Cascadia Mono", "JetBrains Mono", Consolas, ui-monospace, monospace',
    jetbrains:
        '"JetBrains Mono", "Cascadia Code", Consolas, Menlo, ui-monospace, SFMono-Regular, monospace',
    consolas: 'Consolas, "Cascadia Code", "JetBrains Mono", ui-monospace, monospace',
};

export const CODE_FONT_CSS_VAR = "--xh-code-font";

export function isCodeThemePreference(value: unknown): value is CodeThemePreference {
    return typeof value === "string" && (CODE_THEME_IDS as readonly string[]).includes(value);
}

export function isCodeFontPreference(value: unknown): value is CodeFontPreference {
    return typeof value === "string" && (CODE_FONT_IDS as readonly string[]).includes(value);
}

/**
 * task-1448：旧三档一次性映射（不留双分支）。`light` / `dark` 分别落到 GitHub 浅/深，
 * 读到时立刻写回新值 ⇒ cmTheme 永远只认新集合。
 */
const LEGACY_CODE_THEME_MAP: Record<string, CodeThemePreference> = {
    follow: "follow",
    light: "githubLight",
    dark: "githubDark",
};

function storage(): Storage | null {
    try {
        return typeof localStorage === "undefined" ? null : localStorage;
    } catch {
        return null;
    }
}

/** 读盘侧：脏值 / 读失败一律回落 `follow`（不把坏偏好带进编辑器）。 */
export function readCodeThemePreference(): CodeThemePreference {
    const store = storage();
    if (!store) return DEFAULTS;
    try {
        const raw = store.getItem(CODE_THEME_STORAGE_KEY);
        if (raw !== null && raw in LEGACY_CODE_THEME_MAP) {
            const mapped = LEGACY_CODE_THEME_MAP[raw];
            if (mapped !== raw) store.setItem(CODE_THEME_STORAGE_KEY, mapped);
            return mapped;
        }
        return isCodeThemePreference(raw) ? raw : DEFAULTS;
    } catch {
        return DEFAULTS;
    }
}

const current: Ref<CodeThemePreference> = ref(readCodeThemePreference());

/** 读盘侧：脏值 / 读失败一律回落系统推荐栈。 */
export function readCodeFontPreference(): CodeFontPreference {
    const store = storage();
    if (!store) return DEFAULT_CODE_FONT;
    try {
        const raw = store.getItem(CODE_FONT_STORAGE_KEY);
        return isCodeFontPreference(raw) ? raw : DEFAULT_CODE_FONT;
    } catch {
        return DEFAULT_CODE_FONT;
    }
}

/** 字体通过根节点 CSS 变量投影，已挂载的 CodeMirror 也会即时换栈，不需要重建视图。 */
function applyCodeFont(preference: CodeFontPreference): void {
    if (typeof document === "undefined") return;
    document.documentElement.style.setProperty(CODE_FONT_CSS_VAR, CODE_FONT_STACKS[preference]);
}

const currentFont: Ref<CodeFontPreference> = ref(readCodeFontPreference());
applyCodeFont(currentFont.value);

export function useCodeTheme() {
    function setCodeTheme(value: CodeThemePreference): void {
        if (current.value === value) return;
        current.value = value;
        const store = storage();
        if (!store) return;
        try {
            store.setItem(CODE_THEME_STORAGE_KEY, value);
        } catch {
            // 偏好写失败不影响当前会话内的选择；下次刷新回落默认值。
        }
    }

    function setCodeFont(value: CodeFontPreference): void {
        if (currentFont.value === value) return;
        currentFont.value = value;
        applyCodeFont(value);
        const store = storage();
        if (!store) return;
        try {
            store.setItem(CODE_FONT_STORAGE_KEY, value);
        } catch {
            // 偏好写失败不影响当前会话内的选择；下次刷新回落默认值。
        }
    }

    return {
        codeTheme: readonly(current) as Readonly<Ref<CodeThemePreference>>,
        setCodeTheme,
        codeFont: readonly(currentFont) as Readonly<Ref<CodeFontPreference>>,
        setCodeFont,
    };
}
