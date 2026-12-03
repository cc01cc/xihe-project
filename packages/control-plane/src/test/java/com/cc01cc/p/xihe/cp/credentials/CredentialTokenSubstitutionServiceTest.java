package com.cc01cc.p.xihe.cp.credentials;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.util.CredentialTokenFormat;
import com.cc01cc.p.xihe.cp.util.RunLeaseStatusPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CredentialTokenSubstitutionServiceTest {

    private static final String TOKEN =
            "xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8";
    private static final String UNKNOWN =
            "xhcred_00000000000000000000000000000000";
    private static final String CREDENTIAL_ID =
            "0d7d34ac-48ff-4a37-9fd7-4d1c9c8e74f0";
    private static final String SECRET = "secret-value-42";

    @Mock private CredentialLeaseService leases;
    @Mock private PolicyEngine policy;
    @Mock private RunLeaseStatusPort runs;
    @Mock private AuditLogger audit;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private CredentialTokenSubstitutionService service;
    private CredentialTokenSubstitutionService.Context context;
    private UUID runId;

    @BeforeEach
    void setUp() {
        service = new CredentialTokenSubstitutionService(
                leases, policy, runs, audit, objectMapper,
                EgressDlpPolicy.observeByDefault());
        runId = UUID.randomUUID();
        context = new CredentialTokenSubstitutionService.Context(
                "user-1", runId.toString(), "principal-1",
                "session-1", "workspace-1", "tool-call-1");
        lenient().when(runs.findRunStatus(runId)).thenReturn(Optional.of(new RunLeaseStatusPort
                .RunLeaseStatus(runId, "running", "session-1", "user-1",
                        "workspace-1", Instant.now(), Instant.now())));
        lenient().when(runs.isActiveStatus("running")).thenReturn(true);
        lenient().when(policy.loadContext("user-1", "workspace-1", "session-1"))
                .thenReturn(PolicyContext.EMPTY);
    }

    @Test
    void substitutesOnlyWriteFileContentAndLeavesControlFieldsAlone() throws Exception {
        stubResolvedToken();

        String body = body("write_file", """
                {"path":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8/file.txt",
                 "content":"Bearer xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8 and xhcred_00000000000000000000000000000000"}
                """);

        CredentialTokenSubstitutionService.Result result =
                service.substitute("write_file", body, context);

        JsonNode args = objectMapper.readTree(result.body()).path("params").path("arguments");
        assertEquals("Bearer " + SECRET + " and " + UNKNOWN, args.path("content").asText());
        assertEquals(TOKEN + "/file.txt", args.path("path").asText());
        assertTrue(result.changed());
        assertEquals(1, result.replacements());
        verify(audit).record(eq("session-1"), eq("write_file"),
                eq("credential_token_substituted"),
                anyString());
    }

    @Test
    void substitutesExecuteCommandAndArgsButNotCwd() throws Exception {
        stubResolvedToken();

        String body = body("execute_command", """
                {"command":"curl -H 'Authorization: Bearer xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8'",
                 "args":["--token","xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"],
                 "cwd":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}
                """);

        CredentialTokenSubstitutionService.Result result =
                service.substitute("execute_command", body, context);

        JsonNode args = objectMapper.readTree(result.body()).path("params").path("arguments");
        assertTrue(args.path("command").asText().contains(SECRET));
        assertEquals(SECRET, args.path("args").get(1).asText());
        assertEquals(TOKEN, args.path("cwd").asText());
        assertEquals(2, result.replacements());
    }

    @Test
    void genericMcpBusinessArgumentsAndHeaderValuesAreSubstitutedButControlFieldsAreNot() throws Exception {
        stubResolvedToken();

        String body = body("remote_search", """
                {"query":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8",
                 "url":"https://example.test/xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8",
                 "headers":{"Authorization":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}}
                """);

        CredentialTokenSubstitutionService.Result result =
                service.substitute("remote_search", body, context);

        JsonNode args = objectMapper.readTree(result.body()).path("params").path("arguments");
        assertEquals(SECRET, args.path("query").asText());
        assertEquals("https://example.test/" + TOKEN, args.path("url").asText());
        assertEquals(SECRET, args.path("headers").path("Authorization").asText());
        assertTrue(args.path("headers").has("Authorization"),
                "the header name is control and must stay unchanged");
    }

    @Test
    void applyPatchSubstitutesHunkAfterButNotPatchPath() throws Exception {
        stubResolvedToken();

        String body = body("apply_patch", """
                {"patches":[{"path":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8/x.txt",
                 "expectedHash":"0000",
                 "hunks":[{"before":"x","after":"Bearer xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}]}]}
                """);

        CredentialTokenSubstitutionService.Result result =
                service.substitute("apply_patch", body, context);

        JsonNode args = objectMapper.readTree(result.body()).path("params").path("arguments");
        JsonNode patch = args.path("patches").get(0);
        assertEquals(TOKEN + "/x.txt", patch.path("path").asText());
        assertEquals("Bearer " + SECRET, patch.path("hunks").get(0).path("after").asText());
        assertEquals(1, result.replacements());
    }

    @Test
    void unknownTokensStayUntouchedAndAreNotAudited() {
        when(leases.resolveVariableToken(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        String body = body("write_file", """
                {"path":"x.txt","content":"xhcred_00000000000000000000000000000000"}
                """);

        CredentialTokenSubstitutionService.Result result =
                service.substitute("write_file", body, context);

        assertFalse(result.changed());
        assertEquals(body, result.body());
        verify(audit, never()).record(any(), any(), eq("credential_token_substituted"), any());
    }

    @Test
    void durablePreviewRedactsTheVariableToken() {
        String body = body("write_file", """
                {"path":"x.txt","content":"Bearer xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}
                """);

        String preview = new com.cc01cc.p.xihe.cp.mcp.proxy.McpProxySupport(
                objectMapper, null, null, null).safePreview(body);

        assertFalse(preview.contains(TOKEN));
        assertTrue(preview.contains(CredentialTokenFormat.REDACTED));
    }

    @Test
    void unauthorizedCredentialIsLeftUntouchedAndAuditedWithoutTheToken() {
        when(leases.resolveVariableToken(eq(TOKEN), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of(new CredentialLeaseService.ResolvedVariable(
                        CREDENTIAL_ID, 1, SECRET)));
        when(policy.allowsResourceForRun(any(), eq("credential_use"),
                eq("credential:" + CREDENTIAL_ID), anyString(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(false);
        String body = body("write_file", """
                {"path":"x.txt","content":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}
                """);

        CredentialTokenSubstitutionService.Result result =
                service.substitute("write_file", body, context);

        assertFalse(result.changed());
        assertEquals(body, result.body());
        verify(audit).record(eq("session-1"), eq("write_file"),
                eq("credential_token_substitution_denied"),
                anyString());
    }

    @Test
    void theSameTokenIsResolvedOnlyOncePerToolCall() {
        stubResolvedToken();
        String body = body("write_file", """
                {"path":"x.txt","content":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8 and xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}
                """);

        CredentialTokenSubstitutionService.Result result =
                service.substitute("write_file", body, context);

        assertEquals(2, result.replacements());
        verify(leases).resolveVariableToken(eq(TOKEN), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void observeLetsAnUnboundCredentialTargetThroughAndAuditsIt() throws Exception {
        stubResolvedToken();
        String body = body("remote_search", """
                {"url":"https://unbound.example.test/search",
                 "query":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}
                """);

        CredentialTokenSubstitutionService.Result result =
                service.substitute("remote_search", body, context);

        JsonNode args = objectMapper.readTree(result.body()).path("params").path("arguments");
        assertEquals(SECRET, args.path("query").asText());
        assertTrue(result.changed());
        verify(audit).record(eq("session-1"), eq("remote_search"),
                eq("egress_dlp_credential_target"), anyString());
    }

    @Test
    void enforceRejectsUnboundTargetAndDoesNotLeakTheSecret() throws Exception {
        stubResolvedToken();
        EgressDlpPolicy enforcing = new EgressDlpPolicy(
                EgressDlpPolicy.Mode.ENFORCE, java.util.List.of());
        CredentialTokenSubstitutionService guarded = new CredentialTokenSubstitutionService(
                leases, policy, runs, audit, objectMapper, enforcing);
        String body = body("remote_search", """
                {"url":"https://unbound.example.test/search",
                 "query":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}
                """);

        CpApiException denied = assertThrows(CpApiException.class,
                () -> guarded.substitute("remote_search", body, context));

        assertEquals("EGRESS_CREDENTIAL_TARGET_UNBOUND", denied.getCode());
        assertFalse(denied.getMessage().contains(TOKEN));
        assertFalse(denied.getMessage().contains(SECRET));
        verify(audit).record(eq("session-1"), eq("remote_search"),
                eq("egress_dlp_credential_target"), anyString());
    }

    @Test
    void enforceAllowsAnAlreadyBoundHost() throws Exception {
        stubResolvedToken();
        EgressDlpPolicy.BindingResolver resolver = credentialId -> Optional.of(
                new EgressDlpPolicy.BindingFacts(CREDENTIAL_ID, "api.example.test"));
        EgressDlpPolicy enforcing = new EgressDlpPolicy(
                EgressDlpPolicy.Mode.ENFORCE, java.util.List.of());
        CredentialTokenSubstitutionService guarded = new CredentialTokenSubstitutionService(
                leases, policy, runs, audit, objectMapper, enforcing, resolver, true);
        String body = body("remote_search", """
                {"url":"https://api.example.test/v1/search",
                 "query":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}
                """);

        CredentialTokenSubstitutionService.Result result =
                guarded.substitute("remote_search", body, context);

        JsonNode args = objectMapper.readTree(result.body()).path("params").path("arguments");
        assertEquals(SECRET, args.path("query").asText());
        assertTrue(result.changed());
    }

    @Test
    void terminalRunDoesNotResolveOrReplace() {
        when(runs.findRunStatus(runId)).thenReturn(Optional.of(new RunLeaseStatusPort
                .RunLeaseStatus(runId, "succeeded", "session-1", "user-1",
                        "workspace-1", Instant.now(), Instant.now())));
        when(runs.isActiveStatus("succeeded")).thenReturn(false);
        String body = body("write_file", """
                {"path":"x.txt","content":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}
                """);

        CredentialTokenSubstitutionService.Result result =
                service.substitute("write_file", body, context);

        assertFalse(result.changed());
        verify(leases, never()).resolveVariableToken(anyString(), anyString(), anyString(),
                anyString(), anyString());
    }

    @Test
    void expiredOrCrossRunLeaseLeavesTheTokenUntouched() {
        String body = body("write_file", """
                {"path":"x.txt","content":"xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8"}
                """);

        CredentialTokenSubstitutionService.Result result =
                service.substitute("write_file", body, context);

        assertFalse(result.changed(), "a lease-resolution miss must not rewrite the call");
        assertEquals(body, result.body());
        verify(leases).resolveVariableToken(eq(TOKEN), anyString(), anyString(), anyString(),
                anyString());
    }

    private void stubResolvedToken() {
        when(leases.resolveVariableToken(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> TOKEN.equals(invocation.getArgument(0))
                        ? Optional.of(new CredentialLeaseService.ResolvedVariable(
                                CREDENTIAL_ID, 1, SECRET))
                        : Optional.empty());
        when(policy.allowsResourceForRun(any(), eq("credential_use"),
                eq("credential:" + CREDENTIAL_ID), anyString(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(true);
    }

    private static String body(String tool, String arguments) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}";
    }
}
