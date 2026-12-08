package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.service.ContextTemplateService;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Directional coverage for the six template-write routes and their service delegation. */
class TemplateWriteControllerTest {

    private static final UUID USER = UUID.randomUUID();
    private static final UUID WORKSPACE = UUID.randomUUID();
    private static final UUID CONNECTION = UUID.randomUUID();

    private final ObjectMapper json = new ObjectMapper();
    private ContextTemplateService contextTemplates;
    private ApiRequestTemplateService requestTemplates;
    private ProviderConnectionService connections;
    private WorkspaceService workspaces;
    private RequesterAuthority requesterAuthority;
    private TemplateWriteController controller;

    @BeforeEach
    void setUp() {
        contextTemplates = mock(ContextTemplateService.class);
        requestTemplates = mock(ApiRequestTemplateService.class);
        connections = mock(ProviderConnectionService.class);
        workspaces = mock(WorkspaceService.class);
        requesterAuthority = mock(RequesterAuthority.class);
        controller = new TemplateWriteController(contextTemplates, requestTemplates, connections,
                workspaces, requesterAuthority, json);
        TenantContext.clear();
        TenantContext.setUserId(USER.toString());
        TenantContext.setWorkspaceId(WORKSPACE.toString());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void createContextTemplate_appendsRevisionOne() throws Exception {
        when(contextTemplates.readLayer("user", USER, null))
                .thenReturn(new LinkedHashMap<>(Map.of("templates", "[]")));

        ResponseEntity<?> response = controller.createContextTemplate(
                "user", null, contextRequest());

        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        ObjectNode body = (ObjectNode) response.getBody();
        assertNotNull(body);
        assertEquals(1, body.path("version").asInt());
        assertNotNull(UUID.fromString(body.path("id").asText()));
        Map<String, String> entries = capturedContextPut("user", USER, null);
        ArrayNode persisted = (ArrayNode) json.readTree(entries.get("templates"));
        assertEquals(1, persisted.size());
        assertEquals(body.path("id").asText(), persisted.get(0).path("id").asText());
    }

    @Test
    void appendContextTemplate_usesNextVersion() throws Exception {
        UUID id = UUID.randomUUID();
        when(contextTemplates.readLayer("user", USER, null))
                .thenReturn(new LinkedHashMap<>(Map.of(
                        "templates", json.createArrayNode().add(contextRevision(id, 1)).toString())));

        ResponseEntity<?> response = controller.appendContextTemplateRevision(
                "user", id.toString(), null, contextRequest());

        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        ObjectNode body = (ObjectNode) response.getBody();
        assertNotNull(body);
        assertEquals(2, body.path("version").asInt());
        Map<String, String> entries = capturedContextPut("user", USER, null);
        ArrayNode persisted = (ArrayNode) json.readTree(entries.get("templates"));
        assertEquals(2, persisted.size());
    }

    @Test
    void setContextTemplateBindings_nullClearsDefault() throws Exception {
        when(requesterAuthority.holdsActionAtom(
                USER, ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT, null)).thenReturn(true);
        Map<String, String> current = new LinkedHashMap<>();
        current.put("templates", "[]");
        current.put("defaultTemplate", """
                {"layer":"instance","templateId":"00000000-0000-4000-8000-000000000001","version":1}
                """);
        when(contextTemplates.readLayer("instance", null, null)).thenReturn(current);
        JsonNode body = json.readTree("{\"defaultTemplate\":null}");

        ResponseEntity<?> response = controller.setContextTemplateBindings("instance", null, body);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, String> entries = capturedContextPut("instance", null, null);
        assertFalse(entries.containsKey("defaultTemplate"));
        assertTrue(entries.containsKey("templates"));
    }

    @Test
    void createContextTemplate_instanceDeniedWithoutAtom() {
        when(requesterAuthority.holdsActionAtom(
                USER, ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT, null)).thenReturn(false);

        ResponseEntity<?> response = controller.createContextTemplate(
                "instance", null, contextRequest());

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals("FORBIDDEN", problemCode(response));
        verifyNoInteractions(contextTemplates);
    }

    @Test
    void invalidLayer_rejected() {
        ResponseEntity<?> response = controller.createContextTemplate(
                "bogus", null, contextRequest());

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("INVALID_LAYER", problemCode(response));
        verifyNoInteractions(contextTemplates);
    }

    @Test
    void appendContextTemplate_unknownFamilyReturns404() {
        when(contextTemplates.readLayer("user", USER, null))
                .thenReturn(new LinkedHashMap<>(Map.of("templates", "[]")));

        ResponseEntity<?> response = controller.appendContextTemplateRevision(
                "user", UUID.randomUUID().toString(), null, contextRequest());

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals("CONTEXT_TEMPLATE_NOT_FOUND", problemCode(response));
    }

    @Test
    void contextTemplateBindings_workspaceLayerRejected() throws Exception {
        ResponseEntity<?> response = controller.setContextTemplateBindings(
                "workspace", null, json.readTree("{\"defaultTemplate\":null}"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("INVALID_LAYER", problemCode(response));
        verifyNoInteractions(contextTemplates);
    }

    @Test
    void createApiRequestTemplate_appendsRevisionOne() throws Exception {
        when(requestTemplates.readLayer("user", USER, null))
                .thenReturn(new LinkedHashMap<>(Map.of("templates", "[]")));
        when(requestTemplates.builtins()).thenReturn(List.of());

        ResponseEntity<?> response = controller.createApiRequestTemplate(
                "user", null, requestRequest());

        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        ObjectNode body = (ObjectNode) response.getBody();
        assertNotNull(body);
        assertEquals(1, body.path("version").asInt());
        assertNotNull(UUID.fromString(body.path("id").asText()));
        Map<String, String> entries = capturedRequestPut("user", USER, null);
        ArrayNode persisted = (ArrayNode) json.readTree(entries.get("templates"));
        assertEquals(1, persisted.size());
        assertEquals(body.path("id").asText(), persisted.get(0).path("id").asText());
    }

    @Test
    void appendApiRequestTemplate_unknownFamilyReturns404() {
        when(requestTemplates.readLayer("user", USER, null))
                .thenReturn(new LinkedHashMap<>(Map.of("templates", "[]")));
        when(requestTemplates.builtins()).thenReturn(List.of());

        ResponseEntity<?> response = controller.appendApiRequestTemplateRevision(
                "user", UUID.randomUUID().toString(), null, requestRequest());

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals("API_REQUEST_TEMPLATE_NOT_FOUND", problemCode(response));
    }

    @Test
    void createApiRequestTemplate_serviceDeniedPropagates() {
        when(requestTemplates.readLayer("user", USER, null))
                .thenReturn(new LinkedHashMap<>(Map.of("templates", "[]")));
        doThrow(new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "denied"))
                .when(requestTemplates).putLayer(eq("user"), anyMap(), eq(USER.toString()),
                        eq(USER), isNull());

        ResponseEntity<?> response = controller.createApiRequestTemplate(
                "user", null, requestRequest());

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals("FORBIDDEN", problemCode(response));
    }

    @Test
    void appendApiRequestTemplate_builtinRejected() {
        UUID builtin = UUID.randomUUID();
        when(requestTemplates.builtins()).thenReturn(List.of(
                json.createObjectNode().put("id", builtin.toString())));

        ResponseEntity<?> response = controller.appendApiRequestTemplateRevision(
                "instance", builtin.toString(), null, requestRequest());

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("API_REQUEST_TEMPLATE_REVISION_IMMUTABLE", problemCode(response));
    }

    @Test
    void setApiRequestTemplateBinding_modelBindingWritesProviderMap() throws Exception {
        when(requestTemplates.readLayer("user", USER, null))
                .thenReturn(new LinkedHashMap<>(Map.of(
                        "templates", "[]",
                        "providerModelBindings", "{}")));
        JsonNode ref = json.readTree("""
                {"layer":"user","templateId":"%s","version":1}
                """.formatted(UUID.randomUUID()));

        ResponseEntity<?> response = controller.setApiRequestTemplateBinding(
                "user", CONNECTION.toString(), null,
                new TemplateWriteController.ApiRequestTemplateBindingWriteRequest("gpt-4o", ref));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, String> entries = capturedRequestPut("user", USER, null);
        ObjectNode bindings = (ObjectNode) json.readTree(entries.get("providerModelBindings"));
        assertEquals(ref.path("templateId").asText(),
                bindings.path(CONNECTION.toString()).path("gpt-4o").path("templateId").asText());
    }

    @Test
    void setApiRequestTemplateBinding_nullClearsConnectionDefault() {
        ProviderConnection connection = new ProviderConnection();
        connection.setOwnerType("USER");
        connection.setOwnerId(USER.toString());
        when(connections.requireVisible(CONNECTION.toString())).thenReturn(connection);

        ResponseEntity<?> response = controller.setApiRequestTemplateBinding(
                "user", CONNECTION.toString(), null,
                new TemplateWriteController.ApiRequestTemplateBindingWriteRequest(null, null));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(requestTemplates).changeConnectionDefault(connection, null);
    }

    @Test
    void requestBinding_workspaceDefaultRejected() {
        ResponseEntity<?> response = controller.setApiRequestTemplateBinding(
                "workspace-default", CONNECTION.toString(), null,
                new TemplateWriteController.ApiRequestTemplateBindingWriteRequest(null, null));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("INVALID_LAYER", problemCode(response));
        verifyNoInteractions(requestTemplates);
    }

    private Map<String, String> capturedContextPut(String layer, UUID user, UUID workspace) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(contextTemplates).putLayer(eq(layer), captor.capture(), eq(USER.toString()),
                eq(user), isNull());
        return captor.getValue();
    }

    private Map<String, String> capturedRequestPut(String layer, UUID user, UUID workspace) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(requestTemplates).putLayer(eq(layer), captor.capture(), eq(USER.toString()),
                eq(user), isNull());
        return captor.getValue();
    }

    private TemplateWriteController.ContextTemplateWriteRequest contextRequest() {
        ObjectNode component = json.createObjectNode();
        component.put("instanceId", UUID.randomUUID().toString());
        component.put("type", "text");
        component.put("enabled", true);
        component.set("config", json.createObjectNode().put("text", "hello"));
        ArrayNode components = json.createArrayNode().add(component);
        return new TemplateWriteController.ContextTemplateWriteRequest(
                "Custom context", "description", "hello", components);
    }

    private ObjectNode contextRevision(UUID id, int version) {
        ObjectNode revision = json.createObjectNode();
        revision.put("id", id.toString());
        revision.put("version", version);
        revision.put("name", "Custom context");
        revision.put("description", "");
        revision.put("document", "hello");
        revision.set("components", json.createArrayNode());
        return revision;
    }

    private TemplateWriteController.ApiRequestTemplateWriteRequest requestRequest() {
        return new TemplateWriteController.ApiRequestTemplateWriteRequest(
                "Custom request", "description", "openai-chat-completions", 1,
                "{\"model\":\"${xh.model}\"}", "draft");
    }

    private static String problemCode(ResponseEntity<?> response) {
        return String.valueOf(((Map<?, ?>) response.getBody()).get("code"));
    }
}
