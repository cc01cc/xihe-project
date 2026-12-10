package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * task-1880: the five context fields are present on both success and refusal, including explicit
 * null/empty values, so an operator never has to guess whether a field was absent or not applicable.
 */
class SpawnAuditWriterTest {

    private static final String WORKSPACE = "11111111-1111-4111-8111-111111111111";
    private static final String USER = "33333333-3333-4333-8333-333333333333";

    private final ObjectMapper mapper = new ObjectMapper();
    private final AuditLogger audit = mock(AuditLogger.class);
    private final SpawnAuditWriter writer = new SpawnAuditWriter(mapper, audit);

    @Test
    void refusalCarriesAllFiveFieldsAsNullEmptyOrDefault() throws Exception {
        ChatRun parentRun = run();
        SpawnAgents.SpawnArguments arguments = new SpawnAgents.SpawnArguments("p", null, null,
                SpawnAgents.CONTEXT_MODE_FRESH, List.of(), null);

        writer.refused(parentRun, arguments, "target_session_not_found");

        JsonNode detail = capture("agent_spawn_refused", "chat_run", parentRun.getId().toString());
        assertEquals(SpawnAgents.CONTEXT_MODE_FRESH, detail.path("contextMode").asText());
        assertTrue(detail.path("targetSessionId").isNull());
        assertEquals(0, detail.path("contextRefs").size());
        assertTrue(detail.path("snapshotId").isNull());
        assertEquals(0, detail.path("injectedAmount").asInt());
        assertEquals("target_session_not_found", detail.path("reason").asText());
    }

    @Test
    void successCarriesTheTargetRefsSnapshotAndInjectedAmount() throws Exception {
        ChatRun parentRun = run();
        Session parent = session("parent");
        Session child = session("child");
        ChatRun childRun = run();
        SpawnAgents.SpawnArguments arguments = new SpawnAgents.SpawnArguments("p", null,
                child.getId().toString(), SpawnAgents.CONTEXT_MODE_REFS,
                List.of("task:" + UUID.randomUUID()), "snapshot-1");

        writer.created(parentRun, parent, child, childRun, UUID.randomUUID().toString(),
                arguments, "grant-1", 2);

        JsonNode detail = capture("agent_spawn_created", "chat_session", child.getId().toString());
        assertEquals(SpawnAgents.CONTEXT_MODE_REFS, detail.path("contextMode").asText());
        assertEquals(child.getId().toString(), detail.path("targetSessionId").asText());
        assertEquals(1, detail.path("contextRefs").size());
        assertEquals("snapshot-1", detail.path("snapshotId").asText());
        assertEquals(2, detail.path("injectedAmount").asInt());
        assertTrue(detail.path("reusedSession").asBoolean());
        assertEquals("grant-1", detail.path("approvalRequestId").asText());
    }

    private JsonNode capture(String action, String resourceType, String resourceId) throws Exception {
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit).recordDurableChange(eq(USER), eq(WORKSPACE), eq(action), eq(resourceType),
                eq(resourceId), detail.capture());
        return mapper.readTree(detail.getValue());
    }

    private static ChatRun run() {
        return new ChatRun(UUID.randomUUID().toString(), UUID.randomUUID().toString(), USER,
                WORKSPACE, "idem-" + UUID.randomUUID(), "hash", "openai", "gpt-test",
                "workspace", "running");
    }

    private static Session session(String title) {
        Session session = new Session(WORKSPACE, USER, title);
        session.setId(UUID.randomUUID());
        return session;
    }
}
