<script setup lang="ts">
import { computed, ref } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import Dialog from "../../ui/dialog/Dialog.vue";
import DialogContent from "../../ui/dialog/DialogContent.vue";
import DialogTitle from "../../ui/dialog/DialogTitle.vue";
import { Search } from "@lucide/vue";
import type { ProviderDefinition } from "../../../types/providerConnection";
import { validateField } from "../../../lib/formValidation";
import {
    adapterLabel,
    discoveryLabelOf,
    providerHubDiscoveryOptions,
    pickerGroupLabel,
} from "./providerHubDisplay";

const props = defineProps<{
    open: boolean;
    search: string;
    providers: ProviderDefinition[];
    connectedProviderIds: Set<string>;
    readonly: boolean;
}>();

const emit = defineEmits<{
    "update:open": [open: boolean];
    "update:search": [search: string];
    select: [provider: ProviderDefinition];
}>();

const t = useT();

const searchModel = computed({
    get: () => props.search,
    set: (value: string) => emit("update:search", value),
});

/**
 * 检索框：视图过滤，**没有提交动作**。接通用族的可选文本判据只为输入卫生
 * （长度 / 控制字符），不参与任何提交门控 —— 过滤参数非法时列表自然为空。
 */
const searchTried = ref(false);
const searchModelValidation = computed(() =>
    validateField("text.optional.medium", searchModel.value, { touched: searchTried.value }),
);

const discoveryOptions = computed(() => providerHubDiscoveryOptions(widenTranslate(t)));

const selectableProviders = computed(() => {
    const query = props.search.trim().toLowerCase();
    return props.providers
        .filter(() => !props.readonly)
        .filter((provider) => {
            if (!query) return true;
            return `${provider.displayName} ${provider.id} ${provider.description ?? ""}`
                .toLowerCase()
                .includes(query);
        });
});

const pickerGroups = computed(() => {
    const groups: Array<{ label: string; items: ProviderDefinition[] }> = [],
        labels = [
            t("settings.providerHub.groupNative"),
            t("settings.providerHub.groupOpenAi"),
            t("settings.providerHub.groupLocal"),
        ];
    for (const label of labels) {
        const items = selectableProviders.value.filter(
            (provider) => pickerGroupLabel(widenTranslate(t), provider) === label,
        );
        if (items.length > 0) groups.push({ label, items });
    }
    return groups;
});
</script>

<template>
    <Dialog :open="props.open" @update:open="(value) => emit('update:open', value)">
        <DialogContent
            data-testid="provider-picker-modal"
            width="config"
            :show-close-button="false"
            class="flex max-h-[calc(100vh-48px)] flex-col overflow-hidden rounded-xl border bg-card p-0 shadow-2xl"
        >
            <header class="border-b px-5 py-4">
                <DialogTitle class="text-lg font-semibold">
                    {{ t("settings.providerHub.pickTitle") }}
                </DialogTitle>
                <label
                    class="mt-3 flex items-center gap-2.5 rounded-lg border bg-background px-3 py-2"
                >
                    <Search class="size-4 shrink-0 text-muted-foreground" aria-hidden="true" />
                    <input
                        v-model="searchModel"
                        data-form-field="text.optional.medium"
                        data-testid="provider-picker-search"
                        class="min-w-0 flex-1 bg-transparent text-sm outline-none placeholder:text-muted-foreground"
                        :placeholder="t('settings.providerHub.pickSearchPlaceholder')"
                    />
                    <p v-if="searchModelValidation.showError" class="text-xs text-destructive">
                        {{ t(searchModelValidation.primaryIssue!.messageKey) }}
                    </p>
                </label>
            </header>
            <div class="flex-1 overflow-y-auto px-2 py-2">
                <p
                    v-if="selectableProviders.length === 0"
                    class="px-3 py-8 text-center text-sm text-muted-foreground"
                >
                    {{ t("settings.providerHub.pickNoMatch") }}
                </p>
                <template v-for="group in pickerGroups" :key="group.label">
                    <div
                        class="px-3 pb-1 pt-3 text-xs font-semibold tracking-wider text-muted-foreground"
                    >
                        {{ group.label }}
                    </div>
                    <button
                        v-for="provider in group.items"
                        :key="provider.id"
                        class="flex w-full items-center gap-3 rounded-lg px-3 py-2.5 text-left transition-colors hover:bg-muted"
                        :data-testid="`provider-picker-${provider.id}`"
                        @click="emit('select', provider)"
                    >
                        <span class="min-w-0 flex-1">
                            <span class="block text-sm font-medium">{{
                                provider.displayName
                            }}</span>
                            <span class="block truncate text-xs text-muted-foreground">
                                {{ provider.description || provider.displayName }}
                            </span>
                            <span class="mt-0.5 block text-xs text-muted-foreground">
                                {{ adapterLabel(widenTranslate(t), provider) }} ·
                                {{ discoveryLabelOf(discoveryOptions, provider.modelDiscovery) }}
                            </span>
                            <span
                                class="mt-0.5 flex flex-wrap items-center gap-1"
                                :data-testid="`provider-supports-${provider.id}`"
                            >
                                <!-- 这 5 个 supports 徽章是纯 bg-muted 底 + text-muted-foreground 字，
                                     实测 4.286 < 4.5（"新建连接"弹窗内实名量，13 个同类徽章一起验）。
                                     改 text-foreground/60 后 4.903，五套配色 × 浅深全 PASS；
                                     与 DEFAULT 徽章同族同值同手。 -->
                                <span
                                    v-if="provider.supports.streaming"
                                    class="rounded bg-muted px-1 text-xs text-foreground/60"
                                    >{{ t("settings.providerHub.supportsStreaming") }}</span
                                >
                                <span
                                    v-if="provider.supports.tools"
                                    class="rounded bg-muted px-1 text-xs text-foreground/60"
                                    >{{ t("settings.providerHub.supportsTools") }}</span
                                >
                                <span
                                    v-if="provider.supports.toolsPartial"
                                    class="rounded bg-muted px-1 text-xs text-foreground/60"
                                    :data-testid="`provider-supports-tools-partial-${provider.id}`"
                                    >{{ t("settings.providerHub.supportsToolsPartial") }}</span
                                >
                                <span
                                    v-if="provider.supports.vision"
                                    class="rounded bg-muted px-1 text-xs text-foreground/60"
                                    >{{ t("settings.providerHub.supportsVision") }}</span
                                >
                                <span
                                    v-if="provider.supports.customBaseUrl"
                                    class="rounded bg-muted px-1 text-xs text-foreground/60"
                                    >{{ t("settings.providerHub.supportsCustomBaseUrl") }}</span
                                >
                            </span>
                        </span>
                        <span
                            v-if="props.connectedProviderIds.has(provider.id)"
                            class="shrink-0 text-xs text-muted-foreground"
                            >{{ t("settings.providerHub.pickConnected") }}</span
                        >
                    </button>
                </template>
            </div>
            <footer
                class="flex items-center justify-between border-t px-5 py-3 text-xs text-muted-foreground"
            >
                <span>{{
                    t("settings.providerHub.pickCount", { count: selectableProviders.length })
                }}</span>
                <button
                    class="rounded-md border px-3 py-1.5 transition-colors hover:border-primary hover:text-foreground"
                    @click="emit('update:open', false)"
                >
                    {{ t("settings.providerHub.cancel") }}
                </button>
            </footer>
        </DialogContent>
    </Dialog>
</template>
