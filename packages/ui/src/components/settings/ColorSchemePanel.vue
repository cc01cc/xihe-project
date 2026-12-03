<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Label } from "../ui/label";
import { RadioGroup, RadioGroupItem } from "../ui/radio-group";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../ui/select";
import { useColorScheme } from "../../composables/useColorScheme";
import { useTheme } from "../../composables/useTheme";
import {
    CODE_FONT_STACKS,
    resolveCodeFont,
    useCodeTheme,
    type CodeFontPreference,
    type CodeFontResolution,
    type CodeThemePreference,
} from "../../composables/useCodeTheme";
import { NAMED_CODE_THEME_LIST, type CodeThemePreview } from "../../composables/codeThemes";
import { COLOR_SCHEMES, DEFAULT_COLOR_SCHEME, type ColorScheme } from "../../lib/colorScheme";
import SettingsSectionCard from "./SettingsSectionCard.vue";

/**
 * 设置区 · 外观 · 配色方案（task-48 M2，用户 2026-11-11 裁定：统一用 shadcn-vue 官方 5 个 base color）。
 *
 * 为什么是 RadioGroup 而不是自研按钮组：单选项语义 = `<input type="radio">`，键盘方向键、
 * 焦点环、`aria-checked` 全由 reka-ui 的 `RadioGroup` 提供（本仓已 vendor，见 `components/ui/radio-group`）。
 * 备选 `ToggleGroup` 也可用，但它语义是"切换开关组"，对 5 选 1 需要自己补 `aria-checked` 语义；
 * `Select` 会把 5 个选项藏进弹层，切方案想"挨个看一眼"就得多点两下。故取 RadioGroup。
 *
 * 为什么选项里没有色块缩略图：色值只在 `styles/themes/color-shadcn-*.css` 里存在一份（官方原值），
 * 在 TS 里再复制一套 RGB/oklch 就会漂移（改了 CSS 忘了 TS，缩略图开始说谎）。所以这里只给名字，
 * 直观预览靠下方"当前方案实样"——它直接吃当前生效 token，切方案即变。
 *
 * 明暗开关同一张卡：`useTheme` 的 `xihe-theme`（light/dark/system）本来就是唯一明暗入口，
 * 只是此前没有 UI 入口；5 方案 × 明暗要能并排看，缺了它这张卡就只能看一半。
 */
const { t } = useI18n();
const { colorScheme, setColorScheme } = useColorScheme();
const { colorMode, setColorMode } = useTheme();
const {
    codeTheme,
    setCodeTheme,
    codeFont,
    setCodeFont,
    previewedCodeTheme,
    previewedCodeFont,
    previewCodeTheme,
    previewCodeFont,
    clearCodeThemePreview,
    clearCodeFontPreview,
} = useCodeTheme();
const themeMenuOpen = ref(false);
const fontMenuOpen = ref(false);
watch(themeMenuOpen, (open) => {
    if (!open) clearCodeThemePreview();
});
watch(fontMenuOpen, (open) => {
    if (!open) clearCodeFontPreview();
});

const SCHEME_LABEL_KEYS: Record<ColorScheme, string> = {
    neutral: "settings.colorScheme.options.neutral",
    gray: "settings.colorScheme.options.gray",
    slate: "settings.colorScheme.options.slate",
    stone: "settings.colorScheme.options.stone",
    zinc: "settings.colorScheme.options.zinc",
};

const MODE_LABEL_KEYS = {
    light: "settings.colorScheme.modeLight",
    dark: "settings.colorScheme.modeDark",
    system: "settings.colorScheme.modeSystem",
} as const;
type ColorMode = keyof typeof MODE_LABEL_KEYS;
const MODES: ColorMode[] = ["light", "dark", "system"];

const options = computed(() =>
    COLOR_SCHEMES.map((value) => ({ value, label: t(SCHEME_LABEL_KEYS[value]) })),
);
const modeOptions = computed(() =>
    MODES.map((value) => ({ value, label: t(MODE_LABEL_KEYS[value]) })),
);
interface CodeThemeOption {
    value: CodeThemePreference;
    label: string;
    preview: CodeThemePreview;
}

const codeThemeOptions = computed<CodeThemeOption[]>(() => [
    {
        value: "follow",
        label: t("settings.colorScheme.codeThemeFollow"),
        preview: {
            background: "var(--background)",
            foreground: "var(--foreground)",
            accent: "var(--primary)",
        },
    },
    ...NAMED_CODE_THEME_LIST.map((theme) => ({
        value: theme.id,
        label: theme.label,
        preview: theme.preview,
    })),
]);

