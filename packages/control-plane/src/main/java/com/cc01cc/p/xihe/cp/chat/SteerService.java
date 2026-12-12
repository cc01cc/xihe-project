package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionFollowUpItem;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionFollowUpItemRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

@Service
public class SteerService {
    private static final Logger logger = LoggerFactory.getLogger(SteerService.class);
    static final int TEXT_MAX = 8192;
    public record SteerRequest(String text, Integer expectedRevision) {}
    public record SteerResult(FollowUpQueueSnapshot snapshot, boolean replayed) {}
    private final SessionRepository sessions;
    private final SessionFollowUpItemRepository items;
    private final ChatRunRepository runs;
    private final DelegationChainWalker chainWalker;
    private final FollowUpQueueService queue;
    private final AuditLogger audit;
    public SteerService(SessionRepository sessions, SessionFollowUpItemRepository items,
                        ChatRunRepository runs, DelegationChainWalker chainWalker,
                        FollowUpQueueService queue, AuditLogger audit) {
        this.sessions = sessions;
        this.items = items;
        this.runs = runs;
        this.chainWalker = chainWalker;
        this.queue = queue;
        this.audit = audit;
    }
    @Transactional
    public SteerResult steer(String childSessionId, String userId, String workspaceId,
                             String idempotencyKey, SteerRequest request) {
        String key = validateIdempotencyKey(idempotencyKey);
        String text = validateText(request);
        Session child = requireChild(childSessionId, userId, workspaceId);
        String steeringSessionId = requireLead(child, userId);
        FollowUpCreateRequest followUp = new FollowUpCreateRequest(
                text, null, currentBranchId(child), null, null, null);
        FollowUpQueueService.EnqueueResult result = queue.enqueue(
                childSessionId, userId, workspaceId, key, followUp);
        if (!result.replayed()) {
            stampAttribution(childSessionId, key, steeringSessionId, request == null ? null
                    : request.expectedRevision());
            audit.recordDurableChange(userId, workspaceId, "steer_enqueued", "session_follow_up_item",
                    childSessionId, "fromSessionId=" + steeringSessionId
                            + " spawnHops=" + spawnHopsOf(child));
            logger.info("[LIFECYCLE] service=cp event=steer_enqueued childSessionId={} "
                            + "fromSessionId={} replayed=false", childSessionId, steeringSessionId);
        }
        return new SteerResult(result.snapshot(), result.replayed());
    }
    private void stampAttribution(String childSessionId, String idempotencyKey,
                                  String steeringSessionId, Integer expectedRevision) {
        SessionFollowUpItem row = items.findBySessionIdAndIdempotencyKey(childSessionId, idempotencyKey)
                .orElseThrow(() -> new IllegalStateException(
                        "steer row vanished between enqueue and attribution stamp"));
        row.setSourceKind(SessionFollowUpItem.SOURCE_AGENT_STEER);
        row.setFromSessionId(steeringSessionId);
        row.setExpectedRevision(expectedRevision);
        items.save(row);
    }
    private Session requireChild(String sessionId, String userId, String workspaceId) {
        requireTenant(userId, workspaceId);
        Session child = sessions.findById(parseUuid(sessionId, "sessionId"))
                .orElseThrow(() -> notFound("SESSION_NOT_FOUND", "Session not found"));
        if (child.getDeleteRequestedAt() != null) {
            throw conflict("SESSION_DELETING", "Session is being deleted");
        }
        if (workspaceId.equals(child.getWorkspaceId()) || userId.equals(child.getUserId())) {
            return child;
        }
        throw notFound("SESSION_NOT_FOUND", "Session not found");
    }
    private String requireLead(Session child, String userId) {
        DelegationChainWalker.ChainWalk childWalk;
        try {
            childWalk = chainWalker.walkFromSession(child);
        } catch (DelegationChainWalker.AncestorMissingException broken) {
            throw forbidden("this Session's delegation chain is broken: " + broken.reason());
        }
        UUID rootId = childWalk.hops().get(childWalk.hops().size() - 1).nodeId();
        Session root = sessions.findById(rootId)
                .orElseThrow(() -> forbidden("the tree root vanished during the Lead check"));
        if (!userId.equals(root.getUserId())) {
            throw forbidden("only the team root's owner may steer a Session of this tree");
        }
        return root.getId().toString();
    }
    private int spawnHopsOf(Session session) {
        try {
            return chainWalker.walkFromSession(session).spawnHops();
        } catch (DelegationChainWalker.AncestorMissingException broken) {
            return 0;
        }
    }
    private String currentBranchId(Session child) {
        ChatRun latest = runs.findFirstBySessionIdOrderByCreatedAtDescIdDesc(child.getId().toString())
                .orElse(null);
        if (latest != null && latest.getBranchId() != null) {
            return latest.getBranchId().toString();
        }
        throw conflict("FOLLOW_UP_NOT_AVAILABLE",
                "This Session has no branch to attach a steer to");
    }
    private static String validateIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.length() > 128) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Idempotency-Key must contain 1 to 128 characters");
        }
        return key.trim();
    }
    private static String validateText(SteerRequest request) {
        if (request == null || request.text() == null || request.text().isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "text is required");
        }
        if (request.text().length() > TEXT_MAX) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "text must be at most " + TEXT_MAX + " characters");
        }
        return request.text();
    }
    private static void requireTenant(String userId, String workspaceId) {
        if (userId == null || workspaceId == null
                || !userId.equals(TenantContext.getUserId())
                || !workspaceId.equals(TenantContext.getWorkspaceId())) {
            throw notFound("SESSION_NOT_FOUND", "Session not found");
        }
    }
    private static UUID parseUuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", field + " must be a UUID");
        }
    }
    private static CpApiException conflict(String code, String detail) {
        return new CpApiException(HttpStatus.CONFLICT, code, detail);
    }
    private static CpApiException notFound(String code, String detail) {
        return new CpApiException(HttpStatus.NOT_FOUND, code, detail);
    }
    private static CpApiException forbidden(String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, "STEER_FORBIDDEN", detail);
    }
}
