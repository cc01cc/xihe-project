package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real HTTP mapper/security/service/PG tests; no production data or provider network. */
@TestPropertySource(properties = {
        "cp.oauth.encryption-key=", "cp.oauth.allow-dev-key=true"
})
class ApiRequestTemplateHttpIntegrationTest extends AbstractIntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.cc01cc.p.xihe.cp.integration.WorkspaceFixture workspaceFixture;
    @Autowired private com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService workspaceService;
    @Autowired private ObjectMapper json;
    @Autowired private ConfigService config;
    @Autowired private SessionRepository sessions;
    @Autowired private com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository connections;
    @Autowired private ApiRequestTemplateService templates;
    @Autowired private ApiRequestValidator apiRequestValidator;
    @Autowired private com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService identity;
    @Autowired private ProviderCredentialLeaseService leases;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired private ProviderCatalogService catalog;
    private JsonNode originalSupportedPairs;

    @org.junit.jupiter.api.AfterEach
    void restoreCatalogFixture() {
        if (originalSupportedPairs != null) {
            ((tools.jackson.databind.node.ObjectNode) catalog.require("custom-openai-compatible"))
                    .set("supportedApiTypes", originalSupportedPairs);
        }
    }
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private String token;
    private String workspaceId;
    private String userId;

    /** The same registry the service loads — one built-in template per API Type entry. */
    private int builtinApiTypeCount() throws Exception {
        try (var input = new org.springframework.core.io.ClassPathResource(
                "api-input-types/api-input-types.json").getInputStream()) {
            return json.readTree(input).size();
        }
    }

    private String apiTypeOperation(String type, int version) throws Exception {
        try (var input = new org.springframework.core.io.ClassPathResource(
                "api-input-types/api-input-types.json").getInputStream()) {
            for (JsonNode entry : json.readTree(input)) {
                if (type.equals(entry.path("apiTypeId").asText()) && version == entry.path("version").asInt()) {
                    return entry.path("operation").asText();
                }
            }
        }
        throw new AssertionError("API Type not found: " + type + "@" + version);
    }

    @BeforeEach
    void register() {
        var response = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest("template-http-" + UUID.randomUUID() + "@test.com", TestDataFactory.PASSWORD, "Template HTTP"),
                AuthResponse.class);
        assertEquals(201, response.getStatusCode().value());
        assertNotNull(response.getBody());
        token = response.getBody().getAccessToken();
        userId = response.getBody().getUser().getId();
        // PLAN-0614: register no longer creates a workspace; the fixture creates it explicitly.
        workspaceId = workspaceFixture.createOwnedWorkspace("Template HTTP workspace", userId).getId().toString();
    }

    @Test
    void builtinsAreUserVisibleAndDraftSourceRoundTripsBeforeImmutablePublish() throws Exception {
        var builtin = send("GET", "/api/v1/config/model-config?layer=instance", null);
        assertEquals(200, builtin.statusCode());
        JsonNode definitions = json.readTree(json.readTree(builtin.body()).path("templates").asText());
        // No hard-coded total: ApiRequestTemplateService.builtins() emits TWO immutable revisions per
        // entry of the SAME classpath registry the service loads (task-965: every operation, not just
        // chat) — v1 is the frozen pre-PLAN-0632 seed (no context slots), v2 is the current seed
        // carrying ${xh.skill_catalog} and ${xh.agent_memory}. Deriving the expectation from that file
        // keeps this green for the next apiType.
        assertEquals(builtinApiTypeCount() * 2, definitions.size());
        assertTrue(definitions.toString().contains("openai-responses"),
                "every chat apiType (incl. the Responses wire shape) ships a built-in template");
        assertTrue(definitions.toString().contains("dashscope-multimodal-embedding"),
                "task-965: the embedding apiType ships a built-in template too");
        // PLAN-0632 G-0: v1 must stay slot-free, chat v2 must carry both slots, and every seeded body
        // must pass the independent publish validator — a seed nobody can publish would only surface as
        // a 400 for whoever pinned it. task-965: non-chat seeds are library-only (requireChat still
        // rejects them from Sessions) and have no conversation/context blocks, so their v2 keeps the
        // v1 wire shape (see ApiRequestTemplateService.contextBody) and only chat seeds pass the
        // chat validator.
        java.util.Map<String, Integer> revisionsSeen = new java.util.HashMap<>();
        for (JsonNode definition : definitions) {
            String type = definition.path("apiTypeId").asText();
            int apiTypeVersion = definition.path("apiTypeVersion").asInt();
            int revision = definition.path("version").asInt();
            String bodySource = definition.path("bodySource").asText();
            String operation = apiTypeOperation(type, apiTypeVersion);
            revisionsSeen.merge(type, 1, Integer::sum);
            if ("chat".equals(operation)) {
                assertTrue(apiRequestValidator.validate(type, apiTypeVersion, bodySource).valid(),
                        "built-in seed must be publishable: " + type + "@" + apiTypeVersion + " v" + revision);
            }
            if (revision == 1) {
                assertFalse(bodySource.contains("${xh.skill_catalog}") || bodySource.contains("${xh.agent_memory}"),
                        "revision 1 is frozen: it must never gain the G-0 slots");
            } else {
                assertEquals(2, revision, "only revisions 1 and 2 exist for a built-in template");
                if ("chat".equals(operation)) {
                    assertTrue(bodySource.contains("${xh.skill_catalog}") && bodySource.contains("${xh.agent_memory}"),
                            "revision 2 of a chat seed seeds both context-block slots: "
                                    + type + "@" + apiTypeVersion);
                } else {
                    // task-965 widened built-ins to every apiType, but an embedding request has no
                    // instruction block: revision 2 intentionally shares the v1 wire shape, so a
                    // context slot here would be a seed regression rather than a missing feature.
                    assertFalse(bodySource.contains("${xh.skill_catalog}") || bodySource.contains("${xh.agent_memory}"),
                            "revision 2 of a non-chat seed must stay slot-free: " + type + "@" + apiTypeVersion);
                }
            }
        }
        revisionsSeen.values().forEach(count -> assertEquals(2, count, "each apiType ships v1 + v2"));
        String source = "{\n  \"model\":\"${xh.model}\", \"messages\":[{\"role\":\"user\",\"content\":\"${xh.user_input}\"}]\n}";
        String id = UUID.randomUUID().toString();
        var draft = json.createObjectNode().put("id", id).put("version", 1).put("name", "Raw source")
                .put("description", "isolated").put("apiTypeId", "openai-chat-completions").put("apiTypeVersion", 1)
                .put("bodySource", "invalid provider JSON is permitted in a draft").put("status", "draft");
        assertEquals(200, putTemplate(draft).statusCode());
        draft.put("bodySource", source);
        assertEquals(200, putTemplate(draft).statusCode());
        var read = send("GET", "/api/v1/config/model-config?layer=user", null);
        assertEquals(source, json.readTree(json.readTree(read.body()).path("templates").asText()).get(0).path("bodySource").asText());
        draft.put("status", "published");
        assertEquals(200, putTemplate(draft).statusCode());
        draft.put("name", "Changed published name");
        assertProblem(putTemplate(draft), 409, "API_REQUEST_TEMPLATE_REVISION_IMMUTABLE");
        assertProblem(send("PUT", "/api/v1/config/user/model-config", json.writeValueAsString(Map.of("templates", "[]"))),
                409, "API_REQUEST_TEMPLATE_REVISION_IMMUTABLE");
    }

    @Test
    void embeddingTemplateCanExistInLibraryWithoutEnteringTheChatDomain() throws Exception {
        var embedding = json.createObjectNode().put("id", UUID.randomUUID().toString()).put("version", 1)
                .put("name", "Embedding copy").put("description", "isolated")
                .put("apiTypeId", "dashscope-multimodal-embedding").put("apiTypeVersion", 1)
                .put("bodySource", "{\"model\":\"${xh.model}\",\"input\":{\"contents\":[{\"text\":\"${xh.user_input}\"}]},"
                        + "\"parameters\":{\"dimension\":1024}}")
                .put("status", "draft");
        assertEquals(200, putTemplate(embedding).statusCode(), "the template domain is no longer chat-only");
        var read = json.readTree(json.readTree(send("GET",
                "/api/v1/config/model-config?layer=user", null).body()).path("templates").asText());
        assertEquals("dashscope-multimodal-embedding", read.get(0).path("apiTypeId").asText());
        assertEquals("draft", read.get(0).path("status").asText());
    }

    @Test
    void independentValidatorRejectsDuplicateKeysConflictsAndWrongPositionsWithoutWrites() throws Exception {
        for (String body : java.util.List.of(
                "{\"model\":\"${xh.model}\",\"model\":\"literal\",\"messages\":[]}",
                "{\"model\":\"literal\",\"messages\":[]}",
                "{\"model\":\"${xh.model}\",\"messages\":[],\"tools\":[{\"name\":\"forged\"}]}",
                "{\"model\":\"${xh.model}\",\"messages\":[{\"${xh.user_input}\":\"x\"}]}",
                "{\"model\":\"${xh.model}\",\"messages\":[\"prefix ${xh.conversation_history}\"]}",
                "{\"model\":\"${xh.model}\",\"messages\":[\"${xh.user_input\"]}")) {
            var response = send("POST", "/api/v1/api-input-types/openai-chat-completions/versions/1/validate",
                    json.writeValueAsString(Map.of("bodySource", body)));
            assertEquals(200, response.statusCode());
            assertEquals(false, json.readTree(response.body()).path("valid").asBoolean());
            assertTrue(json.readTree(response.body()).path("diagnostics").size() > 0);
        }
        var response = send("POST", "/api/v1/api-input-types/openai-chat-completions/versions/1/validate",
                json.writeValueAsString(Map.of("bodySource", "{\"model\":\"${xh.model}\",\"messages\":[\"${other.literal}\",\"$${xh.unknown}\"]}")));
        assertEquals(200, response.statusCode());
        assertEquals(true, json.readTree(response.body()).path("valid").asBoolean());
    }

    @Test
    void embeddingValidatorAcceptsCopyableObjectsAndRejectsInvalidBodies() throws Exception {
        String bodySource = "{\"model\":\"${xh.model}\",\"input\":\"${xh.user_input}\"}";
        var valid = send("POST", "/api/v1/api-input-types/openai-embeddings/versions/1/validate",
                json.writeValueAsString(Map.of("bodySource", bodySource)));
        assertEquals(200, valid.statusCode(), valid.body());
        JsonNode result = json.readTree(valid.body());
        assertTrue(result.path("valid").asBoolean(), valid.body());
        assertEquals(0, result.path("diagnostics").size());

        var malformed = send("POST", "/api/v1/api-input-types/openai-embeddings/versions/1/validate",
                json.writeValueAsString(Map.of("bodySource", "{\"input\":")));
        assertEquals(200, malformed.statusCode(), malformed.body());
        assertEquals(false, json.readTree(malformed.body()).path("valid").asBoolean());
        assertEquals("INVALID_JSON",
                json.readTree(malformed.body()).path("diagnostics").get(0).path("code").asText());

        var nonObject = send("POST", "/api/v1/api-input-types/openai-embeddings/versions/1/validate",
                json.writeValueAsString(Map.of("bodySource", "[]")));
        assertEquals(200, nonObject.statusCode(), nonObject.body());
        assertEquals(false, json.readTree(nonObject.body()).path("valid").asBoolean());
        assertEquals("INVALID_REQUEST_SHAPE",
                json.readTree(nonObject.body()).path("diagnostics").get(0).path("code").asText());

        var duplicateKey = send("POST", "/api/v1/api-input-types/openai-embeddings/versions/1/validate",
                json.writeValueAsString(Map.of("bodySource", "{\"input\":\"one\",\"input\":\"two\"}")));
        assertEquals(200, duplicateKey.statusCode(), duplicateKey.body());
        assertEquals(false, json.readTree(duplicateKey.body()).path("valid").asBoolean());
        assertEquals("INVALID_JSON",
                json.readTree(duplicateKey.body()).path("diagnostics").get(0).path("code").asText());

        var copy = json.createObjectNode().put("id", UUID.randomUUID().toString()).put("version", 1)
                .put("name", "OpenAI embeddings copy").put("description", "copied built-in")
                .put("apiTypeId", "openai-embeddings").put("apiTypeVersion", 1)
                .put("bodySource", bodySource).put("status", "published");
        assertEquals(200, putTemplate(copy).statusCode(), "a valid embedding copy should persist");
    }

    @Test
    void invalidIdentifiersAre400AndGenericDeleteCannotBypassPublicationGuard() throws Exception {
        var invalid = json.createObjectNode().put("id", "invalid-uuid").put("version", 1).put("name", "Invalid")
                .put("apiTypeId", "openai-chat-completions").put("apiTypeVersion", 1).put("bodySource", "{}").put("status", "draft");
        assertProblem(putTemplate(invalid), 400, "INVALID_REQUEST");
        assertProblem(send("PUT", "/api/v1/config/user/model-config",
                json.writeValueAsString(Map.of("providerModelBindings", "{\"invalid-id\":{}}"))), 400, "INVALID_REQUEST");
        CpApiException failure = assertThrows(CpApiException.class, () -> config.deleteKey("user", ApiRequestTemplateService.DOMAIN,
                "templates", "test", UUID.fromString(userId), null));
        assertEquals("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE", failure.getCode());
    }

    // ------------------------------------------------------------------
    // PLAN-0505: delete-impact preview, session blocking, cascade cleanup
    // ------------------------------------------------------------------

    @Test
    void deleteImpactPreviewsAndDeleteCascadesReferencesAcrossScopes() throws Exception {
        JsonNode connection = createConnection("custom-openai-compatible", "USER", "cascade", "manual",
                java.util.List.of("m1", "m2"), null, null, "https://provider.invalid/v1", "isolated-test-only");
        String id = connection.path("id").asText();
        JsonNode definitions = json.readTree(json.readTree(send("GET",
                "/api/v1/config/model-config?layer=instance", null).body()).path("templates").asText());
        JsonNode openai = null;
        for (JsonNode definition : definitions) {
            if (definition.path("apiTypeId").asText().equals("openai-chat-completions")) {
                openai = ref(definition);
            }
        }
        assertNotNull(openai);

        // User-layer bindings for the owner plus a second user's row (seeded
        // directly: the token workspace claim is JWT-bound).
        var inner = json.createObjectNode();
        inner.set("m1", openai);
        inner.set("m2", openai);
        var models = json.createObjectNode();
        models.set(id, inner);
        assertEquals(200, send("PUT", "/api/v1/config/user/model-config",
                json.writeValueAsString(Map.of("providerModelBindings", models.toString()))).statusCode());
        var second = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest("plan0505-b-" + UUID.randomUUID() + "@test.com", TestDataFactory.PASSWORD, "Plan 0505 B"),
                AuthResponse.class);
        assertEquals(201, second.getStatusCode().value());
        String userB = second.getBody().getUser().getId();
        var innerB = json.createObjectNode();
        innerB.set("m1", openai);
        var modelsB = json.createObjectNode();
        modelsB.set(id, innerB);
        upsertUserConfig(userB, "providerModelBindings", modelsB.toString());

        // Owner-layer connectionDefaultTemplates entry via the dedicated writer
        // (PATCH connectionDefaultTemplateRef; same API type, so no CAS change).
        var patch = json.createObjectNode().put("expectedRevision", connection.path("revision").asLong());
        patch.set("connectionDefaultTemplateRef", openai);
        assertEquals(200, send("PATCH", "/api/v1/provider-connections/" + id, patch.toString()).statusCode());

        // A profile row pointing at this connection (user layer, 0504 shape).
        var profile = json.createObjectNode().put("providerId", "custom-openai-compatible")
                .put("connectionKey", "cascade").put("model", "m1");
        upsertUserConfig(userId, "profile", profile.toString());
        // A malformed profile row must be skipped, not counted nor blocking.
        upsertUserConfig(userB, "profile", "not-json");

        var preview = send("GET", "/api/v1/provider-connections/" + id + "/delete-impact", null);
        assertEquals(200, preview.statusCode(), preview.body());
        JsonNode impact = json.readTree(preview.body());
        assertEquals(3, impact.path("bindingCount").asInt(), preview.body());
        assertEquals(2, impact.path("bindingUserScopes").asInt(), preview.body());
        assertTrue(impact.path("defaultTemplateRef").asBoolean(), preview.body());
        assertEquals(1, impact.path("profileCount").asInt(), preview.body());
        assertEquals(0, impact.path("sessionCount").asInt(), preview.body());
        assertFalse(impact.path("blocked").asBoolean(), preview.body());

        // V2 baseline: the templates key must stay byte-identical across the
        // delete (I1). Builtins are code-derived, so seed a user-layer draft
        // templates row and snapshot every templates row before the DELETE.
        var draft = json.createObjectNode().put("id", UUID.randomUUID().toString()).put("version", 1)
                .put("name", "V2 Byte Identity").put("description", "isolated")
                .put("apiTypeId", "openai-chat-completions")
                .put("apiTypeVersion", 1).put("bodySource", "{\"model\":\"${xh.model}\"}").put("status", "draft");
        assertEquals(200, send("PUT", "/api/v1/config/user/model-config",
                json.writeValueAsString(Map.of("templates", json.writeValueAsString(json.createArrayNode().add(draft)))))
                .statusCode());
        var templatesBefore = jdbc.queryForList(
                "SELECT id, config_value FROM config WHERE config_key = 'templates'");
        assertFalse(templatesBefore.isEmpty(), "user templates rows must exist as baseline");

        assertEquals(204, send("DELETE", "/api/v1/provider-connections/" + id, null).statusCode(),
                "a connection without session references deletes cleanly");

        // V1: all references are gone after the delete, including the second
        // user's row; the malformed profile row survives (skipped, not owned).
        assertEquals(1, countConfigRows("model-config", "not-json"),
                "malformed profile rows are left for their owner to fix");
        assertTrue(connections.findById(UUID.fromString(id)).isEmpty());
        // V2: templates are byte-identical after the delete (I1).
        for (var before : templatesBefore) {
            var after = jdbc.queryForObject(
                    "SELECT config_value FROM config WHERE id = ?::uuid",
                    String.class, before.get("id"));
            assertEquals(before.get("config_value"), after,
                    "templates row " + before.get("id") + " must be byte-identical after delete");
        }
        var auditRows = jdbc.queryForList(
                "SELECT to_status FROM provider_connection_audit WHERE provider_connection_id = ?::uuid AND action = 'DELETED'",
                id);
        assertEquals(1, auditRows.size());
    }

    @Test
    void sameKeyProfileRowsOfOtherUsersSurviveTheDelete() throws Exception {
        // PLAN-0505 review fix #1 (decision #1 supersede): connectionKey is
        // unique per owner, so another user's same-key profile resolves to
        // THEIR own connection and must survive this connection's delete.
        JsonNode connection = createConnection("custom-openai-compatible", "USER", "shared-key", "manual",
                java.util.List.of("m1"), null, null, "https://provider.invalid/v1", "isolated-test-only");
        String id = connection.path("id").asText();

        // A second user with their own same-key connection + profile row.
        var second = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest("plan0505-c-" + UUID.randomUUID() + "@test.com", TestDataFactory.PASSWORD, "Plan 0505 C"),
                AuthResponse.class);
        assertEquals(201, second.getStatusCode().value());
        String userB = second.getBody().getUser().getId();
        // PLAN-0614: register no longer creates a workspace; the second account creates its own.
        String secondWorkspaceId = workspaceFixture
                .createOwnedWorkspace("Template HTTP second workspace", userB).getId().toString();
        var connectionB = createConnectionAs(second.getBody().getAccessToken(), secondWorkspaceId,
                "custom-openai-compatible", "USER", "shared-key", "manual",
                java.util.List.of("m1"), null, null, "https://provider.invalid/v1", "isolated-test-only");
        assertNotNull(connectionB.path("id").asText());
        var profileB = json.createObjectNode().put("providerId", "custom-openai-compatible")
                .put("connectionKey", "shared-key").put("model", "m1");
        upsertUserConfig(userB, "profile", profileB.toString());

        // The deleting user's own profile row (must be cascaded away).
        var profileA = json.createObjectNode().put("providerId", "custom-openai-compatible")
                .put("connectionKey", "shared-key").put("model", "m1");
        upsertUserConfig(userId, "profile", profileA.toString());

        // Preview must count only the owner's own profile row.
        var preview = send("GET", "/api/v1/provider-connections/" + id + "/delete-impact", null);
        assertEquals(200, preview.statusCode(), preview.body());
        assertEquals(1, json.readTree(preview.body()).path("profileCount").asInt(), preview.body());

        assertEquals(204, send("DELETE", "/api/v1/provider-connections/" + id, null).statusCode());

        // User B's same-key profile row must survive; user A's row is gone.
        assertEquals(1, countUserProfiles(userB), "other user's same-key profile must survive");
        assertEquals(0, countUserProfiles(userId), "the owner's profile row is cascaded away");
        // The preview must have never exposed user B's row either.
        assertTrue(connections.findById(UUID.fromString(id)).isEmpty());
    }

    private int countUserProfiles(String ownerUserId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM config WHERE layer = 'user' AND domain = 'model-config' "
                        + "AND config_key = 'profile' AND user_id = ?::uuid",
                Integer.class, ownerUserId);
    }

    @Test
    void deleteIsBlockedWithSessionCountAndPreviewReportsBlocked() throws Exception {
        JsonNode connection = createConnection("custom-openai-compatible", "USER", "blocked", "manual",
                java.util.List.of("m1"), null, null, "https://provider.invalid/v1", "isolated-test-only");
        String id = connection.path("id").asText();
        Session pinned = new Session(workspaceId, userId, "Blocked delete");
        pinned.setId(UUID.randomUUID());
        pinned.setProviderConnectionId(id);
        sessions.saveAndFlush(pinned);
        // A delete-requested (awaiting deletion) session still counts: fail-closed.
        Session pending = new Session(workspaceId, userId, "Pending delete");
        pending.setId(UUID.randomUUID());
        pending.setProviderConnectionId(id);
        pending.setDeleteRequestedAt(java.time.Instant.now());
        sessions.saveAndFlush(pending);

        var preview = send("GET", "/api/v1/provider-connections/" + id + "/delete-impact", null);
        assertEquals(200, preview.statusCode(), preview.body());
        JsonNode impact = json.readTree(preview.body());
        assertEquals(2, impact.path("sessionCount").asInt(), preview.body());
        assertTrue(impact.path("blocked").asBoolean(), preview.body());

        var response = send("DELETE", "/api/v1/provider-connections/" + id, null);
        assertEquals(409, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("application/problem+json"));
        JsonNode problem = json.readTree(response.body());
        assertEquals("CONNECTION_IN_USE", problem.path("code").asText());
        assertEquals(2, problem.path("sessionCount").asInt(), response.body());
        assertEquals(id, problem.path("connectionId").asText());
        assertTrue(connections.findById(UUID.fromString(id)).isPresent(),
                "a blocked connection must not be deleted");

        // V3: other connections are untouched by the blocked delete attempt.
        JsonNode other = createConnection("custom-openai-compatible", "USER", "other", "manual",
                java.util.List.of("m1"), null, null, "https://provider.invalid/v1", "isolated-test-only");
        assertTrue(connections.findById(UUID.fromString(other.path("id").asText())).isPresent());
    }

    private int countConfigRows(String domain, String valueFragment) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM config WHERE domain = ? AND config_value LIKE ?",
                Integer.class, domain, "%" + valueFragment + "%");
    }

    @Test
    void schemaAndEntityKeepUnboundSessionUnboundOnOrdinaryUpdate() {
        Session session = new Session(workspaceId, userId, "Unbound");
        session.setId(UUID.randomUUID());
        session = sessions.saveAndFlush(session);
        assertNull(session.getContextTemplateId());
        session.setTitle("Metadata only");
        session = sessions.saveAndFlush(session);
        assertNull(sessions.findById(session.getId()).orElseThrow().getContextTemplateVersion());
        Session unbound = session;
        CpApiException failure = assertThrows(CpApiException.class, () -> templates.admissionSnapshot(unbound));
        assertEquals("API_TYPE_REBIND_REQUIRED", failure.getCode());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE sessions SET context_template_layer = ? WHERE id = ?", "instance", unbound.getId()));
        assertNull(sessions.findById(unbound.getId()).orElseThrow().getContextTemplateLayer());
    }

    @Test
    void connectionTypeCasSerializesWritersAndAtomicallyClearsIncompatibleModelOverrides() throws Exception {
        // Test-only catalog fixture: production supported pairs remain frozen.
        var catalogDefinition = (tools.jackson.databind.node.ObjectNode) catalog.require("custom-openai-compatible");
        originalSupportedPairs = catalogDefinition.path("supportedApiTypes").deepCopy();
        var supported = (tools.jackson.databind.node.ArrayNode) catalogDefinition.path("supportedApiTypes");
        supported.add(json.createObjectNode().put("apiTypeId", "anthropic-messages").put("version", 1));
        var created = send("POST", "/api/v1/provider-connections", """
                {"providerId":"custom-openai-compatible","label":"Type CAS","scope":"USER",
                 "apiKey":"isolated-test-only","baseUrl":"https://provider.invalid/v1",
                 "modelDiscovery":"manual","manualModels":["manual-model"],"connectionKey":"type-cas"}
                """);
        assertEquals(201, created.statusCode(), created.body());
        JsonNode connection = json.readTree(created.body());
        String id = connection.path("id").asText();
        JsonNode definitions = json.readTree(json.readTree(send("GET",
                "/api/v1/config/model-config?layer=instance", null).body()).path("templates").asText());
        JsonNode openai = null;
        JsonNode anthropic = null;
        for (JsonNode definition : definitions) {
            if (definition.path("apiTypeId").asText().equals("openai-chat-completions")) {
                openai = ref(definition);
            }
            if (definition.path("apiTypeId").asText().equals("anthropic-messages")) {
                anthropic = ref(definition);
            }
        }
        assertNotNull(openai);
        assertNotNull(anthropic);
        var models = json.createObjectNode().set(id, json.createObjectNode().set("manual-model", openai));
        assertEquals(200, send("PUT", "/api/v1/config/user/model-config",
                json.writeValueAsString(Map.of("providerModelBindings", models.toString()))).statusCode());
        var patch = json.createObjectNode().put("apiTypeId", "anthropic-messages").put("apiTypeVersion", 1)
                .put("expectedRevision", connection.path("revision").asLong()).put("confirmedTypeChange", true);
        patch.set("connectionDefaultTemplateRef", anthropic);
        String body = patch.toString();
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> send("PATCH", "/api/v1/provider-connections/" + id, body));
            var second = executor.submit(() -> send("PATCH", "/api/v1/provider-connections/" + id, body));
            var results = java.util.List.of(first.get(30, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(30, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(java.util.List.of(200, 409), results.stream().map(HttpResponse::statusCode).sorted().toList(),
                    results.stream().map(HttpResponse::body).toList().toString());
            assertProblem(results.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow(),
                    409, "CONNECTION_REVISION_CHANGED");
        }
        JsonNode layer = json.readTree(send("GET", "/api/v1/config/model-config?layer=user", null).body());
        JsonNode storedModels = json.readTree(layer.path("providerModelBindings").asText());
        assertTrue(!storedModels.has(id) || storedModels.path(id).isEmpty());
        assertEquals(anthropic, json.readTree(layer.path("connectionDefaultTemplates").asText()).path(id));
        var updated = connections.findById(UUID.fromString(id)).orElseThrow();
        assertEquals("anthropic-messages", updated.getApiTypeId());
        assertEquals(connection.path("revision").asLong() + 1, updated.getRevision());
    }

    @Test
    void effectiveConnectionSetOverlaysSameKeyFallsBackToUserAndUnionsDistinctKeys() throws Exception {
        JsonNode userShared = createConnection("custom-openai-compatible", "USER", "shared", "manual",
                java.util.List.of("m1"), null, null, "https://provider.invalid/v1", "isolated-test-only");
        JsonNode workspaceShared = createConnection("custom-openai-compatible", "WORKSPACE", "shared", "manual",
                java.util.List.of("m1"), null, null, "https://provider.invalid/v1", "isolated-test-only");

        var effective = templates.effectiveConnections(userId, workspaceId, "custom-openai-compatible");
        assertEquals(1, effective.size());
        assertEquals("WORKSPACE", effective.get(0).getOwnerType());
        assertEquals(workspaceShared.path("id").asText(), effective.get(0).getId().toString());

        var disable = json.createObjectNode().put("enabled", false)
                .put("expectedRevision", workspaceShared.path("revision").asLong());
        assertEquals(200, send("PATCH", "/api/v1/provider-connections/" + workspaceShared.path("id").asText(),
                disable.toString()).statusCode());
        effective = templates.effectiveConnections(userId, workspaceId, "custom-openai-compatible");
        assertEquals(1, effective.size());
        assertEquals("USER", effective.get(0).getOwnerType());
        assertEquals(userShared.path("id").asText(), effective.get(0).getId().toString());

        createConnection("custom-openai-compatible", "USER", "solo", "manual", java.util.List.of("m1"),
                null, null, "https://provider.invalid/v1", "isolated-test-only");
        createConnection("dashscope-qwen", "USER", "emb", "manual",
                java.util.List.of("tongyi-embedding-vision-flash-2026-03-06"),
                "dashscope-multimodal-embedding", 1, null, "isolated-test-only");
        effective = templates.effectiveConnections(userId, workspaceId, "custom-openai-compatible");
        assertEquals(java.util.List.of("shared", "solo"),
                effective.stream().map(com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection::getConnectionKey).toList(),
                "the embedding connection must stay out of the Chat slot set");
        assertTrue(templates.effectiveConnections(userId, workspaceId, "openai").isEmpty());
    }

    @Test
    void instanceConnectionIsTheLastFallbackCandidate() throws Exception {
        var instance = new com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection();
        instance.setId(UUID.randomUUID());
        instance.setOwnerType(com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection.OWNER_INSTANCE);
        instance.setOwnerId(identity.ownerId());
        instance.setProviderId("custom-openai-compatible");
        instance.setLabel("Inst Fallback");
        instance.setConnectionKey("inst-fallback");
        instance.setApiTypeId("openai-chat-completions");
        instance.setApiTypeVersion(1);
        instance.setEnabled(true);
        instance.setStatus(com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection.STATUS_READY);
        instance.setRevision(1L);
        connections.save(instance);

        assertEquals(java.util.List.of("inst-fallback"),
                templates.effectiveConnections(userId, workspaceId, "custom-openai-compatible").stream()
                        .map(com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection::getConnectionKey).toList(),
                "with no USER/WORKSPACE chat candidate the shared INSTANCE connection is usable");

        createConnection("custom-openai-compatible", "USER", "own-chat", "manual",
                java.util.List.of("m1"), null, null, "https://provider.invalid/v1", "isolated-test-only");
        assertEquals(java.util.List.of("own-chat"),
                templates.effectiveConnections(userId, workspaceId, "custom-openai-compatible").stream()
                        .map(com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection::getConnectionKey).toList(),
                "a USER candidate demotes the INSTANCE fallback out of the slot set");
    }

    @Test
    void credentialKeysAreRejectedAndImpactPreviewMatchesCrossScopeRemovals() throws Exception {
        for (String body : java.util.List.of(
                "{\"model\":\"${xh.model}\",\"messages\":[\"${xh.user_input}\"],\"apiKey\":\"leak\"}",
                "{\"model\":\"${xh.model}\",\"messages\":[\"${xh.user_input}\"],\"authorization\":\"Bearer leak\"}",
                "{\"model\":\"${xh.model}\",\"messages\":[\"${xh.user_input}\"],\"baseurl\":\"https://evil.invalid\"}")) {
            var response = send("POST", "/api/v1/api-input-types/openai-chat-completions/versions/1/validate",
                    json.writeValueAsString(Map.of("bodySource", body)));
            assertEquals(200, response.statusCode());
            assertEquals(false, json.readTree(response.body()).path("valid").asBoolean(), body);
        }

        var catalogDefinition = (tools.jackson.databind.node.ObjectNode) catalog.require("custom-openai-compatible");
        originalSupportedPairs = catalogDefinition.path("supportedApiTypes").deepCopy();
        ((tools.jackson.databind.node.ArrayNode) catalogDefinition.path("supportedApiTypes"))
                .add(json.createObjectNode().put("apiTypeId", "anthropic-messages").put("version", 1));

        String material = "credential-material-" + UUID.randomUUID();
        JsonNode connection = createConnection("custom-openai-compatible", "WORKSPACE", "impact", "manual",
                java.util.List.of("m1", "m2"), null, null, "https://provider.invalid/v1", material);
        String id = connection.path("id").asText();
        JsonNode definitions = json.readTree(json.readTree(send("GET",
                "/api/v1/config/model-config?layer=instance", null).body()).path("templates").asText());
        JsonNode openai = null;
        JsonNode anthropic = null;
        for (JsonNode definition : definitions) {
            if (definition.path("apiTypeId").asText().equals("openai-chat-completions")) {
                openai = ref(definition);
            }
            if (definition.path("apiTypeId").asText().equals("anthropic-messages")) {
                anthropic = ref(definition);
            }
        }
        assertNotNull(openai);
        assertNotNull(anthropic);

        var innerA = json.createObjectNode();
        innerA.set("m1", openai);
        innerA.set("m2", openai);
        var modelsA = json.createObjectNode();
        modelsA.set(id, innerA);
        assertEquals(200, send("PUT", "/api/v1/config/user/model-config",
                json.writeValueAsString(Map.of("providerModelBindings", modelsA.toString()))).statusCode());

        var second = restClient.postForEntity(url("/api/v1/auth/register"),
                new RegisterRequest("template-http-b-" + UUID.randomUUID() + "@test.com", TestDataFactory.PASSWORD, "Template HTTP B"),
                AuthResponse.class);
        assertEquals(201, second.getStatusCode().value());
        assertNotNull(second.getBody());
        String userB = second.getBody().getUser().getId();
        // A second user-scope row for the same connection (the user-scope write
        // path itself is exercised by the request above; the token workspace
        // claim is JWT-bound, so a second scope is seeded directly).
        var innerB = json.createObjectNode();
        innerB.set("m1", openai);
        var modelsB = json.createObjectNode();
        modelsB.set(id, innerB);
        upsertUserConfig(userB, "providerModelBindings", modelsB.toString());

        Session pinned = new Session(workspaceId, userId, "Rebind count");
        pinned.setId(UUID.randomUUID());
        pinned.setProviderConnectionId(id);
        sessions.saveAndFlush(pinned);

        var preview = send("GET", "/api/v1/provider-connections/" + id
                + "/api-type-change-impact?apiTypeId=anthropic-messages&version=1", null);
        assertEquals(200, preview.statusCode(), preview.body());
        JsonNode impact = json.readTree(preview.body());
        assertEquals(3, impact.path("incompatibleOverrides").get(0).path("count").asInt(), preview.body());
        assertEquals(1, impact.path("sessionRebindCount").asInt(), preview.body());

        var patch = json.createObjectNode().put("apiTypeId", "anthropic-messages").put("apiTypeVersion", 1)
                .put("expectedRevision", connection.path("revision").asLong()).put("confirmedTypeChange", true);
        patch.set("connectionDefaultTemplateRef", anthropic);
        assertEquals(200, send("PATCH", "/api/v1/provider-connections/" + id, patch.toString()).statusCode());
        assertEquals(0, bindingCount(token, id));
        Integer remainingB = jdbc.queryForObject(
                "SELECT count(*) FROM config WHERE layer='user' AND domain='model-config' "
                        + "AND user_id = ? AND config_value LIKE ?",
                Integer.class, UUID.fromString(userB), "%" + id + "%");
        assertEquals(0, remainingB, "the second user scope must lose its overrides too");

        Integer leaked = jdbc.queryForObject(
                "SELECT count(*) FROM config WHERE domain='model-config' AND config_value LIKE ?",
                Integer.class, "%" + material + "%");
        assertEquals(0, leaked, "credential material must never reach the template config domain");
    }

    @Test
    void catalogWildcardLeaseEnumeratesManualConnectionsWithoutModelRegistration() throws Exception {
        JsonNode connection = createConnection("custom-openai-compatible", "USER", "catalog", "manual",
                java.util.List.of("m1"), null, null, "https://provider.invalid/v1", "isolated-test-only");
        String connectionId = connection.path("id").asText();
        long revision = connection.path("revision").asLong();

        var lease = leases.issue(userId, workspaceId, null, null, connectionId, "custom-openai-compatible", "*");
        assertNotNull(lease.token());
        var grant = leases.redeem(new ProviderCredentialLeaseService.RedeemRequest(
                lease.token(), null, connectionId, "custom-openai-compatible", "*", revision));
        assertEquals("manual", grant.modelDiscovery());
        assertEquals(java.util.List.of("m1"), grant.manualModels());
        assertNotNull(grant.apiKey());

        CpApiException failure = assertThrows(CpApiException.class, () -> leases.issue(
                userId, workspaceId, null, null, connectionId, "custom-openai-compatible", "not-registered"));
        assertEquals("INVALID_REQUEST", failure.getCode());
    }

    private JsonNode createConnection(String provider, String scope, String key, String discovery,
                                      java.util.List<String> models, String apiTypeId, Integer apiTypeVersion,
                                      String baseUrl, String apiKey) throws Exception {
        var node = json.createObjectNode().put("providerId", provider).put("label", "T3.2 " + key).put("scope", scope)
                .put("apiKey", apiKey).put("modelDiscovery", discovery).put("connectionKey", key);
        node.set("manualModels", json.valueToTree(models));
        if (baseUrl != null) {
            node.put("baseUrl", baseUrl);
        }
        if (apiTypeId != null) {
            node.put("apiTypeId", apiTypeId).put("apiTypeVersion", apiTypeVersion);
        }
        var created = send("POST", "/api/v1/provider-connections", node.toString());
        assertEquals(201, created.statusCode(), created.body());
        JsonNode connection = json.readTree(created.body());
        var verified = send("POST", "/api/v1/provider-connections/" + connection.path("id").asText() + "/verify", null);
        assertEquals(200, verified.statusCode(), verified.body());
        return json.readTree(verified.body()).path("connection");
    }

    private JsonNode createConnectionAs(String bearer, String workspace, String provider, String scope, String key,
                                        String discovery, java.util.List<String> models, String apiTypeId,
                                        Integer apiTypeVersion, String baseUrl, String apiKey) throws Exception {
        var node = json.createObjectNode().put("providerId", provider).put("label", "T3.2 " + key).put("scope", scope)
                .put("apiKey", apiKey).put("modelDiscovery", discovery).put("connectionKey", key);
        node.set("manualModels", json.valueToTree(models));
        if (baseUrl != null) {
            node.put("baseUrl", baseUrl);
        }
        if (apiTypeId != null) {
            node.put("apiTypeId", apiTypeId).put("apiTypeVersion", apiTypeVersion);
        }
        var created = sendAs(bearer, workspace, "POST", "/api/v1/provider-connections", node.toString());
        assertEquals(201, created.statusCode(), created.body());
        return json.readTree(created.body());
    }

    private int bindingCount(String bearer, String connectionId) throws Exception {
        var layer = json.readTree(sendAs(bearer, workspaceId, "GET",
                "/api/v1/config/model-config?layer=user", null).body());
        JsonNode node = json.readTree(layer.path("providerModelBindings").asText()).path(connectionId);
        return node.isObject() ? node.size() : 0;
    }

    private JsonNode ref(JsonNode definition) {
        return json.createObjectNode().put("layer", "instance").put("templateId", definition.path("id").asText())
                .put("version", definition.path("version").asInt());
    }

    private HttpResponse<String> putTemplate(JsonNode template) throws Exception {
        return send("PUT", "/api/v1/config/user/model-config",
                json.writeValueAsString(Map.of("templates", json.createArrayNode().add(template).toString())));
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        return sendAs(token, workspaceId, method, path, body);
    }

    private HttpResponse<String> sendAs(String bearer, String workspace, String method, String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url(path))).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + bearer).header("X-Workspace-Id", workspace)
                .header("Content-Type", "application/json").header("X-Request-Id", "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private void assertProblem(HttpResponse<String> response, int status, String code) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(code, json.readTree(response.body()).path("code").asText());
        assertEquals("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                json.readTree(response.body()).path("requestId").asText());
        assertEquals("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                response.headers().firstValue("X-Request-Id").orElseThrow());
    }

    /** Registration seeds user-scope config rows, so fixture writes must upsert, not insert. */
    private void upsertUserConfig(String user, String key, String value) {
        jdbc.update("INSERT INTO config (id, layer, domain, config_key, config_value, user_id,"
                        + " updated_at, created_at) VALUES (?, 'user', 'model-config', ?, ?, ?, now(), now())"
                        + " ON CONFLICT (user_id, domain, config_key) WHERE layer = 'user'"
                        + " DO UPDATE SET config_value = EXCLUDED.config_value, updated_at = now()",
                UUID.randomUUID(), key, value, UUID.fromString(user));
    }

}
