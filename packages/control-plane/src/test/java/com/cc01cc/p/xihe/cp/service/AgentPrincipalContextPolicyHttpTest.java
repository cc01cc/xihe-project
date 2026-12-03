package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.DefaultResponseErrorHandler;
import com.cc01cc.p.xihe.cp.support.TestRestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0629 M1 (D29-21): wiring of {@code agent_principals.context_policy} — the memory policy
 * document of V92's column, which had no entity field, no writer and no reader before this batch.
 *
 * <p>Everything is asserted at the HTTP boundary against a real PostgreSQL (Testcontainers), because
 * the previous batches taught the lesson twice: a mock can hold a document that the JPA mapping or the
 * Jackson-3 wire cannot. The shape being pinned is the D29-25 ruling, extended by M1-6 / D29-26:</p>
 * <pre>{@code
 * { "memory": { "enabled": false, "writeMode": "off", "passive": "off",
 *               "types": ["profile", "fact"] } }
 * }</pre>
 *
 * <p>Deliberately not asserted here: any automatic write that <i>takes effect</i> — D29-24 rejected it,
 * and the M1-6 passive path can only produce {@code candidate} rows, whose assertions belong to the
 * memory-write tests rather than to the policy wire test.
 * The hooks document has its own class ({@link AgentPrincipalHooksHttpTest}); this one owns the
 * model-config document and the interplay of the two on the shared PATCH.</p>
 */
