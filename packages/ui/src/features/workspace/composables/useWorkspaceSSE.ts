import {
    computed,
    getCurrentInstance,
    onBeforeUnmount,
    ref,
    toValue,
    watch,
    type MaybeRefOrGetter,
} from "vue";
import {
    ApiError,
    apiErrorFromResponse,
    normalizeWorkspaceEvent,
    workspaceHeaders,
} from "../../../composables/api";
import { getActivePinia } from "pinia";
import { useWorkspaceConnectionStore } from "../../../stores/workspaceConnection";
import { logger } from "@/lib/logger";
import { chatTransport } from "@/services/chatTransport";
import type { WorkspaceEvent } from "@/types";
import {
    useSharedEventLeader,
    type SharedLeaderConnectionContext,
} from "../../../composables/useSharedEventLeader";
import {
    clearSseSubscriberLimit,
    reportSseSubscriberLimit,
    useSseSubscriberLimit,
    workspaceSseChannel,
} from "./sseSubscriberLimit";
import { __resetWorkspaceSseHubsForTests, useSharedWorkspaceSseLease } from "./workspaceSseLease";
import {
    PLUGIN_BINDING_EVENT_KIND,
    type WorkspaceSSEOptions,
    type WorkspaceSseNoticeState,
} from "./workspaceSseContract";

export {
    __resetWorkspaceSseHubsForTests,
    __setWorkspaceSseReleaseGraceMsForTests,
} from "./workspaceSseLease";
export { PLUGIN_BINDING_EVENT_KIND } from "./workspaceSseContract";
export type { WorkspaceSSEOptions, WorkspaceSseNoticeState } from "./workspaceSseContract";

/**
 * Workspace-scoped SSE subscription.
 *
 * <p>PLAN-0676 T2：本 composable 不再自己建连接，而是把"谁持有连接"交给
 * `useSharedEventLeader`（同一 workspace 的多个标签页共享一条上游 SSE，其余标签页经
 * `BroadcastChannel` 收同一份事件）。这样 CP 侧的"每 workspace 8 条订阅"重新变成"用户数"
 * 而不是"标签页数"，复制标签页不再把自己挤出额度（BL-332）。</p>
 *
 * <p>语义保持：事件仍是归一化后的 `WorkspaceEvent`，`snapshot_required` 仍然只表示"拉全量"
 * （`stores/workspace.ts` 与 `stores/scheduledTasks.ts` 已按此消费）；序列缺口同样合成一条
 * `snapshot_required` 交给上层，绝不从 0 重放。</p>
 */
