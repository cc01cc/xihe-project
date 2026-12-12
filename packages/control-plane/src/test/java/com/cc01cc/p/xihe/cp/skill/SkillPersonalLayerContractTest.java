package com.cc01cc.p.xihe.cp.skill;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillPersonalLayerContractTest extends AbstractReusableIntegrationTest {
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private SkillRepository skillRepository;
    @Autowired
    private SkillBindingRepository bindingRepository;
    @Autowired
    private SkillCatalogSourceService catalogSourceService;
    @Autowired
    private com.cc01cc.p.xihe.cp.integration.WorkspaceFixture workspaceFixture;
    @Test
    void aPlainUserImportsIntoItsOwnPersonalLibrary() throws Exception {
        AuthResponse alice = register("v156-alice@test.com");
        ResponseEntity<String> imported = post(alice.getAccessToken(), "/api/v1/skills/import",
                personalBody(item("writing", "do the thing")));
        assertEquals(HttpStatus.OK, imported.getStatusCode(), imported.getBody());
        JsonNode body = parse(imported.getBody());
        assertEquals("created", body.path("results").get(0).path("action").asText(), imported.getBody());
        assertEquals(1, body.path("summary").path("created").asInt(), imported.getBody());
        ResponseEntity<String> personal = get(alice.getAccessToken(),
                "/api/v1/skills?definitionScope=user");
        JsonNode personalItems = parse(personal.getBody()).path("items");
        assertEquals(1, personalItems.size(), personal.getBody());
        assertEquals("writing", personalItems.get(0).path("name").asText());
        assertEquals("user", personalItems.get(0).path("definitionScope").path("type").asText(),
                "the row must be a user-scope definition: " + personal.getBody());
        ResponseEntity<String> instance = get(alice.getAccessToken(), "/api/v1/skills");
        assertTrue(instance.getBody() != null
                        && !parse(instance.getBody()).path("items").toString().contains("\"type\":\"user\""),
                "the default listing is the instance library and must contain no personal row: "
                        + instance.getBody());
    }
    @Test
    void anotherUsersPersonalDefinitionIsTheSame404AsARandomUuid() throws Exception {
        AuthResponse alice = register("v156-owner2@test.com");
        AuthResponse bob = register("v156-stranger2@test.com");
        String skillId = importPersonal(alice, "writing");
        ResponseEntity<String> other = get(bob.getAccessToken(), "/api/v1/skills/" + skillId);
        ResponseEntity<String> random = get(bob.getAccessToken(),
                "/api/v1/skills/" + UUID.randomUUID());
        assertEquals(HttpStatus.NOT_FOUND, other.getStatusCode(), other.getBody());
        assertEquals(HttpStatus.NOT_FOUND, random.getStatusCode(), random.getBody());
        assertEquals("SKILL_NOT_FOUND", problemCode(other.getBody()));
        assertEquals(problemCode(random.getBody()), problemCode(other.getBody()),
                "another owner's definition must be indistinguishable from a random UUID");
        assertEquals(parse(random.getBody()).path("detail").asText(),
                parse(other.getBody()).path("detail").asText(),
                "same code AND same wording — otherwise the wording is an oracle");
        ResponseEntity<String> owner = get(alice.getAccessToken(), "/api/v1/skills/" + skillId);
        assertEquals(HttpStatus.OK, owner.getStatusCode(), owner.getBody());
    }
    @Test
    void anotherUserCannotDeleteAPersonalDefinition() throws Exception {
        AuthResponse alice = register("v156-owner3@test.com");
        AuthResponse bob = register("v156-stranger3@test.com");
        String skillId = importPersonal(alice, "writing");
        ResponseEntity<String> deleted = delete(bob.getAccessToken(), "/api/v1/skills/" + skillId);
        assertEquals(HttpStatus.NOT_FOUND, deleted.getStatusCode(), deleted.getBody());
        assertEquals("SKILL_NOT_FOUND", problemCode(deleted.getBody()),
                "must not be 403 or 204: existence is not disclosed to a non-owner");
        ResponseEntity<String> stillThere = get(alice.getAccessToken(), "/api/v1/skills/" + skillId);
        assertEquals(HttpStatus.OK, stillThere.getStatusCode(),
                "the refusal must not have deleted the row: " + stillThere.getBody());
        ResponseEntity<String> byOwner = delete(alice.getAccessToken(), "/api/v1/skills/" + skillId);
        assertEquals(HttpStatus.NO_CONTENT, byOwner.getStatusCode(), byOwner.getBody());
    }
    @Test
    void revokingTheAtomForbidsPersonalWritesButKeepsPersonalReadsOpen() throws Exception {
        AuthResponse alice = register("v156-revoke@test.com");
        String skillId = importPersonal(alice, "writing");
        jdbc.update("DELETE FROM grants WHERE subject_type = 'user' AND subject_id = ? "
                + "AND permissions->0->>'actionClass' = 'action:MANAGE_PERSONAL_SKILLS'",
                UUID.fromString(alice.getUser().getId()));
        Logger denyLogger = (Logger) LoggerFactory.getLogger(RequesterAuthority.class);
        ListAppender<ILoggingEvent> denyLog = new ListAppender<>();
        denyLog.start();
        denyLogger.addAppender(denyLog);
        try {
            ResponseEntity<String> refused = post(alice.getAccessToken(), "/api/v1/skills/import",
                    personalBody(item("second", "another one")));
            assertEquals(HttpStatus.FORBIDDEN, refused.getStatusCode(), refused.getBody());
            assertEquals("SKILL_IMPORT_FORBIDDEN", problemCode(refused.getBody()),
                    "the personal write face refuses through the same code as the instance library");
        } finally {
            denyLogger.detachAppender(denyLog);
        }
        String denyLine = denyLog.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(line -> line.contains("event=action_atom_denied"))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "no [POLICY] event=action_atom_denied line was emitted for the refused personal write"));
        assertTrue(denyLine.contains("atom=action:MANAGE_PERSONAL_SKILLS"), denyLine);
        assertTrue(denyLine.contains("subject=" + alice.getUser().getId()), denyLine);
        assertTrue(denyLine.contains("workspaceId=-"), denyLine);
        assertTrue(denyLine.contains("source=none"), denyLine);
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'action_atom_denied'", Integer.class),
                "a denial is an atom-layer log event, never an audit_logs row (T1.5 B4)");
        ResponseEntity<String> personal = get(alice.getAccessToken(),
                "/api/v1/skills?definitionScope=user");
        assertEquals(1, parse(personal.getBody()).path("items").size(),
                "reads stay open: 0 new rows AND the existing one is still listed — "
                        + personal.getBody());
        assertFalse(parse(personal.getBody()).path("items").toString().contains("\"second\""),
                "the refused request wrote nothing: " + personal.getBody());
        ResponseEntity<String> read = get(alice.getAccessToken(), "/api/v1/skills/" + skillId);
        assertEquals(HttpStatus.OK, read.getStatusCode(),
                "P-189-3: revoking the write atom must not close the read surface: " + read.getBody());
    }
    @Test
    void personalImportRefusesTheTrustedMemberEvenWhenFalse() throws Exception {
        AuthResponse alice = register("v156-trusted@test.com");
        for (Object trustedValue : List.of(Boolean.TRUE, Boolean.FALSE)) {
            Map<String, Object> item = item("writing", "do the thing");
            item.put("trusted", trustedValue);
            ResponseEntity<String> refused = post(alice.getAccessToken(), "/api/v1/skills/import",
                    personalBody(item));
            assertEquals(HttpStatus.BAD_REQUEST, refused.getStatusCode(),
                    "trusted=" + trustedValue + " must be refused as a whole request: " + refused.getBody());
            assertEquals("INVALID_REQUEST", problemCode(refused.getBody()));
        }
        assertEquals(0, personalCount(alice), "a refused request writes zero rows");
    }
    @Test
    void personalImportRefusesAUserIdMember() throws Exception {
        AuthResponse alice = register("v156-userid@test.com");
        AuthResponse bob = register("v156-userid-other@test.com");
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("type", "user");
        scope.put("userId", bob.getUser().getId().toString());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("definitionScope", scope);
        body.put("skills", List.of(item("n5-probe", "do the thing")));
        ResponseEntity<String> refused = post(alice.getAccessToken(), "/api/v1/skills/import", body);
        assertEquals(HttpStatus.BAD_REQUEST, refused.getStatusCode(), refused.getBody());
        assertEquals("INVALID_REQUEST", problemCode(refused.getBody()),
                "the schema has no userId member; an attempt to address another owner is a 400");
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM skills WHERE name = 'n5-probe'", Integer.class),
                "SELECT count(*) must stay 0 after a refused import");
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM skills WHERE definition_scope_type = 'user' "
                        + "AND definition_scope_user_id IN (?, ?)", Integer.class,
                UUID.fromString(alice.getUser().getId()),
                UUID.fromString(bob.getUser().getId())),
                "no personal row may exist for either of the two users");
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM skills WHERE definition_scope_type = 'instance' "
                        + "AND name = 'n5-probe'", Integer.class),
                "and nothing may fall back to the instance library (I-1)");
        assertEquals(0, personalCount(alice), "the API listing agrees with the SQL count");
        assertEquals(0, personalCount(bob));
        assertTrue(get(alice.getAccessToken(), "/api/v1/skills").getBody() != null
                        && !get(alice.getAccessToken(), "/api/v1/skills").getBody().contains("n5-probe"),
                "the refused name never reaches the instance listing either");
    }
    @Test
    void personalImportRefusesAWorkspaceIdMember() throws Exception {
        AuthResponse alice = register("v156-wsid@test.com");
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("type", "user");
        scope.put("workspaceId", UUID.randomUUID().toString());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("definitionScope", scope);
        body.put("skills", List.of(item("writing", "do the thing")));
        ResponseEntity<String> refused = post(alice.getAccessToken(), "/api/v1/skills/import", body);
        assertEquals(HttpStatus.BAD_REQUEST, refused.getStatusCode(), refused.getBody());
        assertEquals("INVALID_REQUEST", problemCode(refused.getBody()));
        assertEquals(0, personalCount(alice));
    }
    @Test
    void personalDefinitionsAreAlwaysUntrusted() throws Exception {
        AuthResponse alice = register("v156-untrusted@test.com");
        String skillId = importPersonal(alice, "writing");
        JsonNode view = parse(get(alice.getAccessToken(),
                "/api/v1/skills/" + skillId + "?includeBody=true").getBody());
        assertFalse(view.path("trusted").asBoolean(), "a personal definition is always untrusted");
    }
    @Test
    void listingThePersonalLibraryNeverShowsAnotherOwner() throws Exception {
        AuthResponse alice = register("v156-list-a@test.com");
        AuthResponse bob = register("v156-list-b@test.com");
        importPersonal(alice, "alice-only");
        importPersonal(bob, "bob-only");
        String aliceList = get(alice.getAccessToken(), "/api/v1/skills?definitionScope=user").getBody();
        String bobList = get(bob.getAccessToken(), "/api/v1/skills?definitionScope=user").getBody();
        assertEquals(1, parse(aliceList).path("items").size(), aliceList);
        assertEquals(1, parse(bobList).path("items").size(), bobList);
        assertTrue(parse(aliceList).path("items").toString().contains("alice-only"), aliceList);
        assertFalse(parse(aliceList).path("items").toString().contains("bob-only"),
                "another owner's row must never appear: " + aliceList);
        assertFalse(parse(bobList).path("items").toString().contains("alice-only"), bobList);
    }
    @Test
    void bindingAPersonalDefinitionIsA404NotA400() throws Exception {
        AuthResponse alice = register("v156-bind@test.com");
        String skillId = importPersonal(alice, "writing");
        Map<String, Object> bind = new LinkedHashMap<>();
        bind.put("skillId", skillId);
        bind.put("subjectType", "user");
        bind.put("subjectId", alice.getUser().getId().toString());
        bind.put("scopeType", "instance");
        ResponseEntity<String> refused = post(alice.getAccessToken(), "/api/v1/skill-bindings", bind);
        assertEquals(HttpStatus.NOT_FOUND, refused.getStatusCode(), refused.getBody());
        assertEquals("SKILL_NOT_FOUND", problemCode(refused.getBody()),
                "I-4: the personal definition is never bindable, and the refusal is the invisibility"
                        + " code (a 400 with a definition wording would reveal it exists)");
    }
    @Test
    void definitionScopeCarriesWorkspaceIdOnlyForWorkspaceRows() throws Exception {
        AuthResponse alice = register("v222-shape@test.com");
        UUID workspaceId = workspaceFixture.ensureOwnedWorkspace(
                UUID.fromString(alice.getUser().getId())).getId();
        String personalId = importPersonal(alice, "shape-personal");
        JsonNode personal = parse(readSkill(alice, personalId));
        assertEquals("user", personal.at("/definitionScope/type").asText(), String.valueOf(personal));
        assertFalse(personal.at("/definitionScope").has("workspaceId"),
                "type=user must not carry workspaceId: " + personal.at("/definitionScope"));
        evidence("user", personal.at("/definitionScope"));
        String workspaceDefinitionId = importWorkspaceSkill(alice, "shape-ws");
        JsonNode workspace = parse(readSkill(alice, workspaceDefinitionId));
        assertEquals("workspace", workspace.at("/definitionScope/type").asText(), String.valueOf(workspace));
        assertTrue(workspace.at("/definitionScope").has("workspaceId"),
                "type=workspace must carry workspaceId: " + workspace.at("/definitionScope"));
        assertEquals(workspaceId.toString(),
                workspace.at("/definitionScope/workspaceId").asText(),
                "and it must be the definition's own workspace");
        evidence("workspace", workspace.at("/definitionScope"));
        Skill instanceRow = instanceSkill(alice, "shape-instance");
        try {
            JsonNode instance = parse(readSkill(alice, instanceRow.getId().toString()));
            assertEquals("instance", instance.at("/definitionScope/type").asText(), String.valueOf(instance));
            assertFalse(instance.at("/definitionScope").has("workspaceId"),
                    "type=instance must not carry workspaceId (the pre-existing half of the deviation): "
                            + instance.at("/definitionScope"));
            evidence("instance", instance.at("/definitionScope"));
        } finally {
            jdbc.update("DELETE FROM skills WHERE id = ?", instanceRow.getId());
        }
    }
    @Test
    void aForgedPersonalBindingNeverResolvesIntoACatalog() throws Exception {
        AuthResponse alice = register("v222-forge@test.com");
        String personalId = importPersonal(alice, "catalog-personal");
        UUID aliceId = UUID.fromString(alice.getUser().getId());
        UUID workspaceId = workspaceFixture.ensureOwnedWorkspace(aliceId).getId();
        UUID bindingId = UUID.randomUUID();
        jdbc.update("INSERT INTO skill_bindings (id, skill_id, subject_type, subject_id, scope_type, "
                        + "scope_id, created_by_user_id) VALUES (?, ?, 'user', ?, 'workspace', ?, ?)",
                bindingId, UUID.fromString(personalId), aliceId, workspaceId, aliceId);
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM skill_bindings WHERE skill_id = ?::uuid", Integer.class,
                personalId), "precondition: the rogue row really exists");
        SkillCatalogSourceService.Request request = new SkillCatalogSourceService.Request(
                null, aliceId, workspaceId, 40, false, SkillCatalogSourceService.SORT_BINDING);
        SkillCatalogSourceService.Listing listing = catalogSourceService.resolveListing(request);
        assertTrue(listing.items().stream()
                        .noneMatch(item -> item.skillId().equals(UUID.fromString(personalId))),
                "a type=user definition must never appear in the catalog listing: "
                        + listing.items());
        assertTrue(bindingRepository.findResolvable(aliceId, aliceId, workspaceId).stream()
                        .noneMatch(row -> Skill.DEFINITION_SCOPE_USER.equals(
                                ((Skill) row[1]).getDefinitionScopeType())),
                "findResolvable must not return personal definitions");
        assertTrue(bindingRepository.findResolvable(aliceId, aliceId, null).stream()
                        .noneMatch(row -> Skill.DEFINITION_SCOPE_USER.equals(
                                ((Skill) row[1]).getDefinitionScopeType())),
                "the instance axis must not return them either");
        jdbc.update("DELETE FROM skill_bindings WHERE id = ?::uuid", bindingId.toString());
    }
    private static Map<String, Object> personalBody(Map<String, Object> skill) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("definitionScope", Map.of("type", "user"));
        body.put("skills", List.of(skill));
        return body;
    }
    private static Map<String, Object> item(String name, String body) {
        Map<String, Object> skill = new LinkedHashMap<>();
        skill.put("name", name);
        skill.put("description", "desc of " + name);
        skill.put("body", body);
        skill.put("sourcePath", ".agents/skills/" + name + "/SKILL.md");
        skill.put("attachments", List.of());
        return skill;
    }
    private String importPersonal(AuthResponse owner, String name) throws Exception {
        ResponseEntity<String> imported = post(owner.getAccessToken(), "/api/v1/skills/import",
                personalBody(item(name, "body of " + name)));
        assertEquals(HttpStatus.OK, imported.getStatusCode(), imported.getBody());
        String skillId = parse(imported.getBody()).path("results").get(0).path("skillId").asText();
        assertNotNull(skillId, imported.getBody());
        return skillId;
    }
    private static void evidence(String type, JsonNode node) {
        LoggerFactory.getLogger(SkillPersonalLayerContractTest.class)
                .info("[EVIDENCE] i2 definitionScope type={} wire={}", type, node);
    }
    private String importWorkspaceSkill(AuthResponse owner, String name) throws Exception {
        UUID workspaceId = workspaceFixture.ensureOwnedWorkspace(
                UUID.fromString(owner.getUser().getId())).getId();
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("type", "workspace");
        scope.put("workspaceId", workspaceId.toString());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("definitionScope", scope);
        body.put("skills", List.of(item(name, "body of " + name)));
        ResponseEntity<String> imported = post(owner.getAccessToken(), "/api/v1/skills/import", body);
        assertEquals(HttpStatus.OK, imported.getStatusCode(), imported.getBody());
        return parse(imported.getBody()).path("results").get(0).path("skillId").asText();
    }
    private String readSkill(AuthResponse reader, String skillId) {
        ResponseEntity<String> response = get(reader.getAccessToken(), "/api/v1/skills/" + skillId);
        assertEquals(HttpStatus.OK, response.getStatusCode(), response.getBody());
        return response.getBody();
    }
    private Skill instanceSkill(AuthResponse creator, String name) {
        Skill skill = new Skill();
        skill.setName(name);
        skill.setDefinitionScopeType(Skill.DEFINITION_SCOPE_INSTANCE);
        skill.setDescription(name + " description");
        skill.setBody("body of " + name);
        skill.setBodyTokensEst(3);
        skill.setOversize(false);
        skill.setAttachments(objectMapper.createArrayNode());
        skill.setTrusted(false);
        skill.setSourcePath("test/" + name + "/SKILL.md");
        skill.setContentHash("0123456789abcdef".repeat(4));
        skill.setVersion(1);
        skill.setCreatedByUserId(UUID.fromString(creator.getUser().getId()));
        return skillRepository.saveAndFlush(skill);
    }
    private int personalCount(AuthResponse owner) throws Exception {
        String list = get(owner.getAccessToken(), "/api/v1/skills?definitionScope=user").getBody();
        return parse(list).path("items").size();
    }
    private AuthResponse register(String email) {
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email, TestDataFactory.PASSWORD, "v156"),
                AuthResponse.class);
        assertTrue(response.getStatusCode().is2xxSuccessful(), String.valueOf(response.getBody()));
        return response.getBody();
    }
    private JsonNode parse(String body) throws Exception {
        return objectMapper.readTree(body);
    }
    private String problemCode(String body) throws Exception {
        return parse(body).path("code").asText();
    }
    private ResponseEntity<String> get(String token, String path) {
        return restClient.exchange(baseUrl + path, HttpMethod.GET,
                new HttpEntity<>(bearer(token)), String.class);
    }
    private ResponseEntity<String> delete(String token, String path) {
        return restClient.exchange(baseUrl + path, HttpMethod.DELETE,
                new HttpEntity<>(bearer(token)), String.class);
    }
    private ResponseEntity<String> post(String token, String path, Map<String, Object> body) {
        return restClient.exchange(baseUrl + path, HttpMethod.POST,
                new HttpEntity<>(body, bearer(token)), String.class);
    }
    private static HttpHeaders bearer(String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return headers;
    }
}
