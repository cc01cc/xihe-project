package com.cc01cc.p.xihe.cp.service.principal;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.service.SessionParticipantService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * task-1365（用户裁定 2026-11-27）：**默认 TO 可以多选，不存在「主智能体」**。
 *
 * <p>{@code SessionParticipantService.responderFor} 取 default TO 集合里的第一个 enabled AGENT，那是
 * 「单个回答者」时代的模型。本类按每个成员自己的 {@code respond_policy} 求值，返回**多个**
 * responder：</p>
 *
 * <ul>
 *   <li>{@code ALWAYS} — 每条消息都响应；</li>
 *   <li>{@code WHEN_MENTIONED} — 仅当本消息 @ 到该主体；</li>
 *   <li>{@code JUDGE} — 交给判定方，被 @ 时纳入候选；</li>
 *   <li>{@code MUTED} — 永不响应。</li>
 * </ul>
 *
 * <p>空列表 = 这条消息没有 TO ⇒ 调用方**只落消息、不派发 run**（{@code chat_runs} 0 行）。
 * 显式 {@code asParticipantId}（UI 里点了「对谁说」）胜过一切策略。</p>
 *
 * <p>为什么单独成类而不是加进 {@code SessionParticipantService}：该文件是长度门的
 * shrink-carrier（基线 1088 行），任何增长都会被 {@code check-length-gates} 判 FAIL。</p>
 */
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
