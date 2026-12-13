<script setup lang="ts">
/**
 * 「按模型覆盖」子表（`model-config.models`）。
 *
 * <p>为什么不再是 JSON 文本框：用户原话「模型窗口表又是什么」——`models` 是**按模型的覆盖表**
 * （`LlmSummaryProvider.java:282` 的 `models.path(baseModel)`，每行 `pick(modelCfg, defaults, key)`
 * 覆盖同名默认值），不是「窗口尺寸表」。标签与形态一起改：标签说清是什么，形态说清能填哪些键。
 *
 * <p>每行只暴露该行真实可用的键 —— 键清单来自生成物 `mapValueFields`（CP schema 的
 * `models.additionalProperties.properties`），**不手抄第二份**；未登记的键原样保留并在行内点名，
 * 因为「UI 不认识就丢掉」是静默丢数据。
 */
import { computed, onBeforeUnmount, ref, watch } from "vue";
import { useT } from "@/i18n/useT";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "../ui/select";
import { Input } from "../ui/input";
import SettingsSectionCard from "./SettingsSectionCard.vue";
import {
    composeModels,
    decomposeModels,
    modelOverrideFields,
    unknownKeysOf,
    type ModelRowDraft,
} from "./contextPolicyForm";
import type { I18nKey } from "@/i18n/generated/I18nKey";
import { hasOwn } from "../../lib/hasOwn";

const t = useT();

const props = defineProps<{
    /** 当前 `models` 键的原文（CP 存的就是 JSON 文本）。 */
    modelsRaw: string;
    readonly?: boolean;
    saving?: boolean;
}>();

const emit = defineEmits<{
    save: [payload: Record<string, string>];
    /** 接进设置页离开守卫的**同一套**域级 dirty 通道（父组件聚合表），不是第二套信号。 */
    dirty: [dirty: boolean];
}>();

type StripI18nPrefix<K extends string, P extends string> = K extends `${P}${infer R}` ? R : never;
/** `settings.ctx.*` 的叶子名联合，从 `I18nKey` 推导：新增配置项自动进联合。 */
type CtxFieldSuffix = StripI18nPrefix<Extract<I18nKey, `settings.ctx.${string}`>, "settings.ctx.">;
const CTX_FIELD_LABEL_KEYS = {
    agentsMdMaxBytes: "settings.ctx.agentsMdMaxBytes",
    envMaxBytes: "settings.ctx.envMaxBytes",
    fingerprintEnabled: "settings.ctx.fingerprintEnabled",
    hardThresholdPct: "settings.ctx.hardThresholdPct",
    keepRecentMessages: "settings.ctx.keepRecentMessages",
    maxConsecutiveIneffective: "settings.ctx.maxConsecutiveIneffective",
    maxInputTokens: "settings.ctx.maxInputTokens",
    pruneWindowChars: "settings.ctx.pruneWindowChars",
    recoveryBand: "settings.ctx.recoveryBand",
    softThresholdPct: "settings.ctx.softThresholdPct",
    summaryModel: "settings.ctx.summaryModel",
    summaryProvider: "settings.ctx.summaryProvider",
    summaryTimeoutMs: "settings.ctx.summaryTimeoutMs",
    tokenizerRef: "settings.ctx.tokenizerRef",
} satisfies Record<CtxFieldSuffix, I18nKey>;
function isCtxFieldSuffix(key: string): key is CtxFieldSuffix {
    return hasOwn(CTX_FIELD_LABEL_KEYS, key);
}
/** 叶子名 → 文案；表外叶子退回原始键名（与旧行为一致，不静默换成空串）。 */
function ctxFieldLabel(key: string): string {
    return isCtxFieldSuffix(key) ? t(CTX_FIELD_LABEL_KEYS[key]) : `settings.ctx.${key}`;
}
const fields = modelOverrideFields();
const rows = ref<ModelRowDraft[]>([]);
const editing = ref<Set<number>>(new Set());

function reload(): void {
    rows.value = decomposeModels(props.modelsRaw);
}
// 每次 `entries` 变化（保存后 reload / 切层）都重算草稿；与 ConfigDomainPanel 的展开重取同源。
watch(() => props.modelsRaw, reload, { immediate: true });

const locked = computed(() => props.readonly === true);

/** 名字重复或为空时不发请求 —— 否则后一行会静默盖掉前一行。 */
const nameProblem = computed<boolean>(() => {
    const names = rows.value.map((row) => row.name.trim());
    return names.some((name) => name === "") || new Set(names).size !== names.length;
});