class AgentPrincipalContextPolicyHttpTest extends AbstractReusableIntegrationTest {
    private static final String HOOKS_JSON =
            "{\"advisors\":[{\"kind\":\"guard\",\"on\":[\"approval.requested\"]}]}";
    private static final String POLICY_JSON =
            "{\"memory\":{\"enabled\":true,\"writeMode\":\"tool\",\"passive\":\"summary\","
                    + "\"types\":[\"profile\",\"fact\"]}}";
    @Autowired private UserRepository userRepository;
    @Autowired private AgentPrincipalRepository principalRepository;
    @Autowired private WorkspaceAgentRepository bindingRepository;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private AuthorizationGrantRepository grantRepository;
    @Autowired private GrantPresetRepository accessRoleRepository;
    @Autowired private GrantPresetBindingRepository roleBindingRepository;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private GrantDefaultService grantDefaultService;
    @Autowired private WorkspaceFixture workspaceFixture;
    @Autowired private AgentPrincipalService agentPrincipalService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private DerivedRunToolSurfaceResolver derivedRunToolSurfaceResolver;
    private TestRestClient patchClient;
    private UUID adminUserId;
    private UUID strangerUserId;
    private UUID workspaceId;
    private final List<UUID> seededRoleBindingIds = new ArrayList<>();
    private final List<UUID> principalIds = new ArrayList<>();
    @BeforeEach
    void initPatchClient() {
        // PATCH is not supported by HttpURLConnection (the shared TestRestClient's default factory).
        patchClient = new TestRestClient(new JdkClientHttpRequestFactory());
        patchClient.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) {
                return false;
            }
        });
    }

    @AfterEach
    void cleanFixtures() {
        for (UUID principalId : principalIds) {
            bindingRepository.deleteAll(bindingRepository.findByIdPrincipalId(principalId));
            grantRepository.deleteAll(
                    grantRepository.findBySubjectTypeAndSubjectId("agent_principal", principalId));
            jdbcTemplate.update("DELETE FROM audit_logs WHERE resource_type = 'agent_principal' "
                    + "AND CAST(resource_id AS VARCHAR) = ?", principalId.toString());
            principalRepository.deleteById(principalId);
        }
        principalIds.clear();
        if (workspaceId != null) {
            jdbcTemplate.update("DELETE FROM audit_logs WHERE CAST(workspace_id AS VARCHAR) = ?",
                    workspaceId.toString());
            workspaceFixture.unbindWorkspace(workspaceId);
            workspaceRepository.deleteById(workspaceId);
            workspaceId = null;
        }
        for (UUID roleBindingId : seededRoleBindingIds) {
            roleBindingRepository.deleteById(roleBindingId);
        }
        seededRoleBindingIds.clear();
        deleteUser(adminUserId);
        adminUserId = null;
        deleteUser(strangerUserId);
        strangerUserId = null;
    }

    // ---------------------------------------------------------------------------------------
    // Mapping round trip: PATCH -> DB column -> view
    // ---------------------------------------------------------------------------------------

    @Test
    void patchStoresTheContextPolicyAndBothReadSurfacesProjectIt() {
        fixture();
        UUID principalId = createPrincipal("MemoryAgent");

        ResponseEntity<Map> response = patch(principalId, body("contextPolicy", plainJson(POLICY_JSON)),
                globalToken());

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(principalId.toString(), response.getBody().get("principalId"));
        assertNull(response.getBody().get("hooks"), "an untouched hooks document stays null here");
        assertEquals(plainJson(POLICY_JSON), response.getBody().get("contextPolicy"),
                "the response echoes the persisted document: " + response.getBody());

        assertEquals(readJson(POLICY_JSON),
                principalRepository.findById(principalId).orElseThrow().getContextPolicy(),
                "the entity mapping must read the jsonb column back (V92 created it; this is its first writer)");
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM agent_principals WHERE id = CAST(? AS UUID) "
                        + "AND context_policy::jsonb = CAST(? AS jsonb)",
                Integer.class, principalId.toString(), POLICY_JSON),
                "the value must be in the column, not merely in the persistence context");

        Map<String, Object> row = personalPrincipalRow(principalId);
        assertEquals(plainJson(POLICY_JSON), row.get("contextPolicy"),
                "GET /agent-principals projects the memory policy: " + row);
    }

    // --- task-423: the user-face LIST projection carries the allow-list too ---------------------
    // Same shared projection as the instance face (AgentPrincipalWireView#principalView, D-932),
    // pinned here so ui-2's edit comparison has a guaranteed contract on both faces.

    @Test
    void patchStoresAllowedModelsAndTheListSurfaceProjectsIt() {
        fixture();
        UUID principalId = createPrincipal("AllowListAgent");
        String allowJson = "[{\"provider\":\"openai\",\"model\":\"gpt-4o\"}]";

        ResponseEntity<Map> response = patch(principalId, body("allowedModels", plainJson(allowJson)),
                globalToken());
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(plainJson(allowJson), response.getBody().get("allowedModels"),
                "the PATCH echo is the persisted allow-list: " + response.getBody());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM agent_principals WHERE id = CAST(? AS UUID) "
                        + "AND allowed_models::jsonb = CAST(? AS jsonb)",
                Integer.class, principalId.toString(), allowJson),
                "the value must be in the column, not merely in the persistence context");

        Map<String, Object> row = personalPrincipalRow(principalId);
        assertEquals(plainJson(allowJson), row.get("allowedModels"),
                "GET /agent-principals projects the allow-list for the edit comparison: " + row);
    }

    // --- task-974 / R35: the persona becomes writable after creation ---------------------------

    @Test
    void patchStoresThePersonaAndPreservesEveryOtherSnapshotKey() {
        fixture();
        UUID principalId = createPrincipal("PersonaAgent");
        JsonNode before = principalRepository.findById(principalId).orElseThrow()
                .getTemplateSnapshot().deepCopy();
        String prompt = "你是羲和，负责评审代码并给出可执行的修复建议。";

        ResponseEntity<Map> response = patch(principalId, body("systemPrompt", prompt), globalToken());

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(prompt, response.getBody().get("systemPrompt"),
                "the PATCH echo is the persisted persona: " + response.getBody());

        JsonNode snapshot = principalRepository.findById(principalId).orElseThrow()
                .getTemplateSnapshot();
        assertEquals(prompt, snapshot.path("systemPrompt").asText(),
                "the persona lives in template_snapshot.systemPrompt");
        ObjectNode expected = (ObjectNode) before.deepCopy();
        expected.put("systemPrompt", prompt);
        expected.remove("personaRevision");
        expected.remove("personaRevisions");
        ObjectNode actual = (ObjectNode) snapshot.deepCopy();
        actual.remove("personaRevision");
        actual.remove("personaRevisions");
        assertEquals(expected, actual,
                "only the persona key and its history may change; every other snapshot key is preserved verbatim");
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM agent_principals WHERE id = CAST(? AS UUID) "
                        + "AND template_snapshot::jsonb ->> 'systemPrompt' = ?",
                Integer.class, principalId.toString(), prompt),
                "the value must be in the jsonb column, not merely in the persistence context");

        Map<String, Object> row = personalPrincipalRow(principalId);
        assertEquals(prompt, row.get("systemPrompt"),
                "GET /agent-principals only projects the persona key: " + row);
    }

    @Test
    void patchClearsThePersonaWithAnExplicitNull() {
        fixture();
        UUID principalId = createPrincipal("PersonaClearAgent");
        assertEquals(HttpStatus.OK, patch(principalId, body("systemPrompt", "旧人设"), globalToken())
                .getStatusCode());

        ResponseEntity<Map> response = patch(principalId, body("systemPrompt", null), globalToken());

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertNull(response.getBody().get("systemPrompt"), "null clears the persona");
        JsonNode snapshot = principalRepository.findById(principalId).orElseThrow()
                .getTemplateSnapshot();
        assertTrue(snapshot.path("systemPrompt").isNull(),
                "a clear keeps the key present-but-null instead of erasing other snapshot structure");
        assertNull(personalPrincipalRow(principalId).get("systemPrompt"));
    }

    @Test
    void personaAuditRecordsLengthAndHashButNeverTheBody() {
        fixture();
        UUID principalId = createPrincipal("PersonaAuditAgent");
        String prompt = "SENSITIVE-MARKER persona body";

        assertEquals(HttpStatus.OK, patch(principalId, body("systemPrompt", prompt), globalToken())
                .getStatusCode());

        assertEquals(1, auditCount(principalId, "agent_principal_system_prompt_updated"));
        String detail = jdbcTemplate.queryForObject(
                "SELECT details FROM audit_logs WHERE action = 'agent_principal_system_prompt_updated' "
                        + "AND CAST(resource_id AS VARCHAR) = ?",
                String.class, principalId.toString());
        assertNotNull(detail);
        assertTrue(detail.contains("\"systemPromptLength\":" + prompt.length()), detail);
        assertTrue(detail.contains("systemPromptSha256"), detail);
        assertFalse(detail.contains(prompt),
                "the audit must never store the persona body: " + detail);
    }

    @Test
    void personaTakesEffectOnTheNextRunAndTheCapturedRunKeepsItsPrompt() {
        fixture();
        UUID principalId = createPrincipal("PersonaRunAgent");
        // "In flight": the dispatch already resolved its prompt; a later write cannot rewrite it.
        String inFlight = agentPrincipalService.resolveSystemInstructionsForRun(principalId.toString());
        assertNotNull(inFlight, "the default template supplies a baseline persona");
        assertEquals(HttpStatus.OK, patch(principalId, body("systemPrompt", "第一版"), globalToken())
                .getStatusCode());
        assertFalse("第一版".equals(inFlight),
                "the prompt already handed to an in-flight run is a plain string, not a live view");
        assertEquals("第一版", agentPrincipalService.resolveSystemInstructionsForRun(
                principalId.toString()), "the next dispatch reads the new snapshot");
        assertEquals(HttpStatus.OK, patch(principalId, body("systemPrompt", "第二版"), globalToken())
                .getStatusCode());
        assertEquals("第二版", agentPrincipalService.resolveSystemInstructionsForRun(
                principalId.toString()), "each dispatch re-reads the snapshot (no caching)");
    }

    @Test
    void personaHistoryKeepsEveryRevisionAndRestoreAppendsANewCurrentOne() {
        fixture();
        UUID principalId = createPrincipal("PersonaHistoryAgent");
        JsonNode initialNode = principalRepository.findById(principalId).orElseThrow()
                .getTemplateSnapshot().path("systemPrompt");
        String initialPrompt = initialNode.isTextual() ? initialNode.asText() : null;
        assertEquals(HttpStatus.OK, patch(principalId, body("systemPrompt", "第一版"), globalToken())
                .getStatusCode());
        assertEquals(HttpStatus.OK, patch(principalId, body("systemPrompt", "第二版"), globalToken())
                .getStatusCode());

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(globalToken());
        ResponseEntity<List> listed = restClient.exchange(
                url("/api/v1/agent-principals/" + principalId + "/persona/revisions"),
                HttpMethod.GET, new HttpEntity<>(headers), List.class);
        assertEquals(HttpStatus.OK, listed.getStatusCode(), String.valueOf(listed.getBody()));
        List<Map<String, Object>> revisions = (List<Map<String, Object>>) listed.getBody();
        assertEquals(3, revisions.size(),
                "the initial revision plus two writes; a write never overwrites: " + revisions);
        assertEquals(3, revisions.get(0).get("revision"));
        assertEquals("第二版", revisions.get(0).get("systemPrompt"));
        assertEquals(2, revisions.get(1).get("revision"));
        assertEquals("第一版", revisions.get(1).get("systemPrompt"));
        assertEquals(1, revisions.get(2).get("revision"));
        assertEquals(initialPrompt, revisions.get(2).get("systemPrompt"));

        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Void> restored = patchClient.exchange(
                url("/api/v1/agent-principals/" + principalId + "/persona/revisions/1/restore"),
                HttpMethod.POST, new HttpEntity<>(null, headers), Void.class);
        assertEquals(HttpStatus.NO_CONTENT, restored.getStatusCode());

        ResponseEntity<List> after = restClient.exchange(
                url("/api/v1/agent-principals/" + principalId + "/persona/revisions"),
                HttpMethod.GET, new HttpEntity<>(headers), List.class);
        List<Map<String, Object>> appended = (List<Map<String, Object>>) after.getBody();
        assertEquals(4, appended.size(), "restore is an append: " + appended);
        assertEquals(4, appended.get(0).get("revision"));
        assertEquals(initialPrompt, appended.get(0).get("systemPrompt"));
        assertEquals(initialPrompt, agentPrincipalService.resolveSystemInstructionsForRun(
                principalId.toString()), "the next dispatch reads the restored current revision");
    }

    @Test
    void patchRejectsNonStringPersonaAndPresetGuards() {
        fixture();
        UUID principalId = createPrincipal("PersonaShapeAgent");
        assertBadRequest(principalId, body("systemPrompt", List.of("not-a-string")),
                "a non-string persona is a wire-shape 400");

        UUID guardId = seedPresetGuard("PersonaGuard");
        ResponseEntity<Map> response = patch(guardId, body("systemPrompt", "x"), globalToken());
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("GUARD_SYSTEM_PROMPT_IMMUTABLE", response.getBody().get("code"));
    }

    @Test
    void patchCarriesHooksAndContextPolicyTogether() {
        fixture();
        UUID principalId = createPrincipal("BothDocumentsAgent");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("hooks", plainJson(HOOKS_JSON));
        body.put("contextPolicy", plainJson(POLICY_JSON));

        ResponseEntity<Map> response = patch(principalId, body, globalToken());

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(plainJson(HOOKS_JSON), response.getBody().get("hooks"));
        assertEquals(plainJson(POLICY_JSON), response.getBody().get("contextPolicy"));
        assertEquals(readJson(HOOKS_JSON),
                principalRepository.findById(principalId).orElseThrow().getHooks());
        assertEquals(readJson(POLICY_JSON),
                principalRepository.findById(principalId).orElseThrow().getContextPolicy());
        assertEquals(1, auditCount(principalId, "agent_principal_hooks_updated"));
        assertEquals(1, auditCount(principalId, "agent_principal_context_policy_updated"),
                "each surface keeps its own audit action");
    }

    @Test
    void patchOnOneDocumentLeavesTheOtherUntouched() {
        fixture();
        UUID principalId = createPrincipal("HalfUpdateAgent");
        assertEquals(HttpStatus.OK, patch(principalId, body("contextPolicy", plainJson(POLICY_JSON)),
                globalToken()).getStatusCode());
        int policyAuditsAfterFirstPatch = auditCount(principalId, "agent_principal_context_policy_updated");

        ResponseEntity<Map> response = patch(principalId, body("hooks", plainJson(HOOKS_JSON)),
                globalToken());

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(readJson(POLICY_JSON),
                principalRepository.findById(principalId).orElseThrow().getContextPolicy(),
                "a hooks-only PATCH must not clear the memory policy");
        assertEquals(plainJson(POLICY_JSON), response.getBody().get("contextPolicy"),
                "the echo reports the persisted policy, not a stale null for an untouched field");
        assertEquals(policyAuditsAfterFirstPatch,
                auditCount(principalId, "agent_principal_context_policy_updated"),
                "a hooks-only PATCH must not add a model-config audit entry");
    }

    @Test
    void patchClearsContextPolicyWithNull() {
        fixture();
        UUID principalId = createPrincipal("ClearableMemoryAgent");
        patch(principalId, body("contextPolicy", plainJson(POLICY_JSON)), globalToken());

        ResponseEntity<Map> response = patch(principalId, body("contextPolicy", null), globalToken());

        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertTrue(response.getBody().containsKey("contextPolicy"));
        assertNull(response.getBody().get("contextPolicy"), "null = cleared");
        assertNull(principalRepository.findById(principalId).orElseThrow().getContextPolicy());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM agent_principals WHERE id = CAST(? AS UUID) AND context_policy IS NULL",
                Integer.class, principalId.toString()));
    }

    // ---------------------------------------------------------------------------------------
    // task-16: the derived-run tool surface lives on the same document, and the product face owns it
    // ---------------------------------------------------------------------------------------

    /**
     * Task-16's acceptance core: before this change the only producer of
     * {@code context_policy->>'derivedRunToolMode'} was a direct SQL UPDATE, because the top-level
     * whitelist knew only {@code memory} (PATCH answered 400). The assertions here walk the whole loop
     * — absent key means no grant, PATCH means a stored value, and the resolver that actually decides a
     * derived run's surface reads the same column back and grants it — so "the product face can set it"
     * cannot be satisfied by a document that merely echo-round-trips.
     */
    @Test
    void patchStoresTheDerivedRunToolSurfaceAndTheResolverGrantsItWithoutSql() {
        fixture();
        UUID principalId = createPrincipal("DerivedSurfaceAgent");
        String document = "{\"derivedRunToolMode\":\"workspace\"}";

        // 1) no key yet = refusal, which is the documented pre-task-16 behaviour (not "default none")
        DerivedRunToolSurfaceResolver.Resolution before = derivedRunToolSurfaceResolver.resolve(principalId);
        assertFalse(before.granted(), "an absent key must not read as a grant: " + before);
        assertEquals("no_key", before.reason());

        // 2) the product face writes it (no SQL, no 400)
        ResponseEntity<Map> response = patch(principalId, body("contextPolicy", plainJson(document)),
                globalToken());
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals(plainJson(document), response.getBody().get("contextPolicy"),
                "the PATCH echo is the persisted document: " + response.getBody());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM agent_principals WHERE id = CAST(? AS UUID) "
                        + "AND context_policy->>'derivedRunToolMode' = 'workspace'",
                Integer.class, principalId.toString()),
                "the value must be readable through the JSON operator the resolver uses");

        // 3) the deciding seam reads the same column: granted, same value, no coercion
        DerivedRunToolSurfaceResolver.Resolution after = derivedRunToolSurfaceResolver.resolve(principalId);
        assertTrue(after.granted(), "after a product-face write the resolver must grant: " + after);
        assertEquals("workspace", after.toolMode(), "the stored value is handed over verbatim");
        assertEquals("granted", after.reason());

        // 4) flipping the value through the same face flips the decision
        assertEquals(HttpStatus.OK,
                patch(principalId, body("contextPolicy", plainJson("{\"derivedRunToolMode\":\"none\"}")),
                        globalToken()).getStatusCode());
        DerivedRunToolSurfaceResolver.Resolution flipped = derivedRunToolSurfaceResolver.resolve(principalId);
        assertTrue(flipped.granted());
        assertEquals("none", flipped.toolMode(), "none is a grant of a workspace-less surface, not a refusal");
    }

    /**
     * The memory section and the derived-run surface share one document, and PATCH replaces that
     * document as a whole (the reason the UI must merge instead of sending a single key). Both halves
     * therefore have to survive one another in the only way the wire allows: by being carried together.
     */
    @Test
    void theTwoSectionsOfOneDocumentCoexistAndAWholeDocumentPatchReplacesIt() {
        fixture();
        UUID principalId = createPrincipal("BothSectionsAgent");
        String both = "{\"memory\":{\"enabled\":true,\"writeMode\":\"tool\",\"types\":[\"profile\"]},"
                + "\"derivedRunToolMode\":\"workspace\"}";

        ResponseEntity<Map> written = patch(principalId, body("contextPolicy", plainJson(both)), globalToken());
        assertEquals(HttpStatus.OK, written.getStatusCode(), String.valueOf(written.getBody()));
        assertEquals(plainJson(both), written.getBody().get("contextPolicy"));
        assertTrue(derivedRunToolSurfaceResolver.resolve(principalId).granted(),
                "the derived surface survives next to the memory section");

        // Deliberate and documented: sending only the derived key replaces the whole document, so the
        // memory section is gone. This is the exact trap the UI merge helper (mergeMemoryEnabled /
        // mergeDerivedToolMode) exists to avoid; pinned here so a "convenience" server-side merge cannot
        // be introduced silently.
        ResponseEntity<Map> replaced = patch(principalId,
                body("contextPolicy", plainJson("{\"derivedRunToolMode\":\"workspace\"}")), globalToken());
        assertEquals(HttpStatus.OK, replaced.getStatusCode());
        assertEquals(plainJson("{\"derivedRunToolMode\":\"workspace\"}"),
                replaced.getBody().get("contextPolicy"),
                "PATCH replaces the document; it does not deep-merge");
    }

    /** Acceptance ③: an illegal surface is a readable 400 and never lands in the column. */
    @Test
    void patchRejectsDerivedRunToolSurfacesOutsideTheResolverEnumeration() {
        fixture();
        UUID principalId = createPrincipal("InvalidDerivedSurfaceAgent");

        for (String document : List.of(
                "{\"derivedRunToolMode\":\"full\"}",          // an imagined third surface
                "{\"derivedRunToolMode\":\"workspace, none\"}", // no alias set
                "{\"derivedRunToolMode\":\"\"}",               // empty is not "none"
                "{\"derivedRunToolMode\":true}",                // non-textual
                "{\"derivedRunToolMode\":1}")) {
            ResponseEntity<Map> response = patch(principalId,
                    body("contextPolicy", plainJson(document)), globalToken());
            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(),
                    "must reject " + document + " — " + response.getBody());
            assertEquals("INVALID_REQUEST", response.getBody().get("code"), String.valueOf(response.getBody()));
            assertTrue(String.valueOf(response.getBody().get("detail"))
                            .contains("contextPolicy.derivedRunToolMode must be \"none\" or \"workspace\""),
                    "the refusal must name the key, the two accepted values and the offending value: "
                            + response.getBody());
        }
        assertNull(principalRepository.findById(principalId).orElseThrow().getContextPolicy(),
                "a rejected document must not reach the column (no store-then-lose-later path)");
        assertFalse(derivedRunToolSurfaceResolver.resolve(principalId).granted(),
                "nothing granted after an all-rejected session");
    }

    @Test
    void workspaceAgentListProjectsTheDerivedRunToolSurface() {
        fixture();
        UUID principalId = createPrincipal("ListedDerivedSurfaceAgent");
        String document = "{\"derivedRunToolMode\":\"workspace\"}";
        assertEquals(HttpStatus.OK,
                patch(principalId, body("contextPolicy", plainJson(document)), globalToken()).getStatusCode());
        bindToWorkspace(principalId);

        Map<String, Object> row = listAgents().stream()
                .filter(item -> principalId.toString().equals(String.valueOf(item.get("principalId"))))
                .findFirst()
                .orElseThrow(() -> new AssertionError("principal not listed in the workspace agent list"));
        assertEquals(plainJson(document), row.get("contextPolicy"),
                "the agent list must project the derived surface, or the UI cannot show it: " + row);
    }

    // ---------------------------------------------------------------------------------------
    // Body and shape rejections
    // ---------------------------------------------------------------------------------------

    @Test
    void patchRejectsUnknownKeysAndEmptyBodies() {
        fixture();
        UUID principalId = createPrincipal("BodyShapeAgent");

        assertBadRequest(principalId, Map.of("name", "renamed"),
                "additionalProperties:false — no key outside hooks/contextPolicy is accepted");
        assertBadRequest(principalId, new LinkedHashMap<>(),
                "an empty body names no document");

        Map<String, Object> withExtraKey = body("contextPolicy", plainJson(POLICY_JSON));
        withExtraKey.put("origin", "ui");
        assertBadRequest(principalId, withExtraKey,
                "the origin enum belongs to the (future) memory rows, not to this document");

        assertNull(principalRepository.findById(principalId).orElseThrow().getContextPolicy(),
                "rejected bodies must not write");
    }

    @Test
    void patchRejectsMemoryDocumentsOutsideTheFrozenV1Shape() {
        fixture();
        UUID principalId = createPrincipal("InvalidPolicyAgent");

        // The memory section and each of its values is validated by ContextPolicyValidator (single
        // write-side gate); this table is the user-facing contract of D29-25.
        List<String> invalidDocuments = List.of(
                "{\"unknown\":1}",                                  // unknown top-level key
                "{\"memory\":\"nope\"}",                            // memory not an object
                "{\"memory\":{\"unknown\":true}}",                  // unknown memory key
                "{\"memory\":{\"enabled\":\"yes\"}}",               // enabled not a boolean
                "{\"memory\":{\"writeMode\":\"auto\"}}",            // mode outside off|tool
                "{\"memory\":{\"passive\":\"auto\"}}",              // passive outside off|summary|judge
                "{\"memory\":{\"passive\":\"always\"}}",            // no alias may silently mean summary
                "{\"memory\":{\"types\":\"profile\"}}",             // types not an array
                "{\"memory\":{\"types\":[\"secret\"]}}",            // type outside profile|fact
                "{\"memory\":{\"types\":[1]}}"                      // non-string type
        );
        for (String document : invalidDocuments) {
            assertBadRequest(principalId, body("contextPolicy", plainJson(document)),
                    "must reject " + document);
        }

        ResponseEntity<Map> judge = patch(principalId,
                body("contextPolicy", plainJson("{\"memory\":{\"writeMode\":\"judge\"}}")),
                globalToken());
        assertEquals(HttpStatus.BAD_REQUEST, judge.getStatusCode(), String.valueOf(judge.getBody()));
        assertEquals("INVALID_REQUEST", judge.getBody().get("code"));
        assertTrue(String.valueOf(judge.getBody().get("detail"))
                        .contains("writeMode judge is not implemented in v1 (planned for M2)"),
                "the v1-reserved value must carry the roadmap detail: " + judge.getBody());

        assertNull(principalRepository.findById(principalId).orElseThrow().getContextPolicy(),
                "none of the rejected documents may reach the column");
    }

    @Test
    void patchRequiresCreatorOrManagementAuthority() {
        fixture();
        UUID principalId = createPrincipal("OwnerOnlyMemoryAgent");

        ResponseEntity<Map> response = patch(principalId, body("contextPolicy", plainJson(POLICY_JSON)),
                tokenOf(strangerUserId));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("AGENT_PRINCIPAL_MANAGE_FORBIDDEN", response.getBody().get("code"));
        assertNull(principalRepository.findById(principalId).orElseThrow().getContextPolicy(),
                "a stranger must not write somebody else's memory policy");
    }

    // ---------------------------------------------------------------------------------------
    // Guard lock (Lead ruling 2026-11-02) + the two projections the UI needs
    // ---------------------------------------------------------------------------------------

    @Test
    void patchRefusesToWriteAPresetGuardsMemoryPolicy() {
        fixture();
        UUID guardId = seedPresetGuard("PresetGuardMemory");

        ResponseEntity<Map> policy = patch(guardId, body("contextPolicy", plainJson(POLICY_JSON)),
                globalToken());
        assertEquals(HttpStatus.FORBIDDEN, policy.getStatusCode(), String.valueOf(policy.getBody()));
        assertEquals("GUARD_CONTEXT_POLICY_IMMUTABLE", policy.getBody().get("code"),
                "a guard is a system asset: its memory policy must refuse with its own code");

        ResponseEntity<Map> hooks = patch(guardId, body("hooks", plainJson(HOOKS_JSON)), globalToken());
        assertEquals(HttpStatus.FORBIDDEN, hooks.getStatusCode(), String.valueOf(hooks.getBody()));
        assertEquals("GUARD_HOOKS_IMMUTABLE", hooks.getBody().get("code"),
                "the two guard refusals must stay distinguishable on the wire");

        assertNull(principalRepository.findById(guardId).orElseThrow().getContextPolicy(),
                "a refused write must not touch the row");
        assertEquals(0, auditCount(guardId, "agent_principal_context_policy_updated"),
                "a refused write must not be audited as applied");
    }

    @Test
    void workspaceAgentListProjectsTheMemoryPolicy() {
        fixture();
        UUID principalId = createPrincipal("ListedMemoryAgent");
        assertEquals(HttpStatus.OK, patch(principalId, body("contextPolicy", plainJson(POLICY_JSON)),
                globalToken()).getStatusCode());
        bindToWorkspace(principalId);

        Map<String, Object> row = listAgents().stream()
                .filter(item -> principalId.toString().equals(String.valueOf(item.get("principalId"))))
                .findFirst()
                .orElseThrow(() -> new AssertionError("principal not listed in the workspace agent list"));

        assertTrue(row.containsKey("contextPolicy"), "every row carries the key: " + row);
        assertEquals(plainJson(POLICY_JSON), row.get("contextPolicy"),
                "the workspace agent list must project the memory policy, or the UI cannot manage it");
    }

    @Test
    void createResponseReportsThatMemoryIsOff() {
        fixture();
        Map<String, Object> created = createPrincipalResponse("FreshMemoryAgent");

        assertTrue(created.containsKey("contextPolicy"),
                "the create view must state the memory policy: " + created);
        assertNull(created.get("contextPolicy"),
                "a new subject starts with memory off (null = no policy)");
    }

    // ---------------------------------------------------------------------------------------
    // fixtures / helpers
    // ---------------------------------------------------------------------------------------

    private void fixture() {
        User admin = userRepository.saveAndFlush(new User(
                "memory-http-" + UUID.randomUUID() + "@test.com", "hash", "Memory HTTP admin"));
        adminUserId = admin.getId();
        grantDefaultService.ensureUserDefault(admin);
        GrantPreset adminRole = accessRoleRepository.findByName("ADMIN")
                .orElseThrow(() -> new IllegalStateException("ADMIN role missing (V87)"));
        GrantPresetBinding binding = roleBindingRepository.save(new GrantPresetBinding(adminRole.getId(),
                "user", adminUserId, AccessScope.INSTANCE, null, adminUserId));
        seededRoleBindingIds.add(binding.getId());
        materializer.materializeSubject("user", adminUserId, adminUserId, null);
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Memory ws", adminUserId.toString());
        workspaceId = workspace.getId();
        User stranger = userRepository.saveAndFlush(new User(
                "memory-http-stranger-" + UUID.randomUUID() + "@test.com", "hash", "Memory stranger"));
        strangerUserId = stranger.getId();
        grantDefaultService.ensureUserDefault(stranger);
        // D22（2026-11-05 Lead 裁定）：agent-principal 写面改为"上下文最先"。stranger 仍需能证明
        // "上下文合法但不是 owner" ⇒ 必须真的是本 workspace 成员，否则会先在租户层被 403 拦下。
        workspaceFixture.bindWorkspaceRole(workspaceId, strangerUserId,
                com.cc01cc.p.xihe.cp.entity.WorkspaceRole.MEMBER);
    }

    private UUID createPrincipal(String name) {
        return UUID.fromString(String.valueOf(createPrincipalResponse(name).get("principalId")));
    }
    private Map<String, Object> createPrincipalResponse(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        // D-174: no tier field; the single creation path is workspace-authorized.
        ResponseEntity<Map> response = exchange(HttpMethod.POST, "/api/v1/agent-principals",
                workspaceToken(), body);
        assertEquals(HttpStatus.CREATED, response.getStatusCode(), String.valueOf(response.getBody()));
        principalIds.add(UUID.fromString(String.valueOf(response.getBody().get("principalId"))));
        return response.getBody();
    }
    /** Seeds the exact provenance a builtin-template create writes (origin + preset_id). */
    private UUID seedPresetGuard(String name) {
        var snapshot = objectMapper.createObjectNode();
        snapshot.putNull("templateId");
        snapshot.put("templateName", "守卫 Guard");
        snapshot.putArray("permissions");
        AgentPrincipal guard = agentPrincipalService.createPrincipal(
                adminUserId.toString(), name, null, snapshot,
                null, null, null, null,
                AgentPrincipal.ORIGIN_SYSTEM_PRESET, "00000000-0000-4000-8000-0000000000a2", null,
                ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS);
        guard = principalRepository.saveAndFlush(guard);
        principalIds.add(guard.getId());
        return guard.getId();
    }
    /** PLAN-0629: the list contains bound rows plus rows holding a role binding here. */
    private void bindToWorkspace(UUID principalId) {
        ResponseEntity<Map> response = exchange(HttpMethod.PUT,
                "/api/v1/workspaces/" + workspaceId + "/agents/" + principalId,
                workspaceToken(), Map.of("permissions", List.of()));
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
    }
    private List<Map<String, Object>> listAgents() {
        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/workspaces/" + workspaceId + "/agents", workspaceToken(), null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        List<Map<String, Object>> agents = (List<Map<String, Object>>) response.getBody().get("agents");
        assertNotNull(agents, "the frozen {agents:[...]} envelope: " + response.getBody());
        return agents;
    }
    private Map<String, Object> body(String key, Object value) {
        Map<String, Object> body = new LinkedHashMap<>(); body.put(key, value); return body;
    }
    private Map<String, Object> personalPrincipalRow(UUID principalId) {
        ResponseEntity<Map> response = exchange(HttpMethod.GET,
                "/api/v1/agent-principals", globalToken(), null);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        List<Map<String, Object>> principals =
                (List<Map<String, Object>>) response.getBody().get("principals");
        assertNotNull(principals, String.valueOf(response.getBody()));
        return principals.stream()
                .filter(item -> principalId.toString().equals(String.valueOf(item.get("principalId"))))
                .findFirst()
                .orElseThrow(() -> new AssertionError("principal not listed: " + principals));
    }
    private ResponseEntity<Map> patch(UUID principalId, Map<String, Object> body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        // Keep an explicit workspace context; authority is evaluated against bound workspaces.
        headers.set("X-Workspace-Id", workspaceId.toString());
        return patchClient.exchange(url("/api/v1/agent-principals/" + principalId),
                HttpMethod.PATCH, new HttpEntity<>(body, headers), Map.class);
    }
    private void assertBadRequest(UUID principalId, Map<String, Object> body, String why) {
        ResponseEntity<Map> response = patch(principalId, body, globalToken());
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), why + " — " + response.getBody());
        assertEquals("INVALID_REQUEST", response.getBody().get("code"), why);
    }
    private int auditCount(UUID principalId, String action) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = ? "
                        + "AND CAST(resource_id AS VARCHAR) = ?",
                Integer.class, action, principalId.toString());
    }
    private String globalToken() { return tokenOf(adminUserId); }
    private String workspaceToken() { return TestDataFactory.createWorkspaceToken(adminUserId.toString(), emailOf(adminUserId), "USER", workspaceId.toString(), 0); }
    private String tokenOf(UUID userId) { return TestDataFactory.createGlobalToken(userId.toString(), emailOf(userId), "USER", 0); }
    private String emailOf(UUID userId) { return userRepository.findById(userId).orElseThrow().getEmail(); }
    private void deleteUser(UUID userId) {
        if (userId == null) {
            return;
        }
        jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = CAST(? AS UUID)", userId.toString());
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId("user", userId));
        roleBindingRepository.deleteAll(
                roleBindingRepository.findBySubjectTypeAndSubjectId("user", userId));
        userRepository.deleteById(userId);
    }
    private JsonNode readJson(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("fixture JSON is invalid: " + json, e);
        }
    }
    /** Jackson-2 tree lowered to plain Java so the Jackson-3 wire converter sends the document. */
    private Object plainJson(String json) { return objectMapper.convertValue(readJson(json), Object.class); }
    private ResponseEntity<Map> exchange(HttpMethod method, String path, String token, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }
}
