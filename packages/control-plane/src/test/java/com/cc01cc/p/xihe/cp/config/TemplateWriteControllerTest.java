package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
    private ApiRequestTemplateService requestTemplates;
    private ProviderConnectionService connections;
    private WorkspaceService workspaces;
    private RequesterAuthority requesterAuthority;
    private TemplateWriteController controller;

    @BeforeEach
    void setUp() {
        requestTemplates = mock(ApiRequestTemplateService.class);
        connections = mock(ProviderConnectionService.class);
        workspaces = mock(WorkspaceService.class);
        requesterAuthority = mock(RequesterAuthority.class);
        controller = new TemplateWriteController(requestTemplates, connections,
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

    private Map<String, String> capturedRequestPut(String layer, UUID user, UUID workspace) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(requestTemplates).putLayer(eq(layer), captor.capture(), eq(USER.toString()),
                eq(user), isNull());
        return captor.getValue();
    }

    private TemplateWriteController.ApiRequestTemplateWriteRequest requestRequest() {
        return new TemplateWriteController.ApiRequestTemplateWriteRequest(
                "Custom request", "description", "openai-chat-completions", 1,
                "{\"model\":\"${xh.model}\"}", "draft", null);
    }

    private static String problemCode(ResponseEntity<?> response) {
        return String.valueOf(((Map<?, ?>) response.getBody()).get("code"));
    }
}
