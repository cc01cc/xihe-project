package com.cc01cc.p.xihe.cp.policy;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillReadResourceWiringTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final GrantIntersectionEvaluator evaluator = new GrantIntersectionEvaluator();
    @Test
    void defaultSeedReadWildcardStillAllowsTheSkillResource() throws Exception {
        UUID skillId = UUID.randomUUID();
        assertTrue(evaluator.allows(requestFor(skillId),
                        List.of(parse("[{\"actionClass\":\"read\",\"resource\":\"*\"}]"))),
                "the default `read + *` grant must still authorize skill_read");
    }
    @Test
    void aGrantScopedToAnotherSkillDoesNotCoverThisSkill() throws Exception {
        UUID target = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        assertFalse(evaluator.allows(requestFor(target), List.of(grantFor(other))),
                "a grant for another skill must not authorize the target skill");
        assertTrue(evaluator.allows(requestFor(target), List.of(grantFor(target))),
                "the exact skill:<uuid> grant must cover its own skill");
    }
    private static PolicyRequest requestFor(UUID skillId) throws Exception {
        String body = "{\"params\":{\"name\":\"skill_read\",\"arguments\":{\"skill\":\""
                + skillId + "\"}}}";
        return new PolicyRequest("skill_read", List.of(ToolFaceRegistry.ACTION_READ),
                PolicyResourceExtractor.extract(body), ToolShape.STRUCTURED,
                "user-1", "workspace-1", "session-1", null, null);
    }
    private Set<GrantIntersectionEvaluator.PermissionAtom> grantFor(UUID skillId) throws Exception {
        return parse("[{\"actionClass\":\"read\",\"resource\":\""
                + ToolFaceRegistry.SKILL_RESOURCE_PREFIX + skillId + "\"}]");
    }
    private Set<GrantIntersectionEvaluator.PermissionAtom> parse(String json) throws Exception {
        return evaluator.parse(MAPPER.readTree(json));
    }
}
