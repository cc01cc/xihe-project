import {
    computed,
    effectScope,
    getCurrentInstance,
    onBeforeUnmount,
    ref,
    toValue,
    watch,
    type MaybeRefOrGetter,
    type Ref,
} from "vue";
import { getActivePinia } from "pinia";
import { logger } from "@/lib/logger";
import type { WorkspaceEvent } from "@/types";
import { useWorkspaceConnectionStore } from "../../../stores/workspaceConnection";
import {
    useSharedEventLeader,
    type SharedEventLeader,
    type SharedLeaderConnectionContext,
    type SharedLeaderDeps,
} from "../../../composables/useSharedEventLeader";
import {
    clearSseSubscriberLimit,
    useSseSubscriberLimit,
    workspaceSseChannel,
} from "./sseSubscriberLimit";
import {
    PLUGIN_BINDING_EVENT_KIND,
    type WorkspaceSSEOptions,
    type WorkspaceSseNoticeState,
} from "./workspaceSseContract";
import { openWorkspaceSseStream } from "./workspaceSseStream";

interface WorkspaceSseSubscriber {
    options: WorkspaceSSEOptions;
}

interface WorkspaceSseHub {
    id: string;
    subscribers: Set<WorkspaceSseSubscriber>;
    leader: SharedEventLeader<WorkspaceEvent> | null;
    scope: ReturnType<typeof effectScope> | null;
    disposed: boolean;
    disposeScheduled: boolean;
    disposeTimer: ReturnType<typeof setTimeout> | null;
    attachOrder: number;
    connectionError: Ref<string | null>;
    connectionErrorCode: Ref<string | null>;
    pluginBindingRevision: Ref<number | null>;
    connectionStore: ReturnType<typeof useWorkspaceConnectionStore> | null;
}

/**
 * Last-subscriber release grace.
 *
 * A workspace page handoff can outlive one microtask (route teardown, async setup, drawer
 * transition). Keep the hub metadata briefly so the next page reuses the same workspace/leader
 * identity, but stop the old upstream immediately: a page that has no subscribers must never keep
 * reconnecting with its previous workspace headers. The next page starts a fresh stream from the
 * retained hub instead of leaking the old one for the grace period.
 */
export const WORKSPACE_SSE_RELEASE_GRACE_MS = 20_000;
let workspaceSseReleaseGraceMs = WORKSPACE_SSE_RELEASE_GRACE_MS;

/** Test seam: set a short/zero grace without changing route/page code. */
export function __setWorkspaceSseReleaseGraceMsForTests(ms: number): void {
    workspaceSseReleaseGraceMs = Math.max(0, ms);
}

const workspaceSseHubs = new Map<string, WorkspaceSseHub>();
let activeWorkspaceSseHub: WorkspaceSseHub | null = null;
let workspaceSseAttachOrder = 0;

function firstWorkspaceSseSubscriber(hub: WorkspaceSseHub): WorkspaceSseSubscriber | undefined {
    return hub.subscribers.values().next().value;
}

function hubLeaderConnecting(hub: WorkspaceSseHub): boolean {
    const leader = hub.leader;
    if (!leader) return true;
    return (
        leader.role.value === "acquiring" ||
        (leader.role.value === "leader" && !leader.isConnected.value)
    );
}

function publishHubConnection(hub: WorkspaceSseHub): void {
    if (activeWorkspaceSseHub !== hub || !hub.connectionStore || hub.subscribers.size === 0) return;
    hub.connectionStore.publishConnection({
        connected: hub.leader?.isConnected.value ?? false,
        connecting: hubLeaderConnecting(hub),
        error: hub.connectionError.value,
    });
}

function requestHubFullRefresh(hub: WorkspaceSseHub, reason: string): void {
    if (hub.disposed || hub.subscribers.size === 0) return;
    const sequence = hub.leader?.lastSeq.value ?? 0;
    logger.warn("workspace_sse_full_refresh", { workspaceId: hub.id, reason });
    for (const subscriber of Array.from(hub.subscribers)) {
        try {
            void subscriber.options.onEvent?.({
                workspaceId: hub.id,
                sequence,
                kind: "snapshot_required",
                source: reason === "gap" ? "ui-sequence-gap" : "ui-full-refresh",
                reason,
            });
        } catch (error) {
            logger.warn("workspace_sse_subscriber_failed", {
                workspaceId: hub.id,
                callback: "onEvent",
                error,
            });
        }
    }
}

function openHubWorkspaceStream(hub: WorkspaceSseHub, context: SharedLeaderConnectionContext) {
    const options = firstWorkspaceSseSubscriber(hub)?.options;
    if (hub.disposed || hub.subscribers.size === 0 || !options) {
        queueMicrotask(() => hub.leader?.stop());
        return { close: () => undefined };
    }
    return openWorkspaceSseStream(
        {
            workspaceId: hub.id,
            clientTag: options.clientTag,
            isActive: () => !hub.disposed && hub.subscribers.size > 0,
            onConnectionError: (message, code) => {
                hub.connectionError.value = message;
                hub.connectionErrorCode.value = code;
            },
            emit: (event) => context.emit(event),
        },
        context,
    );
}

