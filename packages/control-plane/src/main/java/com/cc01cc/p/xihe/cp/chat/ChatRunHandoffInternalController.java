package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/internal/v1/chat/runs/{runId}/to")
public class ChatRunHandoffInternalController {
    private final AgentHandoffService agentHandoffService;
    public ChatRunHandoffInternalController(AgentHandoffService agentHandoffService) {
        this.agentHandoffService = agentHandoffService;
    }
    public record HandoffRequest(String content, List<UUID> toParticipantIds,
                                 List<String> toDisplayNames, List<UUID> ccParticipantIds,
                                 List<String> ccDisplayNames) {
    }
    @PostMapping
    public ResponseEntity<?> handoff(@PathVariable String runId,
                                     @RequestHeader(value = "Idempotency-Key", required = false)
                                     String idempotencyKey,
                                     @RequestBody(required = false) HandoffRequest request) {
        try {
            String content = request == null ? null : request.content();
            List<UUID> toIds = request == null ? List.of() : request.toParticipantIds();
            List<UUID> ccIds = request == null ? List.of() : request.ccParticipantIds();
            List<String> toNames = request == null ? List.of() : request.toDisplayNames();
            List<String> ccNames = request == null ? List.of() : request.ccDisplayNames();
            AgentHandoffService.HandoffOutcome outcome = agentHandoffService.handoff(runId, content,
                    toIds, toNames, ccIds, ccNames, idempotencyKey);
            WakeFanOutService.TargetedWake to = outcome.to();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("runId", outcome.runId());
            body.put("roundId", outcome.roundId());
            body.put("messageId", outcome.messageId());
            if (!outcome.unresolvedNames().isEmpty()) {
                body.put("unresolvedNames", outcome.unresolvedNames());
            }
            body.put("to", Map.of(
                    "requested", to.targets(),
                    "runIds", to.runIds(),
                    "failedTargets", to.failedTargets(),
                    "deferredTargets", to.deferredTargets(),
                    "notifiedTargets", to.notifiedTargets(),
                    "suppressedTargets", to.suppressedTargets(),
                    "alreadyTargeted", to.alreadyTargeted()));
            body.put("cc", Map.of("notified", outcome.ccNotified(), "ignored", outcome.ccIgnored()));
            return ResponseEntity.ok(body);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }
}
