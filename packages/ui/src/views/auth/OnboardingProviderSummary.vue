<script setup lang="ts">
import { useI18n } from "vue-i18n";
import Loader2 from "@/components/MotionStateIcon.vue";

/**
 * 首跑向导的「模型已就绪」摘要块（成功态 + 进入失败的重试出口）。
 *
 * <p>从 OnboardingView 抽出的纯展示段：渲染顺序、testid、class 与父组件里逐字一致；
 * 状态仍由父组件持有，本组件只把重试点击经 finish 事件递回。</p>
 */
defineProps<{
    providerModel: string | null;
    welcomeLandingBusy: boolean;
    welcomeLandingError: string | null;
}>();

const emit = defineEmits<{ finish: [] }>();

const { t } = useI18n();
</script>

<template>
    <div
        v-if="providerModel"
        data-testid="onboarding-provider-summary"
        class="space-y-2 rounded-md border bg-muted/20 p-3"
    >
        <p role="status" class="text-sm">
            {{ t("onboarding.providerWizardReady", { model: providerModel }) }}
        </p>
        <p
            v-if="welcomeLandingBusy"
            role="status"
            data-testid="onboarding-provider-entering"
            class="flex items-center gap-2 text-xs text-muted-foreground"
        >
            <Loader2 class="size-3.5" aria-hidden="true" />
            {{ t("onboarding.providerWizardEntering") }}
        </p>
    </div>
    <p
        v-if="welcomeLandingError"
        role="alert"
        data-testid="onboarding-provider-welcome-error"
        class="rounded-md border border-destructive/30 px-3 py-2 text-sm text-destructive"
    >
        {{ welcomeLandingError }}
    </p>
    <button
        v-if="welcomeLandingError"
        type="button"
        data-testid="onboarding-provider-finish"
        class="w-full rounded-md bg-primary px-4 py-2 font-medium text-primary-foreground disabled:opacity-60"
        :disabled="welcomeLandingBusy"
        @click="emit('finish')"
    >
        {{ t("onboarding.providerWizardRetryEnter") }}
    </button>
</template>
