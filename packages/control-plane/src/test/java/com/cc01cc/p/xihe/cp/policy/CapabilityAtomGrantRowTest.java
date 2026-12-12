package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CapabilityAtomGrantRowTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final GrantIntersectionEvaluator evaluator = new GrantIntersectionEvaluator();
    @Test
    void storedCapabilityAtomIsSkippedInsteadOfFailingTheWholeRead() throws Exception {
        AuthorizationGrant capOnly = grant("[{\"actionClass\":\"cap:workspace:admin\"}]");
        AuthorizationGrant unregisteredCap = grant("[{\"actionClass\":\"cap:not:registered\"}]");
        assertEquals(Set.of(), evaluator.union(List.of(capOnly)));
        assertEquals(List.of(), evaluator.unionAttributed(List.of(capOnly)));
        assertEquals(Set.of(), evaluator.union(List.of(unregisteredCap)),
                "an unregistered cap:* value is inert too -- it must never be read as an action class");
    }
    @Test
    void capabilityRowNeitherGrantsNorWidensAnAction() throws Exception {
        AuthorizationGrant readRow = grant("[{\"actionClass\":\"action:read\"}]");
        AuthorizationGrant capRow = grant("[{\"actionClass\":\"cap:workspace:admin\"}]");
        Set<GrantIntersectionEvaluator.PermissionAtom> withoutCap =
                evaluator.union(List.of(readRow));
        Set<GrantIntersectionEvaluator.PermissionAtom> withCap =
                evaluator.union(List.of(readRow, capRow));
        assertEquals(withoutCap, withCap,
                "the cap row must not change the effective atom set");
        PolicyRequest read = request("read");
        PolicyRequest write = request("write");
        assertTrue(evaluator.allows(read, List.of(withoutCap)));
        assertTrue(evaluator.allows(read, List.of(withCap)),
                "ALLOW is unchanged (the read action was and stays held)");
        assertFalse(evaluator.allows(write, List.of(withoutCap)));
        assertFalse(evaluator.allows(write, List.of(withCap)),
                "DENY is unchanged -- a cap row must never widen the action judgement");
    }
    @Test
    void callerSuppliedAtomArraysStayStrict() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> evaluator.parse(
                        mapper.readTree("[{\"actionClass\":\"cap:workspace:admin\"}]")),
                "the skip is a stored-row rule; a request that sends a capability atom still fails closed");
    }
    private AuthorizationGrant grant(String permissionsJson) throws Exception {
        AuthorizationGrant grant = new AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSource(GrantSources.ASSIGNED);
        grant.setPermissions(mapper.readTree(permissionsJson));
        return grant;
    }
    private static PolicyRequest request(String actionClass) {
        return new PolicyRequest("task-895", List.of(actionClass), List.of("*"), ToolShape.OPAQUE,
                null, null, null, null, null);
    }
}
