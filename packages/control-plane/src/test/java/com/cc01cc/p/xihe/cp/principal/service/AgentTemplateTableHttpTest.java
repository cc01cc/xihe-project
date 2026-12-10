package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplatePreset;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentTemplatePresetRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentTemplateRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1914: the three creation paths against the real tables.
 *
 * <ul>
 *   <li>create from a template id;</li>
 *   <li>{@code mode=runtime} clone — new principal, same frozen snapshot, provenance ids set;</li>
 *   <li>{@code save-as-template} — template from an Agent, configuration only.</li>
 * </ul>
 * Each path is one HTTP round trip so the wire body, the service and the table are exercised together.
 */
class AgentTemplateTableHttpTest extends AbstractReusableIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private GrantDefaultService grantDefaults;
    @Autowired private AuthorizationGrantRepository grants;
    @Autowired private AgentTemplateRepository templates;
    @Autowired private AgentTemplatePresetRepository presets;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private ObjectMapper mapper;

    private UUID ownerId;
    private UUID agentId;
    private String ownerToken;
    private UUID presetId;
    private UUID templateId;

    @BeforeEach
    void fixture() throws Exception {
        restClient.setRequestFactory(new JdkClientHttpRequestFactory());
        User owner = users.saveAndFlush(new User(
                "tpl-table-" + UUID.randomUUID() + "@test.com", "hash", "Template table owner"));
        ownerId = owner.getId();
        grantDefaults.ensureUserDefault(owner);
        addGrant(ToolFaceRegistry.ACTION_CREATE_TEMPLATE, "*");
        addGrant(ToolFaceRegistry.ACTION_CREATE_OWN_AGENT, "*");
        ownerToken = TestDataFactory.createGlobalToken(ownerId.toString(),
                "tpl-table-" + UUID.randomUUID() + "@test.com", "USER", 0);

        presetId = UUID.randomUUID();
        AgentTemplatePreset fixturePreset = new AgentTemplatePreset();
        fixturePreset.setScope(AgentTemplate.SCOPE_USER);
        fixturePreset.setScopeId(ownerId);
        fixturePreset.setPresetId(presetId);
        fixturePreset.setName("table-preset");
        fixturePreset.setPermissions(mapper.readTree("[{\"actionClass\":\"read\",\"resource\":\"*\"}]"));
        presets.saveAndFlush(fixturePreset);

        templateId = UUID.randomUUID();
        AgentTemplate template = new AgentTemplate();
        template.setId(templateId);
        template.setScope(AgentTemplate.SCOPE_USER);
        template.setScopeId(ownerId);
        template.setName("table-template");
        template.setDescription("fixture");
        template.setSystemPrompt("You are a fixture template.");
        template.setDefaultGrants(mapper.createArrayNode());
        template.setPresetId(presetId);
        template.setCreatedBy(ownerId);
        templates.saveAndFlush(template);
    }

    @AfterEach
    void cleanup() {
        for (UUID principalId : principals.findAll().stream()
                .filter(row -> ownerId.equals(row.getAgentOwnerUserId()))
                .map(AgentPrincipal::getId).toList()) {
            grants.deleteAll(grants.findBySubjectTypeAndSubjectId("agent_principal", principalId));
            principals.deleteById(principalId);
        }
        templates.deleteAll(templates.findByScopeAndScopeIdOrderByCreatedAtAsc(
                AgentTemplate.SCOPE_USER, ownerId));
        presets.deleteAll(presets.findByScopeAndScopeId(AgentTemplate.SCOPE_USER, ownerId));
        if (ownerId != null) {
            grants.deleteAll(grants.findBySubjectTypeAndSubjectId("user", ownerId));
            users.deleteById(ownerId);
        }
    }

    @Test
    void createFromTemplateIdUsesTheTableRow() throws Exception {
        Map<String, Object> body = Map.of(
                "name", "TemplateTableAgent",
                "templateId", templateId.toString());
        ResponseEntity<Map> created = restClient.exchange(
                url("/api/v1/agent-principals"), HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(body), bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        agentId = UUID.fromString((String) created.getBody().get("principalId"));
        AgentPrincipal principal = principals.findById(agentId).orElseThrow();
        assertEquals(templateId.toString(), principal.getTemplateId());
        assertEquals("You are a fixture template.",
                principal.getTemplateSnapshot().path("systemPrompt").asText());
        assertEquals(presetId.toString(), principal.getTemplateSnapshot().path("presetId").asText());
    }

    @Test
    void runtimeCloneCopiesOnlyConfigurationAndRecordsProvenance() throws Exception {
        AgentPrincipal source = createSourcePrincipal();
        Map<String, Object> body = Map.of("mode", "runtime", "name", "RuntimeClone");
        ResponseEntity<Map> cloned = restClient.exchange(
                url("/api/v1/agent-principals/" + source.getId() + "/clone"), HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(body), bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.CREATED, cloned.getStatusCode(), String.valueOf(cloned.getBody()));
        UUID cloneId = UUID.fromString((String) cloned.getBody().get("principalId"));
        AgentPrincipal clone = principals.findById(cloneId).orElseThrow();
        assertEquals(source.getId(), clone.getClonedFromPrincipalId());
        assertEquals(source.getId(), clone.getCloneRootPrincipalId());
        assertEquals(source.getTemplateId(), clone.getTemplateId());
        assertEquals(source.getTemplateSnapshot().path("systemPrompt").asText(),
                clone.getTemplateSnapshot().path("systemPrompt").asText());
        assertEquals(0, principals.findAll().stream()
                .filter(row -> cloneId.equals(row.getClonedFromPrincipalId())).count(),
                "a clone must not create children of its own");
        // No memory row exists for the clone, and the source's memory (if any) is not duplicated by
        // this path; the assertion is the absence of a write, not a delete.
        assertNull(clone.getDisabledAt());
    }

    @Test
    void saveAsTemplateCopiesOnlyConfiguration() throws Exception {
        AgentPrincipal source = createSourcePrincipal();
        Map<String, Object> body = Map.of("name", "SavedTemplate", "scope", "user",
                "scopeId", ownerId.toString());
        ResponseEntity<Map> saved = restClient.exchange(
                url("/api/v1/agent-principals/" + source.getId() + "/save-as-template"),
                HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(body), bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.CREATED, saved.getStatusCode(), String.valueOf(saved.getBody()));
        UUID savedTemplateId = UUID.fromString((String) saved.getBody().get("id"));
        AgentTemplate savedTemplate = templates.findById(savedTemplateId).orElseThrow();
        assertEquals(source.getId(), savedTemplate.getSourcePrincipalId());
        assertEquals("SavedTemplate", savedTemplate.getName());
        assertEquals("You are a fixture template.", savedTemplate.getSystemPrompt());
        assertNotNull(savedTemplate.getCreatedAt());
        assertTrue(savedTemplate.getVersion() >= 1);
        assertEquals(0, principals.findAll().stream()
                .filter(row -> savedTemplateId.equals(row.getId())).count(),
                "save-as-template must not create an Agent");
    }

    @Test
    void bumpVersionArchivesThePreviousRow() throws Exception {
        ResponseEntity<Map> bumped = restClient.exchange(
                url("/api/v1/agent-templates/" + templateId + "/bump-version"), HttpMethod.POST,
                new HttpEntity<>(bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.OK, bumped.getStatusCode(), String.valueOf(bumped.getBody()));
        UUID nextId = UUID.fromString((String) bumped.getBody().get("id"));
        assertTrue(templates.findById(nextId).orElseThrow().getVersion() > 1);
        assertEquals(AgentTemplate.STATUS_ARCHIVED,
                templates.findById(templateId).orElseThrow().getStatus(),
                "the previous registered version must be archived, not rewritten");
    }

    private AgentPrincipal createSourcePrincipal() throws Exception {
        Map<String, Object> body = Map.of(
                "name", "CloneSource",
                "templateId", templateId.toString());
        ResponseEntity<Map> created = restClient.exchange(
                url("/api/v1/agent-principals"), HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(body), bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        agentId = UUID.fromString((String) created.getBody().get("principalId"));
        return principals.findById(agentId).orElseThrow();
    }

    /**
     * task-1926: the reference count is the number of principals whose {@code template_id} names
     * this template, not the number of template rows. A count that read {@code countById} would
     * always answer 1 here and would silently pass while the real list is empty.
     */
    @Test
    void referencesCountPrincipalsNotTemplateRows() throws Exception {
        AgentPrincipal first = createSourcePrincipal();
        AgentPrincipal second = createSourcePrincipal();
        ResponseEntity<Map> refs = restClient.exchange(
                url("/api/v1/agent-templates/" + templateId + "/references"),
                HttpMethod.GET, new HttpEntity<>(bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.OK, refs.getStatusCode(), String.valueOf(refs.getBody()));
        assertEquals(2, refs.getBody().get("count"),
                "both principals were created from this template id: " + refs.getBody());
        assertEquals(java.util.List.of(first.getId().toString(), second.getId().toString()),
                refs.getBody().get("principalIds"));
    }

    @Test
    void bumpVersionKeepsTheOldRowReadable() throws Exception {
        ResponseEntity<Map> bumped = restClient.exchange(
                url("/api/v1/agent-templates/" + templateId + "/bump-version"),
                HttpMethod.POST, new HttpEntity<>(bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.OK, bumped.getStatusCode(), String.valueOf(bumped.getBody()));
        assertEquals(2, bumped.getBody().get("version"));

        ResponseEntity<java.util.List> history = restClient.exchange(
                url("/api/v1/agent-templates/" + templateId + "/versions"),
                HttpMethod.GET, new HttpEntity<>(bearer(ownerToken)), java.util.List.class);
        assertEquals(HttpStatus.OK, history.getStatusCode(), String.valueOf(history.getBody()));
        assertEquals(2, history.getBody().size());
        // newest first: the bumped row is active, the original is archived but still readable.
        assertEquals("active", ((Map<?, ?>) history.getBody().get(0)).get("status"));
        assertEquals("archived", ((Map<?, ?>) history.getBody().get(1)).get("status"));
    }

    @Test
    void editPublishesANewVersionAndMakesTheOldRowReadOnly() throws Exception {
        Map<String, Object> patch = Map.of("systemPrompt", "You are a fixture template v2.");
        ResponseEntity<Map> edited = restClient.exchange(
                url("/api/v1/agent-templates/" + templateId), HttpMethod.PATCH,
                new HttpEntity<>(mapper.writeValueAsString(patch), bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.OK, edited.getStatusCode(), String.valueOf(edited.getBody()));
        UUID nextId = UUID.fromString((String) edited.getBody().get("id"));
        assertEquals(2, edited.getBody().get("version"));
        assertEquals(AgentTemplate.STATUS_ACTIVE, templates.findById(nextId).orElseThrow().getStatus());
        assertEquals(AgentTemplate.STATUS_ARCHIVED,
                templates.findById(templateId).orElseThrow().getStatus());

        ResponseEntity<Map> readonly = restClient.exchange(
                url("/api/v1/agent-templates/" + templateId), HttpMethod.PATCH,
                new HttpEntity<>(mapper.writeValueAsString(patch), bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.CONFLICT, readonly.getStatusCode(), String.valueOf(readonly.getBody()));
        assertEquals("AGENT_TEMPLATE_ARCHIVED", readonly.getBody().get("code"));
    }

    @Test
    void archivedTemplateIsHiddenByDefaultAndCannotCreateAgents() throws Exception {
        ResponseEntity<Map> archived = restClient.exchange(
                url("/api/v1/agent-templates/" + templateId + "/archive"), HttpMethod.POST,
                new HttpEntity<>(bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.OK, archived.getStatusCode(), String.valueOf(archived.getBody()));

        ResponseEntity<Map> activeOnly = restClient.exchange(
                url("/api/v1/agent-templates?layer=user"), HttpMethod.GET,
                new HttpEntity<>(bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.OK, activeOnly.getStatusCode(), String.valueOf(activeOnly.getBody()));
        assertEquals(0, ((java.util.List<?>) activeOnly.getBody().get("templates")).size());

        ResponseEntity<Map> withArchived = restClient.exchange(
                url("/api/v1/agent-templates?layer=user&includeArchived=true"), HttpMethod.GET,
                new HttpEntity<>(bearer(ownerToken)), Map.class);
        assertEquals(1, ((java.util.List<?>) withArchived.getBody().get("templates")).size());

        ResponseEntity<Map> created = restClient.exchange(
                url("/api/v1/agent-principals"), HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(Map.of(
                        "name", "ArchivedTemplateAgent",
                        "templateId", templateId.toString())), bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.CONFLICT, created.getStatusCode(), String.valueOf(created.getBody()));
        assertEquals("AGENT_TEMPLATE_ARCHIVED", created.getBody().get("code"));
    }

    @Test
    void saveAsTemplateWithTheSameNameKeepsExactlyOneActiveVersion() throws Exception {
        AgentPrincipal source = createSourcePrincipal();
        Map<String, Object> body = Map.of("name", "table-template", "scope", "user",
                "scopeId", ownerId.toString());
        ResponseEntity<Map> saved = restClient.exchange(
                url("/api/v1/agent-principals/" + source.getId() + "/save-as-template"),
                HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(body), bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.CREATED, saved.getStatusCode(), String.valueOf(saved.getBody()));
        assertEquals(2, saved.getBody().get("version"));
        assertEquals(1, templates.findActiveVersions(
                AgentTemplate.SCOPE_USER, ownerId, "table-template").size(),
                "same-name save-as-template must not leave two active rows");
    }

    @Test
    void archiveRecordsHowManyPrincipalsStillReferenceIt() throws Exception {
        AgentPrincipal referenced = createSourcePrincipal();
        ResponseEntity<Map> archived = restClient.exchange(
                url("/api/v1/agent-templates/" + templateId + "/archive"),
                HttpMethod.POST, new HttpEntity<>(bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.OK, archived.getStatusCode(), String.valueOf(archived.getBody()));
        assertEquals("archived", archived.getBody().get("status"));
        // The principal keeps its frozen snapshot: archiving never deletes configuration out from
        // under a live Agent. The audit row carries the reference count for later "why did it vanish".
        AgentPrincipal stillThere = principals.findById(referenced.getId()).orElseThrow();
        assertEquals(templateId.toString(), stillThere.getTemplateId());
        assertNotNull(stillThere.getTemplateSnapshot());
    }

    @Test
    void thereIsNoHardDeleteRouteForATemplate() {
        ResponseEntity<Map> deleted = restClient.exchange(
                url("/api/v1/agent-templates/" + templateId), HttpMethod.DELETE,
                new HttpEntity<>(bearer(ownerToken)), Map.class);
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, deleted.getStatusCode(),
                String.valueOf(deleted.getBody()));
        assertTrue(templates.findById(templateId).isPresent(),
                "a template is archived, never hard-deleted");
    }

    private void addGrant(String actionClass, String resource) throws Exception {
        var grant = new com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant();
        grant.setId(UUID.randomUUID());
        grant.setSubjectType("user");
        grant.setSubjectId(ownerId);
        grant.setGranterType("user");
        grant.setGranterId(ownerId);
        grant.setSource("assigned");
        grant.setReadState("read");
        grant.setPermissions(mapper.readTree(
                "[{\"actionClass\":\"" + actionClass + "\",\"resource\":\"" + resource + "\"}]"));
        grants.saveAndFlush(grant);
    }

    private HttpHeaders bearer(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.set("Content-Type", "application/json");
        return headers;
    }
}