/**
 * **本域**草稿是否有未保存编辑。
 *
 * <p>判据直接复用 `composeModels` 的「有变化」谓词（`null` = 与原文深度相等）—— 不另写一套
 * 逐键比较：保存走的正是这个函数，两者分家就会出现「界面说脏、点保存却不发请求」的假脏。</p>
 *
 * <p>行名为空的新行被 `composeModels` 跳过 ⇒ 不算改动（此时保存也本来什么都不写），
 * 与「空行不算数据」一致；一旦落了模型名，草稿即成真改动。</p>
 */
const draftDirty = computed(() => composeModels(props.modelsRaw, rows.value) !== null);
watch(draftDirty, (dirty) => emit("dirty", dirty), { immediate: true });
// 卸载归零，理由同 ConfigDomainPanel.vue:188-192（域卡切走后残留 true 会让守卫永远拦人）。
onBeforeUnmount(() => emit("dirty", false));

function addRow(): void {
    rows.value.push({ name: "", values: {} });
    editing.value = new Set([...editing.value, rows.value.length - 1]);
}

function removeRow(index: number): void {
    rows.value.splice(index, 1);
    editing.value = new Set();
}

function unknownFor(name: string): string[] {
    return name.trim() === "" ? [] : unknownKeysOf(props.modelsRaw, name.trim());
}

/** 行内摘要：只列真正覆盖了的键（未填 = 回落默认值，不算覆盖）。 */
function overriddenKeys(row: ModelRowDraft): string {
    const labels = fields
        .filter((field) => String(row.values[field.key] ?? "").trim() !== "")
        .map((field) => ctxFieldLabel(field.key));
    return labels.length > 0 ? labels.join("、") : t("settings.notSet");
}

function toggleRow(index: number): void {
    const next = new Set(editing.value);
    if (next.has(index)) next.delete(index);
    else next.add(index);
    editing.value = next;
}

function isEditing(index: number): boolean {
    return editing.value.has(index);
}

function submit(): void {
    if (nameProblem.value) return;
    const text = composeModels(props.modelsRaw, rows.value);
    // `null` = 与原文深度相等 ⇒ **一个字节都不动**（卡面判据 ② 的机器形式：不改就不写）。
    if (text === null) return;
    emit("save", { models: text });
}
</script>

