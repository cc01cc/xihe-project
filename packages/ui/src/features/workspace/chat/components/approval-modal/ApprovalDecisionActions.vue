<script setup lang="ts">
import { computed, useTemplateRef } from "vue";
import { useT } from "@/i18n/useT";
import { ShieldCheck } from "@lucide/vue";
import type { ApprovalRequest } from "../../../../../types";
import MotionStateIcon from "@/components/MotionStateIcon.vue";

const props = defineProps<{
    /**
     * 折叠区（高级选项）的展开态由父层持有：`cancelSaveConfirmation` 回到操作区时，
     * 这一段是 v-if/v-else 重挂的新实例，原生 `<details>` 的 open 会丢；只有父层能把它恢复，
     * 而「保存为规则」按钮就藏在折叠区里（`focus()` 对不可见元素是静默 no-op）。
     */
    advancedOpen: boolean;
    approval: ApprovalRequest;
    draft: string;
    busy: boolean;
    submitted: boolean;
    error: string | null;
    resolvedElsewhere: boolean;
    isUnclassifiedPolicy: boolean;
    canSubmit: boolean;
    canSubmitReject: boolean;
    feedbackTooLong: boolean;
    canOfferSessionTier: boolean;
    canOfferSavedTier: boolean;
    showClassifyEntry: boolean;
    tierGateReason: string;
}>();

const emit = defineEmits<{
    "update:advanced-open": [value: boolean];
    "update:draft": [value: string];
    "submit-allow": [decision: "once" | "session"];
    "open-save": [];
    "open-classify": [];
    "submit-reject": [];
}>();

const t = useT();

const onceButton = useTemplateRef<HTMLButtonElement>("onceButton");
const sessionButton = useTemplateRef<HTMLButtonElement>("sessionButton");
const saveButton = useTemplateRef<HTMLButtonElement>("saveButton");
const classifyEntryButton = useTemplateRef<HTMLButtonElement>("classifyEntryButton");
const feedback = computed({
    get: () => props.draft,
    set: (value: string) => emit("update:draft", value),
});
const canSubmitSession = computed(() => props.canSubmit && props.canOfferSessionTier);

defineExpose({ onceButton, sessionButton, saveButton, classifyEntryButton });
</script>

<template>
    <p
        v-if="resolvedElsewhere"
        data-testid="approval-resolved-elsewhere"
        class="mb-4 rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-sm"
        role="status"
    >
        {{ t("workspace.approvalResolvedElsewhere") }}
        <span class="block text-xs text-muted-foreground">
            {{ t("workspace.approvalResolvedElsewhereDraftKept") }}
        </span>
    </p>

    <p
        v-if="error"
        id="approval-error"
        data-testid="approval-error"
        class="mb-3 text-sm text-destructive"
        role="alert"
    >
        {{ error }}
    </p>
    <div class="flex flex-wrap justify-end gap-2 border-t pt-3">
        <button
            ref="onceButton"
            data-testid="approval-approve"
            type="button"
            class="order-first inline-flex min-h-10 items-center justify-center rounded-lg bg-primary px-3 py-2 text-sm font-medium text-primary-foreground transition hover:opacity-90 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
            :disabled="!canSubmit"
            @click="emit('submit-allow', 'once')"
        >
            <MotionStateIcon v-if="busy" state="running" size="size-4" class="mr-1.5" />
            {{ busy ? t("common.saving") : t("chat.approvalAllowOnce") }}
        </button>
        <button
            ref="sessionButton"
            data-testid="approval-allow-session"
            type="button"
            class="inline-flex min-h-10 items-center justify-center rounded-lg border px-3 py-2 text-sm font-medium transition hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
            :disabled="!canSubmitSession"
            :title="canOfferSessionTier ? undefined : tierGateReason"
            @click="emit('submit-allow', 'session')"
        >
            {{ t("chat.approvalAllowSession") }}
        </button>
        <button
            data-testid="approval-reject"
            type="button"
            class="inline-flex min-h-10 items-center justify-center rounded-lg border border-destructive/40 px-3 py-2 text-sm font-medium text-destructive transition hover:bg-destructive/10 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
            :disabled="!canSubmitReject"
            @click="emit('submit-reject')"
        >
            {{ t("chat.reject") }}
        </button>
    </div>

    <details
        data-testid="approval-advanced-options"
        class="mt-4 rounded-lg border bg-muted/20 p-3"
        :open="advancedOpen"
        @toggle="emit('update:advanced-open', ($event.currentTarget as HTMLDetailsElement).open)"
    >
        <summary class="cursor-pointer text-sm font-medium">
            {{ t("chat.approvalAdvancedOptions") }}
        </summary>
        <div class="mt-3 space-y-3">
            <p
                v-if="!canOfferSessionTier"
                data-testid="approval-session-unavailable"
                class="text-xs text-muted-foreground"
            >
                {{ t("chat.approvalSessionUnavailable") }}
            </p>
            <p
                v-if="isUnclassifiedPolicy"
                data-testid="approval-unclassified-notice"
                class="rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-sm"
                role="status"
            >
                {{ t("chat.approvalUnclassifiedNotice") }}
            </p>
            <p
                v-if="tierGateReason"
                data-testid="approval-tier-gate-reason"
                class="text-xs text-muted-foreground"
            >
                {{ tierGateReason }}
            </p>

            <div class="flex flex-wrap gap-2">
                <button
                    v-if="canOfferSavedTier"
                    ref="saveButton"
                    data-testid="approval-save-rule"
                    type="button"
                    class="inline-flex min-h-10 items-center justify-center rounded-lg border px-3 py-2 text-sm font-medium transition hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
                    :disabled="!canSubmit"
                    @click="emit('open-save')"
                >
                    {{ t("chat.approvalSaveRule") }}
                </button>
                <button
                    v-if="showClassifyEntry"
                    ref="classifyEntryButton"
                    data-testid="approval-classify-entry"
                    type="button"
                    class="inline-flex min-h-10 items-center justify-center gap-1.5 rounded-lg border border-amber-500/40 px-3 py-2 text-sm font-medium transition hover:bg-amber-500/10 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
                    :disabled="!canSubmit"
                    @click="emit('open-classify')"
                >
                    <ShieldCheck class="size-4" aria-hidden="true" />
                    {{ t("chat.approvalClassifyAndAllow") }}
                </button>
            </div>

            <div class="space-y-1.5">
                <label for="approval-feedback" class="text-sm font-medium">{{
                    t("chat.approvalRejectFeedbackLabel")
                }}</label>
                <p class="text-xs text-muted-foreground">
                    {{ t("chat.approvalRejectFeedbackOptional") }}
                </p>
                <textarea
                    id="approval-feedback"
                    v-model="feedback"
                    data-testid="approval-feedback"
                    rows="3"
                    class="w-full resize-y rounded-lg border bg-background px-3 py-2 text-sm outline-none transition focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-60"
                    :placeholder="t('chat.approvalRejectFeedbackPlaceholder')"
                    :disabled="busy || submitted"
                    maxlength="512"
                />
                <p
                    v-if="feedbackTooLong"
                    data-testid="approval-feedback-validation"
                    class="text-sm text-destructive"
                    role="alert"
                >
                    {{ t("chat.approvalRejectFeedbackTooLong") }}
                </p>
            </div>
        </div>
    </details>
</template>
