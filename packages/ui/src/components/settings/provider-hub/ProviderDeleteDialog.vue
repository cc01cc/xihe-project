<script setup lang="ts">
import { useI18n } from "vue-i18n";
import AlertDialog from "../../ui/alert-dialog/AlertDialog.vue";
import AlertDialogContent from "../../ui/alert-dialog/AlertDialogContent.vue";
import AlertDialogDescription from "../../ui/alert-dialog/AlertDialogDescription.vue";
import AlertDialogTitle from "../../ui/alert-dialog/AlertDialogTitle.vue";
import type { ProviderConnection } from "../../../types/providerConnection";
import type { DeleteImpact } from "../../../services/providerConnectionService";

const props = defineProps<{
    target: ProviderConnection | null;
    impact: DeleteImpact | null;
    impactLoading: boolean;
    deleting: boolean;
    error: string;
    impactSummary: (impact: DeleteImpact) => string[];
}>();

const emit = defineEmits<{
    "update:open": [open: boolean];
    cancel: [];
    confirm: [];
}>();

const { t } = useI18n();
</script>

<template>
    <!-- PLAN-0505 删除二次确认：预览计数 → 确认 → 回显；取消即零变更。 -->
    <AlertDialog :open="!!props.target" @update:open="(value) => emit('update:open', value)">
        <AlertDialogContent
            v-if="props.target"
            data-testid="provider-delete-confirm-modal"
            width="confirm"
            class="max-h-[calc(100vh-2rem)] overflow-y-auto flex flex-col rounded-xl border bg-card p-0 shadow-2xl"
        >
            <header class="border-b px-5 py-4">
                <AlertDialogTitle class="text-lg font-semibold text-destructive">
                    {{ t("settings.providerHub.deleteTitle") }}
                </AlertDialogTitle>
                <AlertDialogDescription class="mt-1 text-sm text-muted-foreground">
                    {{
                        t("settings.providerHub.deleteConfirmDesc", {
                            label: props.target.label,
                        })
                    }}
                </AlertDialogDescription>
            </header>
            <div class="px-5 py-4 text-sm">
                <p v-if="props.impactLoading" class="text-muted-foreground">
                    {{ t("settings.providerHub.deleteImpactLoading") }}
                </p>
                <template v-else-if="props.impact">
                    <div
                        v-if="props.impact.blocked"
                        class="rounded-lg border border-destructive/40 bg-background px-3 py-2.5"
                        data-testid="provider-delete-blocked"
                    >
                        <p class="font-semibold text-destructive">
                            {{
                                t("settings.providerHub.deleteBlocked", {
                                    count: props.impact.sessionCount,
                                })
                            }}
                        </p>
                        <p class="mt-1 text-xs text-muted-foreground">
                            {{ t("settings.providerHub.deleteBlockedHint") }}
                        </p>
                    </div>
                    <div
                        v-else-if="props.impactSummary(props.impact).length > 0"
                        data-testid="provider-delete-impact-summary"
                    >
                        <p class="mb-1.5 font-semibold">
                            {{ t("settings.providerHub.deleteCascade") }}
                        </p>
                        <ul class="list-inside list-disc space-y-0.5 text-muted-foreground">
                            <li v-for="part in props.impactSummary(props.impact)" :key="part">
                                {{ part }}
                            </li>
                        </ul>
                        <p class="mt-2 text-xs text-muted-foreground">
                            {{ t("settings.providerHub.deleteCascadeNote") }}
                        </p>
                    </div>
                    <p v-else class="text-muted-foreground">
                        {{ t("settings.providerHub.deleteNoRefs") }}
                    </p>
                </template>
                <p
                    v-if="props.error"
                    class="mt-2 text-destructive"
                    data-testid="provider-delete-error"
                >
                    {{ props.error }}
                </p>
            </div>
            <footer class="flex justify-end gap-2 border-t bg-muted/30 px-5 py-3.5">
                <button
                    type="button"
                    class="rounded-md border px-3.5 py-2 text-xs text-muted-foreground transition-colors hover:border-primary hover:text-foreground disabled:opacity-50"
                    :disabled="props.deleting"
                    data-testid="provider-delete-cancel"
                    @click="emit('cancel')"
                >
                    {{ t("settings.providerHub.cancel") }}
                </button>
                <button
                    type="button"
                    class="rounded-md bg-destructive px-3.5 py-2 text-xs font-semibold text-destructive-foreground transition-opacity hover:opacity-90 disabled:opacity-50"
                    :disabled="
                        props.impactLoading ||
                        props.deleting ||
                        !props.impact ||
                        !!props.impact.blocked
                    "
                    data-testid="provider-delete-confirm"
                    @click="emit('confirm')"
                >
                    {{
                        props.deleting
                            ? t("settings.providerHub.deleting")
                            : t("settings.providerHub.confirmDelete")
                    }}
                </button>
            </footer>
        </AlertDialogContent>
    </AlertDialog>
</template>
