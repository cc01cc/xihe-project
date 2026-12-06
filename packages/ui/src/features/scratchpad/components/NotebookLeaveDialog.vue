<script setup lang="ts">
import { useI18n } from "vue-i18n";
import {
    AlertDialog,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../../../components/ui/alert-dialog";
import { Button } from "../../../components/ui/button";

defineProps<{ open: boolean }>();
const emit = defineEmits<{ keep: []; discard: [] }>();
const { t } = useI18n();
</script>

<template>
    <AlertDialog :open="open" @update:open="(value: boolean) => !value && emit('keep')">
        <AlertDialogContent data-testid="scratchpad-leave-confirm">
            <AlertDialogHeader>
                <AlertDialogTitle>{{ t("workspaceNav.scratchpadPage.title") }}</AlertDialogTitle>
                <AlertDialogDescription>
                    {{ t("workspaceNav.scratchpadPage.unsavedChanges") }}
                </AlertDialogDescription>
            </AlertDialogHeader>
            <AlertDialogFooter>
                <AlertDialogCancel data-testid="scratchpad-leave-keep" @click="emit('keep')">
                    {{ t("workspaceNav.scratchpadPage.keepEditing") }}
                </AlertDialogCancel>
                <Button
                    variant="destructive"
                    data-testid="scratchpad-leave-discard"
                    @click="emit('discard')"
                >
                    {{ t("workspaceNav.scratchpadPage.discardChanges") }}
                </Button>
            </AlertDialogFooter>
        </AlertDialogContent>
    </AlertDialog>
</template>
