<script setup lang="ts">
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

defineProps<{
    open: boolean;
    memberName: string;
    selfWarning: boolean;
    busy: boolean;
    problem: string;
}>();

const emit = defineEmits<{
    "update:open": [value: boolean];
    confirm: [];
}>();

const { t } = useI18n();
</script>

<template>
    <Dialog :open="open" @update:open="(value) => emit('update:open', value)">
        <DialogContent width="form" data-testid="org-member-remove-dialog">
            <DialogHeader>
                <DialogTitle>{{ t("orgMembers.writeConfirmRemoveTitle") }}</DialogTitle>
                <DialogDescription>{{ memberName }}</DialogDescription>
            </DialogHeader>
            <p class="text-sm text-muted-foreground">
                {{ t("orgMembers.writeConfirmRemoveOther") }}
            </p>
            <p v-if="selfWarning" class="text-xs text-destructive">
                {{ t("orgMembers.writeConfirmRemoveSelf") }}
            </p>
            <p
                v-if="problem"
                class="font-mono text-xs break-words text-destructive"
                data-testid="org-member-remove-problem"
            >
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
                    variant="destructive"
                    data-testid="org-member-remove-confirm"
                    :disabled="busy"
                    @click="emit('confirm')"
                >
                    {{ busy ? t("orgMembers.writeBusy") : t("orgMembers.writeConfirmRemove") }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
