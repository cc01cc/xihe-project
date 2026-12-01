package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PolicyEngineTest {

    private PolicyEngine createEngine() {
        return new PolicyEngine(mock(AuditLogger.class), new BuiltinPolicyContextProvider());
    }

    @Test
    void autoAllow_readFile_returnsAllow() {
        PolicyVerdict verdict = createEngine().evaluateVerdict("read_file", "{}", "s1", null, null, null);
        assertEquals(PolicyEffect.ALLOW, verdict.effect());
    }

    @Test
    void autoAllow_listDirectory_returnsAllow() {
        PolicyVerdict verdict = createEngine().evaluateVerdict("list_directory", "{}", "s1", null, null, null);
        assertEquals(PolicyEffect.ALLOW, verdict.effect());
    }

    @Test
    void requireApproval_writeFile_returnsApproval() {
        PolicyVerdict verdict = createEngine().evaluateVerdict("write_file", "{}", "s1", null, null, null);
        assertEquals(PolicyEffect.ASK, verdict.effect());
        assertTrue(verdict.reason().contains("ask list"));
    }

    @Test
    void requireApproval_executeCommand_returnsApproval() {
        PolicyVerdict verdict = createEngine().evaluateVerdict("execute_command", "{}", "s1", null, null, null);
        assertEquals(PolicyEffect.ASK, verdict.effect());
    }

    @Test
    void requireApproval_applyPatch_returnsApproval() {
        PolicyVerdict verdict = createEngine().evaluateVerdict("apply_patch", "{}", "s1", null, null, null);
        assertEquals(PolicyEffect.ASK, verdict.effect());
    }

    @Test
    void webFetch_withoutNetworkGrantIsDeniedByTheGrantGate() {
        GrantAuthorizationService grants = mock(GrantAuthorizationService.class);
        when(grants.allows(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(false);
        PolicyEngine engine = new PolicyEngine(
                mock(AuditLogger.class), new BuiltinPolicyContextProvider(), grants);

        assertFalse(engine.allowsByGrant(PolicyContext.EMPTY, "web_fetch", "{}", "s1",
                "u1", "ws1", false, java.util.List.of(), java.util.List.of(), null, null, null));

        ArgumentCaptor<PolicyRequest> request = ArgumentCaptor.forClass(PolicyRequest.class);
        verify(grants).allows(request.capture(), org.mockito.ArgumentMatchers.isNull());
        assertTrue(request.getValue().actionClasses()
                .contains(ToolFaceRegistry.ACTION_NETWORK));
    }

    @Test
    void unclassified_unknownTool_returnsAsk() {
        PolicyVerdict verdict = createEngine().evaluateVerdict("unknown_tool", "{}", "s1", null, null, null);
        assertEquals(PolicyEffect.ASK, verdict.effect());
        assertEquals(PolicyLayer.BUILTIN, verdict.sourceLayer());
        assertEquals(LayeredPolicyResolver.MODE_MANUAL, verdict.mode());
        assertNull(verdict.allowedBy());
        assertTrue(verdict.reason().contains("unclassified tool requires explicit classification"));
    }

    @Test
    void unclassified_unknownTool_autoStillAsks() {
        PolicyVerdict verdict = createEngine().evaluateVerdict("unknown_tool", "", "s1",
                LayeredPolicyResolver.MODE_AUTO, null, null);

        assertEquals(PolicyEffect.ASK, verdict.effect());
        assertEquals(LayeredPolicyResolver.MODE_AUTO, verdict.mode());
        assertNull(verdict.allowedBy());
    }

    @Test
    void unclassified_unknownTool_hardGuardDenyWins() {
        String body = "{\"params\":{\"arguments\":{\"path\":\"../../etc/passwd\"}}}";

        PolicyVerdict verdict = createEngine().evaluateVerdict("unknown_tool", body, "s1",
                LayeredPolicyResolver.MODE_AUTO, null, null);

        assertEquals(PolicyEffect.DENY, verdict.effect());
        assertTrue(verdict.reason().startsWith("hard guard:"));
    }

    @Test
    void classifiedTool_usesTheAskListAfterFaceIsPersisted() {
        PolicyContext context = new PolicyContext(Map.of(
                "third_party_tool", new ToolFaceRegistry.Face(ToolFaceRegistry.ACTION_READ,
                        ToolShape.STRUCTURED)), null, null);
        PolicyEngine engine = new PolicyEngine(mock(AuditLogger.class), (userId, workspaceId, sessionId) -> context);

        PolicyVerdict verdict = engine.evaluateVerdict("third_party_tool", "{}", "s1", null, "u1", "ws1");

        assertEquals(PolicyEffect.ALLOW, verdict.effect());
        assertEquals("action class not on the approval ask list", verdict.reason());
    }

    @Test
    void deny_emptyTool_returnsDeny() {
        PolicyVerdict verdict = createEngine().evaluateVerdict("", "{}", "s1", null, null, null);
        assertEquals(PolicyEffect.DENY, verdict.effect());
    }

    @Test
    void deny_nullTool_returnsDeny() {
        PolicyVerdict verdict = createEngine().evaluateVerdict(null, "{}", "s1", null, null, null);
        assertEquals(PolicyEffect.DENY, verdict.effect());
    }

    @Test
    void evaluateVerdict_recordsAuditLog() {
        AuditLogger audit = mock(AuditLogger.class);
        PolicyEngine engine = new PolicyEngine(audit, new BuiltinPolicyContextProvider());
        engine.evaluateVerdict("read_file", "{}", "session-1", null, null, null);
        verify(audit).record("session-1", "read_file", "policy_check", "auto_allow");
    }
}
