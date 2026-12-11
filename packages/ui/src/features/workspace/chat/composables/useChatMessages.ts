import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { useChatStore } from "../stores/chat.ts";
import { useConfigStore } from "../../../../stores/config";
import { useSessionStore } from "../../../../stores/session";
import { api, type ApiSessionMessage } from "../../../../composables/api";
import { parseRawToParts } from "./useStreamParser.ts";
import { mergeHistoryReasoning, mergeHistoryToolCalls } from "../components/jobSummaryToolCalls.ts";
import { logger } from "../../../../lib/logger";
import { MESSAGE_ONLY_NO_RECIPIENT_RECEIPT } from "./useChatSend.ts";
import type {
    Message,
    SessionDerivedStateResponse,
    SessionRunSummary,
    ToolCallWaitingOn,
} from "../../../../types";
import {
    causeErrorToastText,
    presentCauseError,
    type ErrorPresentation,
} from "../../../../lib/errorMessages";

const MESSAGE_PAGE_SIZE = 50;
/** PLAN-0670 M2d.3（Lead 2026-11-05 批准）：最近段内存上限 500；丢弃最旧必须显式折叠。 */
const MAX_LOADED_MESSAGES = 500;
/**
 * PLAN-0760：已展开段上限。与 N 分离 —— N 是内存治理目标（PLAN-0670），
 * M 是用户主动 prepend 的更早段，触顶后停止加载（不静默）。2000 档是 BL-382
 * 已实测过的量级，不引入未知内存风险。
 */
const MAX_EXPANDED_MESSAGES = 1_500;

/**
 * task-1813: failed/cancelled runs stay collapsed, but their prompt is the user's own
 * utterance, not process noise. Keep that prompt outside the collapsed run block so a
 * cold load cannot look like an empty session. The run header + toggle still own the
 * assistant process, and successful runs keep their existing grouping unchanged.
 */
export function revealPromptsForCollapsedRuns(
    messages: readonly Message[],
    runs: readonly SessionRunSummary[],
): Message[] {
    const runState = new Map<
        string,
        { status?: string | null; outcome?: string | null; hasBody: boolean }
    >();
    for (const message of messages) {
        if (!message.runId) continue;
        const state = runState.get(message.runId) ?? { hasBody: false };
        state.hasBody ||= message.role !== "user";
        state.status ??= message.runStatus;
        state.outcome ??= message.terminalOutcome;
        runState.set(message.runId, state);
    }
    for (const run of runs) {
        const state = runState.get(run.runId) ?? { hasBody: false };
        state.status = run.status ?? state.status;
        if (run.terminalOutcome) state.outcome = run.terminalOutcome;
        runState.set(run.runId, state);
    }
    const collapsedRunIds = new Set(
        [...runState].flatMap(([runId, state]) =>
            state.hasBody &&
            (state.status === "failed" ||
                state.status === "cancelled" ||
                state.outcome === "error" ||
                state.outcome === "cancelled")
                ? [runId]
                : [],
        ),
    );
    if (collapsedRunIds.size === 0) return [...messages];
    return messages.map((message) =>
        message.role === "user" && message.runId && collapsedRunIds.has(message.runId)
            ? { ...message, runId: undefined }
            : message,
    );
}

/**
 * 历史消息分页 / 失败发送提示（task-1098 从 `ChatPanel.vue` 逐字外移）。
 *
 * <p>分页的三条竞态闸（`messageLoadRequestId`、`inFlightMessageLoadKey`、
 * `branchesResolvingForSession`）必须与读取逻辑同处一地，否则会退化成「两个文件各记一个 id」。</p>
 */
