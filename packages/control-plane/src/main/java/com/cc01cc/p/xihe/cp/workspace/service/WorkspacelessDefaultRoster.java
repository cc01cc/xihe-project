package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantDeliveryDefaults;
import com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipantCursor;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantCursorRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class WorkspacelessDefaultRoster {
    public static final String DOMAIN = "agent-config";
    public static final String KEY = "defaultParticipants";
    private static final int ORDER_STEP = 10;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger logger = LoggerFactory.getLogger(WorkspacelessDefaultRoster.class);
    private final ConfigService configService;
    private final SessionParticipantRepository participantRepository;
    private final SessionParticipantCursorRepository cursorRepository;
    private final UserRepository userRepository;
    private final AgentPrincipalRepository agentPrincipalRepository;
    public WorkspacelessDefaultRoster(ConfigService configService,
                                      SessionParticipantRepository participantRepository,
                                      SessionParticipantCursorRepository cursorRepository,
                                      UserRepository userRepository,
                                      AgentPrincipalRepository agentPrincipalRepository) {
        this.configService = configService;
        this.participantRepository = participantRepository;
        this.cursorRepository = cursorRepository;
        this.userRepository = userRepository;
        this.agentPrincipalRepository = agentPrincipalRepository;
    }
    @Transactional
    public List<UUID> seed(Session session, String ownerUserId) {
        List<UUID> created = new ArrayList<>();
        if (session == null || session.getId() == null || session.getWorkspaceId() != null) {
            return created;
        }
        String raw = configService.resolve(DOMAIN, KEY, parseOwner(ownerUserId), null);
        if (raw == null || raw.isBlank()) {
            return created;
        }
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(raw);
        } catch (JacksonException invalidJson) {
            logger.warn("[task-48] event=default_roster_skipped sessionId={} reason=invalid_json",
                    session.getId());
            return created;
        }
        if (!parsed.isArray()) {
            logger.warn("[task-48] event=default_roster_skipped sessionId={} reason=not_an_array",
                    session.getId());
            return created;
        }
        int orderIndex = participantRepository.maxOrderIndex(session.getId()) + ORDER_STEP;
        for (JsonNode entry : parsed) {
            try {
                SessionParticipant row = toRow(session.getId(), ownerUserId, entry, orderIndex);
                if (row == null) {
                    continue;
                }
                SessionParticipant saved = participantRepository.save(row);
                cursorRepository.save(new SessionParticipantCursor(saved.getId(), 0L));
                created.add(saved.getId());
                orderIndex += ORDER_STEP;
            } catch (IllegalArgumentException refused) {
                logger.warn("[task-48] event=default_participant_skipped sessionId={} principalId={} "
                                + "reason={} detail={}", session.getId(),
                        entry.path("principalId").asText(""), refused.getMessage(),
                        refused.getClass().getSimpleName());
            }
        }
        if (!created.isEmpty()) {
            logger.info("[task-48] event=default_roster_seeded sessionId={} rows={}",
                    session.getId(), created.size());
        }
        return created;
    }
    private SessionParticipant toRow(UUID sessionId, String ownerUserId, JsonNode entry,
                                     int orderIndex) {
        String kind = entry.path("principalKind").asText("");
        UUID principalId = parseUuid(entry.path("principalId").asText(""));
        if (!SessionParticipant.KIND_HUMAN.equals(kind) && !SessionParticipant.KIND_AGENT.equals(kind)) {
            throw new IllegalArgumentException("unknown principalKind: " + kind);
        }
        if (SessionParticipant.KIND_HUMAN.equals(kind)
                && ownerUserId != null && ownerUserId.equals(principalId.toString())) {
            throw new IllegalArgumentException("the Session owner is derived, not a HUMAN participant");
        }
        requirePrincipalUsable(kind, principalId);
        if (participantRepository.existsBySessionIdAndPrincipalKindAndPrincipalId(
                sessionId, kind, principalId)) {
            return null;
        }
        String role = entry.path("role").asText(SessionParticipant.ROLE_MEMBER);
        List<String> defaults = deliveryDefaults(entry);
        if (!SessionParticipant.ROLE_MEMBER.equals(role) && !SessionParticipant.ROLE_GUARD.equals(role)) {
            throw new IllegalArgumentException("unknown role: " + role);
        }
        String wake = entry.path("wakePolicy").asText(SessionParticipant.WAKE_MENTION);
        boolean deliveryTo = defaults != null && defaults.contains(SessionParticipant.DELIVERY_TO);
        String entryRespond = entry.path("respondPolicy").asText("");
        String respond = entryRespond.isBlank()
                ? SessionParticipant.defaultRespondPolicy(role, deliveryTo)
                : entryRespond;
        SessionParticipant row = new SessionParticipant(sessionId, kind, principalId, role, orderIndex,
                wake, respond);
        row.setDeliveryDefaults(SessionParticipantDeliveryDefaults.normalize(defaults));
        return row;
    }
    private void requirePrincipalUsable(String kind, UUID principalId) {
        if (SessionParticipant.KIND_HUMAN.equals(kind)) {
            if (!userRepository.existsById(principalId)) {
                throw new IllegalArgumentException("human principal does not exist");
            }
            return;
        }
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId).orElse(null);
        if (principal == null) {
            throw new IllegalArgumentException("agent principal does not exist");
        }
        if (!AgentAvailabilityGuard.isActivelyUsable(principal)) {
            throw new IllegalArgumentException("agent principal is disabled");
        }
    }
    private static List<String> deliveryDefaults(JsonNode entry) {
        JsonNode node = entry.path("deliveryDefaults");
        if (!node.isArray()) {
            return null;
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            values.add(item.asText());
        }
        return values;
    }
    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (RuntimeException malformed) {
            throw new IllegalArgumentException("principalId is not a UUID: " + raw);
        }
    }
    private static UUID parseOwner(String ownerUserId) {
        if (ownerUserId == null || ownerUserId.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(ownerUserId);
        } catch (RuntimeException malformed) {
            return null;
        }
    }
}
