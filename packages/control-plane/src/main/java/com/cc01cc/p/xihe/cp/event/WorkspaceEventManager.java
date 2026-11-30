package com.cc01cc.p.xihe.cp.event;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory Workspace event fan-out for the v1 SSE surface.
 *
 * <p>The queue is deliberately zero-depth: events are sent directly to active
 * emitters and a failed/slow connection is removed. A reconnect with a stale
 * Last-Event-ID receives {@code snapshot_required}; v1 does not claim replay.
 */
@Component
public class WorkspaceEventManager {

    /** PLAN-0489 T1.5：scheduled task 状态变化的粗粒度失效事件 kind（无 per-row payload）。 */
    public static final String KIND_SCHEDULED_TASKS_CHANGED =
            EventKeys.SCHEDULED_TASKS_CHANGED.key();

    /**
     * PLAN-0691 T1.6-C1：插件绑定生命周期事件（attach / detach）的粗粒度失效 kind。
     *
     * <p>**这是跨 lane 的 wire 字面量**：UI 侧 `useWorkspaceSSE.ts` 的
     * {@code PLUGIN_BINDING_EVENT_KIND} 与 lane A（T1.2 binding 端点）都按
     * {@code plugin_binding} 对齐，改名会让两侧同时静默失效，所以测试里钉死了该字面量。</p>
     *
     * <p>**白名单登记不是可选项**：{@code validateKind} 是 publish 的唯一闸门，未登记的 kind
     * 会在调用方**已经提交绑定事务之后**抛 400 {@code INVALID_REQUEST}——attach 已持久化、
     * 事件却发不出去，UI 不刷新，用户看到的是"卡住的 pending 插件"，而不是一条校验错误。
     * 因此"加发布方"和"加 kind"必须同批，且不能先加发布方。</p>
     *
     * <p>载荷说明：binding 细分字段（{@code bindingId}/{@code action}/{@code revision}/
     * {@code catalogVersion}）在当前 9 字段 {@link WorkspaceEvent} 信封里**没有位置**，
     * 信封是否扩展属于 T1.6 持久化那一步（B 类）的裁定；本常量只负责让该 kind 合法，
     * 不预设字段形状。</p>
     */
    public static final String KIND_PLUGIN_BINDING = EventKeys.PLUGIN_BINDING.key();

    private static final long HEARTBEAT_INTERVAL_MS = 15_000L;
    private static final int MAX_SUBSCRIBERS_PER_WORKSPACE = 8;
    private static final Logger logger = LoggerFactory.getLogger(WorkspaceEventManager.class);
    private static final ScheduledExecutorService HEARTBEATS = Executors.newScheduledThreadPool(
            1, new DaemonThreadFactory());

    private final ConcurrentMap<String, WorkspaceChannel> channels = new ConcurrentHashMap<>();

    public SseEmitter subscribe(String workspaceId, long lastEventId) {
        WorkspaceChannel channel = channels.computeIfAbsent(workspaceId, ignored -> new WorkspaceChannel());
        SseEmitter emitter = new SseEmitter(0L);
        Subscriber subscriber;
        synchronized (channel) {
            if (channel.subscribers.size() >= MAX_SUBSCRIBERS_PER_WORKSPACE) {
                throw new CpApiException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "WORKSPACE_EVENT_SUBSCRIBERS_LIMIT",
                        "Workspace event subscriber limit reached");
            }
            long subscriptionId = channel.subscriptionIds.incrementAndGet();
            subscriber = new Subscriber(workspaceId, subscriptionId, emitter);
            channel.subscribers.put(subscriptionId, subscriber);
        }
        long subscriptionId = subscriber.subscriptionId;
        subscriber.heartbeat = HEARTBEATS.scheduleAtFixedRate(
                () -> sendHeartbeat(channel, subscriber),
                HEARTBEAT_INTERVAL_MS,
                HEARTBEAT_INTERVAL_MS,
                TimeUnit.MILLISECONDS);
        emitter.onCompletion(() -> remove(channel, subscriber, "completion"));
        emitter.onTimeout(() -> remove(channel, subscriber, "timeout"));
        emitter.onError(error -> remove(channel, subscriber, "error"));

        long currentSequence = channel.sequence.get();
        if (lastEventId < currentSequence) {
            WorkspaceEvent snapshotRequired = new WorkspaceEvent(
                    workspaceId,
                    workspaceId,
                    currentSequence,
                    EventKeys.SNAPSHOT_REQUIRED.key(),
                    null,
                    null,
                    "control-plane",
                    "sequence_gap",
                    null);
            send(channel, subscriber, snapshotRequired);
            logger.info("[LIFECYCLE] service=cp event=workspace_sse_snapshot_required workspaceId={} "
                            + "lastEventId={} currentSequence={} outcome=ok",
                    workspaceId, lastEventId, currentSequence);
        }

