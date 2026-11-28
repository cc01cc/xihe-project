<script setup lang="ts">
import { ref, watch } from "vue";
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

const props = defineProps<{
    open: boolean;
    memberName: string;
    unitChoices: ReadonlyArray<{ id: string; name: string; depth: number }>;
    unitChoicesState: "idle" | "loading" | "ready" | "error";
    busy: boolean;
    problem: string;
}>();

const emit = defineEmits<{
    "update:open": [value: boolean];
    confirm: [unitId: string];
    "load-units": [];
}>();

const { t } = useI18n();
const target = ref("");

watch(
    () => props.open,
    (open) => {
        if (!open) return;
        target.value = "";
        emit("load-units");
    },
);

function confirm(): void {
    if (!target.value) return;
    emit("confirm", target.value);
}
</script>

<template>
    <Dialog :open="open" @update:open="(value) => emit('update:open', value)">
        <DialogContent width="form" data-testid="org-member-move-dialog">
            <DialogHeader>
                <DialogTitle>{{ t("orgMembers.rowMoveTitle") }}</DialogTitle>
                <DialogDescription>
                    {{ t("orgMembers.rowMoveDesc", { name: memberName }) }}
                </DialogDescription>
            </DialogHeader>
            <p v-if="unitChoicesState === 'loading'" class="text-sm text-muted-foreground">
                {{ t("orgMembers.batchMoveLoading") }}
            </p>
            <p v-else-if="unitChoicesState === 'error'" class="text-sm text-destructive">
                {{ t("orgMembers.batchMoveLoadFailed") }}
            </p>
            <Select v-else v-model="target">
                <SelectTrigger class="w-full" data-testid="org-member-move-target">
                    <SelectValue :placeholder="t('orgMembers.batchMoveTarget')" />
                </SelectTrigger>
                <SelectContent>
                    <SelectItem v-for="choice in unitChoices" :key="choice.id" :value="choice.id">
                        {{ "—".repeat(choice.depth) }} {{ choice.name }}
                    </SelectItem>
                </SelectContent>
            </Select>
            <p class="text-xs text-muted-foreground">{{ t("orgMembers.batchMoveHint") }}</p>
            <p v-if="problem" class="font-mono text-xs break-words text-destructive">
                {{ problem }}
            </p>
            <DialogFooter>
                <Button
                    type="button"
                    variant="ghost"
                    :disabled="busy"
                    @click="emit('update:open', false)"
                >
                    {{ t("orgMembers.writeCancel") }}
                </Button>
                <Button
                    type="button"
                    :disabled="busy || !target"
                    data-testid="org-member-move-confirm"
                    @click="confirm"
                >
                    {{ busy ? t("orgMembers.writeBusy") : t("orgMembers.batchMoveConfirm") }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
