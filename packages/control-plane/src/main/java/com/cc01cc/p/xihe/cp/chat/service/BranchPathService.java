package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.RootBranchBinder;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionBranch;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionBranchRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class BranchPathService {
    private static final Set<String> TERMINAL_RUN_STATUSES = Set.of(
            "succeeded", "failed", "partial", "ambiguous", "cancelled");
    private static final int MAX_PATH_DEPTH = 512;
    private final JdbcTemplate jdbcTemplate;
    private final SessionRepository sessionRepository;
    private final MessageRepository messageRepository;
    private final ChatRunRepository chatRunRepository;
    private final SessionBranchRepository sessionBranchRepository;
    public BranchPathService(DataSource dataSource,
                             SessionRepository sessionRepository,
                             MessageRepository messageRepository,
                             ChatRunRepository chatRunRepository,
                             SessionBranchRepository sessionBranchRepository) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.chatRunRepository = chatRunRepository;
        this.sessionBranchRepository = sessionBranchRepository;
        RootBranchBinder.register(this::ensureRootBranchId);
    }
    public String ensureRootBranchId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "sessionId is required to resolve the root branch");
        }
        String existing = findRootBranchId(sessionId);
        if (existing != null) {
            return existing;
        }
        lockSessionRow(sessionId);
        existing = findRootBranchId(sessionId);
        if (existing != null) {
            return existing;
        }
        String branchId = UUID.randomUUID().toString();
        try {
            jdbcTemplate.update(
                    "INSERT INTO session_branches (id, session_id, parent_branch_id, "
                            + "fork_point_message_id, fork_point_run_id, fork_point_sequence, "
                            + "idempotency_key, request_hash, created_at) "
                            + "VALUES (CAST(? AS UUID), CAST(? AS UUID), NULL, NULL, NULL, NULL, "
                            + "NULL, NULL, CURRENT_TIMESTAMP)",
                    branchId, sessionId);
        } catch (RuntimeException insertFailure) {
            try {
                String raced = findRootBranchId(sessionId);
                if (raced != null) {
                    return raced;
                }
            } catch (RuntimeException readFailure) {
                insertFailure.addSuppressed(readFailure);
            }
            throw insertFailure;
        }
        return branchId;
    }
    public void lockSessionRow(String sessionId) {
        requireText(sessionId, "sessionId");
        jdbcTemplate.queryForList(
                "SELECT id FROM sessions WHERE id = CAST(? AS UUID) FOR UPDATE",
                UUID.class, sessionId);
    }
    public String resolvePath(String sessionId, String branchId) {
        List<SessionBranch> path = walkToRoot(sessionId, branchId);
        return path.get(path.size() - 1).getId().toString();
    }
    public BranchVisibility resolveVisibility(String sessionId, String branchId) {
        List<SessionBranch> path = walkToRoot(sessionId, branchId);
        Map<String, Long> cutoffs = new HashMap<>();
        for (int i = 0; i < path.size() - 1; i++) {
            SessionBranch child = path.get(i);
            if (child.getForkPointSequence() == null) {
                throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                        "Branch has no trusted fork-point cursor");
            }
            cutoffs.put(path.get(i + 1).getId().toString(), child.getForkPointSequence());
        }
        String current = path.get(0).getId().toString();
        return new BranchVisibility(current, Map.copyOf(cutoffs));
    }
    public BranchVisibility rootVisibility(String sessionId) {
        String rootId = findRootBranchId(sessionId);
        if (rootId == null) {
            return new BranchVisibility(null, Map.of());
        }
        return resolveVisibility(sessionId, rootId);
    }
    private List<SessionBranch> walkToRoot(String sessionId, String branchId) {
        requireText(sessionId, "sessionId");
        requireText(branchId, "branchId");
        Set<String> visited = new HashSet<>();
        List<SessionBranch> path = new ArrayList<>();
        String current = branchId;
        int depth = 0;
        while (true) {
            if (!visited.add(current)) {
                throw new CpApiException(HttpStatus.NOT_FOUND, "BRANCH_PATH_BROKEN",
                        "Branch parent chain does not reach a root");
            }
            if (++depth > MAX_PATH_DEPTH) {
                throw new CpApiException(HttpStatus.NOT_FOUND, "BRANCH_PATH_BROKEN",
                        "Branch parent chain exceeds the maximum depth");
            }
            UUID branchUuid;
            try {
                branchUuid = UUID.fromString(current);
            } catch (IllegalArgumentException e) {
                throw new CpApiException(HttpStatus.NOT_FOUND, "BRANCH_NOT_FOUND",
                        "Branch does not exist in this Session");
            }
            var branch = sessionBranchRepository.findById(branchUuid)
                    .orElseThrow(() -> new CpApiException(
                            HttpStatus.NOT_FOUND, "BRANCH_NOT_FOUND",
                            "Branch does not exist in this Session"));
            if (!sessionId.equals(branch.getSessionId())) {
                throw new CpApiException(HttpStatus.NOT_FOUND, "BRANCH_CROSS_SESSION",
                        "Branch belongs to a different Session");
            }
            path.add(branch);
            if (branch.getParentBranchId() == null || branch.getParentBranchId().isBlank()) {
                return path;
            }
            current = branch.getParentBranchId();
        }
    }
    public AnchorResolution resolveAnchor(String sessionId, String workspaceId, String anchorMessageId) {
        requireText(sessionId, "sessionId");
        requireText(workspaceId, "workspaceId");
        requireText(anchorMessageId, "anchorMessageId");
        Session session = sessionRepository.findById(parseUuid(sessionId, "SESSION_NOT_FOUND",
                        "Session not found"))
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
        if (!workspaceId.equals(session.getWorkspaceId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found");
        }
        Message message = messageRepository.findById(parseUuid(anchorMessageId,
                        "BRANCH_ANCHOR_NOT_FOUND", "Anchor message not found"))
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND, "BRANCH_ANCHOR_NOT_FOUND", "Anchor message not found"));
        if (!sessionId.equals(message.getSessionId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "BRANCH_ANCHOR_NOT_FOUND",
                    "Anchor message not found");
        }
        MessageRole role = message.getRole();
        if (role != MessageRole.USER && role != MessageRole.ASSISTANT) {
            throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_ROLE_UNSUPPORTED",
                    "Anchor message must be a USER or ASSISTANT message");
        }
        if (message.getRunId() == null || message.getRunId().isBlank()) {
            throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                    "Anchor message has no trusted cursor");
        }
        ChatRun run = chatRunRepository.findById(parseUuid(message.getRunId(),
                        "RUN_NOT_FOUND", "Anchor run not found"))
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND, "RUN_NOT_FOUND", "Anchor run not found"));
        if (!sessionId.equals(run.getSessionId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "RUN_NOT_FOUND", "Anchor run not found");
        }
        if (run.getBranchId() == null || run.getBranchId().isBlank()
                || !run.getBranchId().equals(message.getBranchId())) {
            throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_INVALID",
                    "Anchor message and run disagree on the branch");
        }
        if (!TERMINAL_RUN_STATUSES.contains(run.getStatus())) {
            throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_RUN_ACTIVE",
                    "Anchor run is not terminal");
        }
        resolvePath(sessionId, message.getBranchId());
        long cursor = resolveAnchorCursor(sessionId, message, run);
        return new AnchorResolution(message.getBranchId(), message.getId().toString(),
                run.getId().toString(), cursor);
    }
    public String deriveBranchForRun(String sessionId, String runId) {
        requireText(sessionId, "sessionId");
        requireText(runId, "correlation_id");
        ChatRun run = chatRunRepository.findById(parseUuid(runId,
                        "RUN_NOT_FOUND", "correlation_id does not resolve to a Run"))
                .orElseThrow(() -> new CpApiException(
                        HttpStatus.NOT_FOUND, "RUN_NOT_FOUND",
                        "correlation_id does not resolve to a Run in this Session"));
        if (!sessionId.equals(run.getSessionId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "RUN_NOT_FOUND",
                    "correlation_id does not resolve to a Run in this Session");
        }
        if (run.getBranchId() == null || run.getBranchId().isBlank()) {
            throw new CpApiException(HttpStatus.CONFLICT, "RUN_BRANCH_UNAVAILABLE",
                    "Run has no durable branch binding");
        }
        return run.getBranchId();
    }
    private long resolveAnchorCursor(String sessionId, Message message, ChatRun run) {
        if (message.getRole() == MessageRole.USER) {
            List<Long> admitted = jdbcTemplate.queryForList(
                    "SELECT sequence FROM context_events "
                            + "WHERE session_id = CAST(? AS UUID) AND correlation_id = ? "
                            + "AND event_type = 'prompt.admitted' ORDER BY sequence",
                    Long.class, sessionId, run.getId().toString());
            if (admitted.size() != 1) {
                throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                        "Anchor run has no unique prompt.admitted cursor");
            }
            return admitted.get(0);
        }
        Long maxCorrelated = jdbcTemplate.queryForObject(
                "SELECT MAX(sequence) FROM context_events "
                        + "WHERE session_id = CAST(? AS UUID) AND correlation_id = ?",
                Long.class, sessionId, run.getId().toString());
        if (maxCorrelated == null || maxCorrelated <= 0) {
            throw new CpApiException(HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                    "Anchor run has no correlated event cursor");
        }
        return maxCorrelated;
    }
    private String findRootBranchId(String sessionId) {
        List<String> ids = jdbcTemplate.query(
                "SELECT id FROM session_branches "
                        + "WHERE session_id = CAST(? AS UUID) AND parent_branch_id IS NULL",
                (rs, rowNum) -> rs.getString(1), sessionId);
        return ids.isEmpty() ? null : ids.get(0);
    }
    private static UUID parseUuid(String value, String code, String detail) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.NOT_FOUND, code, detail, e);
        }
    }
    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " is required");
        }
    }
    public record AnchorResolution(String branchId, String messageId, String runId, long cursor) {
    }
    public record BranchVisibility(String currentBranchId, Map<String, Long> ancestorCutoffs) {
        public boolean isVisible(String eventBranchId, long sequence) {
            if (eventBranchId == null || eventBranchId.isBlank()) {
                return true;
            }
            if (eventBranchId.equals(currentBranchId)) {
                return true;
            }
            Long cutoff = ancestorCutoffs.get(eventBranchId);
            return cutoff != null && sequence <= cutoff;
        }
    }
}
