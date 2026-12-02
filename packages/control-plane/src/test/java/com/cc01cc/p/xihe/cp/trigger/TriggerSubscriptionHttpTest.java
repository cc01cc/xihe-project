package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * task-1708: the subscription management face must cross the Boot 4 Jackson-3 converter.
 *
 * <p>The request records deliberately carry plain maps, not Jackson-2 nodes. This test asserts the
 * values reach the service as the CP's Jackson-2 tree and the response is the contract row, not a
 * serialized {@code nodeType} object.</p>
 */
class TriggerSubscriptionHttpTest {

    private static final UUID WORKSPACE = UUID.fromString("b1111111-1111-4111-8111-111111111111");
    private static final UUID USER = UUID.fromString("c1111111-1111-4111-8111-111111111111");
    private static final UUID SUBSCRIPTION =
            UUID.fromString("d1111111-1111-4111-8111-111111111111");
    private static final UUID SESSION = UUID.fromString("e1111111-1111-4111-8111-111111111111");
    private static final String BASE =
            "/api/v1/workspaces/" + WORKSPACE + "/automation/subscriptions";

    private static final ObjectMapper JSON = new ObjectMapper();

    private TriggerSubscriptionService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = Mockito.mock(TriggerSubscriptionService.class);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new TriggerSubscriptionController(service, new ObjectMapper()))
                .setControllerAdvice(new ProblemDetailsHandler(5000))
                .build();
        TenantContext.setUserId(USER.toString());
        TenantContext.setWorkspaceId(WORKSPACE.toString());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void createBindsTheWireMapsIntoTheJackson2TreeAndReturnsTheContractRow() throws Exception {
        when(service.createForCaller(eq(WORKSPACE), eq(USER), isNull(), isNull(),
                eq(TriggerTypes.EventType.CHAT_RUN_TERMINAL), any(),
                eq(TriggerTypes.ActionKind.START_AGENT_RUN), any()))
                .thenReturn(view(0, true));
        String body = """
                {
                  "eventType": "chat.run.terminal",
                  "filter": {"sessionIds": ["%s"]},
                  "actionKind": "start_agent_run",
                  "actionSpec": {"sessionId": "%s", "prompt": "summarize"}
                }
                """.formatted(SESSION, SESSION);

        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(SUBSCRIPTION.toString()))
                .andExpect(jsonPath("$.eventType").value("chat.run.terminal"))
                .andExpect(jsonPath("$.actionKind").value("start_agent_run"))
                .andExpect(jsonPath("$.filter.sessionIds[0]").value(SESSION.toString()))
                .andExpect(jsonPath("$.actionSpec.sessionId").value(SESSION.toString()))
                .andExpect(jsonPath("$.actionSpec.prompt").value("summarize"))
                .andExpect(jsonPath("$.actionSpec.nodeType").doesNotExist());

        ArgumentCaptor<ObjectNode> filter = ArgumentCaptor.forClass(ObjectNode.class);
        ArgumentCaptor<ObjectNode> actionSpec = ArgumentCaptor.forClass(ObjectNode.class);
        verify(service).createForCaller(eq(WORKSPACE), eq(USER), isNull(), isNull(),
                eq(TriggerTypes.EventType.CHAT_RUN_TERMINAL), filter.capture(),
                eq(TriggerTypes.ActionKind.START_AGENT_RUN), actionSpec.capture());
        assertNotNull(filter.getValue());
        assertEquals(SESSION.toString(),
                filter.getValue().path("sessionIds").get(0).asText());
        assertEquals("summarize", actionSpec.getValue().path("prompt").asText());
    }

    @Test
    void patchCarriesRevisionAndDisableIsARevisionCheckedDelete() throws Exception {
        when(service.updateForCaller(eq(WORKSPACE), eq(SUBSCRIPTION), eq(USER), isNull(), isNull(),
                isNull(), any(), isNull(), any(), eq(false), eq(0)))
                .thenReturn(view(1, false));
        String body = """
                {"enabled": false, "expectedRevision": 0}
                """;

        mockMvc.perform(patch(BASE + "/" + SUBSCRIPTION)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.revision").value(1));

        ArgumentCaptor<ObjectNode> filter = ArgumentCaptor.forClass(ObjectNode.class);
        ArgumentCaptor<ObjectNode> actionSpec = ArgumentCaptor.forClass(ObjectNode.class);
        verify(service).updateForCaller(eq(WORKSPACE), eq(SUBSCRIPTION), eq(USER), isNull(),
                isNull(), isNull(), filter.capture(), isNull(), actionSpec.capture(), eq(false),
                eq(0));
        assertNull(filter.getValue(), "an omitted filter must stay null so the service keeps it");
        assertNull(actionSpec.getValue(),
                "an omitted actionSpec must stay null so the service keeps it");

        mockMvc.perform(delete(BASE + "/" + SUBSCRIPTION).param("expectedRevision", "1"))
                .andExpect(status().isNoContent());
        verify(service).disableForCaller(WORKSPACE, SUBSCRIPTION, USER, 1);
    }

    @Test
    void unknownEventAndActionAreRefusedBeforeTheServiceRuns() throws Exception {
        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content("""
                        {"eventType": "feature.local", "actionKind": "start_agent_run",
                         "actionSpec": {"sessionId": "%s", "prompt": "x"}}
                        """.formatted(SESSION)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content("""
                        {"eventType": "chat.run.terminal", "actionKind": "run_shell",
                         "actionSpec": {"command": "sh"}}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        verify(service, never()).createForCaller(any(), any(), any(), any(), any(), any(),
                any(), any());
    }

    @Test
    void serviceConflictsAndMissingBodiesKeepTheProblemContract() throws Exception {
        when(service.createForCaller(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new CpApiException(HttpStatus.CONFLICT,
                        "TRIGGER_SUBSCRIPTION_REVISION_CONFLICT", "stale revision"));

        mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content("""
                        {"eventType": "chat.run.terminal", "actionKind": "notify_human",
                         "actionSpec": {"selector": "self", "title": "done"}}
                        """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TRIGGER_SUBSCRIPTION_REVISION_CONFLICT"));

        mockMvc.perform(post(BASE))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private static TriggerSubscriptionService.SubscriptionView view(int revision, boolean enabled) {
        ObjectNode filter = JSON.createObjectNode();
        filter.putArray("sessionIds").add(SESSION.toString());
        ObjectNode actionSpec = JSON.createObjectNode();
        actionSpec.put("sessionId", SESSION.toString());
        actionSpec.put("prompt", "summarize");
        return new TriggerSubscriptionService.SubscriptionView(
                SUBSCRIPTION, WORKSPACE, "user", USER, "chat.run.terminal", filter,
                "automation", "start_agent_run", actionSpec, enabled,
                Instant.parse("2026-12-01T00:00:00Z"), revision, "user", USER);
    }
}
