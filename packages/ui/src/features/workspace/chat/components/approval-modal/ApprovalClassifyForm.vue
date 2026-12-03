<script setup lang="ts">
import { useTemplateRef } from "vue";
import { useI18n } from "vue-i18n";
import type { ApprovalPolicyShape } from "../../../../../types";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";
import MotionStateIcon from "@/components/MotionStateIcon.vue";

const props = defineProps<{
    busy: boolean;
    submitted: boolean;
    error: string | null;
    canSubmit: boolean;
}>();

const emit = defineEmits<{
    cancel: [];
    submit: [];
}>();

const { t } = useI18n();

const classifyActionClass = defineModel<string>("actionClass", { required: true });
const classifyShape = defineModel<ApprovalPolicyShape>("shape", { required: true });
const classifySubmitting = defineModel<boolean>("submitting", { default: false });
const classifyError = defineModel<string | null>("classificationError", { default: null });
const classifyInput = useTemplateRef<HTMLInputElement>("classifyInput");

const classifyActionClassSuggestions = ["read", "write", "delete", "exec", "network", "credential"];

defineExpose({ input: classifyInput });
</script>

<template>
    <section data-testid="approval-classifying" class="space-y-4">
        <div>
            <h3 class="text-base font-semibold">
                {{ t("chat.approvalClassifyTitle") }}
            </h3>
            <p class="mt-1 text-sm text-muted-foreground">
                {{ t("chat.approvalClassifyDescription") }}
            </p>
        </div>

        <div class="space-y-1.5">
            <label for="approval-classify-action-class" class="text-sm font-medium">
                {{ t("chat.approvalClassifyActionClass") }}
            </label>
            <input
                id="approval-classify-action-class"
                ref="classifyInput"
                v-model="classifyActionClass"
                data-testid="approval-classify-action-class"
                type="text"
                list="approval-classify-action-classes"
                autocomplete="off"
                maxlength="64"
                class="w-full rounded-lg border bg-background px-3 py-2 font-mono text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-60"
                :placeholder="t('chat.approvalClassifyActionClassPlaceholder')"
                :disabled="busy || submitted || classifySubmitting"
            />
            <datalist id="approval-classify-action-classes">
                <option v-for="item in classifyActionClassSuggestions" :key="item" :value="item" />
            </datalist>
            <p v-if="!classifyActionClass.trim()" class="text-xs text-muted-foreground">
                {{ t("chat.approvalClassifyActionClassRequired") }}
            </p>
        </div>

        <div class="space-y-1.5">
            <label for="approval-classify-shape" class="text-sm font-medium">{{
                t("chat.approvalClassifyShape")
            }}</label>
            <Select
                :model-value="classifyShape"
                :disabled="busy || submitted || classifySubmitting"
                @update:model-value="
                    (value) => (classifyShape = String(value) as ApprovalPolicyShape)
                "
            >
                <SelectTrigger
                    id="approval-classify-shape"
                    data-testid="approval-classify-shape"
                    class="w-full rounded-lg border bg-background px-3 py-2 text-sm outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-60"
                >
                    <SelectValue />
                </SelectTrigger>
                <SelectContent>
                    <SelectItem value="structured">{{
                        t("chat.approvalShapeStructured")
                    }}</SelectItem>
                    <SelectItem value="interpreter">{{
                        t("chat.approvalShapeInterpreter")
                    }}</SelectItem>
                    <SelectItem value="opaque">{{ t("chat.approvalShapeOpaque") }}</SelectItem>
                </SelectContent>
            </Select>
        </div>

        <p
            data-testid="approval-classify-authority"
            class="rounded-lg border border-border bg-muted/20 p-3 text-xs text-muted-foreground"
        >
            {{ t("chat.approvalClassifyAuthorityHint") }}
        </p>
        <p data-testid="approval-classify-once-note" class="text-xs text-muted-foreground">
            {{ t("chat.approvalClassifyRequiresOnce") }}
        </p>

        <p
            v-if="classifyError"
            data-testid="approval-classify-error"
            class="text-sm text-destructive"
            role="alert"
        >
            {{ classifyError }}
        </p>
        <p v-if="error" data-testid="approval-error" class="text-sm text-destructive" role="alert">
            {{ error }}
        </p>

        <div class="flex flex-wrap justify-end gap-2 border-t pt-3">
            <button
                type="button"
                data-testid="approval-classify-back"
                class="inline-flex min-h-10 items-center justify-center rounded-lg border px-3 py-2 text-sm font-medium transition hover:bg-accent focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-50"
                :disabled="busy || classifySubmitting"
                @click="emit('cancel')"
            >
                {{ t("chat.approvalClassifyBack") }}
            </button>
            <button
                type="button"
                data-testid="approval-classify-submit"
                class="inline-flex min-h-10 items-center justify-center rounded-lg bg-primary px-3 py-2 text-sm font-medium text-primary-foreground transition hover:opacity-90 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
                :disabled="!canSubmit"
                @click="emit('submit')"
            >
                <MotionStateIcon
                    v-if="classifySubmitting"
                    state="running"
                    size="size-4"
                    class="mr-1.5"
                />
                {{ t("chat.approvalClassifySubmit") }}
            </button>
        </div>
    </section>
</template>