        logger.info("[LIFECYCLE] service=cp event=workspace_sse_registered workspaceId={} "
                        + "subscriptionId={} lastEventId={} currentSequence={} outcome=ok",
                workspaceId, subscriptionId, lastEventId, currentSequence);
        return emitter;
    }

    public WorkspaceEvent publish(
            String workspaceId,
            String kind,
            String path,
            String changeType,
            String source,
            String reason,
            String status) {
        return publish(workspaceId, null, kind, path, changeType, source, reason, status);
    }

    /**
     * PLAN-0639 M7 (VM14): publish with an explicit root attribution.
     *
     * <p>{@code rootId} is the declared root that owns the relative {@code path}
     * ({@code null}/blank ⇒ the workspace id, i.e. the single-root shape). The
     * Runtime already attributes host events to the deepest declared root; without
     * this parameter CP dropped that attribution and re-labelled every event with
     * the workspace id, which made the multi-root file tree refresh the wrong
     * group.</p>
     */
    public WorkspaceEvent publish(
            String workspaceId,
            String rootId,
            String kind,
            String path,
            String changeType,
            String source,
            String reason,
            String status) {
        validateWorkspaceId(workspaceId);
        validateRootId(rootId);
        validateKind(kind);
        validateSource(source);
        validatePath(path);
        String attributedRoot = rootId == null || rootId.isBlank() ? workspaceId : rootId;
        WorkspaceChannel channel = channels.computeIfAbsent(workspaceId, ignored -> new WorkspaceChannel());
        long sequence = channel.sequence.incrementAndGet();
        WorkspaceEvent event = new WorkspaceEvent(
                workspaceId,
                attributedRoot,
                sequence,
                kind,
                path,
                changeType,
                source,
                reason,
                status);
        for (Subscriber subscriber : channel.subscribers.values()) {
            send(channel, subscriber, event);
        }
        return event;
    }

    public WorkspaceEvent publishScheduledTasksChanged(String workspaceId) {
        return publish(workspaceId, KIND_SCHEDULED_TASKS_CHANGED,
                null, null, "control-plane", null, null);
    }

    /**
     * PLAN-0691 T1.6: announce that a session's attached-plugin catalog changed (attach / detach).
     *
     * <p><b>Kind-only, on purpose.</b> The 9-field envelope has no slot for
     * {@code bindingId}/{@code action}/{@code revision}/{@code catalogVersion}, and the UI already
     * consumes this event as "the attached set moved, re-read it" — it tracks only the sequence
     * number and deliberately parses no body. Extending the envelope is T1.6b (a cross-wire change),
     * so this helper carries the coarse cause in {@code reason} and nothing else.</p>
     *
     * <p>The reason is log/diagnostic text, never an authorization input: consumers must not branch
     * on it.</p>
     *
     * @param reason {@code attach} or {@code detach}
     */
    public WorkspaceEvent publishPluginBindingChanged(String workspaceId, String reason) {
        return publish(workspaceId, KIND_PLUGIN_BINDING, null, null, "control-plane", reason, null);
    }

    public long currentSequence(String workspaceId) {
        WorkspaceChannel channel = channels.get(workspaceId);
        return channel == null ? 0L : channel.sequence.get();
    }

    /** Closes all listeners when the Workspace lifecycle reaches deletion. */
    public void completeWorkspace(String workspaceId, String reason) {
        WorkspaceChannel channel = channels.remove(workspaceId);
        if (channel == null) {
            return;
        }
        for (Subscriber subscriber : channel.subscribers.values()) {
            if (remove(channel, subscriber, reason)) {
                subscriber.emitter.complete();
            }
        }
    }

    private void sendHeartbeat(WorkspaceChannel channel, Subscriber subscriber) {
        if (!isCurrent(channel, subscriber)) {
            cancelHeartbeat(subscriber);
            return;
        }
        try {
            subscriber.emitter.send(SseEmitter.event()
                    .name(EventKeys.HEARTBEAT.key())
                    .data(Map.of(
                            "workspaceId", subscriber.workspaceId,
                            "sequence", channel.sequence.get(),
                            "type", "heartbeat")));
        } catch (IOException | IllegalStateException error) {
            logger.info("[LIFECYCLE] service=cp event=workspace_sse_send_failed workspaceId={} "
                            + "subscriptionId={} eventName=heartbeat errorCode=SSE_HEARTBEAT_FAILED",
                    subscriber.workspaceId, subscriber.subscriptionId, error);
            remove(channel, subscriber, "heartbeat_failed");
        }
    }

    private void send(WorkspaceChannel channel, Subscriber subscriber, WorkspaceEvent event) {
        if (!isCurrent(channel, subscriber)) {
            return;
        }
        try {
            subscriber.emitter.send(SseEmitter.event()
                    .id(Long.toString(event.sequence()))
                    .name(event.kind())
                    .data(event));
        } catch (IOException | IllegalStateException error) {
            if (isClientDisconnect(error)) {
                logger.info("[LIFECYCLE] service=cp event=workspace_sse_client_closed workspaceId={} "
                                + "subscriptionId={} sequence={} reason=client_disconnect",
                        subscriber.workspaceId, subscriber.subscriptionId, event.sequence());
            } else {
                logger.warn("[LIFECYCLE] service=cp event=workspace_sse_send_failed workspaceId={} "
                                + "subscriptionId={} sequence={} eventName={} errorCode=SSE_SEND_FAILED",
                        subscriber.workspaceId, subscriber.subscriptionId, event.sequence(), event.kind(), error);
            }
            remove(channel, subscriber, "send_failed");
        }
    }

    private boolean isCurrent(WorkspaceChannel channel, Subscriber subscriber) {
        return !subscriber.closed.get() && channel.subscribers.get(subscriber.subscriptionId) == subscriber;
    }

    private boolean remove(WorkspaceChannel channel, Subscriber subscriber, String reason) {
        if (!subscriber.closed.compareAndSet(false, true)) {
            return false;
        }
        cancelHeartbeat(subscriber);
        boolean removed = channel.subscribers.remove(subscriber.subscriptionId, subscriber);
        if (removed) {
            logger.info("[LIFECYCLE] service=cp event=workspace_sse_closed workspaceId={} "
                            + "subscriptionId={} reason={}",
                    subscriber.workspaceId, subscriber.subscriptionId, reason);
        }
        return removed;
    }

    private void cancelHeartbeat(Subscriber subscriber) {
        ScheduledFuture<?> heartbeat = subscriber.heartbeat;
        if (heartbeat != null) {
            heartbeat.cancel(false);
            subscriber.heartbeat = null;
        }
    }

    private boolean isClientDisconnect(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof AsyncRequestNotUsableException
                    || current.getClass().getName().equals("org.apache.catalina.connector.ClientAbortException")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private void validateWorkspaceId(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "workspaceId is required");
        }
    }

    private void validateKind(String kind) {
        if (!EventKeys.WORKSPACE_STATUS.key().equals(kind)
                && !EventKeys.FILE_CHANGED.key().equals(kind)
                && !EventKeys.SNAPSHOT_REQUIRED.key().equals(kind)
                && !EventKeys.WORKSPACE_EVENT_ERROR.key().equals(kind)
                && !KIND_SCHEDULED_TASKS_CHANGED.equals(kind)
                && !KIND_PLUGIN_BINDING.equals(kind)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Unsupported Workspace event kind");
        }
    }

    private void validateSource(String source) {
        if (source == null || source.isBlank() || source.length() > 80) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "source is required");
        }
    }

    /**
     * PLAN-0639 M7 (VM14): a root id is an opaque attribution token, never a path.
     * Blank = primary root (caller substitutes the workspace id); anything that
     * could be read as a path or exceed the column budget fails closed.
     */
    private void validateRootId(String rootId) {
        if (rootId == null || rootId.isBlank()) {
            return;
        }
        if (rootId.length() > 64
                || rootId.contains("/")
                || rootId.contains("\\")
                || rootId.contains("..")) {
            throw new CpApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "rootId must be an opaque root identifier");
        }
    }

    private void validatePath(String path) {        if (path == null) {
            return;
        }
        if (path.isBlank() || path.startsWith("/") || path.contains("\\") || path.matches("^[A-Za-z]:.*")
                || java.util.Arrays.stream(path.split("/", -1)).anyMatch(".."::equals)) {
            throw new CpApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_WORKSPACE_PATH",
                    "path must be a Workspace-relative POSIX path");
        }
    }

    private static final class WorkspaceChannel {
        private final AtomicLong sequence = new AtomicLong();
        private final AtomicLong subscriptionIds = new AtomicLong();
        private final ConcurrentMap<Long, Subscriber> subscribers = new ConcurrentHashMap<>();
    }

    private static final class Subscriber {
        private final String workspaceId;
        private final long subscriptionId;
        private final SseEmitter emitter;
        private final java.util.concurrent.atomic.AtomicBoolean closed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private volatile ScheduledFuture<?> heartbeat;

        private Subscriber(String workspaceId, long subscriptionId, SseEmitter emitter) {
            this.workspaceId = workspaceId;
            this.subscriptionId = subscriptionId;
            this.emitter = emitter;
        }
    }

    private static final class DaemonThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "xihe-workspace-sse-heartbeat");
            thread.setDaemon(true);
            return thread;
        }
    }
}
