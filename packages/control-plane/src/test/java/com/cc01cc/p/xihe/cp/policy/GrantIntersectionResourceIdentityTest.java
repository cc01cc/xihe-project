package com.cc01cc.p.xihe.cp.policy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GrantIntersectionResourceIdentityTest {
    private static GrantIntersectionEvaluator withScopes(Map<String, ResourceIdentity.RootScope> scopes) {
        GrantIntersectionEvaluator evaluator = new GrantIntersectionEvaluator();
        Function<String, ResourceIdentity.RootScope> resolver = scopes::get;
        evaluator.useScopeResolver(resolver);
        return evaluator;
    }
    @Test
    void instanceGrantAndWorkspaceRootAreOneDirectory() {
        GrantIntersectionEvaluator evaluator = withScopes(Map.of(
                "inst-1", new ResourceIdentity.RootScope(ResourceIdentity.ScopeKind.INSTANCE, "D:/"),
                "ws-1", new ResourceIdentity.RootScope(ResourceIdentity.ScopeKind.WORKSPACE, "d:/ws/")));
        assertTrue(evaluator.matchesResource("fs:inst-1/D:/ws", "fs:ws-1", ToolShape.STRUCTURED),
                "实例级 D:/ws 与工作区根 d:/ws/ 必须相交（phys 相等）");
    }
    @Test
    void instanceAndWorkspaceSpellingsOfOneDirectoryIntersect() {
        GrantIntersectionEvaluator evaluator = withScopes(Map.of(
                "inst-2", new ResourceIdentity.RootScope(ResourceIdentity.ScopeKind.INSTANCE, "H:/"),
                "ws-2", new ResourceIdentity.RootScope(ResourceIdentity.ScopeKind.WORKSPACE, "H:/ws")));
        assertTrue(evaluator.matchesResource("fs:ws-2/a", "fs:inst-2/H:/ws/a", ToolShape.STRUCTURED),
                "同一物理目录的两种声明写法必须判同一");
    }
    @Test
    void differentDirectoriesDoNotIntersect() {
        GrantIntersectionEvaluator evaluator = withScopes(Map.of(
                "inst-2", new ResourceIdentity.RootScope(ResourceIdentity.ScopeKind.INSTANCE, "H:/"),
                "ws-2", new ResourceIdentity.RootScope(ResourceIdentity.ScopeKind.WORKSPACE, "H:/ws")));
        assertFalse(evaluator.matchesResource("fs:ws-2/a", "fs:inst-2/H:/other", ToolShape.STRUCTURED),
                "不同物理目录不得相交");
    }
    @Test
    void declarationKeysAreDeliberatelyUnnormalized() {
        assertNotEquals("fs:ws-2/a", "fs:inst-2/H:/ws/a");
        assertNotEquals("fs:inst-1/D:/ws", "fs:ws-1");
    }
    @Test
    void parseRejectsDotSegmentsUncExtendedPrefixBackslashAndGlob() {
        assertNull(ResourceIdentity.parseDeclaration(null));
        assertNull(ResourceIdentity.parseDeclaration("credential:abc"));
        assertNull(ResourceIdentity.parseDeclaration("fs:/a"));
        assertNull(ResourceIdentity.parseDeclaration("fs:ws-1/./a"));
        assertNull(ResourceIdentity.parseDeclaration("fs:ws-1/../etc"));
        assertNull(ResourceIdentity.parseDeclaration("fs:ws-1////etc"));
        assertNull(ResourceIdentity.parseDeclaration("fs:ws-1/a\\b"));
        assertNull(ResourceIdentity.parseDeclaration("fs:ws-1/*"));
        assertNull(ResourceIdentity.parseDeclaration("fs:ws-1/**"));
    }
    @Test
    void scopeKindsEnforceTheDriveSegmentRuleAndShareOnePhysicalKey() {
        ResourceIdentity.RootScope workspace =
                new ResourceIdentity.RootScope(ResourceIdentity.ScopeKind.WORKSPACE, "H:/ws");
        ResourceIdentity.RootScope instance =
                new ResourceIdentity.RootScope(ResourceIdentity.ScopeKind.INSTANCE, "H:/");
        assertNull(ResourceIdentity.physicalKeyOf(
                ResourceIdentity.parseDeclaration("fs:ws-1/D:/x"), workspace), "工作区级 rel 不得带盘符段");
        assertNull(ResourceIdentity.physicalKeyOf(
                ResourceIdentity.parseDeclaration("fs:inst-1/a"), instance), "实例级 rel 必带盘符段");
        assertEquals("phys:h:/ws/a", ResourceIdentity.physicalKeyOf(
                ResourceIdentity.parseDeclaration("fs:ws-1/a"), workspace));
        assertEquals("phys:h:/ws/a", ResourceIdentity.physicalKeyOf(
                ResourceIdentity.parseDeclaration("fs:inst-1/H:/ws/a"), instance));
    }
    @Test
    void trailingSlashAndRootItselfCollapseToOnePhysicalKey() {
        ResourceIdentity.RootScope root =
                new ResourceIdentity.RootScope(ResourceIdentity.ScopeKind.WORKSPACE, "D:/ws/");
        assertEquals("phys:d:/ws", ResourceIdentity.physicalKeyOf(
                ResourceIdentity.parseDeclaration("fs:ws-1"), root));
        assertEquals("phys:d:/ws/a", ResourceIdentity.physicalKeyOf(
                ResourceIdentity.parseDeclaration("fs:ws-1/a/"), root), "尾斜杠折叠后仍是 a，不是根");
    }
    @Test
    void oneFsKeyMatchesUnderEveryHostRoot() {
        for (String root : List.of("H:/ws", "D:/data/workspace", "C:/Users/x/ws/")) {
            GrantIntersectionEvaluator evaluator = withScopes(Map.of(
                    "ws-1", new ResourceIdentity.RootScope(
                            ResourceIdentity.ScopeKind.WORKSPACE, root)));
            assertTrue(evaluator.matchesResource("fs:ws-1/src", "fs:ws-1/src/app.ts",
                    ToolShape.STRUCTURED), "the fs: key must be root-independent: " + root);
        }
    }
    @Test
    void unresolvableDeclarationsAreRefusedInsteadOfStringCompared() {
        assertEquals(Boolean.FALSE, ResourceIdentity.matchesDeclaration("fs:ws-1/a", "fs:ws-2/a", id -> null));
        assertEquals(Boolean.FALSE, ResourceIdentity.matchesDeclaration("fs:ws-1/a", "credential:abc", id -> null));
        assertNull(ResourceIdentity.matchesDeclaration("a/b", "c/d", id -> null));
        assertNull(ResourceIdentity.matchesDeclaration("*", "fs:ws-1/a", id -> null));
    }
    @Test
    void permissionAtomParsingStillRejectsAnUnknownField() throws Exception {
        GrantIntersectionEvaluator evaluator = new GrantIntersectionEvaluator();
        JsonNode permissions = new ObjectMapper().readTree(
                "[{\"actionClass\":\"read\",\"resource\":\"*\",\"action_class\":\"read\"}]");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> evaluator.parse(permissions));
        assertEquals("Unknown permission atom field: action_class", error.getMessage());
    }
}
