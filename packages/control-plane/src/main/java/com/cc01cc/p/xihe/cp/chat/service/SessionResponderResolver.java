package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class SessionResponderResolver {
    private final SessionParticipantRepository participantRepository;
    public SessionResponderResolver(SessionParticipantRepository participantRepository) {
        this.participantRepository = participantRepository;
    }
    @Transactional(readOnly = true)
    public List<SessionParticipantService.Responder> respondersFor(UUID sessionId, String asParticipantId,
                                                                   Collection<UUID> mentionedPrincipalIds) {
        if (sessionId == null) {
            return List.of();
        }
        if (asParticipantId != null && !asParticipantId.isBlank()) {
            UUID participantId;
            try {
                participantId = UUID.fromString(asParticipantId.trim());
            } catch (IllegalArgumentException invalid) {
                throw new CpApiException(HttpStatus.NOT_FOUND, "PARTICIPANT_NOT_FOUND",
                        "Participant not found in this session");
            }
            return participantRepository.findByIdAndSessionId(participantId, sessionId)
                    .map(row -> List.of(toResponder(row)))
                    .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "PARTICIPANT_NOT_FOUND",
                            "Participant not found in this session"));
        }
        Set<UUID> mentioned = mentionedPrincipalIds == null ? Set.of() : new HashSet<>(mentionedPrincipalIds);
        List<SessionParticipantService.Responder> responders = new ArrayList<>();
        for (SessionParticipant row : participantRepository.findBySessionIdOrderByOrderIndexAsc(sessionId)) {
            if (!SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind())) {
                continue;
            }
            String policy = row.getRespondPolicy();
            if (SessionParticipant.RESPOND_MUTED.equals(policy)) {
                continue;
            }
            boolean mentionedHere = row.getPrincipalId() != null && mentioned.contains(row.getPrincipalId());
            boolean responds = SessionParticipant.RESPOND_ALWAYS.equals(policy)
                    || ((SessionParticipant.RESPOND_WHEN_MENTIONED.equals(policy)
                            || SessionParticipant.RESPOND_JUDGE.equals(policy)) && mentionedHere);
            if (responds) {
                responders.add(toResponder(row));
            }
        }
        return List.copyOf(responders);
    }
    private static SessionParticipantService.Responder toResponder(SessionParticipant row) {
        return new SessionParticipantService.Responder(row.getId(), row.getPrincipalKind(), row.getPrincipalId());
    }
}
