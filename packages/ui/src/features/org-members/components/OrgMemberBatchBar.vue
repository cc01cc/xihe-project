<script setup lang="ts">
import { computed, ref } from "vue";
import { useI18n } from "vue-i18n";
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
    roleOptions: ReadonlyArray<{ id: string; name: string }>;
    moveBlockedReason: string;
    removeBlockedReason: string;
    roleBlockedReason: string;
}>();

const emit = defineEmits<{
    move: [unitId: string];
    remove: [];
    "change-role": [roleId: string];
    "load-units": [];
    "clear-results": [];
}>();

const { t } = useI18n();
const moveOpen = ref(false);
const removeOpen = ref(false);
const roleOpen = ref(false);
const targetUnit = ref("");
const targetRole = ref("__none__");

const roleChoices = computed(() => [
    { id: "__none__", name: t("orgMembers.roleNone") },
    ...props.roleOptions,
]);
const succeed = computed(() => props.results.filter((row) => row.ok).length);
const failed = computed(() => props.results.filter((row) => !row.ok).length);
const blockedReasons = computed(() => [
    ...new Set(
        [props.moveBlockedReason, props.removeBlockedReason, props.roleBlockedReason].filter(
            Boolean,
        ),
    ),
]);

function openMove(): void {
    targetUnit.value = "";
    moveOpen.value = true;
    emit("load-units");
}

function openRole(): void {
    targetRole.value = "__none__";
    roleOpen.value = true;
}

function confirmMove(): void {
    if (!targetUnit.value) return;
    emit("move", targetUnit.value);
    moveOpen.value = false;
}

function confirmRemove(): void {
    emit("remove");
    removeOpen.value = false;
}

function confirmRole(): void {
    emit("change-role", targetRole.value === "__none__" ? "" : targetRole.value);
    roleOpen.value = false;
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
        <Button
            type="button"
            variant="outline"
            size="sm"
            :disabled="busy || selectedCount === 0 || !!roleBlockedReason"
            :title="roleBlockedReason || undefined"
            data-testid="org-member-batch-role"
            @click="openRole"
        >
            {{ t("orgMembers.batchRole") }}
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
                <Select v-else v-model="targetUnit">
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
                        :disabled="busy || !targetUnit"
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

        <Dialog :open="roleOpen" @update:open="roleOpen = $event">
            <DialogContent width="form" data-testid="org-member-batch-role-dialog">
                <DialogHeader>
                    <DialogTitle>{{ t("orgMembers.batchRoleTitle") }}</DialogTitle>
                    <DialogDescription>{{ t("orgMembers.batchRoleDesc") }}</DialogDescription>
                </DialogHeader>
                <Select v-model="targetRole">
                    <SelectTrigger class="w-full" data-testid="org-member-batch-role-target">
                        <SelectValue />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem
                            v-for="choice in roleChoices"
                            :key="choice.id"
                            :value="choice.id"
                        >
                            {{ choice.name }}
                        </SelectItem>
                    </SelectContent>
                </Select>
                <DialogFooter>
                    <Button
                        type="button"
                        variant="ghost"
                        :disabled="busy"
                        @click="roleOpen = false"
                    >
                        {{ t("orgMembers.writeCancel") }}
                    </Button>
                    <Button
                        type="button"
                        :disabled="busy"
                        data-testid="org-member-batch-role-confirm"
                        @click="confirmRole"
                    >
                        {{ busy ? t("orgMembers.writeBusy") : t("orgMembers.batchRoleConfirm") }}
                    </Button>
                </DialogFooter>
            </DialogContent>
        </Dialog>
    </div>
</template>