<template>
    <SettingsSectionCard
        :title="t('settings.fieldCompactionModels')"
        :description="t('settings.ctxModelsHint')"
        collapsible
        data-testid="ctx-models-overrides"
        body-class="space-y-2"
    >
        <template #title-extra>
            <span v-if="rows.length > 0" class="shrink-0 text-xs text-muted-foreground">
                {{ t("settings.ctxModelsRowCount", { count: rows.length }) }}
            </span>
        </template>
        <!-- 0 行：只留一行说明 + 添加入口，不渲染空表头与保存按钮。 -->
        <div v-if="rows.length === 0" class="flex flex-wrap items-center gap-2">
            <p class="min-w-0 flex-1 truncate text-xs text-muted-foreground">
                {{ t("settings.ctxModelsEmpty") }}
            </p>
            <button
                v-if="!locked"
                type="button"
                data-testid="ctx-models-add"
                class="shrink-0 text-xs text-primary hover:underline"
                @click="addRow"
            >
                {{ t("settings.ctxModelAdd") }}
            </button>
        </div>

        <div v-else class="space-y-2">
            <div
                class="grid grid-cols-[minmax(0,1fr)_minmax(0,1.4fr)_auto] items-center gap-2 px-1 text-xs text-muted-foreground"
            >
                <span>{{ t("settings.ctxModelName") }}</span>
                <span>{{ t("settings.ctxModelsKeysLabel") }}</span>
                <span class="text-right">{{ t("settings.ctxModelsActions") }}</span>
            </div>

            <div
                v-for="(row, index) in rows"
                :key="index"
                class="rounded-md border"
                data-testid="ctx-model-row"
            >
                <div
                    class="grid grid-cols-[minmax(0,1fr)_minmax(0,1.4fr)_auto] items-center gap-2 px-2 py-1.5"
                >
                    <!-- 形态回落 vendor `Input` 默认，只保留描边覆盖 -->
                    <Input
                        :id="`ctx-model-name-${index}`"
                        v-model="row.name"
                        :data-testid="`ctx-model-name-${index}`"
                        :disabled="locked"
                        :placeholder="t('settings.ctxModelNamePlaceholder')"
                        :aria-label="t('settings.ctxModelName')"
                        class="min-w-0"
                    />
                    <span class="min-w-0 truncate text-xs" :title="overriddenKeys(row)">
                        {{ overriddenKeys(row) }}
                    </span>
                    <div class="flex items-center justify-end gap-1">
                        <button
                            type="button"
                            :data-testid="`ctx-model-edit-${index}`"
                            class="rounded px-1.5 py-0.5 text-xs text-muted-foreground hover:bg-muted hover:text-foreground"
                            @click="toggleRow(index)"
                        >
                            {{
                                isEditing(index)
                                    ? t("settings.ctxModelsCollapse")
                                    : t("settings.ctxModelsEdit")
                            }}
                        </button>
                        <button
                            v-if="!locked"
                            type="button"
                            :data-testid="`ctx-model-remove-${index}`"
                            class="rounded px-1.5 py-0.5 text-xs text-muted-foreground hover:bg-muted hover:text-foreground"
                            @click="removeRow(index)"
                        >
                            {{ t("settings.ctxModelRemove") }}
                        </button>
                    </div>
                </div>

                <div
                    v-if="isEditing(index)"
                    class="grid grid-cols-1 gap-2 border-t border-border/70 p-2 md:grid-cols-2"
                >
                    <div v-for="field in fields" :key="field.key" class="flex items-center gap-2">
                        <label
                            class="w-40 shrink-0 text-xs text-muted-foreground"
                            :for="`ctx-model-${index}-${field.key}`"
                        >
                            {{ ctxFieldLabel(field.key) }}
                        </label>
                        <Select
                            v-if="field.type === 'enum'"
                            :model-value="row.values[field.key] || ''"
                            :disabled="locked"
                            @update:model-value="
                                (value) =>
                                    (row.values[field.key] =
                                        value === '__unset__' ? '' : String(value ?? ''))
                            "
                        >
                            <SelectTrigger
                                :id="`ctx-model-${index}-${field.key}`"
                                :data-testid="`ctx-model-${index}-${field.key}`"
                                class="min-w-0 flex-1"
                            >
                                <SelectValue />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem value="__unset__">{{
                                    t("settings.notSet")
                                }}</SelectItem>
                                <SelectItem
                                    v-for="option in field.enumValues ?? []"
                                    :key="option.value"
                                    :value="option.value"
                                >
                                    {{
                                        option.value === "llm"
                                            ? t("settings.ctxSummaryProviderLlm")
                                            : t("settings.ctxSummaryProviderRule")
                                    }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                        <Input
                            v-else
                            :id="`ctx-model-${index}-${field.key}`"
                            v-model="row.values[field.key]"
                            :data-testid="`ctx-model-${index}-${field.key}`"
                            :disabled="locked"
                            :type="
                                field.type === 'integer' || field.type === 'number'
                                    ? 'number'
                                    : 'text'
                            "
                            class="min-w-0 flex-1"
                        />
                    </div>
                </div>

                <p
                    v-if="unknownFor(row.name).length > 0"
                    class="px-2 pb-1.5 text-xs text-muted-foreground"
                    :data-testid="`ctx-model-unknown-${index}`"
                >
                    {{
                        t("settings.ctxModelsUnknownKept", {
                            keys: unknownFor(row.name).join(", "),
                        })
                    }}
                </p>
            </div>

            <p
                v-if="nameProblem"
                class="text-xs text-destructive"
                data-testid="ctx-models-name-error"
            >
                {{ t("settings.ctxModelsDuplicateName") }}
            </p>

            <div class="flex flex-wrap items-center justify-end gap-2">
                <button
                    v-if="!locked"
                    type="button"
                    data-testid="ctx-models-add"
                    class="rounded border px-2 py-1 text-xs hover:bg-muted"
                    @click="addRow"
                >
                    {{ t("settings.ctxModelAdd") }}
                </button>
                <button
                    v-if="!locked && draftDirty"
                    type="button"
                    data-testid="ctx-models-save"
                    :disabled="saving || nameProblem"
                    class="rounded border px-2 py-1 text-xs hover:bg-muted disabled:opacity-50"
                    @click="submit"
                >
                    {{ t("settings.ctxModelsSave") }}
                </button>
            </div>
        </div>
    </SettingsSectionCard>
</template>
