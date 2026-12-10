<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { Button } from "@/components/ui/button";
import BaseModal from "../../../../components/shared/BaseModal.vue";

/**
 * task-1741 (D-1995): Agent configuration issue for a Run-targeting message.
 *
 * This dialog never says the Session needs a model binding. It names the addressed Agent and the
 * missing configuration; auto-bind is offered only when the effective default profile supplies a
 * complete provider + model + connection identity.
 */
const props = withDefaults(
    defineProps<{
        show: boolean;
        agentName?: string | null;
        detail?: string | null;
        canAutoBind?: boolean;
    }>(),
    {
        agentName: null,
        detail: null,
        canAutoBind: false,
    },
);

const emit = defineEmits<{
    close: [];
    retry: [];
    settings: [];
}>();

const { t } = useI18n();

const body = computed(() =>
    t("chat.providerBindingGuideProviderRequired", {
        agent: props.agentName ?? t("chat.providerBindingGuideUnknownAgent"),
        missing: t("chat.providerBindingGuideMissingDefaultModel"),
    }),
);
</script>

<template>
    <BaseModal
        width="form"
        :show="show"
        :title="t('chat.providerBindingGuideTitle')"
        @close="emit('close')"
    >
        <p
            data-testid="provider-binding-guide-body"
            class="text-sm leading-relaxed text-muted-foreground"
        >
            {{ body }}
        </p>
        <p
            v-if="!canAutoBind"
            data-testid="provider-binding-guide-alternative"
            class="mt-2 text-xs leading-relaxed text-muted-foreground"
        >
            {{ t("errors.recoveryProviderAlternative") }}
        </p>
        <p
            v-if="detail"
            data-testid="provider-binding-guide-detail"
            class="mt-2 break-all text-xs text-muted-foreground/80"
        >
            <!-- task-846：detail 是诊断字段（可能是 CP 英文原文），显式标成技术详情而非主文案。 -->
            <span class="font-medium">{{ t("errors.technicalDetail") }}：</span>{{ detail }}
        </p>
        <div class="mt-5 flex justify-end gap-2">
            <Button
                variant="outline"
                data-testid="provider-binding-guide-settings"
                @click="emit('settings')"
            >
                {{ t("chat.providerBindingGuideSettings") }}
            </Button>
            <Button
                v-if="canAutoBind"
                data-testid="provider-binding-guide-retry"
                @click="emit('retry')"
            >
                {{ t("chat.providerBindingGuideRetry") }}
            </Button>
        </div>
    </BaseModal>
</template>