function startWorkspaceSseHub(hub: WorkspaceSseHub, leaderDeps?: SharedLeaderDeps): void {
    if (hub.disposed || hub.subscribers.size === 0) return;
    if (hub.leader) {
        hub.leader.start();
        return;
    }
    const scope = effectScope(true);
    hub.scope = scope;
    const createdLeader = scope.run(() => {
        const leader = useSharedEventLeader<WorkspaceEvent>(
            hub.id,
            (context) => openHubWorkspaceStream(hub, context),
            {
                sequenceOf: (event) => event.sequence,
                onEvent: (event) => {
                    if (hub.disposed || hub.subscribers.size === 0) return;
                    if (event.kind === PLUGIN_BINDING_EVENT_KIND) {
                        hub.pluginBindingRevision.value = event.sequence;
                    }
                    for (const subscriber of Array.from(hub.subscribers)) {
                        try {
                            void subscriber.options.onEvent?.(event);
                        } catch (error) {
                            logger.warn("workspace_sse_subscriber_failed", {
                                workspaceId: hub.id,
                                callback: "onEvent",
                                error,
                            });
                        }
                    }
                },
                onResync: (reason) => requestHubFullRefresh(hub, reason),
                logTag: "workspace_sse",
                deps: leaderDeps,
            },
        );
        hub.leader = leader;
        watch([leader.isConnected, leader.role, hub.connectionError], () =>
            publishHubConnection(hub),
        );
        return leader;
    });
    publishHubConnection(hub);
    createdLeader?.start();
}

function retryWorkspaceSseHub(hub: WorkspaceSseHub): void {
    if (hub.disposed) return;
    if (!hub.leader) {
        startWorkspaceSseHub(hub);
        return;
    }
    hub.leader.stop();
    hub.leader.start();
}

function activateWorkspaceSseHub(hub: WorkspaceSseHub): void {
    hub.attachOrder = ++workspaceSseAttachOrder;
    activeWorkspaceSseHub = hub;
    if (hub.connectionStore) {
        hub.connectionStore.registerRetry(() => retryWorkspaceSseHub(hub));
    }
    publishHubConnection(hub);
}

function acquireWorkspaceSseHub(id: string, subscriber: WorkspaceSseSubscriber): WorkspaceSseHub {
    let hub = workspaceSseHubs.get(id);
    if (!hub || hub.disposed) {
        const appPinia = getCurrentInstance()?.appContext.config.globalProperties.$pinia;
        const pinia = getActivePinia();
        hub = {
            id,
            subscribers: new Set(),
            leader: null,
            scope: null,
            disposed: false,
            disposeScheduled: false,
            disposeTimer: null,
            attachOrder: 0,
            connectionError: ref<string | null>(null),
            connectionErrorCode: ref<string | null>(null),
            pluginBindingRevision: ref<number | null>(null),
            connectionStore: pinia && appPinia ? useWorkspaceConnectionStore() : null,
        };
        workspaceSseHubs.set(id, hub);
    }
    if (hub.disposeScheduled) {
        hub.disposeScheduled = false;
    }
    if (hub.disposeTimer !== null) {
        clearTimeout(hub.disposeTimer);
        hub.disposeTimer = null;
    }
    hub.subscribers.add(subscriber);
    hub.disposeScheduled = false;
    activateWorkspaceSseHub(hub);
    queueMicrotask(() => startWorkspaceSseHub(hub, subscriber.options.leaderDeps));
    return hub;
}

function newestAttachedHub(): WorkspaceSseHub | null {
    let newest: WorkspaceSseHub | null = null;
    for (const hub of workspaceSseHubs.values()) {
        if (hub.disposed || hub.subscribers.size === 0) continue;
        if (!newest || hub.attachOrder > newest.attachOrder) newest = hub;
    }
    return newest;
}

function disposeWorkspaceSseHub(hub: WorkspaceSseHub): void {
    if (hub.disposed) return;
    hub.disposed = true;
    if (workspaceSseHubs.get(hub.id) === hub) workspaceSseHubs.delete(hub.id);
    if (activeWorkspaceSseHub === hub) {
        const next = newestAttachedHub();
        activeWorkspaceSseHub = next;
        if (next) {
            activateWorkspaceSseHub(next);
        } else {
            hub.connectionStore?.registerRetry(null);
            hub.connectionStore?.reset();
        }
    }
    if (hub.disposeTimer !== null) {
        clearTimeout(hub.disposeTimer);
        hub.disposeTimer = null;
    }
    clearSseSubscriberLimit(undefined, workspaceSseChannel(hub.id));
    hub.leader?.stop();
    hub.scope?.stop();
    hub.scope = null;
}

