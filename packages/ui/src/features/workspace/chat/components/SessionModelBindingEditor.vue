<script setup lang="ts">
/**
 * task-1580：会话模型覆盖的编辑视图。
 *
 * 只渲染三键选择与动作，不读 store；`provider → connection → model` 的候选与提交逻辑
 * 全部由 `SessionModelBindingSection.vue` 编排。
 */
import { useI18n } from "vue-i18n";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import type { ProviderConnection } from "../../../../types/providerConnection";

defineProps<{
    sessionId: string;
    provider: string;
    connectionId: string;
    model: string;
    providerOptions: Array<{ id: string; label: string }>;
    connectionOptions: ProviderConnection[];
    modelOptions: string[];
    busy: boolean;
    dirty: boolean;
    complete: boolean;
    partial: boolean;
    editable: boolean;
    noConnections: boolean;
    catalogFailed: boolean;
    whitelistNotice: string | null;
    readOnlyReason: string;
}>();

const emit = defineEmits<{
    "select-provider": [provider: string];
    "select-connection": [connectionId: string];
    "select-model": [model: string];
    save: [];
}>();

const { t } = useI18n();
</script>

<template>
    <div
        class="mt-2 space-y-1.5"
        data-testid="session-model-editor"
        :data-editable="editable ? 'true' : 'false'"
    >
        <div class="grid gap-1.5 sm:grid-cols-3">
            <label class="min-w-0 space-y-0.5">
                <span class="block truncate text-xs text-muted-foreground">{{
                    t("settings.instanceResources.agents.modelProviderLabel")
                }}</span>
                <Select
                    :model-value="provider"
                    :disabled="!editable || busy"
                    @update:model-value="(value) => emit('select-provider', String(value ?? ''))"
                >
                    <SelectTrigger
                        :id="`session-model-provider-${sessionId}`"
                        data-testid="session-model-provider"
                        class="w-full min-w-0 truncate"
                        :aria-label="t('settings.instanceResources.agents.modelProviderLabel')"
                    >
                        <SelectValue />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem
                            v-for="option in providerOptions"
                            :key="option.id"
                            :value="option.id"
                        >
                            {{ option.label }}
                        </SelectItem>
                    </SelectContent>
                </Select>
            </label>
            <label class="min-w-0 space-y-0.5">
                <span class="block truncate text-xs text-muted-foreground">{{
                    t("settings.instanceResources.agents.modelConnectionLabel")
                }}</span>
                <Select
                    :model-value="connectionId"
                    :disabled="!editable || busy || !provider"
                    @update:model-value="(value) => emit('select-connection', String(value ?? ''))"
                >
                    <SelectTrigger
                        :id="`session-model-connection-${sessionId}`"
                        data-testid="session-model-connection-select"
                        class="w-full min-w-0 truncate"
                        :aria-label="t('settings.instanceResources.agents.modelConnectionLabel')"
                    >
                        <SelectValue />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem
                            v-for="option in connectionOptions"
                            :key="option.id"
                            :value="option.id"
                        >
                            {{ option.label }}
                        </SelectItem>
                    </SelectContent>
                </Select>
            </label>
            <label class="min-w-0 space-y-0.5">
                <span class="block truncate text-xs text-muted-foreground">{{
                    t("settings.instanceResources.agents.modelNameLabel")
                }}</span>
                <Select
                    :model-value="model"
                    :disabled="!editable || busy || !connectionId"
                    @update:model-value="(value) => emit('select-model', String(value ?? ''))"
                >
                    <SelectTrigger
                        :id="`session-model-name-${sessionId}`"
                        data-testid="session-model-name"
                        class="w-full min-w-0 truncate"
                        :aria-label="t('settings.instanceResources.agents.modelNameLabel')"
                    >
                        <SelectValue />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem v-for="name in modelOptions" :key="name" :value="name">
                            {{ name }}
                        </SelectItem>
                    </SelectContent>
                </Select>
            </label>
        </div>
        <p v-if="partial" data-testid="session-model-incomplete" class="text-xs text-destructive">
            {{ t("sessionSettings.modelIncomplete") }}
        </p>
        <p
            v-if="noConnections"
            data-testid="session-model-no-connections"
            class="text-xs text-muted-foreground"
        >
            {{ t("settings.instanceResources.agents.modelNoConnections") }}
        </p>
        <p
            v-if="catalogFailed"
            data-testid="session-model-catalog-error"
            class="text-xs text-muted-foreground"
        >
            {{ t("settings.instanceResources.agents.modelLoadFailed") }}
        </p>
        <p
            v-if="whitelistNotice"
            data-testid="session-model-whitelist-notice"
            class="text-xs text-amber-700 dark:text-amber-300"
        >
            {{ whitelistNotice }}
        </p>
        <div v-if="editable" class="flex min-w-0 flex-wrap items-center gap-2">
            <button
                type="button"
                data-testid="session-model-save"
                class="shrink-0 rounded-md border px-2 py-0.5 text-xs hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
                :disabled="busy || !dirty || !complete || partial"
                @click="emit('save')"
            >
                {{ t("sessionSettings.modelSave") }}
            </button>
        </div>
        <p
            v-if="!editable"
            data-testid="session-model-readonly"
            class="text-xs text-muted-foreground"
            :title="readOnlyReason"
        >
            {{ readOnlyReason }}
        </p>
    </div>
</template>