function useLocalWorkspaceSSE(
    workspaceId: MaybeRefOrGetter<string | null | undefined>,
    options: WorkspaceSSEOptions = {},
) {
    const connectionError = ref<string | null>(null),
        /** BL-335：`connectionError` 的 problem code（例如 `WORKSPACE_EVENT_SUBSCRIBERS_LIMIT`）。 */
        connectionErrorCode = ref<string | null>(null);

    const limitChannel = computed(() => {
        const id = toValue(workspaceId);
        return id ? workspaceSseChannel(id) : null;
    });
    const { isActive: limitActive } = useSseSubscriberLimit(limitChannel);
    let activeWorkspaceId: string | null = null;

    /**
     * PLAN-0691 T1.6-C1：最近一条 `plugin_binding` 事件的序列号（`null` = 还没收到过）。
     *
     * <p>它是"绑定目录变了"的单调事实源：消费方（会话插件面板）看到它前进就重新拉
     * `GET /api/v1/sessions/{sessionId}/plugins`，**不解析事件体**——binding 细分字段
     * （`bindingId`/`action`/`revision`/`catalogVersion`）尚未进 `WorkspaceEvent` 信封
     * （T1.6 持久化那步裁定，B 类），这里不猜字段形状。</p>
     */
    const pluginBindingRevision = ref<number | null>(null);

    const channelKey = computed(() => {
        const id = toValue(workspaceId);
        return id ? `ws:${id}` : null;
    });

    /** 把一条"请拉全量"的信号交给上层；`reason` 进日志与事件里，便于区分来源。 */
    function requestFullRefresh(reason: string) {
        const id = activeWorkspaceId;
        if (!id) {
            return;
        }
        logger.warn("workspace_sse_full_refresh", { workspaceId: id, reason });
        void options.onEvent?.({
            workspaceId: id,
            sequence: leader.lastSeq.value,
            kind: "snapshot_required",
            // 保持历史来源串：序列缺口是 `ui-sequence-gap`（老断言依赖它），其余合成刷新标明来源。
            source: reason === "gap" ? "ui-sequence-gap" : "ui-full-refresh",
            reason,
        });
    }

    function upstreamConnect(context: SharedLeaderConnectionContext) {
        const id = activeWorkspaceId;
        if (!id) {
            return { close: () => undefined };
        }
        const key = `workspace:${id}`;
        const headers: Record<string, string> = {
            ...workspaceHeaders(id),
            Accept: "text/event-stream",
        };
        if (options.clientTag) {
            headers["X-Workspace-SSE-Client"] = options.clientTag;
        }
        connectionError.value = null;
        connectionErrorCode.value = null;
        void chatTransport
            .sendMessages(key, {
                url: `/api/v1/workspaces/${encodeURIComponent(id)}/events`,
                headers,
                onopen: async (response) => {
                    if (!response.ok) {
                        // BL-335：非 2xx 是在 `onopen` 里抛出的，**不会**落到 `sendMessages` 的
                        // `.catch`（异步 onopen 的 throw 会被 transport 吞掉）。就地记录 code 并
                        // 上报横幅，再按原语义抛给 transport。
                        try {
                            await apiErrorFromResponse(response);
                        } catch (error) {
                            connectionError.value =
                                error instanceof Error ? error.message : String(error);
                            if (error instanceof ApiError) {
                                connectionErrorCode.value = error.problem.code ?? null;
                                reportSseSubscriberLimit(error.problem.code, key);
                            }
                            throw error;
                        }
                    }
                    context.setConnected(true);
                    connectionError.value = null;
                    connectionErrorCode.value = null;
                    // BL-335：重新连上 ⇒ 之前的订阅上限提示作废（否则横幅会一直挂着）。
                    clearSseSubscriberLimit(undefined, key);
                },
                onmessage: async (message) => {
                    if (activeWorkspaceId !== id) return;
                    let payload: unknown;
                    try {
                        payload = JSON.parse(message.data) as unknown;
                    } catch (error) {
                        logger.warn("workspace_sse_invalid_json", {
                            workspaceId: id,
                            event: message.event,
                            error,
                        });
                        return;
                    }
                    const event = normalizeWorkspaceEvent(payload, id, message.event);
                    if (!event) {
                        logger.warn("workspace_sse_invalid_event", {
                            workspaceId: id,
                            event: message.event,
                        });
                        return;
                    }
                    // 去重 / 缺口判定 / 扇出到其它标签页都交给 leader 层（它按 sequence 单调处理，
                    // 并在缺口处回调 onResync ⇒ requestFullRefresh）。
                    context.emit(event);
                },
                onerror: (error) => {
                    if (activeWorkspaceId !== id) return;
                    context.setConnected(false);
                    connectionError.value = error.message;
                    if (error instanceof ApiError) {
                        connectionErrorCode.value = error.problem.code ?? null;
                        reportSseSubscriberLimit(error.problem.code, key);
                    }
                },
                onclose: () => {
                    if (activeWorkspaceId !== id) return;
                    context.setConnected(false);
                },
            })
            .catch((error: unknown) => {
                if (activeWorkspaceId !== id) return;
                context.setConnected(false);
                connectionError.value = error instanceof Error ? error.message : String(error);
                // BL-335：把 problem code 留住（原来只存 message，429 的具体码被丢掉）。
                if (error instanceof ApiError) {
                    connectionErrorCode.value = error.problem.code ?? null;
                    reportSseSubscriberLimit(error.problem.code, key);
                }
            });
        return {
            close: () => chatTransport.stop(key),
        };
    }

    const leader = useSharedEventLeader<WorkspaceEvent>(channelKey, upstreamConnect, {
        sequenceOf: (event) => event.sequence,
        onEvent: (event) => {
            if (event.kind === PLUGIN_BINDING_EVENT_KIND) {
                // 只推进序列号，不解析 payload（见 `pluginBindingRevision` 的注释）。
                pluginBindingRevision.value = event.sequence;
            }
            void options.onEvent?.(event);
        },
        onResync: (reason) => requestFullRefresh(reason),
        logTag: "workspace_sse",
        deps: options.leaderDeps,
    });

    const isConnecting = computed(
        () =>
            leader.role.value === "acquiring" ||
            (leader.role.value === "leader" && !leader.isConnected.value),
    );

    /**
     * task-160 / `D-1527` ①：把**连接读数**发布给壳层（底部状态栏在 `WorkspaceShell`，
     * 拿不到页面实例）。这里发布的是只读读数，连接生命周期仍在本 composable 里。
     *
     * <p>`getActivePinia()` 守卫：本 composable 在 `useWorkspaceSSE.spec.ts` 里是**脱离组件**
     * 调用的（无 pinia），此时跳过发布而不是抛 "no active Pinia"。</p>
     */
    const connectionStore = getActivePinia() ? useWorkspaceConnectionStore() : null;
    if (connectionStore) {
        watch(
            [leader.isConnected, isConnecting, connectionError],
            () => {
                connectionStore.publishConnection({
                    connected: leader.isConnected.value,
                    connecting: isConnecting.value,
                    error: connectionError.value,
                });
            },
            { immediate: true },
        );
    }

    const noticeState = computed<WorkspaceSseNoticeState>(() => {
        if (limitActive.value) {
            return "limit";
        }
        if (
            leader.role.value === "acquiring" ||
            (leader.role.value === "follower" && !leader.isConnected.value)
        ) {
            return "reconnecting";
        }
        if (connectionError.value) {
            return "disconnected";
        }
        return null;
    });

    watch(
        () => toValue(workspaceId),
        (nextId) => {
            if (activeWorkspaceId) {
                clearSseSubscriberLimit(undefined, workspaceSseChannel(activeWorkspaceId));
            }
            activeWorkspaceId = nextId ?? null;
            leader.stop();
            if (nextId) {
                leader.start();
            }
        },
        { immediate: true },
    );

    if (getCurrentInstance()) {
        onBeforeUnmount(() => {
            leader.stop();
            if (activeWorkspaceId) {
                clearSseSubscriberLimit(undefined, workspaceSseChannel(activeWorkspaceId));
            }
            // task-160：页面卸载后壳层状态栏必须读成「未连接」，不能留着上一页的旧读数。
            connectionStore?.reset();
        });
    }

    /**
     * task-1516：壳层横幅的「重试」通过 store 回调进来 —— 连接的 owner 仍是本 composable，
     * AppLayout 不直接碰 leader。卸载时清掉，避免调到一个已销毁页面的闭包。
     */
    if (connectionStore) {
        connectionStore.registerRetry(() => {
            leader.stop();
            leader.start();
        });
        if (getCurrentInstance()) {
            onBeforeUnmount(() => connectionStore.registerRetry(null));
        }
    }

    return {
        /** leader 家族自身已连上；follower 由"近期收到 peer 心跳"派生（空窗必降级）。 */
        isConnected: leader.isConnected,
        isConnecting,
        connectionError,
        connectionErrorCode,
        lastSequence: leader.lastSeq,
        /** PLAN-0691 T1.6-C1：最近一条 `plugin_binding` 事件的序列号（`null` = 未收到过）。 */
        pluginBindingRevision,
        role: leader.role,
        noticeState,
        flapCount: leader.flapCount,
        /** 横幅的"重试"：重选 leader 并重建上游（follower 侧等价于请 leader 重连）。 */
        retry: () => {
            leader.stop();
            leader.start();
        },
        stop: () => leader.stop(),
    };
}

export function useWorkspaceSSE(
    workspaceId: MaybeRefOrGetter<string | null | undefined>,
    options: WorkspaceSSEOptions = {},
) {
    return getCurrentInstance()
        ? useSharedWorkspaceSseLease(workspaceId, options)
        : useLocalWorkspaceSSE(workspaceId, options);
}