function scheduleWorkspaceSseHubDispose(hub: WorkspaceSseHub): void {
    if (hub.disposeScheduled) return;
    hub.disposeScheduled = true;
    const finalize = () => {
        hub.disposeTimer = null;
        hub.disposeScheduled = false;
        if (hub.subscribers.size === 0) disposeWorkspaceSseHub(hub);
    };
    if (workspaceSseReleaseGraceMs <= 0) {
        queueMicrotask(finalize);
        return;
    }
    hub.disposeTimer = setTimeout(finalize, workspaceSseReleaseGraceMs);
}

function releaseWorkspaceSseHub(hub: WorkspaceSseHub, subscriber: WorkspaceSseSubscriber): void {
    if (!hub.subscribers.delete(subscriber)) return;
    if (hub.subscribers.size === 0) {
        clearSseSubscriberLimit(undefined, workspaceSseChannel(hub.id));
        if (activeWorkspaceSseHub === hub) hub.connectionStore?.reset();
        // Grace retains the hub identity, never an upstream that can reconnect with the old
        // workspace headers. `startWorkspaceSseHub` restarts this same leader for the next page.
        hub.leader?.stop();
        scheduleWorkspaceSseHubDispose(hub);
        return;
    }
    publishHubConnection(hub);
}

/**
 * Component-scoped lease over one ref-counted leader per workspace.
 *
 * <p>`useSharedEventLeader` already coordinates tabs; this layer coordinates *Vue pages*
 * inside one tab. Rapid route/drawer churn used to unmount one page (aborting the
 * leader) and mount the next page (acquiring it again). The CP still counted the
 * short-lived streams and returned 429. Here the first subscriber starts the leader,
 * same-workspace subscribers join it, and only the last unsubscribe aborts it.</p>
 *
 * <p>The leader is created in a detached effect scope on a microtask, never inside a
 * page setup. Otherwise `useSharedEventLeader`'s own `onBeforeUnmount(stop)` would bind
 * the connection to the first page and defeat the ref-count.</p>
 */
export function useSharedWorkspaceSseLease(
    workspaceId: MaybeRefOrGetter<string | null | undefined>,
    options: WorkspaceSSEOptions = {},
) {
    const subscriber: WorkspaceSseSubscriber = { options };
    let hub: WorkspaceSseHub | null = null;

    function detach() {
        if (!hub) return;
        const previous = hub;
        hub = null;
        releaseWorkspaceSseHub(previous, subscriber);
    }

    function attach() {
        const id = toValue(workspaceId) ?? null;
        if (hub?.id === id) return;
        detach();
        if (id) hub = acquireWorkspaceSseHub(id, subscriber);
    }

    watch(() => toValue(workspaceId), attach, { immediate: true });
    onBeforeUnmount(detach);

    const limitChannel = computed(() => {
        const id = toValue(workspaceId);
        return id ? workspaceSseChannel(id) : null;
    });
    const { isActive: limitActive } = useSseSubscriberLimit(limitChannel);

    const isConnected = computed(() => hub?.leader?.isConnected.value ?? false);
    const isConnecting = computed(() => (hub ? hubLeaderConnecting(hub) : false));
    const connectionError = computed(() => hub?.connectionError.value ?? null);
    const connectionErrorCode = computed(() => hub?.connectionErrorCode.value ?? null);
    const pluginBindingRevision = computed(() => hub?.pluginBindingRevision.value ?? null);
    const lastSequence = computed(() => hub?.leader?.lastSeq.value ?? 0);
    const role = computed(() => hub?.leader?.role.value ?? "idle");
    const flapCount = computed(() => hub?.leader?.flapCount.value ?? 0);
    const noticeState = computed<WorkspaceSseNoticeState>(() => {
        if (limitActive.value) return "limit";
        const leader = hub?.leader;
        if (
            hub &&
            (hubLeaderConnecting(hub) || (leader?.role.value === "follower" && !isConnected.value))
        ) {
            return "reconnecting";
        }
        if (connectionError.value) return "disconnected";
        return null;
    });

    return {
        isConnected,
        isConnecting,
        connectionError,
        connectionErrorCode,
        lastSequence,
        pluginBindingRevision,
        role,
        noticeState,
        flapCount,
        retry: () => {
            if (hub) retryWorkspaceSseHub(hub);
        },
        stop: () => hub?.leader?.stop(),
    };
}

/** 测试 seam：组件卸载已经会释放；这里只兜住失败用例留下的模块级状态。 */
export function __resetWorkspaceSseHubsForTests(): void {
    for (const hub of Array.from(workspaceSseHubs.values())) disposeWorkspaceSseHub(hub);
    activeWorkspaceSseHub = null;
}
