<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Plus } from "@lucide/vue";
import type { SessionParticipantView } from "../../../../../types/participant";
import RecipientField from "../RecipientField.vue";
import ComposerRecipientEmpty from "../ComposerRecipientEmpty.vue";

/**
 * composer 的「发送（TO） / 抄送（CC）」合并行。
 * 来源：InputArea.vue（task-1584 结构拆分，模板与 testid 原样搬迁，无行为变更）。
 */
defineProps<{
    noAgentRecipient: boolean;
    showToTargets: boolean;
    toTargetIds: string[];
    toTargetCandidates: SessionParticipantView[];
    showCcSection: boolean;
    ccBarVisible: boolean;
    ccIds: string[];
    ccCandidates: SessionParticipantView[];
}>();

const emit = defineEmits<{
    "to-change": [ids: string[]];
    "cc-change": [ids: string[]];
    "expand-cc": [];
    "collapse-cc": [];
}>();

const { t } = useI18n();
</script>

<template>
    <!-- task-1528：没有可作答的智能体时收起发送/抄送栏，只留一行说明。 -->
    <p
        v-if="noAgentRecipient"
        id="composer-no-agent"
        data-testid="composer-no-agent"
        class="px-2 text-xs text-muted-foreground"
    >
        {{ t("chat.input.noAgentRecipient") }}
    </p>
    <div
        v-else
        class="flex min-w-0 flex-col gap-2 sm:flex-row sm:flex-wrap sm:items-center"
        data-testid="composer-recipient-row"
    >
        <RecipientField
            v-if="showToTargets"
            class="min-w-0 w-full sm:w-auto sm:flex-1"
            :label="t('chat.input.toTargetsLabel')"
            :model-value="toTargetIds"
            :candidates="toTargetCandidates"
            :multiple="true"
            :placeholder="t('chat.input.recipientPlaceholder')"
            testid="to-targets"
            data-testid="to-targets-bar"
            :hint="t('chat.input.toHint')"
            hint-testid="composer-send-hint"
            @update:model-value="emit('to-change', $event)"
        />
        <!-- task-1410 N5：无候选不静默消失；与抄送同形（组件只画这一种禁用态）。 -->
        <ComposerRecipientEmpty
            v-else
            testid="to-expand-empty"
            :label="t('chat.input.toTargetsLabel')"
            :hint="t('chat.input.toHint')"
            hint-testid="to-empty-hint"
        />
        <ComposerRecipientEmpty
            v-if="!showCcSection"
            testid="cc-expand-empty"
            :label="t('chat.input.ccLabel')"
            :hint="t('chat.input.ccEmptyHint')"
            hint-testid="cc-empty-hint"
        />
        <div v-else class="flex min-w-0 w-full items-center gap-1 sm:w-auto sm:flex-none">
            <button
                v-if="!ccBarVisible"
                type="button"
                data-testid="cc-expand"
                class="inline-flex shrink-0 items-center gap-1 rounded-full bg-muted/40 px-2 py-0.5 text-xs text-muted-foreground shadow-xs transition-colors hover:bg-accent hover:text-foreground"
                @click="emit('expand-cc')"
            >
                <Plus class="size-3" />
                {{ t("chat.input.ccLabel") }}
            </button>
            <template v-else>
                <RecipientField
                    class="cc-field w-full max-w-full sm:w-56 sm:min-w-[13.5rem] sm:shrink-0"
                    :label="t('chat.input.ccLabel')"
                    :model-value="ccIds"
                    :candidates="ccCandidates"
                    :multiple="true"
                    :placeholder="t('chat.input.recipientPlaceholder')"
                    testid="cc"
                    data-testid="cc-bar"
                    :hint="t('chat.input.ccHint')"
                    hint-testid="composer-cc-hint"
                    @update:model-value="emit('cc-change', $event)"
                />
                <button
                    v-if="ccIds.length === 0"
                    type="button"
                    data-testid="cc-collapse"
                    :aria-label="t('chat.input.ccCollapse')"
                    class="inline-flex size-6 shrink-0 items-center justify-center rounded-sm text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:outline-none"
                    @click="emit('collapse-cc')"
                >
                    ×
                </button>
            </template>
        </div>
    </div>
</template>

<style scoped>
/*
 * RecipientField 的内层输入自带 `min-w-[9rem]`（task-1814 卡面证据：cc-input 144px
 * 曾大于 cc-bar 110px，父容器把子元素裁成竖排）。该根因在共享字段组件里；本卡写域只到
 * input-area，故只在 CC 字段上解除这层最小宽，TO 的原有行为不变。
 */
.cc-field :deep(.relative) {
    min-width: 0;
}
</style>
