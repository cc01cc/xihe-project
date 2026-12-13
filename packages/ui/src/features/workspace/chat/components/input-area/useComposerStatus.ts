import { computed, watch } from "vue";

interface ComposerStatusInput {
    sessionId: () => string;
    participantsSessionId: () => string | null;
    participantsLoaded: () => boolean;
    hasAgentRecipient: () => boolean;
    text: () => string;
    attachmentCount: () => number;
    toTargetIds: () => readonly string[];
    ccIds: () => readonly string[];
    hasMentionRecipient: (text: string) => boolean;
    queueMode: () => boolean;
}

/**
 * composer 的「谁在输入、会不会发错」派生状态。
 *
 * <p>名册恒含人类 owner，所以「有没有参与者」不等于「能不能发送」；
 * `participants === null` 是未加载、不当成空，避免打开会话瞬间误禁用。</p>
 */
export function useComposerStatus(input: ComposerStatusInput) {
    const noAgentRecipient = computed(
        () =>
            input.participantsSessionId() === input.sessionId() &&
            input.participantsLoaded() &&
            !input.hasAgentRecipient(),
    );

    /**
     * A message with no TO/CC/mention is a valid plain conversation message. Explain the
     * consequence while a draft exists, and keep a recoverable receipt after sending.
     */
    const hasDraft = computed(() => input.text().trim().length > 0 || input.attachmentCount() > 0);
    const hasNoRecipientTarget = computed(
        () =>
            input.toTargetIds().length === 0 &&
            input.ccIds().length === 0 &&
            !input.hasMentionRecipient(input.text()),
    );
    const showNoRecipientHint = computed(
        () =>
            input.participantsSessionId() === input.sessionId() &&
            input.participantsLoaded() &&
            !noAgentRecipient.value &&
            hasNoRecipientTarget.value &&
            hasDraft.value,
    );
    /**
     * B1-04: 说明句描述的是「这份草稿接下来会怎样」；发送成功后 `clearDraft()` 会清空两者，
     * 所以 banner 只在真有草稿内容时出现，避免刚发出的消息看起来像又被排队。
     */
    const showQueueNotice = computed(
        () => input.queueMode() && (input.text().trim() !== "" || input.attachmentCount() > 0),
    );

    return {
        noAgentRecipient,
        hasDraft,
        hasNoRecipientTarget,
        showNoRecipientHint,
        showQueueNotice,
    };
}

interface SessionSyncInput {
    sessionId: () => string;
    settledWorkspaceId: () => string | null;
    resetRecipients: () => void;
    clearUnsatRecipients: () => void;
    ensureParticipants: (sessionId: string | null) => void;
    ensureModelSource: (sessionId: string, workspaceId: string) => void;
}

/** 换会话 / 换工作区时把草稿级状态与模型来源判定收敛到同一条链。 */
export function useComposerSessionSync(input: SessionSyncInput): void {
    watch(
        input.sessionId,
        (id) => {
            // to/cc 是草稿级纯前端状态：换会话即重置，绝不跨会话残留。
            input.resetRecipients();
            input.clearUnsatRecipients();
            input.ensureParticipants(id || null);
            // 来源判定要「名册 + 工作区主体默认」两块数据；这里幂等补齐后面那块。
            if (id && input.settledWorkspaceId()) {
                input.ensureModelSource(id, input.settledWorkspaceId() as string);
            }
        },
        { immediate: true },
    );

    // 工作区切换后主体默认模型会变；只有 auth、tab 与已提交路由收敛到同一个 id 才读取。
    watch(input.settledWorkspaceId, (workspaceId) => {
        if (!workspaceId || !input.sessionId()) return;
        input.ensureModelSource(input.sessionId(), workspaceId);
    });
}
