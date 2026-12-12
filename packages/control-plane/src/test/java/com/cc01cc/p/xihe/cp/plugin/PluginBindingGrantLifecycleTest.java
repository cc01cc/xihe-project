package com.cc01cc.p.xihe.cp.plugin;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.PluginBindingAuthorization;
import com.cc01cc.p.xihe.cp.policy.PluginBindingAuthorization.GrantRow;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestPropertySource(properties = {
        "cp.plugin.enabled=true",
        "cp.plugin.advisory-lock=false"
})
class PluginBindingGrantLifecycleTest extends AbstractH2Test {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ACTION_PLUGIN_BIND = ToolFaceRegistry.ACTION_PLUGIN_BIND;
    @Autowired
    private PluginRepository plugins;
    @Autowired
    private com.cc01cc.p.xihe.cp.chat.repository.SessionRepository sessions;
    @Autowired
    private PluginBindingService pluginBindingService;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private GrantPresetRepository accessRoles;
    @Autowired
    private GrantPresetBindingRepository roleBindings;
    @Autowired
    private PresetGrantMaterializer roleGrantMaterializer;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
    @Autowired
    private AuthzContext authzContext;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private JdbcTemplate jdbc;
    @BeforeEach
    void usePatchCapableClient() {
        restClient.setRequestFactory(new JdkClientHttpRequestFactory(HttpClient.newHttpClient()));
    }
    @Test
    void createIssuesOneWorkspaceScopedRowForTheCreatingActor() {
        Actor actor = adminActor();
        String bindingId = createBinding(actor, seedPlugin(true));
        List<AuthorizationGrant> issued = issuedRows(UUID.fromString(bindingId));
        assertEquals(1, issued.size(), "create must issue exactly one grant row");
        AuthorizationGrant row = issued.get(0);
        assertEquals(GrantSources.PLUGIN_BINDING, row.getSource());
        assertEquals(GrantSources.PLUGIN_BINDING, row.getGranterType(),
                "granter_type carries the provenance, and equals the source token by construction");
        assertEquals(UUID.fromString(bindingId), row.getGranterId(),
                "granter_id is the binding that issued the row");
        assertEquals(AuthzContext.SUBJECT_USER, row.getSubjectType());
        assertEquals(UUID.fromString(actor.userId()), row.getSubjectId(),
                "the grantee is the creating actor");
        assertEquals("workspace", row.getScopeType(), "the authorization surface is the workspace");
        assertEquals(UUID.fromString(actor.workspaceId()), row.getScopeId());
        assertEquals(List.of(ACTION_PLUGIN_BIND), actionClasses(row),
                "the row carries the binding atom and nothing else");
        assertEquals("read", row.getReadState());
    }
    @Test
    void aBindingRowAuthorizesOnlyTheBindAtomAndOnlyFromAnEvaluatedSource() {
        String bind = PluginBindingAuthorization
                .requiredAtom(PluginBindingAuthorization.Op.BIND_TO_WORKSPACE);
        List<GrantRow> held = List.of(new GrantRow(bind, GrantSources.PLUGIN_BINDING, null));
        assertTrue(PluginBindingAuthorization.evaluate(held, bind).allowed(),
                "a plugin_binding row must authorize the atom it carries");
        for (String other : List.of(ToolFaceRegistry.ACTION_PLUGIN_MANAGE,
                ToolFaceRegistry.ACTION_PLUGIN_INVOKE, ToolFaceRegistry.ACTION_PLUGIN_DATA)) {
            assertFalse(PluginBindingAuthorization.evaluate(held, other).allowed(),
                    "a plugin_binding row must not authorize " + other);
        }
        for (String inert : List.of(GrantSources.DEFAULT, GrantSources.DIRECT)) {
            assertFalse(PluginBindingAuthorization
                            .evaluate(List.of(new GrantRow(bind, inert, null)), bind).allowed(),
                    "source " + inert + " must stay inert");
        }
    }
    @Test
    void theIssuedRowAloneSatisfiesTheWriteGate() {
        Actor actor = adminActor();
        String bindingId = createBinding(actor, seedPlugin(true));
        revokeInstanceAdmin(actor.userId());
        assertNotEquals(0, countGrantRows(UUID.fromString(bindingId)),
                "precondition: the issued row survives the role change");
        assertEquals(HttpStatus.OK, patch(actor, bindingId, "disabled").getStatusCode(),
                "with only the plugin_binding row left, the same subject must still pass the gate");
        jdbc.update("delete from grants where source = ? and granter_id = ?",
                GrantSources.PLUGIN_BINDING, UUID.fromString(bindingId));
        ResponseEntity<Map> denied = patch(actor, bindingId, "enabled");
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode(),
                "without the row the same subject is denied — the 200 above was the row's doing");
        assertEquals(PluginBindingAuthorization.CODE_PLUGIN_GRANT_DENIED,
                denied.getBody().get("code"));
    }
    @Test
    void deleteRevokesTheRowsAndTheSameCallThenAnswers403() {
        Actor actor = adminActor();
        String bindingId = createBinding(actor, seedPlugin(true));
        revokeInstanceAdmin(actor.userId());
        assertEquals(HttpStatus.OK, patch(actor, bindingId, "disabled").getStatusCode(),
                "fixture: the creator manages the binding through the issued row");
        assertEquals(HttpStatus.NO_CONTENT,
                exchange(actor, HttpMethod.DELETE, "/api/v1/plugin-bindings/" + bindingId, null)
                        .getStatusCode(), "the delete itself must be authorized by the issued row");
        assertEquals(0, countGrantRows(UUID.fromString(bindingId)),
                "delete ⇒ every row of that binding origin is gone");
        assertEquals(0, countBindingRows(UUID.fromString(bindingId)), "the binding row is gone too");
        ResponseEntity<Map> after = patch(actor, bindingId, "enabled");
        assertEquals(HttpStatus.FORBIDDEN, after.getStatusCode(),
                "after the delete the subject's require() must throw, not just the table be empty");
        assertEquals(PluginBindingAuthorization.CODE_PLUGIN_GRANT_DENIED, after.getBody().get("code"));
        assertTrue(String.valueOf(after.getBody().get("detail")).contains("PLUGIN_BIND"),
                "the denial must name the atom: " + after.getBody().get("detail"));
    }
    @Test
    void updateKeepsOneRowAndDoesNotMoveAuthorityToTheUpdater() {
        String pluginId = seedPlugin(true);
        Actor creator = adminActor();
        String bindingId = createBinding(creator, pluginId);
        Actor otherAdmin = adminActor();
        workspaceFixture.bindWorkspaceRole(creator.workspaceId(), otherAdmin.userId(),
                WorkspaceRole.EDITOR);
        authzContext.invalidate(UUID.fromString(otherAdmin.userId()));
        assertEquals(HttpStatus.OK, patchIn(otherAdmin, creator.workspaceId(), bindingId, "disabled")
                        .getStatusCode(),
                "a second administrator may update the binding (they hold the atom from their role)");
        assertEquals(1, countGrantRows(UUID.fromString(bindingId)),
                "update must replace, not add: still exactly one row for this binding");
        assertEquals(UUID.fromString(creator.userId()), issuedRows(UUID.fromString(bindingId))
                .get(0).getSubjectId(), "update must not move the hold to the updating actor");
        revokeInstanceAdmin(otherAdmin.userId());
        assertEquals(HttpStatus.FORBIDDEN,
                patchIn(otherAdmin, creator.workspaceId(), bindingId, "enabled").getStatusCode(),
                "the updater never received a plugin_binding row of their own");
        revokeInstanceAdmin(creator.userId());
        assertEquals(HttpStatus.OK, patch(creator, bindingId, "enabled").getStatusCode(),
                "the creator still holds the binding through the row issued at create");
        assertEquals(1, countGrantRows(UUID.fromString(bindingId)), "still one row after the update");
    }
    @Test
    void detachDoesNotRevokeTheWorkspaceHold() {
        Actor actor = adminActor();
        String bindingId = createBinding(actor, seedPlugin(true));
        UUID session = seedSession(actor.workspaceId());
        assertEquals(HttpStatus.CREATED, exchange(actor, HttpMethod.POST,
                "/api/v1/sessions/" + session + "/plugins", Map.of("bindingId", bindingId))
                .getStatusCode(), "fixture: attach succeeds");
        revokeInstanceAdmin(actor.userId());
        assertEquals(HttpStatus.NO_CONTENT, exchange(actor, HttpMethod.DELETE,
                "/api/v1/sessions/" + session + "/plugins/" + bindingId, null).getStatusCode(),
                "the detach is authorized by the issued row");
        assertEquals(1, countGrantRows(UUID.fromString(bindingId)),
                "detach must not revoke anything: no per-session authority was ever issued");
        assertEquals(HttpStatus.OK, patch(actor, bindingId, "disabled").getStatusCode(),
                "the reverse assertion: after the detach the workspace hold still passes the gate");
    }
    @Test
    void aRolledBackDeleteRestoresTheBindingAndItsGrant() {
        Actor actor = adminActor();
        String bindingId = createBinding(actor, seedPlugin(true));
        revokeInstanceAdmin(actor.userId());
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.executeWithoutResult(status -> {
            pluginBindingService.delete(actor.workspaceId(), bindingId, actor.userId());
            status.setRollbackOnly();
        });
        assertEquals(1, countBindingRows(UUID.fromString(bindingId)),
                "rollback must bring the binding row back");
        assertEquals(1, countGrantRows(UUID.fromString(bindingId)),
                "rollback must bring the grant row back too — a REQUIRES_NEW writer would not");
        assertEquals(HttpStatus.OK, patch(actor, bindingId, "disabled").getStatusCode(),
                "the restored row still authorizes, so it is a live row and not a residue");
    }
    private List<AuthorizationGrant> issuedRows(UUID bindingId) {
        List<AuthorizationGrant> rows = new ArrayList<>();
        for (AuthorizationGrant grant : grantRepository.findBySubjectTypeAndSubjectId(
                AuthzContext.SUBJECT_USER, subjectOf(bindingId))) {
            if (GrantSources.PLUGIN_BINDING.equals(grant.getSource())
                    && bindingId.equals(grant.getGranterId())) {
                rows.add(grant);
            }
        }
        return rows;
    }
    private int countGrantRows(UUID bindingId) {
        Integer rows = jdbc.queryForObject(
                "select count(*) from grants where source = ? and granter_id = ?", Integer.class,
                GrantSources.PLUGIN_BINDING, bindingId);
        return rows == null ? -1 : rows;
    }
    private int countBindingRows(UUID bindingId) {
        Integer rows = jdbc.queryForObject("select count(*) from plugin_bindings where id = ?",
                Integer.class, bindingId);
        return rows == null ? -1 : rows;
    }
    private UUID subjectOf(UUID bindingId) {
        return UUID.fromString(jdbc.queryForObject(
                "select subject_id from grants where source = ? and granter_id = ?", String.class,
                GrantSources.PLUGIN_BINDING, bindingId));
    }
    private static List<String> actionClasses(AuthorizationGrant row) {
        List<String> atoms = new ArrayList<>();
        JsonNode permissions = row.getPermissions();
        if (permissions != null && permissions.isArray()) {
            for (JsonNode permission : permissions) {
                atoms.add(permission.path("actionClass").asText(null));
            }
        }
        return atoms;
    }
    private record Actor(String token, String userId, String workspaceId) {}
    private Actor actor() {
        String email = "plugin-grant-" + UUID.randomUUID() + "@example.test";
        ResponseEntity<Map> registered = restClient.postForEntity(url("/api/v1/auth/register"),
                new HttpEntity<>(Map.of("email", email, "password", "pw-12345678",
                        "name", "Grant Tester"), jsonHeaders()), Map.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode(),
                String.valueOf(registered.getBody()));
        Map<?, ?> user = (Map<?, ?>) registered.getBody().get("user");
        String userId = String.valueOf(user.get("id"));
        String workspaceId = workspaceFixture.ensureOwnedWorkspace(UUID.fromString(userId))
                .getId().toString();
        return new Actor(String.valueOf(registered.getBody().get("accessToken")), userId,
                workspaceId);
    }
    private Actor adminActor() {
        Actor actor = actor();
        grantInstanceAdmin(actor.userId());
        return actor;
    }
    private void grantInstanceAdmin(String userId) {
        UUID subject = UUID.fromString(userId);
        GrantPreset adminRole = accessRoles.findByName("ADMIN").orElseThrow();
        roleBindings.save(new GrantPresetBinding(adminRole.getId(), AuthzContext.SUBJECT_USER,
                subject, "instance", null, subject));
        roleBindings.flush();
        roleGrantMaterializer.materializeSubject(AuthzContext.SUBJECT_USER, subject, subject, null);
        authzContext.invalidate(subject);
    }
    private void revokeInstanceAdmin(String userId) {
        UUID subject = UUID.fromString(userId);
        roleBindings.deleteAll(roleBindings.findBySubjectTypeAndSubjectIdAndScopeType(
                AuthzContext.SUBJECT_USER, subject, "instance"));
        roleBindings.flush();
        roleGrantMaterializer.materializeSubject(AuthzContext.SUBJECT_USER, subject, subject, null);
        authzContext.invalidate(subject);
    }
    private ResponseEntity<Map> exchange(Actor actor, HttpMethod method, String path, Object body) {
        return exchange(actor, actor.workspaceId(), method, path, body);
    }
    private ResponseEntity<Map> exchange(Actor actor, String workspaceId, HttpMethod method,
            String path, Object body) {
        HttpHeaders headers = jsonHeaders();
        headers.setBearerAuth(actor.token());
        headers.set("X-Workspace-Id", workspaceId);
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }
    private ResponseEntity<Map> patch(Actor actor, String bindingId, String state) {
        return exchange(actor, HttpMethod.PATCH, "/api/v1/plugin-bindings/" + bindingId,
                Map.of("state", state));
    }
    private ResponseEntity<Map> patchIn(Actor actor, String workspaceId, String bindingId,
            String state) {
        return exchange(actor, workspaceId, HttpMethod.PATCH,
                "/api/v1/plugin-bindings/" + bindingId, Map.of("state", state));
    }
    private static HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
    private String createBinding(Actor actor, String pluginId) {
        ResponseEntity<Map> created = exchange(actor, HttpMethod.POST, "/api/v1/plugin-bindings",
                Map.of("pluginId", pluginId));
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), String.valueOf(created.getBody()));
        return String.valueOf(created.getBody().get("bindingId"));
    }
    private String seedPlugin(boolean enabled) {
        String pluginId = "official.g-" + UUID.randomUUID().toString().substring(0, 8);
        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("manifestVersion", "1");
        manifest.put("id", pluginId);
        manifest.put("version", "1.0.0");
        manifest.put("source", Plugin.SOURCE_BUILTIN);
        manifest.putObject("runtime").put("kind", "mcp-http")
                .put("endpoint", "https://plugins.example.test/mcp");
        manifest.putArray("actions").addObject().put("name", "demo.echo").put("actionClass", "read");
        manifest.putArray("requestedAtoms").add("plugin:invoke");
        manifest.putObject("limits").put("timeoutMs", 5000);
        manifest.put("digest", PluginManifestValidator.computeDigest(manifest));
        Plugin plugin = new Plugin(pluginId, String.valueOf(manifest.get("digest")), "1.0.0",
                Plugin.SOURCE_BUILTIN, manifest);
        plugin.setCurrent(true);
        if (enabled) {
            plugin.setState(Plugin.STATE_ENABLED);
        }
        plugins.save(plugin);
        return pluginId;
    }
    private UUID seedSession(String workspaceId) {
        var session = new com.cc01cc.p.xihe.cp.chat.entity.Session(workspaceId,
                UUID.randomUUID().toString(), "plugin grant lifecycle fixture");
        session.setId(UUID.randomUUID());
        sessions.save(session);
        return session.getId();
    }
}
