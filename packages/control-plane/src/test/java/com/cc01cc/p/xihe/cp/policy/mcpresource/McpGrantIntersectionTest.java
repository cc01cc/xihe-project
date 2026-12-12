package com.cc01cc.p.xihe.cp.policy.mcpresource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ResourceIdentity;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class McpGrantIntersectionTest {
    private static final String WS = "11111111-1111-4111-8111-111111111111";
    private static final String OBJECT = "fs:" + WS + "/src/a.txt";
    private static final String SERVER = "mcp:github";
    private final GrantIntersectionEvaluator evaluator = new GrantIntersectionEvaluator();
    {
        evaluator.useScopeResolver(id -> new ResourceIdentity.RootScope(
                ResourceIdentity.ScopeKind.WORKSPACE, "/ws"));
    }
    @Test
    void holdsBothObjectAndServerPairIsAllowed() {
        assertTrue(allows(false, write(OBJECT), write(SERVER)));
    }
    @Test
    void onlyTheServerPairIsRefused() {
        assertFalse(allows(false, write(SERVER), write("mcp:*")));
    }
    @Test
    void onlyTheObjectPairIsRefusedWhenTheServerPairIsRequired() {
        assertFalse(allows(false, write(OBJECT)));
    }
    @Test
    void controlWithoutTheServerResourceIsAllowed() {
        assertTrue(allows(true, write(OBJECT)));
    }
    @Test
    void aBareWildcardDoesNotCoverTheServerPair() {
        assertFalse(allows(false, write(OBJECT), wildcardWrite()));
    }
    private boolean allows(boolean withServer, GrantIntersectionEvaluator.PermissionAtom... atoms) {
        List<String> resources = withServer ? List.of(OBJECT) : List.of(OBJECT, SERVER);
        PolicyRequest request = new PolicyRequest("write_file", List.of("write"), resources,
                ToolShape.STRUCTURED, "user", WS, "session", null, null);
        return evaluator.allows(request, List.of(Set.of(atoms)));
    }
    private static GrantIntersectionEvaluator.PermissionAtom write(String resource) {
        return new GrantIntersectionEvaluator.PermissionAtom("write", resource);
    }
    private static GrantIntersectionEvaluator.PermissionAtom wildcardWrite() {
        return write("*");
    }
}
