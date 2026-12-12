package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.principal.service.PassiveMemoryJudge;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class JudgeSeamPassiveMemoryJudge implements PassiveMemoryJudge {
    private static final Logger logger = LoggerFactory.getLogger(JudgeSeamPassiveMemoryJudge.class);
    static final String MODEL_PROVIDER = "bailian";
    static final String MODEL_NAME = "decision-model-preview";
    static final int MAX_JUDGED_CHARS = 4_000;
    private static final String PROMPT_HEADER =
            "You are deciding whether a compacted conversation summary is worth keeping as durable"
                    + " memory for an agent. Answer with ONLY a short JSON object:"
                    + " {\"remember\": true|false, \"reason\": \"...\"}."
                    + " Say true only for stable, reusable facts; say false for small talk, one-off"
                    + " task state, or anything that will not help a future session.\n\nSummary:\n";
    private final JudgeModelClient judgeModelClient;
    private final ObjectMapper objectMapper;
    public JudgeSeamPassiveMemoryJudge(JudgeModelClient judgeModelClient, ObjectMapper objectMapper) {
        this.judgeModelClient = judgeModelClient;
        this.objectMapper = objectMapper;
    }
    @Override
    public Verdict judge(UUID principalId, String sessionId, String content) {
        try {
            JudgeModelClient.JudgeVerdict verdict = judgeModelClient.decide(
                    new JudgeModelClient.JudgeRequest(MODEL_PROVIDER, MODEL_NAME, prompt(content)));
            JsonNode parsed = objectMapper.readTree(verdict.verdictText());
            boolean remember = parsed.path("remember").asBoolean(false);
            return Verdict.answer(remember, parsed.path("reason").asText(""),
                    verdict.promptTokens(), verdict.completionTokens());
        } catch (JudgeModelClient.JudgeException notAnswered) {
            String reason = notAnswered.kind() == JudgeModelClient.JudgeException.Kind.TIMEOUT
                    ? "judge_timeout" : "judge_unavailable";
            logger.warn("[LIFECYCLE] service=cp event=agent_memory_passive_judge_unavailable "
                    + "reason={} sessionId={} principalId={}", reason, sessionId, principalId);
            return Verdict.unavailable(reason);
        } catch (Exception unparseable) {
            logger.warn("[LIFECYCLE] service=cp event=agent_memory_passive_judge_unparseable "
                    + "sessionId={} principalId={} error={}", sessionId, principalId,
                    unparseable.getClass().getSimpleName());
            return Verdict.unavailable("judge_verdict_unparseable");
        }
    }
    private static String prompt(String content) {
        String bounded = content == null ? "" : content;
        if (bounded.length() > MAX_JUDGED_CHARS) {
            bounded = bounded.substring(0, MAX_JUDGED_CHARS);
        }
        return PROMPT_HEADER + bounded;
    }
}
