package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.policy.ContextPolicyValidator;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class AgentMemoryPassiveWriter {
    private static final Logger logger = LoggerFactory.getLogger(AgentMemoryPassiveWriter.class);
    public static final String EVENT = "agent_memory_passive_write";
    public static final String OUTCOME_OK = "ok";
    public static final String OUTCOME_SKIPPED = "skipped";
    public static final String OUTCOME_FAILED = "failed";
    public static final String REASON_PASSIVE_OFF = "passive_off";
    public static final String REASON_MEMORY_DISABLED = "memory_disabled";
    public static final String REASON_TYPE_NOT_ALLOWED = "type_not_allowed";
    public static final String REASON_EMPTY_SUMMARY = "empty_summary";
    public static final String REASON_ALREADY_WRITTEN = "already_written";
    public static final String REASON_ALREADY_ACTIVE = "already_active";
    public static final String REASON_NO_PRINCIPAL = "no_agent_principal";
    public static final String REASON_NO_SESSION_OWNER = "no_session_owner";
    public static final String REASON_INVALID_SCOPE = "invalid_scope";
    public static final String REASON_JUDGE_DECLINED = "judge_declined";
    public static final String REASON_JUDGE_UNAVAILABLE = "judge_unavailable";
    public static final String REASON_UNEXPECTED = "unexpected_failure";
    public static final String REASON_WRITTEN = "candidate_written";
    public static final String LEGACY_POLICY_TYPE = "fact";
    static final String TRUNCATION_MARKER = " …[truncated]";
    private final SessionRepository sessions;
    private final AgentPrincipalRepository principals;
    private final AgentMemoryService memoryService;
    private final PassiveMemoryJudge judge;
    private final SessionParticipantService sessionParticipantService;
    public AgentMemoryPassiveWriter(SessionRepository sessions, AgentPrincipalRepository principals,
                                    AgentMemoryService memoryService, PassiveMemoryJudge judge,
                                    SessionParticipantService sessionParticipantService) {
        this.sessions = sessions;
        this.principals = principals;
        this.memoryService = memoryService;
        this.judge = judge;
        this.sessionParticipantService = sessionParticipantService;
    }
    public record CompactionEnd(String sessionId, String workspaceId, String trigger, long cursor,
                                String summary) {}
    public void onCompaction(CompactionEnd end) {
        if (end == null) {
            return;
        }
        String origin = null;
        UUID principalId = null;
        try {
            UUID workspaceId = uuidOrNull(end.workspaceId());
            UUID sessionUuid = uuidOrNull(end.sessionId());
            if (workspaceId == null || sessionUuid == null) {
                skip(end, null, null, REASON_INVALID_SCOPE);
                return;
            }
            Session session = sessions.findById(sessionUuid).orElse(null);
            principalId = session == null ? null
                    : sessionParticipantService.responderPrincipalIdFor(sessionUuid, null);
            if (principalId == null) {
                skip(end, null, null, REASON_NO_PRINCIPAL);
                return;
            }
            String auditActor = session.getUserId();
            if (auditActor == null || auditActor.isBlank()) {
                skip(end, principalId, null, REASON_NO_SESSION_OWNER);
                return;
            }
            AgentPrincipal principal = principals.findById(principalId).orElse(null);
            MemoryPolicy policy = MemoryPolicy.of(principal == null ? null : principal.getContextPolicy());
            if (ContextPolicyValidator.PASSIVE_OFF.equals(policy.passive())) {
                skip(end, principalId, null, REASON_PASSIVE_OFF);
                return;
            }
            if (!policy.enabled()) {
                skip(end, principalId, null, REASON_MEMORY_DISABLED);
                return;
            }
            if (!policy.types().contains(LEGACY_POLICY_TYPE)) {
                skip(end, principalId, null, REASON_TYPE_NOT_ALLOWED);
                return;
            }
            String content = passiveContent(end.summary());
            if (content.isEmpty()) {
                skip(end, principalId, null, REASON_EMPTY_SUMMARY);
                return;
            }
            origin = ContextPolicyValidator.PASSIVE_SUMMARY.equals(policy.passive())
                    ? AgentMemory.ORIGIN_PASSIVE_SUMMARY
                    : AgentMemory.ORIGIN_PASSIVE_JUDGE;
            String sourceRef = origin + ":" + end.sessionId() + ":" + end.cursor();
            if (memoryService.passiveAlreadyWritten(principalId, sourceRef)) {
                skip(end, principalId, origin, REASON_ALREADY_WRITTEN);
                return;
            }
            if (AgentMemory.ORIGIN_PASSIVE_JUDGE.equals(origin)) {
                PassiveMemoryJudge.Verdict verdict = judge.judge(principalId, end.sessionId(), content);
                if (!verdict.available()) {
                    skip(end, principalId, origin, REASON_JUDGE_UNAVAILABLE + ":" + verdict.reason());
                    return;
                }
                if (!verdict.worthRemembering()) {
                    skip(end, principalId, origin, REASON_JUDGE_DECLINED);
                    return;
                }
            }
            Optional<AgentMemory> written = memoryService.rememberPassive(
                    new AgentMemoryService.PassiveWrite(principalId, workspaceId, content,
                            origin, sourceRef, auditActor));
            if (written.isEmpty()) {
                skip(end, principalId, origin, REASON_ALREADY_ACTIVE);
                return;
            }
            log(OUTCOME_OK, REASON_WRITTEN, end, principalId, origin,
                    written.get().getId() == null ? null : written.get().getId().toString(),
                    content.length());
        } catch (Exception failure) {
            logger.warn("[LIFECYCLE] service=cp event={} outcome={} reason={} sessionId={} principalId={} "
                            + "origin={} trigger={} cursor={} error={}", EVENT, OUTCOME_FAILED,
                    REASON_UNEXPECTED, end.sessionId(), principalId, origin, end.trigger(), end.cursor(),
                    failure.getClass().getSimpleName());
        }
    }
    static String passiveContent(String summary) {
        String normalized = AgentMemoryNormalizer.normalize(summary == null ? "" : summary);
        if (normalized.isEmpty()) {
            return "";
        }
        if (normalized.length() <= AgentMemory.MAX_CONTENT_LENGTH) {
            return normalized;
        }
        int keep = AgentMemory.MAX_CONTENT_LENGTH - TRUNCATION_MARKER.length();
        return normalized.substring(0, keep) + TRUNCATION_MARKER;
    }
    private void skip(CompactionEnd end, UUID principalId, String origin, String reason) {
        if (REASON_PASSIVE_OFF.equals(reason)) {
            if (logger.isDebugEnabled()) {
                logDebug(OUTCOME_SKIPPED, reason, end, principalId, origin, null, 0);
            }
            return;
        }
        log(OUTCOME_SKIPPED, reason, end, principalId, origin, null, 0);
    }
    private void log(String outcome, String reason, CompactionEnd end, UUID principalId, String origin,
                     String memoryId, int contentChars) {
        logger.info("[LIFECYCLE] service=cp event={} outcome={} reason={} sessionId={} principalId={} "
                        + "origin={} memoryId={} trigger={} cursor={} contentChars={}", EVENT, outcome, reason,
                end.sessionId(), principalId, origin, memoryId, end.trigger(), end.cursor(), contentChars);
    }
    private void logDebug(String outcome, String reason, CompactionEnd end, UUID principalId, String origin,
                          String memoryId, int contentChars) {
        logger.debug("[LIFECYCLE] service=cp event={} outcome={} reason={} sessionId={} principalId={} "
                        + "origin={} memoryId={} trigger={} cursor={} contentChars={}", EVENT, outcome, reason,
                end.sessionId(), principalId, origin, memoryId, end.trigger(), end.cursor(), contentChars);
    }
    private static UUID uuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
    record MemoryPolicy(boolean enabled, String passive, Set<String> types) {
        static MemoryPolicy of(JsonNode contextPolicy) {
            JsonNode memory = contextPolicy != null && contextPolicy.isObject()
                    ? contextPolicy.get("memory") : null;
            if (memory == null || !memory.isObject()) {
                return new MemoryPolicy(false, ContextPolicyValidator.PASSIVE_OFF, Set.of());
            }
            Set<String> types = new LinkedHashSet<>();
            JsonNode declared = memory.get("types");
            if (declared != null && declared.isArray()) {
                for (JsonNode type : declared) {
                    if (type.isTextual()) {
                        types.add(type.asText());
                    }
                }
            }
            return new MemoryPolicy(memory.path("enabled").asBoolean(false),
                    memory.path("passive").asText(ContextPolicyValidator.PASSIVE_OFF), types);
        }
    }
}
