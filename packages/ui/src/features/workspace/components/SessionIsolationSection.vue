<script setup lang="ts">
import { useI18n } from "vue-i18n";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import SettingsSectionCard from "../../../components/settings/SettingsSectionCard.vue";

/**
 * 会话隔离段（scoped / workspace）：只负责渲染与选中转发。
 *
 * <p>状态仍由 SessionContextPanel 持有 —— 这里不新建第二份 isolation，
 * 避免「同一会话两个 ref 各记一份」；本块只把 Select 的取值经 change 事件递回。</p>
 */
type IsolationMode = "scoped" | "workspace";

defineProps<{
    isolation: IsolationMode;
    isolationLoading: boolean;
    isolationSaving: boolean;
    isolationError: string;
    options: readonly { value: string; label: string }[];
    scopedDisabled: boolean;
    executionMode: string;
}>();

const emit = defineEmits<{ change: [value: unknown] }>();

const { t } = useI18n();
</script>

<template>
    <SettingsSectionCard
        :title="t('sessionSettings.isolationTitle')"
        variant="nested"
        data-testid="session-settings-section-isolation"
    >
        <div
            class="space-y-2 px-3 py-2"
            data-testid="session-isolation-section"
            :data-isolation="isolation"
            :data-execution-mode="executionMode"
            :data-saving="isolationSaving"
        >
            <p class="text-muted-foreground">
                {{ t("sessionSettings.isolationAffectsNextRun") }}
            </p>
            <p
                v-if="isolationLoading"
                class="text-muted-foreground"
                data-testid="session-isolation-loading"
            >
                {{ t("sessionSettings.isolationLoading") }}
            </p>
            <Select
                v-else
                :model-value="isolation"
                :disabled="isolationSaving"
                data-testid="session-isolation-select"
                @update:model-value="emit('change', $event)"
            >
                <SelectTrigger
                    class="w-full"
                    data-testid="session-isolation-select-trigger"
                    :aria-label="t('sessionSettings.isolationTitle')"
                >
                    <SelectValue />
                </SelectTrigger>
                <SelectContent>
                    <SelectItem
                        v-for="option in options"
                        :key="option.value"
                        :value="option.value"
                        :disabled="option.value === 'scoped' && scopedDisabled"
                    >
                        {{ option.label }}
                    </SelectItem>
                </SelectContent>
            </Select>
            <p
                v-if="scopedDisabled"
                class="text-muted-foreground"
                data-testid="session-isolation-scoped-disabled"
            >
                {{ t("sessionSettings.isolationScopedDisabled") }}
            </p>
            <p class="text-muted-foreground">
                {{ t("sessionSettings.isolationMxcPerCall") }}
            </p>
            <p class="text-muted-foreground">
                {{ t("sessionSettings.isolationScopedMeaning") }}
            </p>
            <div
                class="space-y-2 rounded-md border border-border/60 px-3 py-2"
                data-testid="session-isolation-host-advisory"
            >
                <p class="font-medium text-foreground">
                    {{ t("sessionSettings.isolationHostTitle") }}
                </p>
                <div data-testid="session-isolation-host-invalid">
                    <p class="font-medium">
                        {{ t("sessionSettings.isolationHostInvalidTitle") }}
                    </p>
                    <ul class="list-disc space-y-0.5 pl-4 text-muted-foreground">
                        <li data-testid="session-isolation-host-invalid-file-path">
                            {{ t("sessionSettings.isolationHostFilePath") }}
                        </li>
                        <li data-testid="session-isolation-host-invalid-command-path">
                            {{ t("sessionSettings.isolationHostCommandPath") }}
                        </li>
                        <li data-testid="session-isolation-host-invalid-workspace-write">
                            {{ t("sessionSettings.isolationHostWorkspaceWrite") }}
                        </li>
                        <li data-testid="session-isolation-host-invalid-network">
                            {{ t("sessionSettings.isolationHostNetwork") }}
                        </li>
                    </ul>
                </div>
                <div data-testid="session-isolation-host-valid">
                    <p class="font-medium">
                        {{ t("sessionSettings.isolationHostValidTitle") }}
                    </p>
                    <ul class="list-disc space-y-0.5 pl-4 text-muted-foreground">
                        <li data-testid="session-isolation-host-valid-capabilities">
                            {{ t("sessionSettings.isolationHostCapabilities") }}
                        </li>
                        <li data-testid="session-isolation-host-valid-credentials">
                            {{ t("sessionSettings.isolationHostCredentials") }}
                        </li>
                        <li data-testid="session-isolation-host-valid-governance">
                            {{ t("sessionSettings.isolationHostGovernance") }}
                        </li>
                        <li data-testid="session-isolation-host-valid-tool-entry">
                            {{ t("sessionSettings.isolationHostToolEntry") }}
                        </li>
                    </ul>
                </div>
            </div>
            <p v-if="isolationError" class="text-destructive" data-testid="session-isolation-error">
                {{ isolationError }}
            </p>
        </div>
    </SettingsSectionCard>
</template>
