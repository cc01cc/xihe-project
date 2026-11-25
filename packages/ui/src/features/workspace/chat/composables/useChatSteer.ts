import { computed, ref, watch, type Ref } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { ApiError, api } from "../../../../composables/api";
import { presentCauseError, type ErrorPresentation } from "../../../../lib/errorMessages";
import type { AttachmentFile, SessionDerivedStateResponse } from "../../../../types";

/**
 * task-188 S3（MVP⑤）：steer 插话入口（task-1098 从 `ChatPanel.vue` 逐字外移）。
 *
 * <p>复用既有 composer（InputArea 零改动）：steer 模式下 `@send` 改道 `POST /steers`。
 * 面板写面裁定不冲突 —— steer 的写原语就是 CP 的 steer 端点本身。</p>
 */
export function useChatSteer(opts: {
    sessionId: () => string;
    derivedState: Ref<SessionDerivedStateResponse | null>;
    followUpQueueMode: Ref<boolean>;
}) {
    const { t } = useI18n();

    const steerMode = ref(false);
    const steerTargetId = ref<string | null>(null);
    const steerSending = ref(false);
    const steerError = ref<ErrorPresentation | null>(null);

    /** 可插话目标 = 本会话 derived-state 的存活子会话（PLAN-0408 契约，既有读面零新增）。 */
    const steerTargets = computed<SessionDerivedStateResponse["activeChildren"]>(
        () => opts.derivedState.value?.activeChildren ?? [],
    );
    const steerEntryVisible = computed(
        () => steerTargets.value.length > 0 && !steerMode.value && !opts.followUpQueueMode.value,
    );

    function enterSteerMode(): void {
        steerTargetId.value = steerTargets.value[0]?.childSessionId ?? null;
        steerError.value = null;
        steerMode.value = true;
    }

    function exitSteerMode(): void {
        steerMode.value = false;
        steerTargetId.value = null;
        steerError.value = null;
    }

    // 目标从 activeChildren 消失（child 终态被移出投影）⇒ 立即退出，防止把插话发给陈旧目标。
    watch(steerTargets, (targets) => {
        if (
            steerMode.value &&
            steerTargetId.value &&
            !targets.some((item) => item.childSessionId === steerTargetId.value)
        ) {
            exitSteerMode();
        }
    });
    watch(
        () => opts.sessionId(),
        () => exitSteerMode(),
    );

    /** 逐码错误面（drawer sectionError 同款模式：码不同、补救不同）。 */
    function steerErrorPresentation(cause: unknown): ErrorPresentation {
        const presentation = presentCauseError(t, cause, t("steer.errorTitle"));
        const code = cause instanceof ApiError ? cause.problem.code : undefined;
        switch (code) {
            case "STEER_FORBIDDEN":
                return { ...presentation, copy: t("steer.forbidden") };
            case "FOLLOW_UP_NOT_AVAILABLE":
                return { ...presentation, copy: t("steer.unavailable") };
            case "FOLLOW_UP_QUEUE_FULL":
                return { ...presentation, copy: t("steer.queueFull") };
            case "IDEMPOTENCY_KEY_REUSED":
                return { ...presentation, copy: t("steer.keyReused") };
            default:
                return presentation;
        }
    }

    async function handleSteer(content: string, attachments?: AttachmentFile[]): Promise<void> {
        const target = steerTargetId.value;
        if (!target || steerSending.value) return;
        if (attachments && attachments.length > 0) {
            toast.error(t("steer.attachmentsUnsupported"));
            return;
        }
        steerSending.value = true;
        steerError.value = null;
        try {
            await api.steerSession(target, { text: content }, crypto.randomUUID());
            toast.success(t("steer.sent"));
            exitSteerMode();
        } catch (cause) {
            // 失败留在原地呈现错误面（无条件关弹窗会吞错误）。
            steerError.value = steerErrorPresentation(cause);
        } finally {
            steerSending.value = false;
        }
    }

    return {
        steerMode,
        steerTargetId,
        steerSending,
        steerError,
        steerTargets,
        steerEntryVisible,
        enterSteerMode,
        exitSteerMode,
        handleSteer,
    };
}
