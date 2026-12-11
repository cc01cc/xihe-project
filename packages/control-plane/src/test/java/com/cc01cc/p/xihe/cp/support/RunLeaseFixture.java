package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Test-side factory for the run-bound Lease required by every business
 * {@code /internal/v1/...} surface (spawn, context, MCP, queries).
 *
 * <p>The Lease must mirror {@code chat_runs} exactly (the database trigger
 * rejects a divergent session/workspace/principal), so this fixture reads the
 * durable run instead of trusting caller input.</p>
 */
public final class RunLeaseFixture {

    /** The first run of a session, creating one if the fixture has none yet. */
    public static ChatRun ensureRun(ChatRunRepository runs, SessionRepository sessions,
                                    SessionParticipantService participants, String sessionId,
                                    String userId, String workspaceId) {
        return ensureRun(runs, sessions, participants, sessionId, userId, workspaceId, null);
    }

    public static ChatRun ensureRun(ChatRunRepository runs, SessionRepository sessions,
                                    SessionParticipantService participants, String sessionId,
                                    String userId, String workspaceId, String principalId) {
        var existing = runs.findBySessionIdOrderByCreatedAtDescIdDesc(sessionId,
                org.springframework.data.domain.Pageable.ofSize(20));
        for (ChatRun run : existing) {
            if (run.getAgentPrincipalId() != null) {
                return run;
            }
        }
        // A context route only needs a liveness row; a run without a principal is legal.
        UUID localPrincipal = principalId == null ? null : UUID.fromString(principalId);
        String runId = UUID.randomUUID().toString();
        ChatRun run = new ChatRun(runId, sessionId, userId, workspaceId,
                "lease-" + runId, "lease-hash", "provider", "model", "workspace", "running");
        run.setAgentPrincipalId(localPrincipal);
        runs.saveAndFlush(run);
        if (localPrincipal != null) {
            participants.ensureDefaultToParticipant(UUID.fromString(sessionId), localPrincipal.toString());
        }
        return run;
    }

    /** Mint a Lease for the run as it actually exists in the database. */
    public static String issue(AgentRunTokenService tokens, ChatRun run) {
        if (run == null) {
            return null;
        }
        UUID workspaceId = run.getWorkspaceId() == null ? null : UUID.fromString(run.getWorkspaceId());
        return tokens.issue(run.getId(), UUID.fromString(run.getSessionId()), workspaceId,
                run.getAgentPrincipalId(), AgentRunTokenService.ISSUER_DISPATCH).token();
    }

    /** Headers that present a Lease on the business internal surface. */
    public static Map<String, String> headers(String lease) {
        Map<String, String> headers = new HashMap<>();
        if (lease != null) {
            headers.put("x-xh-run-lease", lease);
        }
        return headers;
    }

    private RunLeaseFixture() {
    }
}
