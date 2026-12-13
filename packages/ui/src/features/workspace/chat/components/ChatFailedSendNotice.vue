<script setup lang="ts">
import { computed } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import type { ErrorPresentation } from "../../../../lib/errorMessages";
import {
    errorRecoveryActionsForCode,
    errorRecoveryForCode,
    type ErrorRecoveryActionId,
} from "../../../../lib/errorRecovery";
import type { Message } from "../../../../types";
import ErrorRecoveryNotice from "./ErrorRecoveryNotice.vue";

/**
 * Persistent notice for a failed send.
 * Name the connection and model involved.
 * The first screen is "what happened + where to fix"; code and raw detail
 * move into Technical details.
 */
const props = defineProps<{
    notice: Message;
    presentation: ErrorPresentation;
    agentName: string | null;
    target: { connection: string; model: string } | null;
}>();

const emit = defineEmits<{
    recover: [payload: { code: string; messageId: string; action: ErrorRecoveryActionId }];
}>();

const t = useT();
const runtimeT = useRuntimeT();

const recovery = computed(() => errorRecoveryForCode(props.notice.errorCode));
const actions = computed(() => {
    if (!recovery.value) {
        return [{ id: "retry" as const, label: t("common.retry"), emphasis: "primary" as const }];
    }
    return errorRecoveryActionsForCode(props.notice.errorCode, widenTranslate(t));
});
const alternative = computed(() =>
    recovery.value ? runtimeT(recovery.value.alternativeKey) : null,
);
const copy = computed(() =>
    recovery.value ? runtimeT(recovery.value.copyKey) : props.presentation.copy,
);
const title = computed(() =>
    props.agentName ? t("chat.delivery.failureTarget", { name: props.agentName }) : t("chat.error"),
);
const context = computed(() =>
    props.target
        ? t("chat.failedSendTarget", {
              connection: props.target.connection,
              model: props.target.model,
          })
        : null,
);
</script>

<template>
    <ErrorRecoveryNotice
        testid="chat-failed-send"
        title-testid="chat-failed-send-agent"
        :title="title"
        :code="notice.errorCode ?? ''"
        :copy="copy"
        :actions="actions"
        :alternative="alternative"
        :context="context"
        :detail="presentation.technicalDetail"
        class="mx-4 mt-2"
        @action="
            emit('recover', { code: notice.errorCode ?? '', messageId: notice.id, action: $event })
        "
    />
</template>