const activeCodeThemePreview = computed<CodeThemePreview>(() => {
    return (
        codeThemeOptions.value.find((option) => option.value === previewedCodeTheme.value) ??
        codeThemeOptions.value[0]!
    ).preview;
});
const codeSampleNumberColor = computed(
    () =>
        `color-mix(in srgb, ${activeCodeThemePreview.value.accent} 65%, ${activeCodeThemePreview.value.foreground})`,
);
interface CodeFontOption {
    value: CodeFontPreference;
    label: string;
    resolution: CodeFontResolution;
}
const codeFontOptions = computed<CodeFontOption[]>(() => {
    const values: CodeFontPreference[] = ["system", "cascadia", "jetbrains", "consolas"];
    const labelKeys: Record<CodeFontPreference, string> = {
        system: "settings.codeFont.follow",
        cascadia: "settings.codeFont.cascadia",
        jetbrains: "settings.codeFont.jetbrains",
        consolas: "settings.codeFont.consolas",
    };
    return values.map((value) => ({
        value,
        label: t(labelKeys[value]),
        resolution: resolveCodeFont(value),
    }));
});
const activeCodeFontStack = computed(() => CODE_FONT_STACKS[previewedCodeFont.value]);
const activeCodeFontOption = computed(
    () =>
        codeFontOptions.value.find((option) => option.value === previewedCodeFont.value) ??
        codeFontOptions.value[0]!,
);
const isDefault = computed(() => colorScheme.value === DEFAULT_COLOR_SCHEME);

function commitCodeTheme(value: unknown): void {
    setCodeTheme(value as CodeThemePreference);
}

function commitCodeFont(value: unknown): void {
    setCodeFont(value as CodeFontPreference);
}
</script>

