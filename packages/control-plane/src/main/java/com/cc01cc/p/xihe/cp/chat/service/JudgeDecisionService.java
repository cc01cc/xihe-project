package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.chat.entity.JudgeDecision;
import com.cc01cc.p.xihe.cp.chat.repository.JudgeDecisionRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class JudgeDecisionService {
    private static final JsonNode NO_SPEAK = new ObjectMapper().createObjectNode().put("speak", false);
    static final String ERROR_VERDICT_EMPTY = "verdict_empty";
    static final String ERROR_VERDICT_NOT_JSON = "verdict_not_json";
    static final String ERROR_VERDICT_NOT_OBJECT = "verdict_not_object";
    static final String ERROR_VERDICT_MISSING_SPEAK = "verdict_missing_speak";
    static final String ERROR_VERDICT_SPEAK_NOT_BOOLEAN = "verdict_speak_not_boolean";
    private static final int DEDUPE_CAPACITY = 100_000;
    private final Set<String> judgedRounds = ConcurrentHashMap.newKeySet();
    private final JudgeModelClient judgeModelClient;
    private final JudgeDecisionRepository judgeDecisionRepository;
    private final ObjectMapper objectMapper;
    public JudgeDecisionService(JudgeModelClient judgeModelClient,
                                JudgeDecisionRepository judgeDecisionRepository,
                                ObjectMapper objectMapper) {
        this.judgeModelClient = judgeModelClient;
        this.judgeDecisionRepository = judgeDecisionRepository;
        this.objectMapper = objectMapper;
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public JudgeOutcome decide(JudgeInput input) {
        String dedupeKey = input.participantId() + ":" + input.wakeRoundId();
        if (!judgedRounds.add(dedupeKey)) {
            return audit(input, JudgeDecision.OUTCOME_THROTTLED,
                    "judge already invoked for this participant in wake round " + input.wakeRoundId(),
                    null, null, null, null);
        }
        if (judgedRounds.size() > DEDUPE_CAPACITY) {
            judgedRounds.clear();
        }
        try {
            JudgeModelClient.JudgeVerdict verdict = judgeModelClient.decide(
                    new JudgeModelClient.JudgeRequest(input.modelProvider(), input.modelName(),
                            input.prompt(), input.sessionId(), input.runId()));
            String invalidReason = invalidVerdictReason(verdict.verdictText());
            if (invalidReason != null) {
                return audit(input, JudgeDecision.OUTCOME_FAILED, invalidReason, null,
                        verdict.promptTokens(), verdict.completionTokens(), verdict.latencyMs());
            }
            return audit(input, JudgeDecision.OUTCOME_SUCCEEDED, null, parseVerdict(verdict.verdictText()),
                    verdict.promptTokens(), verdict.completionTokens(), verdict.latencyMs());
        } catch (JudgeModelClient.JudgeException e) {
            String outcome = e.kind() == JudgeModelClient.JudgeException.Kind.TIMEOUT
                    ? JudgeDecision.OUTCOME_TIMEOUT : JudgeDecision.OUTCOME_FAILED;
            return audit(input, outcome, e.getMessage(), null, null, null, null);
        }
    }
    private JudgeOutcome audit(JudgeInput input, String outcome, String error, JsonNode verdict,
                               Long promptTokens, Long completionTokens, Long latencyMs) {
        JudgeDecision row = new JudgeDecision(input.sessionId(), input.runId(), input.participantId(),
                input.triggerSource(), input.inputWindow(),
                verdict == null ? NO_SPEAK : verdict,
                input.modelProvider(), input.modelName(),
                latencyMs == null ? 0 : latencyMs.intValue(), promptTokens, completionTokens,
                outcome, error);
        judgeDecisionRepository.save(row);
        return new JudgeOutcome(outcome.equals(JudgeDecision.OUTCOME_SUCCEEDED),
                Optional.ofNullable(verdict).map(JsonNode::toString).orElse(null),
                outcome, error);
    }
    private String invalidVerdictReason(String verdictText) {
        if (verdictText == null || verdictText.isBlank()) {
            return ERROR_VERDICT_EMPTY;
        }
        JsonNode parsed;
        try {
            parsed = objectMapper.readTree(verdictText);
        } catch (Exception notJson) {
            return ERROR_VERDICT_NOT_JSON;
        }
        if (parsed == null || !parsed.isObject()) {
            return ERROR_VERDICT_NOT_OBJECT;
        }
        JsonNode speak = parsed.get("speak");
        if (speak == null) {
            return ERROR_VERDICT_MISSING_SPEAK;
        }
        if (!speak.isBoolean()) {
            return ERROR_VERDICT_SPEAK_NOT_BOOLEAN;
        }
        return null;
    }
    private JsonNode parseVerdict(String verdictText) {
        try {
            return objectMapper.readTree(verdictText);
        } catch (Exception notJson) {
            return objectMapper.getNodeFactory().textNode(verdictText);
        }
    }
    public record JudgeInput(UUID sessionId, UUID runId, UUID participantId, String wakeRoundId,
                             String triggerSource, String inputWindow, String dutyDescription,
                             String modelProvider, String modelName, String prompt) {}
    public record JudgeOutcome(boolean answered, String verdictJson, String outcome, String error) {}
}
