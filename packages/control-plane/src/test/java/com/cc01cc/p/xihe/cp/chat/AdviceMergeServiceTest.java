package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookInvocation;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Pure advisory merge: versioning, deny priority, idempotence and fail-closed ask. */
class AdviceMergeServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final UUID WORKSPACE_ID = UUID.randomUUID();
    private static final UUID PARTICIPANT_ID = UUID.randomUUID();

    private final AdviceMergeService service = new AdviceMergeService(MAPPER);
    private final ChatApproval approval = new ChatApproval(
            "22222222-2222-4222-8222-222222222222",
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
    void approveVerdictPatchesTheVersionedHooksSection() throws Exception {
        String merged = service.mergePolicySummary(
                "{\"actionClass\":\"write\",\"effect\":\"ask\"}",
                List.of(new AdviceMergeService.Advice("context-guard", HookVerdict.allow("safe path"))),
                Instant.parse("2026-12-01T00:00:00Z"));

        JsonNode root = MAPPER.readTree(merged);
        assertEquals(AdviceMergeService.HOOKS_SECTION_VERSION,
                root.path("hooks").path("version").asInt());
        assertEquals("context-guard", root.path("hooks").path("advisors").get(0).path("kind").asText());
        assertEquals("approve",
                root.path("hooks").path("advisors").get(0).path("verdict").asText());
        assertEquals("ask", root.path("effect").asText());
    }

    @Test
    void denyWinsAndRepeatedAllowDoesNotDuplicateTheEntry() throws Exception {
        String denied = service.mergePolicySummary(null,
                List.of(new AdviceMergeService.Advice("context-guard", HookVerdict.deny("touches prod"))),
                Instant.parse("2026-12-01T00:00:00Z"));
        String stillDenied = service.mergePolicySummary(denied,
                List.of(new AdviceMergeService.Advice("context-guard", HookVerdict.allow("changed my mind"))),
                Instant.parse("2026-12-01T00:00:01Z"));

        assertEquals(denied, stillDenied);
        JsonNode entries = MAPPER.readTree(stillDenied).path("hooks").path("advisors");
        assertEquals(1, entries.size());
        assertEquals("deny", entries.get(0).path("verdict").asText());
    }

    @Test
    void askAndFailureLeaveTheSummaryUntouched() throws Exception {
        String baseline = "{\"effect\":\"ask\"}";
        String merged = service.mergePolicySummary(baseline,
                List.of(new AdviceMergeService.Advice("context-guard", HookVerdict.ask("timeout"))),
                Instant.parse("2026-12-01T00:00:00Z"));

        assertEquals(baseline, merged);
        assertNull(MAPPER.readTree(baseline).get("hooks"));
    }

    @Test
    void subscribedAdvisorsAreEvaluatedThroughThePureSeam() {
        List<AdviceMergeService.Advice> result = service.advise(
                approval, PARTICIPANT_ID, WORKSPACE_ID,
                List.of(new FixedAdvisor("context-guard", HookVerdict.deny("unsafe")),
                        new FixedAdvisor("lint", HookVerdict.allow("fine"))));

        assertEquals("deny", result.get(0).verdict().decision());
        assertEquals("allow", result.get(1).verdict().decision());
    }
}
