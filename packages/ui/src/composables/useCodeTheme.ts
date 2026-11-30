import { computed, readonly, ref, type Ref } from "vue";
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

type SpecificCodeFontPreference = Exclude<CodeFontPreference, "system">;

/**
 * 选择顺序既用于实际 CSS 栈，也用于“首选字体未安装时回落到谁”的口径。
 * 首选项固定是用户看到的字体名；其余项只负责可解释的回落。
 */
export const CODE_FONT_CANDIDATES: Record<SpecificCodeFontPreference, readonly string[]> = {
    cascadia: ["Cascadia Code", "Cascadia Mono", "JetBrains Mono", "Consolas"],
    jetbrains: ["JetBrains Mono", "Cascadia Code", "Consolas", "Menlo"],
    consolas: ["Consolas", "Cascadia Code", "JetBrains Mono"],
};

export interface CodeFontResolution {
    /** 首选字族是否可用；`system` 表示跟随默认栈，不参与缺失判断。 */
    installed: boolean;
    /** 当前实际命中的字族；全部缺失时为 `monospace`。 */
    resolvedFamily: string;
}

const availabilityCache = new Map<string, boolean>();

/**
 * 用 canvas 的双兜底比对判断本机是否安装了某字族。
 *
 * <p>只和 `monospace` 比会把“系统默认等宽正好是 Consolas”误判为缺失；因此同一个
 * 字族分别与 `serif` / `sans-serif` 比较，两个兜底都同宽才判缺失。测试环境没有
 * canvas 时按“未知即可用”处理，避免把检测能力缺失误报成字体缺失。</p>
 */
export function isCodeFontFamilyAvailable(family: string): boolean {
    const cached = availabilityCache.get(family);
    if (cached !== undefined) return cached;
    if (typeof document === "undefined") return true;
    const canvas = document.createElement("canvas");
    const context = canvas.getContext?.("2d");
    if (!context) return true;
    const sample = "mmmmmmmmmmlliWWW";
    const measure = (stack: string): number => {
        context.font = `72px ${stack}`;
        return context.measureText(sample).width;
    };
    const quoted = `"${family.replace(/"/g, String.raw`\"`)}"`;
    const installed =
        measure(`${quoted}, serif`) !== measure("serif") ||
        measure(`${quoted}, sans-serif`) !== measure("sans-serif");
    availabilityCache.set(family, installed);
    return installed;
}

/** 纯函数，便于单测覆盖“首选缺失 → 第一个可用回落 → monospace”。 */
export function resolveCodeFont(
    preference: CodeFontPreference,
    hasFamily: (family: string) => boolean = isCodeFontFamilyAvailable,
): CodeFontResolution {
    if (preference === "system") {
        return { installed: true, resolvedFamily: "system" };
    }
    const candidates = CODE_FONT_CANDIDATES[preference];
    const primary = candidates[0]!;
    if (hasFamily(primary)) {
        return { installed: true, resolvedFamily: primary };
    }
    return {
        installed: false,
        resolvedFamily: candidates.slice(1).find((family) => hasFamily(family)) ?? "monospace",
    };
}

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
    /**
     * 预览只作为事务态存在：不写 localStorage、不投影根 CSS 变量。
     * 关闭菜单时清空，click/Enter 才把值提交给 `current*`。
     */
    const previewTheme = ref<CodeThemePreference | null>(null);
    const previewFont = ref<CodeFontPreference | null>(null);
    const previewedCodeTheme = computed(() => previewTheme.value ?? current.value);
    const previewedCodeFont = computed(() => previewFont.value ?? currentFont.value);

    function setCodeTheme(value: CodeThemePreference): void {
        previewTheme.value = null;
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
        previewFont.value = null;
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

    function previewCodeTheme(value: CodeThemePreference): void {
        previewTheme.value = value;
    }

    function previewCodeFont(value: CodeFontPreference): void {
        previewFont.value = value;
    }

    function clearCodeThemePreview(): void {
        previewTheme.value = null;
    }

    function clearCodeFontPreview(): void {
        previewFont.value = null;
    }

    return {
        codeTheme: readonly(current) as Readonly<Ref<CodeThemePreference>>,
        setCodeTheme,
        codeFont: readonly(currentFont) as Readonly<Ref<CodeFontPreference>>,
        setCodeFont,
        previewedCodeTheme,
        previewedCodeFont,
        previewCodeTheme,
        previewCodeFont,
        clearCodeThemePreview,
        clearCodeFontPreview,
    };
}
