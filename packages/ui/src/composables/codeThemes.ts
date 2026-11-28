/**
 * task-1448：命名代码高亮主题目录（`@uiw/codemirror-themes-all`，MIT）。
 *
 * <p>一个包收齐 `@uiw/codemirror-theme-*` 的命名主题，避免为每个主题各加一条直接依赖。
 * 这里只做**选择表**：id、展示名、CM6 扩展、三色试色预览；主题色板由上游维护，不在本仓复制。</p>
 *
 * <p>展示名用主题原名（品牌名中英同形）；只有「跟随主题」走 i18n。</p>
 */
import type { Extension } from "@codemirror/state";
import {
    defaultSettingsDracula,
    defaultSettingsGithubDark,
    defaultSettingsGithubLight,
    defaultSettingsMonokai,
    defaultSettingsNord,
    defaultSettingsSolarizedDark,
    defaultSettingsSolarizedLight,
    defaultSettingsVscodeDark,
    defaultSettingsVscodeLight,
    dracula,
    githubDark,
    githubLight,
    monokai,
    nord,
    solarizedDark,
    solarizedLight,
    vscodeDark,
    vscodeLight,
} from "@uiw/codemirror-themes-all";

export const NAMED_CODE_THEME_IDS = [
    "githubLight",
    "githubDark",
    "vscodeLight",
    "vscodeDark",
    "dracula",
    "monokai",
    "nord",
    "solarizedLight",
    "solarizedDark",
] as const;

export type NamedCodeThemeId = (typeof NAMED_CODE_THEME_IDS)[number];

export interface CodeThemePreview {
    background: string;
    foreground: string;
    accent: string;
}

export interface NamedCodeTheme {
    id: NamedCodeThemeId;
    label: string;
    theme: Extension;
    preview: CodeThemePreview;
}

function preview(settings: {
    background?: string;
    foreground?: string;
    caret?: string;
    selection?: string;
}): CodeThemePreview {
    return {
        background: settings.background ?? "transparent",
        foreground: settings.foreground ?? "currentColor",
        accent: settings.caret ?? settings.selection ?? settings.foreground ?? "currentColor",
    };
}

export const NAMED_CODE_THEMES: Record<NamedCodeThemeId, NamedCodeTheme> = {
    githubLight: {
        id: "githubLight",
        label: "GitHub Light",
        theme: githubLight,
        preview: preview(defaultSettingsGithubLight),
    },
    githubDark: {
        id: "githubDark",
        label: "GitHub Dark",
        theme: githubDark,
        preview: preview(defaultSettingsGithubDark),
    },
    vscodeLight: {
        id: "vscodeLight",
        label: "VS Code Light",
        theme: vscodeLight,
        preview: preview(defaultSettingsVscodeLight),
    },
    vscodeDark: {
        id: "vscodeDark",
        label: "VS Code Dark",
        theme: vscodeDark,
        preview: preview(defaultSettingsVscodeDark),
    },
    dracula: {
        id: "dracula",
        label: "Dracula",
        theme: dracula,
        preview: preview(defaultSettingsDracula),
    },
    monokai: {
        id: "monokai",
        label: "Monokai",
        theme: monokai,
        preview: preview(defaultSettingsMonokai),
    },
    nord: {
        id: "nord",
        label: "Nord",
        theme: nord,
        preview: preview(defaultSettingsNord),
    },
    solarizedLight: {
        id: "solarizedLight",
        label: "Solarized Light",
        theme: solarizedLight,
        preview: preview(defaultSettingsSolarizedLight),
    },
    solarizedDark: {
        id: "solarizedDark",
        label: "Solarized Dark",
        theme: solarizedDark,
        preview: preview(defaultSettingsSolarizedDark),
    },
};

export const NAMED_CODE_THEME_LIST: readonly NamedCodeTheme[] = NAMED_CODE_THEME_IDS.map(
    (id) => NAMED_CODE_THEMES[id],
);
