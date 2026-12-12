package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public final class RunLeaseFixture {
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
    public static String issue(AgentRunTokenService tokens, ChatRun run) {
        if (run == null) {
            return null;
        }
        UUID workspaceId = run.getWorkspaceId() == null ? null : UUID.fromString(run.getWorkspaceId());
        return tokens.issue(run.getId(), UUID.fromString(run.getSessionId()), workspaceId,
                run.getAgentPrincipalId(), AgentRunTokenService.ISSUER_DISPATCH).token();
    }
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
