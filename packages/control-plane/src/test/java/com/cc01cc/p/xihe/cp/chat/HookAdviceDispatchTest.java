package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookInvocation;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import com.cc01cc.p.xihe.cp.policy.HookVerdictCache;
import com.cc01cc.p.xihe.cp.service.GuardHookAdvisor;
import com.cc01cc.p.xihe.cp.service.JudgeDecisionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The pure multi-advisor seam used by the durable approval advice channel. */
class HookAdviceDispatchTest {

    private static final UUID WORKSPACE_ID = UUID.randomUUID();
    private static final UUID PARTICIPANT_ID = UUID.randomUUID();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant AT = Instant.parse("2026-12-01T00:00:00Z");

    private final GuardAdviceService service = new GuardAdviceService(MAPPER);
    private final ChatApproval approval = new ChatApproval(
            "33333333-3333-4333-8333-333333333333",
            UUID.randomUUID().toString(),
            UUID.randomUUID().toString(),
            UUID.randomUUID().toString(),
            WORKSPACE_ID.toString(),
            "write_file",
            "write",
            "{}",
            "pending",
            Instant.now().plusSeconds(300));

    private record FixedAdvisor(String kind, HookVerdict verdict) implements HookAdvisor {
        @Override
        public HookVerdict advise(HookInvocation invocation) {
            return verdict;
        }
    }

    @Test
    void twoAdvisorsBothLandInTheVersionedSection() throws Exception {
        List<GuardAdviceService.Advice> verdicts = service.advise(
                approval, PARTICIPANT_ID, WORKSPACE_ID,
                List.of(new FixedAdvisor("guard", HookVerdict.deny("unsafe")),
                        new FixedAdvisor("lint", HookVerdict.allow("fine"))));

        JsonNode advisors = MAPPER.readTree(service.mergePolicySummary(null, verdicts, AT))
                .path("hooks").path("advisors");
        assertEquals(2, advisors.size());
        assertEquals("deny", advisors.get(0).path("verdict").asText());
        assertEquals("approve", advisors.get(1).path("verdict").asText());
    }

    @Test
    void verdictCachePreventsASecondModelCallForTheSameFingerprint() {
        JudgeDecisionService judge = mock(JudgeDecisionService.class);
        when(judge.decide(any())).thenReturn(new JudgeDecisionService.JudgeOutcome(true,
                "{\"approve\":true,\"reason\":\"safe\"}", "succeeded", null));
        GuardAdviceService advisory = new GuardAdviceService(MAPPER);
        GuardHookAdvisor guard = new GuardHookAdvisor(judge, new HookVerdictCache(), MAPPER);

        List<GuardAdviceService.Advice> first = advisory.advise(
                approval, PARTICIPANT_ID, WORKSPACE_ID, List.of(guard));
        List<GuardAdviceService.Advice> second = advisory.advise(
                approval, PARTICIPANT_ID, WORKSPACE_ID, List.of(guard));

        verify(judge, times(1)).decide(any());
        assertEquals("allow", first.getFirst().verdict().decision());
        assertEquals("allow", second.getFirst().verdict().decision());
    }

    @Test
    void unansweredJudgeDowngradesToAskAndLeavesTheSummaryUntouched() throws Exception {
        JudgeDecisionService judge = mock(JudgeDecisionService.class);
        when(judge.decide(any())).thenReturn(new JudgeDecisionService.JudgeOutcome(false,
                null, "timeout", "judge did not answer within 8s"));
        GuardHookAdvisor guard = new GuardHookAdvisor(judge, new HookVerdictCache(), MAPPER);

        List<GuardAdviceService.Advice> verdicts = service.advise(
                approval, PARTICIPANT_ID, WORKSPACE_ID, List.of(guard));
        String merged = service.mergePolicySummary(
                "{\"effect\":\"ask\"}", verdicts, AT);

        assertEquals("ask", verdicts.getFirst().verdict().decision());
        assertEquals("{\"effect\":\"ask\"}", merged);
        assertEquals("pending", approval.getState());
        assertTrue(MAPPER.readTree(merged).path("hooks").isMissingNode());
    }

    @Test
    void denyIsPresentedAndNeverAutoRejects() throws Exception {
        List<GuardAdviceService.Advice> verdicts = service.advise(
                approval, PARTICIPANT_ID, WORKSPACE_ID,
                List.of(new FixedAdvisor("guard", HookVerdict.deny("touches prod"))));
        String merged = service.mergePolicySummary("{\"effect\":\"ask\"}", verdicts, AT);

        assertEquals("pending", approval.getState());
        JsonNode advisors = MAPPER.readTree(merged).path("hooks").path("advisors");
        assertEquals("deny", advisors.get(0).path("verdict").asText());
    }
}
