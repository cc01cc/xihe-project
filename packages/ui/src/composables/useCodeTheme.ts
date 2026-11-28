import { readonly, ref, type Ref } from "vue";

/**
 * task-1433：代码配色偏好（跟随主题 / 中性浅色 / 中性深色）。
 *
 * <p>存储是**客户端偏好**，与 `theme`（明暗）和 `color-scheme`（5 套 base color）正交；
 * 沿用 `xihe-*` 前缀的裸字符串键（与 `xihe-theme` 同族），不写 CP 配置。CodeMirror 的
 * 装载点只有一个（`useCodeMirror`），所以读取函数必须从模块级单例取值，保证设置页切换后
 * 新挂载的编辑器与设置页选项同源。</p>
 */
export const CODE_THEME_STORAGE_KEY = "xihe-code-theme";

export type CodeThemePreference = "follow" | "light" | "dark";

const DEFAULTS: CodeThemePreference = "follow";

export function isCodeThemePreference(value: unknown): value is CodeThemePreference {
    return value === "follow" || value === "light" || value === "dark";
}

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
        return isCodeThemePreference(raw) ? raw : DEFAULTS;
    } catch {
        return DEFAULTS;
    }
}

const current: Ref<CodeThemePreference> = ref(readCodeThemePreference());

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

    return {
        codeTheme: readonly(current) as Readonly<Ref<CodeThemePreference>>,
        setCodeTheme,
    };
}
