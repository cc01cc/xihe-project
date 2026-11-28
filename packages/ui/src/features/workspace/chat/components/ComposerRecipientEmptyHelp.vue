<script setup lang="ts">
import { ref } from "vue";
import { useI18n } from "vue-i18n";
import { Info } from "@lucide/vue";
import Dialog from "../../../../components/ui/dialog/Dialog.vue";
import DialogContent from "../../../../components/ui/dialog/DialogContent.vue";
import DialogHeader from "../../../../components/ui/dialog/DialogHeader.vue";
import DialogTitle from "../../../../components/ui/dialog/DialogTitle.vue";
import SessionParticipantsPanel from "../../components/SessionParticipantsPanel.vue";

defineProps<{
    sessionId: string;
    reasons: string[];
    actionLabel: string;
}>();

const { t } = useI18n();
const open = ref(false);
</script>

<template>
    <div
        data-testid="composer-recipient-empty-help"
        class="flex flex-wrap items-center gap-2 px-2 text-xs text-muted-foreground"
    >
        <Info class="size-3.5 shrink-0" aria-hidden="true" />
        <span data-testid="composer-recipient-empty-reason">{{ reasons.join(" ") }}</span>
        <button
            type="button"
            data-testid="composer-add-members"
            class="shrink-0 font-medium text-foreground underline underline-offset-2"
            @click="open = true"
        >
            {{ actionLabel }}
        </button>
    </div>

    <Dialog :open="open" @update:open="open = $event">
        <DialogContent
            width="workbench"
            class="max-h-[70vh] overflow-y-auto"
            data-testid="composer-members-dialog"
        >
            <DialogHeader>
                <DialogTitle>{{ t("chat.input.mentionsTitle") }}</DialogTitle>
            </DialogHeader>
            <SessionParticipantsPanel :session-id="sessionId" />
        </DialogContent>
    </Dialog>
</template>