export function useChatMessages(opts: {
    sessionId: () => string;
    waitingOnByToolCallId: () => Record<string, ToolCallWaitingOn>;
    getDerivedState: () => SessionDerivedStateResponse | null;
    loadWaitingOnProjection: (
        sessionId: string,
        activeChildren: SessionDerivedStateResponse["activeChildren"],
    ) => Promise<void>;
}) {
    const { t } = useI18n();
    const chatStore = useChatStore();
    const sessionStore = useSessionStore();
    const configStore = useConfigStore();

    const messages = computed(() => chatStore.getMessages(opts.sessionId()));
    /**
     * 会话切换时，历史消息尚未落地不能先渲染“新会话”空态。
     * 这里记录的是真实请求/分支解析生命周期，不用定时器伪造 loading。
     */
    const historyReadyBySession = ref<Record<string, boolean>>({});
    const historyLoadingBySession = ref<Record<string, number>>({});
    const historyErrorBySession = ref<Record<string, string>>({});

    function beginHistoryLoad(sessionId: string): void {
        historyLoadingBySession.value = {
            ...historyLoadingBySession.value,
            [sessionId]: (historyLoadingBySession.value[sessionId] ?? 0) + 1,
        };
        const errors = { ...historyErrorBySession.value };
        delete errors[sessionId];
        historyErrorBySession.value = errors;
    }

    function endHistoryLoad(sessionId: string): void {
        const remaining = (historyLoadingBySession.value[sessionId] ?? 1) - 1;
        const next = { ...historyLoadingBySession.value };
        if (remaining > 0) next[sessionId] = remaining;
        else delete next[sessionId];
        historyLoadingBySession.value = next;
    }

    function markHistoryReady(sessionId: string): void {
        historyReadyBySession.value = {
            ...historyReadyBySession.value,
            [sessionId]: true,
        };
    }

    const historyPhase = computed<"loading" | "empty" | "error" | "ready">(() => {
        const sessionId = opts.sessionId();
        if (messages.value.length > 0) return "ready";
        if (historyErrorBySession.value[sessionId]) return "error";
        if (
            (historyLoadingBySession.value[sessionId] ?? 0) > 0 ||
            !historyReadyBySession.value[sessionId]
        ) {
            return "loading";
        }
        return "ready";
    });
    const historyError = computed(() => historyErrorBySession.value[opts.sessionId()] ?? null);

    /**
     * task-931 / D-1934 / R65: a failed send is durable now, so the transcript can still answer
     * "what did I send, and why did it fail" after a reload. The user bubble itself has no error
     * box (that box is assistant-only by design), so the failure is surfaced as a persistent
     * status region above the list — with the stable code and the technical detail collapsed.
     * The notice disappears as soon as the retried Run succeeds (the Message's runStatus moves on)
     * or a newer user turn arrives.
     */
    const failedSendNotice = computed<Message | null>(() => {
        const list = messages.value;
        for (let index = list.length - 1; index >= 0; index -= 1) {
            const message = list[index];
            if (message.role !== "user") continue;
            return message.runStatus === "failed" && message.errorCode ? message : null;
        }
        return null;
    });

    const failedSendPresentation = computed<ErrorPresentation | null>(() => {
        const notice = failedSendNotice.value;
        if (!notice) return null;
        const presentation = presentCauseError(
            t,
            { problem: { code: notice.errorCode, detail: notice.error ?? undefined } },
            t("errors.requestFailed"),
        );
        if (notice.errorCode === "NO_RECIPIENT") {
            return { ...presentation, copy: t("chat.noRecipient") };
        }
        if (notice.errorCode === "API_TYPE_REBIND_REQUIRED") {
            return { ...presentation, copy: t("chat.rebindRequired") };
        }
        return presentation;
    });

    /** task-1025：失败 Run 的连接/模型标识。消息侧字段优先（未来投影），缺失时回落到会话行。 */
    interface FailedSendModelRef {
        providerConnectionId?: string | null;
        modelName?: string | null;
    }

    const failedSendTarget = computed<{ connection: string; model: string } | null>(() => {
        const notice = failedSendNotice.value;
        if (!notice) return null;
        const messageRef = notice as unknown as FailedSendModelRef;
        const session = sessionStore.sessions.find((item) => item.id === opts.sessionId());
        const connectionId = (
            messageRef.providerConnectionId ??
            session?.providerConnectionId ??
            ""
        ).trim();
        const modelName = (messageRef.modelName ?? session?.modelName ?? "").trim();
        // 取不全就整行不渲染：不写「未知」，也不猜一个占位值。
        if (!connectionId || !modelName) return null;
        const connection = configStore.providerConnections.find((item) => item.id === connectionId);
        return {
            connection: (connection?.label ?? "").trim() || connectionId.slice(-6),
            model: modelName,
        };
    });

    const renderedMessages = computed(() =>
        messages.value.map((message) => {
            if (!message.toolCalls?.length) return message;
            return {
                ...message,
                toolCalls: message.toolCalls.map((toolCall) => ({
                    ...toolCall,
                    waitingOn: opts.waitingOnByToolCallId()[toolCall.id] ?? null,
                })),
            };
        }),
    );

    const olderCursor = ref<string | null>(null);
    const hasOlderMessages = ref(false);
    const loadingOlder = ref(false);
    const olderExhausted = ref(false);
    const expandedMessageCount = ref(0);
    const foldedMessageCount = ref(0);
    let messageLoadRequestId = 0;
    /** task-158：「正在途的首屏拉取」对应的 `sessionId:branchId`。 */
    let inFlightMessageLoadKey: string | null = null;
    /** task-1813：最近一次成功落到当前视图的 branch；分支 watcher 不得把首屏重放一次。 */
    let currentMessageHistoryKey: string | null = null;
    /** task-1813：同会话任何在途历史请求都必须让分支 watcher 让路，而不只认已拿到 branch 的那一段。 */
    const messageLoadsBySession = new Map<string, number>();
    /** task-158：`loadSessionBranches` 在途的会话 id —— 分支解析窗内分支 watcher 必须让路。 */
    let branchesResolvingForSession: string | null = null;

    function beginMessageLoad(sessionId: string): void {
        messageLoadsBySession.set(sessionId, (messageLoadsBySession.get(sessionId) ?? 0) + 1);
    }

    function endMessageLoad(sessionId: string): void {
        const remaining = (messageLoadsBySession.get(sessionId) ?? 1) - 1;
        if (remaining > 0) messageLoadsBySession.set(sessionId, remaining);
        else messageLoadsBySession.delete(sessionId);
    }

    // PLAN-0670 M2d.3：超过 500 条时从最旧端丢弃并累计"已折叠"计数（显式呈现，不静默丢）。
    // 丢弃造成的 scrollHeight 变化由 MessageList 的 captureAnchor/restoreAnchor 补偿。
    // 增长来源必须区分：**prepend**（用户主动展开）不得被当成超限丢弃，否则
    // prepend 进表的行当帧被丢回，功能净效果为零（BL-556，A/B 实测 Δ≈500px）。
    // 首屏裁剪走 loadSessionMessages 的内联 trim（唯一真正的超限来源）。
    watch(
        () => messages.value.length,
        (length) => {
            if (length <= MAX_EXPANDED_MESSAGES + MAX_LOADED_MESSAGES) return;
            // prepend 期间不 trim：本次增长正是用户要展开的内容。
            if (loadingOlder.value) return;
            const dropped = chatStore.trimMessages(
                opts.sessionId(),
                MAX_EXPANDED_MESSAGES + MAX_LOADED_MESSAGES,
            );
            if (dropped > 0) {
                // 丢弃的是**已展开段**（数组最旧端在前部），M 与折叠计数同步回落。
                expandedMessageCount.value = Math.max(0, expandedMessageCount.value - dropped);
                foldedMessageCount.value += dropped;
            }
        },
        { flush: "post" },
    );

    /**
     * 历史 DTO → 本地 Message 的唯一映射（首屏/刷新/向上分页共用，避免三份漂移）。
     */
    function mapRawMessages(rawMessages: ApiSessionMessage[]): Message[] {
        return rawMessages.map((message) => ({
            id: message.id,
            sessionId: message.sessionId,
            role: message.role.toLowerCase() as Message["role"],
            content: message.content,
            parts:
                message.role.toLowerCase() === "assistant"
                    ? // PLAN-0761 (BL-555): reasoning is a separate durable field (V150), not
                      // something the body can carry — parse the text first, then prepend the
                      // persisted thinking block so a refresh replays the same order the live
                      // Run rendered. Absent field (pre-V150 rows) adds nothing.
                      mergeHistoryReasoning(parseRawToParts(message.content), message.reasoning)
                    : undefined,
            timestamp: message.createdAt,
            runId: message.runId,
            runStatus: message.runStatus as Message["runStatus"],
            terminalOutcome: message.terminalOutcome as Message["terminalOutcome"],
            errorCode: message.errorCode,
            // PLAN-0492 T3.1: the messages DTO carries the terminal failure text as
            // `errorDetail` (MessageReadService); map it so a history refresh keeps
            // the exhausted-run reason instead of wiping the local error state.
            error: message.errorDetail ?? message.error,
            retryable: message.retryable,
            // PLAN-0344 T1.4 / PLAN-0465 T2.2：刷新后 job 卡片唯一重建源
            //（messages DTO 的 jobSummary ← workspace_jobs 投影）。
            // PLAN-0572：优先用持久化的 toolCalls 快照，并按 toolCallId 与 jobSummary 合并。
            toolCalls: mergeHistoryToolCalls(message.toolCalls, message.jobSummary),
            // PLAN-0572 / BL-555 G3：快照截断态随历史 DTO 回来（CP 只在 truncated=true 时下发）。
            toolCallsTruncated: message.toolCallsTruncated ?? undefined,
            toolCallsTotal: message.toolCallsTotal ?? undefined,
            participantId: message.participantId ?? undefined,
            // PLAN-0665 M2 / V120：durable 投递语义随历史 DTO 回来；`null` 落成 undefined。
            delivery: message.delivery ?? undefined,
            // A no-recipient send is durable but has no run and no delivery payload. That pair is
            // the durable fact CP writes for a message-only turn, so no client-side memory is needed.
            ...(!message.runId && !message.delivery && message.role.toLowerCase() === "user"
                ? { sendReceipt: { kind: MESSAGE_ONLY_NO_RECIPIENT_RECEIPT } }
                : {}),
            attachments: message.attachments?.map((attachment) => ({
                id: attachment.fileId,
                fileId: attachment.fileId,
                name: attachment.name,
                type: attachment.type,
                size: attachment.size,
                url: `/api/v1/files/${encodeURIComponent(attachment.fileId)}`,
                state: "done" as const,
            })),
        }));
    }

    /**
     * task-1813: branch fetch has two independent outcomes — the returned rows and the
     * store write. A cache invalidation while the request is in flight deliberately drops
     * the store write (version guard), but the rows are still valid for this session.
     * Rebuild that projection here instead of silently returning without a branch id.
     */
    async function resolveSelectedBranchForHistory(sessionId: string): Promise<string | null> {
        let branchId = chatStore.getSelectedBranchId(sessionId);
        if (branchId) return branchId;
        branchesResolvingForSession = sessionId;
        try {
            const fetched = await chatStore.loadSessionBranches(sessionId);
            if (opts.sessionId() !== sessionId) return null;
            let branches = chatStore.getSessionBranches(sessionId);
            if (branches.length === 0 && fetched.length > 0) {
                chatStore.setSessionBranches(sessionId, fetched);
                branches = chatStore.getSessionBranches(sessionId);
            }
            branchId = chatStore.getSelectedBranchId(sessionId);
            if (!branchId) {
                const fallback =
                    branches.find((branch) => branch.parentBranchId === null) ?? branches[0];
                if (fallback && chatStore.selectBranch(sessionId, fallback.branchId)) {
                    branchId = chatStore.getSelectedBranchId(sessionId);
                }
            }
            return branchId ?? null;
        } finally {
            if (branchesResolvingForSession === sessionId) {
                branchesResolvingForSession = null;
            }
        }
    }

    async function loadSessionMessages(
        sessionId: string,
        requiredMessageIds?: ReadonlySet<string>,
    ) {
        const requestId = ++messageLoadRequestId;
        beginMessageLoad(sessionId);
        beginHistoryLoad(sessionId);
        let loadKey: string | null = null;
        try {
            // task-158 / task-1813：解析分支会把 selectedBranchId 写回 store，而该写入触发的
            // `watch(selectedBranchId)` 可能早于本函数恢复执行。整个历史请求都标记为在途，
            // 让分支 watcher 让路；这同时覆盖「分支已解析但 messages 尚未发出」的窄窗。
            const branchId = await resolveSelectedBranchForHistory(sessionId);
            if (opts.sessionId() !== sessionId || requestId !== messageLoadRequestId) {
                return;
            }
            if (!branchId) {
                markHistoryReady(sessionId);
                return;
            }
            loadKey = `${sessionId}:${branchId}`;
            inFlightMessageLoadKey = loadKey;
            const rawPage = await api.getMessages(sessionId, branchId, {
                limit: MESSAGE_PAGE_SIZE,
            });
            if (
                opts.sessionId() !== sessionId ||
                requestId !== messageLoadRequestId ||
                chatStore.getSelectedBranchId(sessionId) !== branchId
            ) {
                return;
            }
            // 兼容两形态：旧 CP 返回数组（忽略 limit ⇒ 自动退化全量）；新 CP 返回
            // { messages|items, nextCursor, truncated }。
            const rawMessages = Array.isArray(rawPage)
                ? rawPage
                : (rawPage.messages ?? rawPage.items ?? []);
            const pageMeta = Array.isArray(rawPage) ? null : rawPage;
            if (!Array.isArray(rawMessages)) {
                markHistoryReady(sessionId);
                return;
            }
            if (!olderExhausted.value) {
                if (!olderCursor.value) olderCursor.value = pageMeta?.nextCursor ?? null;
                if (pageMeta?.truncated && pageMeta?.nextCursor) hasOlderMessages.value = true;
                else if (pageMeta === null) hasOlderMessages.value = false;
            }
            const loadedMessages = mapRawMessages(rawMessages);
            if (requiredMessageIds && chatStore.isStreaming(sessionId)) {
                for (const message of loadedMessages) {
                    if (!requiredMessageIds.has(message.id)) continue;
                    const existing = messages.value.find((current) => current.id === message.id);
                    if (existing) Object.assign(existing, message);
                    else chatStore.addMessage(sessionId, message);
                }
            }
            chatStore.loadMessages(sessionId, loadedMessages);
            currentMessageHistoryKey = `${sessionId}:${branchId}`;
            markHistoryReady(sessionId);
            // PLAN-0760：首屏是唯一真正的「超限」来源 —— 立即内联裁剪到 N（最近段）。
            const dropped = chatStore.trimMessages(sessionId, MAX_LOADED_MESSAGES);
            if (dropped > 0) foldedMessageCount.value += dropped;
            const derived = opts.getDerivedState();
            if (derived?.sessionId === sessionId) {
                void opts.loadWaitingOnProjection(sessionId, derived.activeChildren);
            }
        } catch (cause) {
            if (opts.sessionId() !== sessionId || requestId !== messageLoadRequestId) return;
            logger.error("Failed to load session messages", cause);
            // task-755：本地化文案 + 稳定错误码；英文 detail 只留在上面的 logger.error。
            const message = causeErrorToastText(t, cause, t("chat.loadMessagesFailed"));
            historyErrorBySession.value = {
                ...historyErrorBySession.value,
                [sessionId]: message,
            };
            toast.error(message);
        } finally {
            // 只清自己那一次的键：更晚的加载已经改写键时不能误清，否则又放行一次重复请求。
            if (loadKey !== null && inFlightMessageLoadKey === loadKey) {
                inFlightMessageLoadKey = null;
            }
            endMessageLoad(sessionId);
            endHistoryLoad(sessionId);
        }
    }

    /**
     * PLAN-0670 M2d.1：向上加载更旧一页（`before` 游标由 CP 下发、客户端不解析）。
     */
    async function loadOlderMessages(): Promise<void> {
        const sessionId = opts.sessionId();
        const branchId = sessionId ? chatStore.getSelectedBranchId(sessionId) : undefined;
        if (
            !sessionId ||
            !branchId ||
            !hasOlderMessages.value ||
            loadingOlder.value ||
            !olderCursor.value
        ) {
            return;
        }
        const cursor = olderCursor.value;
        loadingOlder.value = true;
        try {
            const page = await api.getMessages(sessionId, branchId, {
                limit: MESSAGE_PAGE_SIZE,
                before: cursor,
            });
            if (opts.sessionId() !== sessionId) return;
            const rawMessages = Array.isArray(page) ? page : (page.messages ?? page.items ?? []);
            const meta = Array.isArray(page) ? null : page;
            // PLAN-0760：M 触顶后不再发请求。只置 olderExhausted，**不动 hasOlderMessages**。
            if (expandedMessageCount.value >= MAX_EXPANDED_MESSAGES) {
                olderExhausted.value = true;
                return;
            }
            const restored = chatStore.prependMessages(sessionId, mapRawMessages(rawMessages));
            // M 只增不减（双计数的核心：prepend 进表的行不得再被当超限丢弃）。
            expandedMessageCount.value += restored;
            foldedMessageCount.value = Math.max(0, foldedMessageCount.value - restored);
            olderCursor.value = meta?.nextCursor ?? null;
            hasOlderMessages.value = Boolean(meta?.truncated && meta?.nextCursor);
            if (!hasOlderMessages.value) olderExhausted.value = true;
        } catch (cause) {
            logger.error("Failed to load older messages", cause);
            toast.error(causeErrorToastText(t, cause, t("chat.loadOlderFailed")));
        } finally {
            loadingOlder.value = false;
        }
    }

    function resetPaging(): void {
        messageLoadRequestId += 1;
        olderCursor.value = null;
        hasOlderMessages.value = false;
        loadingOlder.value = false;
        olderExhausted.value = false;
        expandedMessageCount.value = 0;
        foldedMessageCount.value = 0;
    }

    function isBranchesResolving(sessionId: string): boolean {
        return branchesResolvingForSession === sessionId;
    }

    function isMessageLoadInFlight(sessionId: string, branchId: string): boolean {
        return (
            (messageLoadsBySession.get(sessionId) ?? 0) > 0 ||
            inFlightMessageLoadKey === `${sessionId}:${branchId}`
        );
    }

    function isMessageHistoryCurrent(sessionId: string, branchId: string): boolean {
        return currentMessageHistoryKey === `${sessionId}:${branchId}`;
    }

    return {
        messages,
        renderedMessages,
        historyPhase,
        historyError,
        failedSendNotice,
        failedSendPresentation,
        failedSendTarget,
        olderCursor,
        hasOlderMessages,
        loadingOlder,
        expandedMessageCount,
        foldedMessageCount,
        MAX_EXPANDED_MESSAGES,
        mapRawMessages,
        loadSessionMessages,
        loadOlderMessages,
        resetPaging,
        isBranchesResolving,
        isMessageLoadInFlight,
        isMessageHistoryCurrent,
    };
}
