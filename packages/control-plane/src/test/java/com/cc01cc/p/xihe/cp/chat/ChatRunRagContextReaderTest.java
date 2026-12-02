package com.cc01cc.p.xihe.cp.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatRunRagContextReaderTest {

    private final ObjectMapper json = new ObjectMapper();
    private final String user = UUID.randomUUID().toString();
    private final String workspace = UUID.randomUUID().toString();
    private final String runId = UUID.randomUUID().toString();

    @Test
    void frozenDocumentIsReusedWithoutASecondSearch() {
        ChatRunRagContextService retrieve = mock(ChatRunRagContextService.class);
        ChatRunReadService runs = mock(ChatRunReadService.class);
        ObjectNode frozen = document("the first retrieval");

        ChatRunRagContextService.RagContext context = ChatRunRagContextReader.resolve(
                retrieve, runs, frozen, runId, user, workspace, "same question", snapshot());

        assertEquals("the first retrieval", context.text());
        verify(retrieve, never()).retrieve(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        verify(runs, never()).freezeRagContext(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void firstDispatchRetrievesAndFreezesTheDocument() {
        ChatRunRagContextService retrieve = mock(ChatRunRagContextService.class);
        ChatRunReadService runs = mock(ChatRunReadService.class);
        ChatRunRagContextService.RagContext context = new ChatRunRagContextService.RagContext(
                "cp-rag-v1", workspace, "workspace:" + workspace, "ready", 1, "fresh retrieval");
        when(retrieve.retrieve(runId, user, workspace, "question", snapshot())).thenReturn(java.util.Optional.of(context));

        ChatRunRagContextService.RagContext resolved = ChatRunRagContextReader.resolve(
                retrieve, runs, null, runId, user, workspace, "question", snapshot());

        assertEquals("fresh retrieval", resolved.text());
        verify(runs).freezeRagContext(runId, context);
    }

    @Test
    void templateWithoutRagSlotReturnsNoContext() {
        ChatRunRagContextService retrieve = mock(ChatRunRagContextService.class);
        ChatRunReadService runs = mock(ChatRunReadService.class);
        when(retrieve.retrieve(runId, user, workspace, "question", snapshot())).thenReturn(java.util.Optional.empty());

        ChatRunRagContextService.RagContext resolved = ChatRunRagContextReader.resolve(
                retrieve, runs, null, runId, user, workspace, "question", snapshot());

        org.junit.jupiter.api.Assertions.assertNull(resolved);
        verify(runs, never()).freezeRagContext(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    private ObjectNode document(String text) {
        ObjectNode node = json.createObjectNode();
        node.put("version", "cp-rag-v1");
        node.put("workspaceId", workspace);
        node.put("profile", "workspace:" + workspace);
        node.put("state", "ready");
        node.put("matches", 1);
        node.put("text", text);
        return node;
    }

    private com.fasterxml.jackson.databind.JsonNode snapshot() {
        return json.createObjectNode().set("template",
                json.createObjectNode().put("bodySource", "{\"data\":\"${xh.rag_context}\"}"));
    }
}
