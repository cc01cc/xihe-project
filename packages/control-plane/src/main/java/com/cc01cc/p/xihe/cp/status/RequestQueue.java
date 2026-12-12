package com.cc01cc.p.xihe.cp.status;

import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

@Component
public class RequestQueue {
    private static final Logger logger = LoggerFactory.getLogger(RequestQueue.class);
    private static final int MAX_SIZE = 100;
    public static final long TTL_SECONDS = 60;
    private final ConcurrentLinkedQueue<QueuedRequest> queue = new ConcurrentLinkedQueue<>();
    private final Clock clock;
    public RequestQueue() {
        this(Clock.systemUTC());
    }
    public RequestQueue(Clock clock) {
        this.clock = clock;
    }
    public boolean enqueue(String sessionId, String content, String model, String userId, String workspaceId) {
        return enqueue(sessionId, content, null, model, "none", List.of(), userId, workspaceId, null, null);
    }
    public boolean enqueue(String sessionId, String content, String model, String userId,
                           String workspaceId, String requestId, String runId) {
        return enqueue(sessionId, content, null, model, "none", List.of(), userId, workspaceId, requestId, runId);
    }
    public boolean enqueue(String sessionId, String content, String provider, String model,
                           String toolMode, List<AttachmentInfo> attachments, String userId,
                           String workspaceId, String requestId, String runId) {
        return enqueue(sessionId, content, provider, model, toolMode, attachments, userId,
                workspaceId, requestId, runId, Map.of());
    }
    public boolean enqueue(String sessionId, String content, String provider, String model,
                           String toolMode, List<AttachmentInfo> attachments, String userId,
                           String workspaceId, String requestId, String runId,
                           Map<String, Integer> toolTimeouts) {
        if (queue.size() >= MAX_SIZE) {
            logger.warn("[LIFECYCLE] service=cp event=requestQueueFull sessionId={} queueSize={}", sessionId, queue.size());
            return false;
        }
        queue.offer(new QueuedRequest(sessionId, content, provider, model, toolMode,
                attachments == null ? List.of() : List.copyOf(attachments), userId, workspaceId,
                Instant.now(clock), requestId, runId,
                toolTimeouts == null ? Map.of() : Map.copyOf(toolTimeouts)));
        logger.info("[LIFECYCLE] service=cp event=requestQueued sessionId={} reason=agent_down queueSize={}", sessionId, queue.size());
        return true;
    }
    @FunctionalInterface
    public interface Deliverer {
        boolean deliver(QueuedRequest request);
    }
    public int drain(Deliverer sender) {
        return drain(sender, ignored -> {});
    }
    public int drain(Deliverer sender, Consumer<QueuedRequest> onDropped) {
        int delivered = 0;
        int dropped = 0;
        int expired = 0;
        while (!queue.isEmpty()) {
            QueuedRequest req = queue.poll();
            if (req == null) {
                break;
            }
            if (Instant.now(clock).getEpochSecond() - req.createdAt().getEpochSecond() > TTL_SECONDS) {
                expired++;
                logger.info("[LIFECYCLE] service=cp event=requestQueueExpired sessionId={} runId={} requestId={} ttlSeconds={} owner=reconciliation",
                        req.sessionId(), req.runId(), req.requestId(), TTL_SECONDS);
                continue;
            }
            try {
                if (sender.deliver(req)) {
                    delivered++;
                } else {
                    dropped++;
                }
            } catch (Exception e) {
                dropped++;
                logger.warn("[LIFECYCLE] service=cp event=requestDrainFailed sessionId={} error={}", req.sessionId(), e.getMessage());
                notifyDropped(onDropped, req);
            }
        }
        if (delivered > 0 || dropped > 0 || expired > 0) {
            logger.info("[LIFECYCLE] service=cp event=requestDrained delivered={} dropped={} expired={}",
                    delivered, dropped, expired);
        }
        return delivered;
    }
    private void notifyDropped(Consumer<QueuedRequest> onDropped, QueuedRequest request) {
        try {
            onDropped.accept(request);
        } catch (Exception e) {
            logger.error("[LIFECYCLE] service=cp event=requestDropHandlerFailed sessionId={} runId={}",
                    request.sessionId(), request.runId(), e);
        }
    }
    public int size() {
        return queue.size();
    }
    public void clear() {
        queue.clear();
    }
    public record QueuedRequest(
        String sessionId,
        String content,
        String provider,
        String model,
        String toolMode,
        List<AttachmentInfo> attachments,
        String userId,
        String workspaceId,
        Instant createdAt,
        String requestId,
        String runId,
        Map<String, Integer> toolTimeouts
    ) {}
}
