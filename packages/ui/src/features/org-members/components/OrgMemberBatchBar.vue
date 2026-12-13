<script setup lang="ts">
import { computed, ref } from "vue";
import { useT } from "@/i18n/useT";
import { validateField } from "../../../lib/formValidation";
import { Button } from "../../../components/ui/button";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../../../components/ui/dialog";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import type { OrgMemberBatchOutcome } from "../composables/useOrgMemberTable";

const props = defineProps<{
    selectedCount: number;
    busy: boolean;
    results: ReadonlyArray<OrgMemberBatchOutcome>;
    unitChoices: ReadonlyArray<{ id: string; name: string; depth: number }>;
    unitChoicesState: "idle" | "loading" | "ready" | "error";
    moveBlockedReason: string;
    removeBlockedReason: string;
}>();

const emit = defineEmits<{
    move: [unitId: string];
    remove: [];
    "load-units": [];
    "clear-results": [];
}>();

const t = useT();
const moveOpen = ref(false);
const removeOpen = ref(false);
const targetUnit = ref("");
/** 未选目标单元 = 「必填未填」：通用族 select.required，与单条搬移弹窗同一判据。 */
const tried = ref(false);
const targetUnitValidation = computed(() =>
    validateField("select.required", targetUnit.value, { touched: tried.value }),
);

const succeed = computed(() => props.results.filter((row) => row.ok).length);
const failed = computed(() => props.results.filter((row) => !row.ok).length);
const blockedReasons = computed(() => [
    ...new Set([props.moveBlockedReason, props.removeBlockedReason].filter(Boolean)),
]);

function openMove(): void {
    targetUnit.value = "";
    tried.value = false;
    moveOpen.value = true;
    emit("load-units");
}

function confirmMove(): void {
    tried.value = true;
    if (targetUnitValidation.value.submitDisabled) return;
    emit("move", targetUnit.value);
    moveOpen.value = false;
}

function confirmRemove(): void {
    emit("remove");
    removeOpen.value = false;
}
</script>

<template>
    <div
        v-if="selectedCount > 0 || results.length > 0"
        class="flex flex-wrap items-center gap-2 border-b bg-muted/20 px-4 py-2"
        data-testid="org-member-batch"
    >
        <p class="text-xs font-medium" data-testid="org-member-batch-count">
            {{ t("orgMembers.batchSelected", { count: selectedCount }) }}
        </p>
        <Button
            type="button"
            variant="outline"
            size="sm"
            :disabled="busy || selectedCount === 0 || !!moveBlockedReason"
            :title="moveBlockedReason || undefined"
            data-testid="org-member-batch-move"
            @click="openMove"
        >
            {{ t("orgMembers.batchMove") }}
        </Button>
        <Button
            type="button"
            variant="outline"
            size="sm"
            class="text-destructive"
            :disabled="busy || selectedCount === 0 || !!removeBlockedReason"
            :title="removeBlockedReason || undefined"
            data-testid="org-member-batch-remove"
            @click="removeOpen = true"
        >
            {{ t("orgMembers.batchRemove") }}
        </Button>
        <p
            v-for="reason in blockedReasons"
            :key="reason"
            class="w-full text-xs text-muted-foreground"
        >
            {{ reason }}
        </p>
        <div
            v-if="results.length"
            class="flex w-full flex-col gap-1"
            data-testid="org-member-batch-results"
        >
            <div class="flex items-center gap-2">
                <p class="text-xs font-medium">
                    {{ t("orgMembers.batchResultSummary", { ok: succeed, failed }) }}
                </p>
                <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    data-testid="org-member-batch-clear-results"
                    @click="emit('clear-results')"
                >
                    {{ t("orgMembers.batchResultClear") }}
                </Button>
            </div>
            <ul class="max-h-32 space-y-0.5 overflow-y-auto">
                <li
                    v-for="row in results"
                    :key="row.key"
                    class="text-xs"
                    :class="row.ok ? 'text-muted-foreground' : 'text-destructive'"
                    :data-testid="'org-member-batch-result-' + row.key"
                >
                    <span class="font-medium">{{ row.name }}</span>
                    <span> · </span>
                    <span>
                        {{
                            row.ok
                                ? t("orgMembers.batchResultSuccess")
                                : t("orgMembers.batchResultFailure", { detail: row.detail })
                        }}
                    </span>
                </li>
            </ul>
        </div>

        <Dialog :open="moveOpen" @update:open="moveOpen = $event">
            <DialogContent width="form" data-testid="org-member-batch-move-dialog">
                <DialogHeader>
                    <DialogTitle>{{ t("orgMembers.batchMoveTitle") }}</DialogTitle>
                    <DialogDescription>{{ t("orgMembers.batchMoveDesc") }}</DialogDescription>
                </DialogHeader>
                <p v-if="unitChoicesState === 'loading'" class="text-sm text-muted-foreground">
                    {{ t("orgMembers.batchMoveLoading") }}
                </p>
                <p v-else-if="unitChoicesState === 'error'" class="text-sm text-destructive">
                    {{ t("orgMembers.batchMoveLoadFailed") }}
                </p>
                <Select v-else v-model="targetUnit" data-form-field="select.required">
                    <SelectTrigger class="w-full" data-testid="org-member-batch-move-target">
                        <SelectValue :placeholder="t('orgMembers.batchMoveTarget')" />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem
                            v-for="choice in unitChoices"
                            :key="choice.id"
                            :value="choice.id"
                        >
                            {{ "—".repeat(choice.depth) }} {{ choice.name }}
                        </SelectItem>
                    </SelectContent>
                </Select>
                <p class="text-xs text-muted-foreground">{{ t("orgMembers.batchMoveHint") }}</p>
                <p v-if="targetUnitValidation.showError" class="text-xs text-destructive">
                    {{ t(targetUnitValidation.primaryIssue!.messageKey) }}
                </p>
                <DialogFooter>
                    <Button
                        type="button"
                        variant="ghost"
                        :disabled="busy"
                        @click="moveOpen = false"
                    >
                        {{ t("orgMembers.writeCancel") }}
                    </Button>
                    <Button
                        type="button"
                        :disabled="busy || targetUnitValidation.submitDisabled"
                        data-testid="org-member-batch-move-confirm"
                        @click="confirmMove"
                    >
                        {{ busy ? t("orgMembers.writeBusy") : t("orgMembers.batchMoveConfirm") }}
                    </Button>
                </DialogFooter>
            </DialogContent>
        </Dialog>

        <Dialog :open="removeOpen" @update:open="removeOpen = $event">
            <DialogContent width="form" data-testid="org-member-batch-remove-dialog">
                <DialogHeader>
                    <DialogTitle>{{ t("orgMembers.batchRemoveTitle") }}</DialogTitle>
                    <DialogDescription>
                        {{ t("orgMembers.batchRemoveDesc", { count: selectedCount }) }}
                    </DialogDescription>
                </DialogHeader>
                <DialogFooter>
                    <Button
                        type="button"
                        variant="ghost"
                        :disabled="busy"
                        @click="removeOpen = false"
                    >
                        {{ t("orgMembers.writeCancel") }}
                    </Button>
                    <Button
                        type="button"
                        variant="destructive"
                        :disabled="busy"
                        data-testid="org-member-batch-remove-confirm"
                        @click="confirmRemove"
                    >
                        {{ busy ? t("orgMembers.writeBusy") : t("orgMembers.batchRemoveConfirm") }}
                    </Button>
                </DialogFooter>
            </DialogContent>
        </Dialog>
    </div>
</template>
