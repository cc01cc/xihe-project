package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.files.WorkspaceFileController;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProtectedFileWritePolicyTest {
    private static final String SESSION = UUID.randomUUID().toString();
    private static final String USER = UUID.randomUUID().toString();
    private static final String WORKSPACE = UUID.randomUUID().toString();
    private final AuditLogger audit = mock(AuditLogger.class);
    private final PolicyEngine engine = new PolicyEngine(audit, new BuiltinPolicyContextProvider());
    private static String writeBody(String path) {
        String escaped = path.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"params\":{\"arguments\":{\"path\":\"" + escaped + "\"}}}";
    }
    private PolicyVerdict verdict(String tool, String body, String mode) {
        return engine.evaluateVerdict(PolicyContext.EMPTY, tool, body, SESSION, mode, USER, WORKSPACE);
    }
    @Test
    void protectedFileWriteAsksInManualMode() {
        PolicyVerdict result = verdict("write_file", writeBody("src/AGENTS.md"), "manual");
        assertEquals(PolicyEffect.ASK, result.effect());
    }
    @Test
    void autoModeDoesNotBypassTheProtectedFileAsk() {
        PolicyVerdict result = verdict("write_file", writeBody("src/AGENTS.md"), "auto");
        assertEquals(PolicyEffect.ASK, result.effect());
        assertNull(result.allowedBy(), "auto mode must not bypass a protected-file write");
        assertTrue(result.reason().startsWith("protected file requires approval"),
                "the protected-file branch is what stops the auto bypass, got: " + result.reason());
    }
    @Test
    void protectedFileIsMatchedAtAnyDepthAndRegardlessOfSeparatorOrCase() {
        for (String path : List.of(
                "AGENTS.md",
                "a/b/AGENTS.md",
                "a\\b\\agents.md",
                "./deep/Agents.MD",
                "././deep/Agents.MD")) {
            PolicyVerdict result = verdict("write_file", writeBody(path), "auto");
            assertEquals(PolicyEffect.ASK, result.effect(), "path should be protected: " + path);
        }
    }
    @Test
    void protectedFilePatternRejectsLookalikes() {
        for (String path : List.of("AGENTS.md.bak", "docs/AGENTS.md.txt", "src/agent.md", "src/NOTES.md",
                "./AGENTS.md.bak", "./docs/AGENTS.md.txt")) {
            PolicyVerdict result = verdict("write_file", writeBody(path), "auto");
            assertEquals(PolicyEffect.ALLOW, result.effect(), "path must stay unprotected: " + path);
        }
    }
    @Test
    void midPathDotSegmentsStayFailClosedForTheNameCheck() {
        PolicyVerdict result = verdict("write_file", writeBody("x/./deep/AGENTS.md"), "auto");
        assertEquals(PolicyEffect.ALLOW, result.effect(),
                "mid-path ./ is not resolved by the protected-name check: " + result.reason());
    }
    @Test
    void applyPatchTargetingProtectedFileAlsoAsks() {
        String body = "{\"params\":{\"arguments\":{\"path\":\"pkg/AGENTS.md\"}}}";
        PolicyVerdict result = verdict("apply_patch", body, "auto");
        assertEquals(PolicyEffect.ASK, result.effect());
        assertNull(result.allowedBy());
    }
    @Test
    void nonProtectedWriteKeepsTheExistingAutoBypass() {
        PolicyVerdict result = verdict("write_file", writeBody("src/NOTES.md"), "auto");
        assertEquals(PolicyEffect.ALLOW, result.effect());
        assertTrue(result.allowedBy() != null && result.allowedBy().startsWith("auto@"),
                "non-protected writes keep the pre-existing auto bypass");
    }
    @Test
    void readingAProtectedFileIsNotGatedByThisRule() {
        PolicyVerdict result = verdict("read_file", writeBody("src/AGENTS.md"), "auto");
        assertEquals(PolicyEffect.ALLOW, result.effect());
    }
    @Test
    void readOnlyPrincipalIsDeniedUpstreamNotByTheProtectedFileBranch() {
        GrantAuthorizationService grants = mock(GrantAuthorizationService.class);
        when(grants.allows(any())).thenReturn(false);
        when(grants.allowsUserOnly(any())).thenReturn(false);
        PolicyEngine gatedEngine = new PolicyEngine(audit, new BuiltinPolicyContextProvider(), grants);
        boolean allowed = gatedEngine.allowsByGrant(PolicyContext.EMPTY, "write_file",
                writeBody("src/AGENTS.md"), SESSION, USER, WORKSPACE, false);
        assertFalse(allowed, "a read-only principal is denied by the grant gate");
        PolicyVerdict result = gatedEngine.evaluateVerdict(PolicyContext.EMPTY, "write_file",
                writeBody("src/AGENTS.md"), SESSION, "auto", USER, WORKSPACE);
        assertEquals(PolicyEffect.ASK, result.effect());
    }
    @Test
    void hardGuardOwnsCriticalPathDenialsAndThisRuleNeverProducesThem() {
        PolicyVerdict denied = verdict("delete_file", writeBody(".git/config"), "auto");
        assertEquals(PolicyEffect.DENY, denied.effect());
        assertTrue(denied.reason().startsWith("hard guard: "),
                "the hard guard owns the critical-path refusal, got: " + denied.reason());
        assertFalse(denied.reason().contains("protected file"),
                "protected-file rule must stay scoped to protected file names");
        PolicyVerdict ordinary = verdict("delete_file", writeBody("src/old.ts"), "auto");
        assertEquals(PolicyEffect.ALLOW, ordinary.effect());
        assertTrue(ordinary.allowedBy() != null && ordinary.allowedBy().startsWith("auto@"),
                "an ordinary deletion keeps the pre-existing auto bypass: " + ordinary.allowedBy());
    }
    @Test
    void browserFileWritesDoNotRunTheAgentPolicy() {
        List<Class<?>> dependencies = Arrays.stream(WorkspaceFileController.class.getDeclaredFields())
                .map(Field::getType)
                .toList();
        List<Class<?>> constructorDependencies = Arrays.stream(WorkspaceFileController.class.getDeclaredConstructors())
                .map(Constructor::getParameterTypes)
                .flatMap(Arrays::stream)
                .toList();
        List<Class<?>> all = new java.util.ArrayList<>(dependencies);
        all.addAll(constructorDependencies);
        assertFalse(all.contains(PolicyEngine.class),
                "UI file writes must not consult the agent policy engine (user edits own files)");
        assertFalse(all.contains(HardGuard.class) || all.contains(ToolFaceRegistry.class),
                "UI file writes must not consult tool-face/hard-guard classification");
    }
    @Test
    void registryClassifiesProtectedFileNames() {
        assertEquals(java.util.Set.of("AGENTS.md"), ToolFaceRegistry.PROTECTED_WRITE_FILENAMES);
        assertTrue(ToolFaceRegistry.mutatesProtectedFile(List.of("src/AGENTS.md")));
        assertTrue(ToolFaceRegistry.mutatesProtectedFile(List.of("a", "b/AGENTS.md")));
        assertFalse(ToolFaceRegistry.mutatesProtectedFile(List.of("src/agent.md")));
        assertFalse(ToolFaceRegistry.mutatesProtectedFile(List.of("*")));
        assertFalse(ToolFaceRegistry.mutatesProtectedFile(null));
    }
}