<template>
    <SettingsSectionCard
        data-testid="settings-color-scheme"
        class="mt-4"
        aria-labelledby="settings-color-scheme-title"
        :title="t('settings.colorScheme.title')"
        :description="t('settings.colorScheme.hint')"
        :title-id="'settings-color-scheme-title'"
        :heading-level="3"
    >
        <RadioGroup
            :model-value="colorScheme"
            class="grid min-w-0 gap-2 sm:grid-cols-3"
            data-testid="settings-color-scheme-options"
            @update:model-value="(value) => setColorScheme(value as ColorScheme)"
        >
            <div
                v-for="option in options"
                :key="option.value"
                class="flex min-w-0 cursor-pointer items-center gap-2 rounded-md border border-border px-2.5 py-2"
                :class="colorScheme === option.value ? 'bg-muted' : ''"
                :data-testid="'settings-color-scheme-' + option.value"
                @click="setColorScheme(option.value)"
            >
                <RadioGroupItem :id="'color-scheme-' + option.value" :value="option.value" />
                <Label
                    :for="'color-scheme-' + option.value"
                    class="min-w-0 cursor-pointer text-sm font-normal"
                >
                    {{ option.label }}
                </Label>
                <!--
                    task-167：角标落在**选中行**的 bg-muted 上，而 text-muted-foreground 对 --muted
                    五套配色**全部**不达 4.5（neutral 4.286 / gray 4.395 / slate 4.349 / stone 4.388
                    / zinc 4.392，浅色侧无一例外；深色侧 5.5–5.9 全过）⇒ 不是某一套配色的偶发。
                    换成 text-foreground/60：对 --muted 浅色 4.903–5.233、深色 5.97–6.17，五套都过。
                    同形态先例：ScheduledTasksView.vue:572 的同类小徽标即 bg-muted + text-foreground/60。
                -->
                <span
                    v-if="colorScheme === option.value && isDefault"
                    data-testid="settings-color-scheme-default-badge"
                    class="ml-auto shrink-0 text-xs text-foreground/60"
                >
                    {{ t("settings.colorScheme.defaultBadge") }}
                </span>
            </div>
        </RadioGroup>

        <div class="mt-3 flex items-center gap-3" data-testid="settings-color-scheme-preview">
            <span class="text-xs text-muted-foreground">
                {{ t("settings.colorScheme.previewLabel") }}
            </span>
            <span
                class="h-6 w-6 rounded-md border border-border bg-background"
                aria-hidden="true"
            />
            <span class="h-6 w-6 rounded-md border border-border bg-muted" aria-hidden="true" />
            <span class="h-6 w-6 rounded-md border border-border bg-card" aria-hidden="true" />
            <span class="h-6 w-6 rounded-md bg-primary" aria-hidden="true" />
            <span class="h-6 w-6 rounded-md bg-secondary" aria-hidden="true" />
        </div>

        <div class="mt-4 border-t border-border pt-3">
            <p class="text-xs font-medium text-card-foreground">
                {{ t("settings.colorScheme.modeLabel") }}
            </p>
            <RadioGroup
                :model-value="colorMode"
                class="mt-2 flex flex-wrap items-center gap-x-4 gap-y-2"
                data-testid="settings-color-scheme-modes"
                @update:model-value="(value) => setColorMode(value as ColorMode)"
            >
                <div
                    v-for="option in modeOptions"
                    :key="option.value"
                    class="flex cursor-pointer items-center gap-2"
                    :data-testid="'settings-color-mode-' + option.value"
                    @click="setColorMode(option.value)"
                >
                    <RadioGroupItem :id="'color-mode-' + option.value" :value="option.value" />
                    <Label
                        :for="'color-mode-' + option.value"
                        class="cursor-pointer text-sm font-normal"
                    >
                        {{ option.label }}
                    </Label>
                </div>
            </RadioGroup>
        </div>

        <!-- task-1433：代码配色与「明暗」正交：中性浅/深不跟系统，避免暗色页面里出现亮底白字。 -->
        <div class="mt-4 border-t border-border pt-3">
            <label for="settings-code-theme" class="text-xs font-medium text-card-foreground">
                {{ t("settings.colorScheme.codeThemeLabel") }}
            </label>
            <Select
                v-model:open="themeMenuOpen"
                :model-value="codeTheme"
                @update:model-value="commitCodeTheme"
            >
                <SelectTrigger
                    id="settings-code-theme"
                    class="mt-2 w-full max-w-56"
                    data-testid="settings-code-theme"
                >
                    <SelectValue />
                </SelectTrigger>
                <SelectContent>
                    <SelectItem
                        v-for="option in codeThemeOptions"
                        :key="option.value"
                        :value="option.value"
                        @focus="previewCodeTheme(option.value)"
                    >
                        <span class="flex min-w-0 items-center gap-2">
                            <span
                                class="flex shrink-0 overflow-hidden rounded-sm border border-border"
                            >
                                <span
                                    class="size-2.5"
                                    :style="{ backgroundColor: option.preview.background }"
                                />
                                <span
                                    class="size-2.5"
                                    :style="{ backgroundColor: option.preview.foreground }"
                                />
                                <span
                                    class="size-2.5"
                                    :style="{ backgroundColor: option.preview.accent }"
                                />
                            </span>
                            <span class="truncate">{{ option.label }}</span>
                        </span>
                    </SelectItem>
                </SelectContent>
            </Select>
            <p class="mt-2 text-xs text-muted-foreground">
                {{ t("settings.colorScheme.previewLabel") }}
            </p>
            <pre
                data-testid="settings-code-theme-sample"
                class="mt-2 max-w-full overflow-x-auto rounded-md border border-border p-3 text-xs leading-relaxed"
                :style="{
                    backgroundColor: activeCodeThemePreview.background,
                    color: activeCodeThemePreview.foreground,
                    fontFamily: activeCodeFontStack,
                }"
            ><code><span :style="{ color: activeCodeThemePreview.foreground, fontWeight: 600 }">"model"</span><span>: </span><span :style="{ color: activeCodeThemePreview.accent }">"gpt-4o"</span>,
  <span :style="{ color: activeCodeThemePreview.foreground, fontWeight: 600 }">"temperature"</span><span>: </span><span :style="{ color: codeSampleNumberColor }">0.2</span>,
  <span :style="{ color: activeCodeThemePreview.foreground, fontWeight: 600 }">"stream"</span><span>: </span><span :style="{ color: activeCodeThemePreview.foreground, fontStyle: 'italic' }">true</span></code></pre>
            <div class="mt-3 border-t border-border pt-3">
                <label for="settings-code-font" class="text-xs font-medium text-card-foreground">
                    {{ t("settings.codeFont.label") }}
                </label>
                <Select
                    v-model:open="fontMenuOpen"
                    :model-value="codeFont"
                    @update:model-value="commitCodeFont"
                >
                    <SelectTrigger
                        id="settings-code-font"
                        class="mt-2 w-full max-w-56"
                        data-testid="settings-code-font"
                    >
                        <SelectValue />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem
                            v-for="option in codeFontOptions"
                            :key="option.value"
                            :value="option.value"
                            @focus="previewCodeFont(option.value)"
                        >
                            <span class="min-w-0 flex-1 truncate">{{ option.label }}</span>
                            <span
                                v-if="option.value !== 'system' && !option.resolution.installed"
                                class="shrink-0 text-xs text-muted-foreground"
                            >
                                → {{ option.resolution.resolvedFamily }}
                            </span>
                        </SelectItem>
                    </SelectContent>
                </Select>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ t("settings.codeFont.hint") }}
                </p>
                <p
                    v-if="
                        activeCodeFontOption.value !== 'system' &&
                        !activeCodeFontOption.resolution.installed
                    "
                    data-testid="settings-code-font-fallback"
                    class="mt-1 text-xs text-foreground/70"
                    role="status"
                >
                    {{ activeCodeFontOption.label }} →
                    {{ activeCodeFontOption.resolution.resolvedFamily }}
                </p>
            </div>
        </div>
    </SettingsSectionCard>
</template>
