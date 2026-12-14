<script setup lang="ts">
import { computed, ref, useTemplateRef } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { actionClassLabel as actionLabel } from "../../../../../lib/actionClassLabels";
import { validateField } from "../../../../../lib/formValidation";
import type { ApprovalRequest } from "../../../../../types";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import MotionStateIcon from "@/components/MotionStateIcon.vue";

const props = defineProps<{
    approval: ApprovalRequest;
    busy: boolean;
    submitted: boolean;
    error: string | null;
    canSubmit: boolean;
    validationMessage: string;
}>();

const emit = defineEmits<{
    cancel: [];
    submit: [];
}>();

const t = useT();
const runtimeT = useRuntimeT();

const savedLayer = defineModel<"workspace" | "user">("layer", { required: true });
const resource = defineModel<string>("resource", { required: true });
const wildcardConfirmed = defineModel<boolean>("wildcardConfirmed", { default: false });
const saveValidationError = defineModel<string | null>("validationError", { default: null });
const saveConfirmButton = useTemplateRef<HTMLButtonElement>("saveConfirmButton");

const normalizedResource = computed(() => resource.value.trim());

/**
 * 通配确认是**条件必选**：只有资源写成 '*（星号）' 时才必须勾。
 * boolean.required 判「值是字符串 true/false」⇒ 未勾选（布尔 false 归一空串）非法；
 * 资源不是通配时按「不适用 ⇒ 通过」喂 "true"，不把常规路径判成必填。
 */
const tried = ref(false);
const wildcardValidation = computed(() =>
    validateField(
        "boolean.required",
        normalizedResource.value === "*" ? wildcardConfirmed.value : "true",
        { touched: tried.value },
    ),
);

/** 提交入口：先置位 tried，非法值直接返回（父组件的 canSubmit 仍保留同一判据）。 */
function confirmSubmit(): void {
    tried.value = true;
    if (!props.canSubmit || wildcardValidation.value.submitDisabled) return;
    emit("submit");
}

defineExpose({ confirmButton: saveConfirmButton });
</script>

<template>
    <section data-testid="approval-save-confirm" class="space-y-4">
        <div>
            <h3 class="text-base font-semibold">
                {{ t("chat.approvalSaveRuleTitle") }}
            </h3>
            <p class="mt-1 text-sm text-muted-foreground">
                {{ t("chat.approvalSaveRuleDescription") }}
            </p>
        </div>

        <div class="space-y-1.5">
            <label for="approval-rule-layer" class="text-sm font-medium">{{
                t("chat.approvalRuleLayer")
            }}</label>
            <Select
                :model-value="savedLayer"
                :disabled="busy || submitted"
                @update:model-value="
                    (value) => (savedLayer = String(value) as 'workspace' | 'user')
                "
            >
                <SelectTrigger
                    id="approval-rule-layer"
                    data-testid="approval-rule-layer"
                    class="w-full rounded-lg border bg-background px-3 py-2 text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-60"
                >
                    <SelectValue />
                </SelectTrigger>
                <SelectContent>
                    <SelectItem value="workspace">{{
                        t("chat.approvalLayerWorkspace")
                    }}</SelectItem>
                    <SelectItem value="user">{{ t("chat.approvalLayerUser") }}</SelectItem>
                </SelectContent>
            </Select>
        </div>

        <div class="space-y-1.5">
            <label for="approval-rule-resource" class="text-sm font-medium">{{
                t("chat.approvalRuleResource")
            }}</label>
            <input
                id="approval-rule-resource"
                v-model="resource"
                data-testid="approval-rule-resource"
                type="text"
                class="w-full rounded-lg border bg-background px-3 py-2 text-sm font-mono outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-60"
                :disabled="busy || submitted"
                maxlength="512"
            />
        </div>

        <div data-testid="approval-rule-preview" class="rounded-lg border bg-muted/30 p-3 text-sm">
            <p class="mb-2 font-medium">{{ t("chat.approvalRulePreview") }}</p>
            <dl class="space-y-1 text-xs">
                <div class="flex items-start justify-between gap-3">
                    <dt class="shrink-0 text-muted-foreground">
                        {{ t("chat.approvalEvidenceActionClass") }}
                    </dt>
                    <dd class="font-mono">
                        {{
                            actionLabel(approval.policy?.actionClass, runtimeT) ||
                            t("chat.approvalRuleActionClassDerived")
                        }}
                    </dd>
                </div>
                <div class="flex items-start justify-between gap-3">
                    <dt class="shrink-0 text-muted-foreground">
                        {{ t("chat.approvalRuleResource") }}
                    </dt>
                    <dd class="break-all font-mono">
                        {{ normalizedResource || t("chat.approvalRuleResourceUnset") }}
                    </dd>
                </div>
                <div class="flex justify-between gap-3">
                    <dt class="text-muted-foreground">
                        {{ t("chat.approvalRuleEffect") }}
                    </dt>
                    <dd>{{ t("chat.approvalRuleAllow") }}</dd>
                </div>
            </dl>
        </div>

        <label v-if="normalizedResource === '*'" class="flex items-start gap-2 text-sm">
            <input
                v-model="wildcardConfirmed"
                data-form-field="boolean.required"
                data-testid="approval-rule-wildcard-confirm"
                type="checkbox"
                class="mt-0.5 size-4 rounded border"
                :disabled="busy || submitted"
            />
            <span>{{ t("chat.approvalRuleWildcardConfirmation") }}</span>
        </label>
        <p
            v-if="wildcardValidation.showError"
            data-testid="approval-rule-wildcard-error"
            class="text-sm text-destructive"
            role="alert"
        >
            {{ t(wildcardValidation.primaryIssue!.messageKey) }}
        </p>
        <p
            v-if="saveValidationError || validationMessage"
            data-testid="approval-rule-validation"
            class="text-sm text-destructive"
            role="alert"
        >
            {{ saveValidationError || validationMessage }}
        </p>

        <p
            data-testid="approval-rule-warning"
            class="rounded-lg border border-amber-500/40 bg-amber-500/10 p-3 text-sm text-foreground"
        >
            {{ t("chat.approvalPersistentWarning") }}
        </p>
        <p data-testid="approval-rule-preflight" class="text-xs text-muted-foreground">
            {{ t("chat.approvalPreflightUnavailable") }}
        </p>

        <p
            v-if="error"
            id="approval-error"
            data-testid="approval-error"
            class="text-sm text-destructive"
            role="alert"
        >
            {{ error }}
        </p>

        <div class="flex flex-wrap justify-end gap-2 border-t pt-3">
            <button
                type="button"
                data-testid="approval-save-back"
                class="inline-flex min-h-10 items-center justify-center rounded-lg border px-3 py-2 text-sm font-medium transition hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-50"
                :disabled="busy"
                @click="emit('cancel')"
            >
                {{ t("chat.approvalSaveBack") }}
            </button>
            <button
                ref="saveConfirmButton"
                type="button"
                data-testid="approval-save-confirm-button"
                class="inline-flex min-h-10 items-center justify-center rounded-lg bg-primary px-3 py-2 text-sm font-medium text-primary-foreground transition hover:opacity-90 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
                :disabled="!canSubmit || wildcardValidation.submitDisabled"
                @click="confirmSubmit"
            >
                <MotionStateIcon v-if="busy" state="running" size="size-4" class="mr-1.5" />
                {{ busy ? t("common.saving") : t("chat.approvalSaveConfirm") }}
            </button>
        </div>
    </section>
</template>
