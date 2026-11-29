<script setup lang="ts">
import { onScopeDispose, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { api } from "../../../composables/api";
import type { ApiWorkspaceMemberCandidate } from "../../../composables/api/workspace";
import { logger } from "../../../lib/logger";
import {
    Combobox,
    ComboboxAnchor,
    ComboboxEmpty,
    ComboboxInput,
    ComboboxItem,
    ComboboxItemIndicator,
    ComboboxList,
    ComboboxViewport,
} from "../../../components/ui/combobox";
import { CheckIcon } from "@lucide/vue";

/**
 * task-1562 第二刀：添加成员的实时搜索候选框。
 *
 * <p>为什么是独立组件：宿主 `WorkspaceMembersPanel.vue` 已有 197 行且受
 * `check-file-size` 的「只许变小」约束；搜索的状态机（去抖、过期响应丢弃、键盘高亮）
 * 全部收在这里，宿主只做一行 v-model 接线。</p>
 *
 * <p>为什么用 reka 的 ComboboxRoot 而不是 SearchableCombobox：后者是「点开弹层后
 * 在面板里搜索」，输入框本身不是搜索源；本组件要的是「输入框即搜索」。
 * `ignoreFilter` 关掉 reka 的二次过滤——服务端已经按 q 返回候选，再过滤会
 * 把「按 email/name 命中的行」错误地剔除。</p>
 */
const props = withDefaults(
    defineProps<{
        workspaceId: string;
        modelValue: string;
        disabled?: boolean;
        /** 供宿主 label 关联的 id。 */
        labelledBy?: string;
    }>(),
    { disabled: false, labelledBy: undefined },
);

const emit = defineEmits<{
    "update:modelValue": [value: string];
}>();

const DEBOUNCE_MS = 300;
const { t } = useI18n();

const open = ref(false);
const search = ref(props.modelValue);
const candidates = ref<ApiWorkspaceMemberCandidate[]>([]);
const selection = ref<ApiWorkspaceMemberCandidate | null>(null);
const loading = ref(false);
const failed = ref(false);

let timer: ReturnType<typeof setTimeout> | undefined;
let controller: AbortController | undefined;
let requestSeq = 0;

function clearPending() {
    if (timer !== undefined) {
        clearTimeout(timer);
        timer = undefined;
    }
    controller?.abort();
    controller = undefined;
}

async function load(needle: string) {
    const seq = ++requestSeq;
    controller?.abort();
    controller = new AbortController();
    const current = controller;
    loading.value = true;
    failed.value = false;
    try {
        const rows = await api.listWorkspaceMemberCandidates(
            props.workspaceId,
            needle,
            current.signal,
        );
        // 过期响应或已被更新的请求/输入取代：丢弃，绝不用旧结果覆盖新结果。
        if (seq !== requestSeq || current.signal.aborted) return;
        candidates.value = rows;
        open.value = true;
    } catch (cause) {
        if (seq !== requestSeq || current.signal.aborted) return;
        // AbortError 是用户继续输入的正常路径，不进日志、不显示为失败。
        if (cause instanceof DOMException && cause.name === "AbortError") return;
        logger.warn("Failed to load workspace member candidates", cause);
        failed.value = true;
        candidates.value = [];
        open.value = true;
    } finally {
        if (seq === requestSeq) loading.value = false;
    }
}

function schedule(needle: string) {
    // 新输入一到就作废旧请求：不能等 300ms 去抖结束才让旧响应失效。
    requestSeq++;
    controller?.abort();
    controller = undefined;
    loading.value = false;
    if (needle.trim().length === 0) {
        // 空 q 不发请求：避免「清空输入 → 空白请求循环」，也避免把全部账号当默认建议。
        clearPending();
        candidates.value = [];
        loading.value = false;
        failed.value = false;
        open.value = false;
        return;
    }
    loading.value = true;
    if (timer !== undefined) clearTimeout(timer);
    timer = setTimeout(() => {
        timer = undefined;
        void load(needle);
    }, DEBOUNCE_MS);
}

watch(
    () => props.modelValue,
    (value) => {
        if (value === search.value) return;
        selection.value = null;
        search.value = value;
        if (value.trim().length === 0) schedule("");
    },
);

watch(
    () => props.workspaceId,
    () => {
        // 旧工作区的候选不能落到新工作区；保留用户草稿，但作废在途响应与列表。
        requestSeq++;
        controller?.abort();
        controller = undefined;
        loading.value = false;
        candidates.value = [];
        failed.value = false;
        open.value = false;
    },
);

function onSearchInput(value: unknown) {
    const next = typeof value === "string" ? value : "";
    if (selection.value && next !== selection.value.username) {
        selection.value = null;
    }
    search.value = next;
    if (props.modelValue !== next) emit("update:modelValue", next);
    schedule(next);
}

onScopeDispose(clearPending);

function choose(value: unknown) {
    if (typeof value !== "string" || value.length === 0) {
        return;
    }
    const candidate = candidates.value.find((row) => row.username === value);
    if (!candidate) {
        return;
    }
    selection.value = candidate;
    emit("update:modelValue", candidate.username);
    search.value = candidate.username;
    candidates.value = [];
    open.value = false;
}
</script>

<template>
    <Combobox
        :model-value="props.modelValue || undefined"
        :open="open"
        :ignore-filter="true"
        :reset-search-term-on-select="false"
        :reset-search-term-on-blur="false"
        :disabled="disabled"
        @update:open="(value: boolean) => (open = value)"
        @update:model-value="choose"
    >
        <ComboboxAnchor class="w-full">
            <ComboboxInput
                :model-value="search"
                :disabled="disabled"
                :placeholder="t('workspace.membersAddSearchPlaceholder')"
                :aria-label="t('workspace.membersAddSearchLabel')"
                :aria-labelledby="labelledBy"
                role="combobox"
                autocomplete="off"
                maxlength="32"
                data-testid="ws-members-add-input"
                @update:model-value="onSearchInput"
            />
        </ComboboxAnchor>
        <ComboboxList
            class="w-(--reka-combobox-trigger-width) min-w-(--reka-combobox-trigger-width)"
        >
            <ComboboxViewport>
                <ComboboxEmpty>
                    {{
                        loading
                            ? t("workspace.membersAddSearchLoading")
                            : failed
                              ? t("workspace.membersAddSearchFailed")
                              : t("workspace.membersAddSearchEmpty")
                    }}
                </ComboboxEmpty>
                <ComboboxItem
                    v-for="candidate in candidates"
                    :key="candidate.userId"
                    :value="candidate.username"
                    :text-value="candidate.username"
                >
                    <span class="min-w-0 flex-1 truncate" :title="candidate.username">
                        {{ candidate.username }}
                    </span>
                    <span
                        v-if="candidate.name || candidate.email"
                        class="shrink-0 text-xs text-muted-foreground"
                    >
                        {{ candidate.name || candidate.email }}
                    </span>
                    <ComboboxItemIndicator>
                        <CheckIcon class="size-4" />
                    </ComboboxItemIndicator>
                </ComboboxItem>
            </ComboboxViewport>
        </ComboboxList>
    </Combobox>
</template>
