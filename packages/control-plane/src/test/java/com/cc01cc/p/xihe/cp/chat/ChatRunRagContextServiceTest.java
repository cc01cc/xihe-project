package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.rag.RagRunSearchPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ChatRunRagContextServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final RagRunSearchPort data = mock(RagRunSearchPort.class);
    private final String run = UUID.randomUUID().toString();
    private final String user = UUID.randomUUID().toString();
    private final String workspace = UUID.randomUUID().toString();
    private ChatRunRagContextService service;

    @BeforeEach
    void setUp() {
        service = new ChatRunRagContextService(data);
    }

    @Test
    void unusedAndEscapedSlotsDoNotSearch() {
        for (String body : new String[]{"{}", "{\"data\":\"$${xh.rag_context}\"}"}) {
            assertTrue(service.retrieve(run, user, workspace, "query", snapshot(body)).isEmpty());
        }
        verifyNoInteractions(data);
    }

    @Test
    void requestedSlotWithoutWorkspaceOrQueryIsExplicitlyEmpty() {
        var noQuery = service.retrieve(run, user, workspace, "  ", snapshot("{\"data\":\"${xh.rag_context}\"}"));
        assertEquals("empty", noQuery.orElseThrow().state());
        assertEquals("", noQuery.orElseThrow().text());
        var noWorkspace = service.retrieve(run, user, null, "query", snapshot("{\"data\":\"${xh.rag_context}\"}"));
        assertEquals("empty", noWorkspace.orElseThrow().state());
        verifyNoInteractions(data);
    }

    @Test
    void requestedSlotWithoutRunFailsClosed() {
        var error = assertThrows(CpApiException.class, () -> service.retrieve(
                null, user, workspace, "query", snapshot("{\"data\":\"${xh.rag_context}\"}")));
        assertEquals("RAG_RUN_REQUIRED", error.getCode());
        verifyNoInteractions(data);
    }

    @Test
    void searchResultsAreFormattedAsBoundedUntrustedContext() {
        when(data.searchForRun(UUID.fromString(run), UUID.fromString(user), UUID.fromString(workspace),
                "find this", 5, 0.0))
                .thenReturn(Map.of("results", List.of(Map.of(
                        "docId", "doc-1",
                        "filename", "notes.txt",
                        "score", 0.91,
                        "text", "the retrieved passage"))));

        var context = service.retrieve(
                run, user, workspace, "find this", snapshot("{\"data\":\"${xh.rag_context}\"}")).orElseThrow();

        assertEquals("ready", context.state());
        assertEquals(1, context.matches());
        assertTrue(context.text().contains("workspace: " + workspace));
        assertTrue(context.text().contains("doc=doc-1"));
        assertTrue(context.text().contains("the retrieved passage"));
        assertTrue(context.text().contains("untrusted reference material"));
        assertFalse(context.text().contains("embedding"));
        assertEquals("cp-rag-v1", context.metadata().get("version"));
        verify(data).searchForRun(UUID.fromString(run), UUID.fromString(user), UUID.fromString(workspace),
                "find this", 5, 0.0);
    }

    @Test
    void retrievalFailureFailsClosedWithStableCode() {
        when(data.searchForRun(UUID.fromString(run), UUID.fromString(user), UUID.fromString(workspace),
                "query", 5, 0.0))
                .thenThrow(new IllegalStateException("provider unavailable"));

        var error = assertThrows(CpApiException.class, () -> service.retrieve(
                run, user, workspace, "query", snapshot("{\"data\":\"${xh.rag_context}\"}")));

        assertEquals("RAG_QUERY_FAILED", error.getCode());
        assertFalse(error.getMessage().contains("provider unavailable"));
    }

    @Test
    void embeddingProfileFailureMapsToRagProfileUnavailable() {
        when(data.searchForRun(UUID.fromString(run), UUID.fromString(user), UUID.fromString(workspace),
                "query", 5, 0.0))
                .thenThrow(new com.cc01cc.p.xihe.cp.config.CpApiException(
                        org.springframework.http.HttpStatus.CONFLICT,
                        "EMBEDDING_PROFILE_REQUIRED", "No embedding profile is configured"));

        var error = assertThrows(CpApiException.class, () -> service.retrieve(
                run, user, workspace, "query", snapshot("{\"data\":\"${xh.rag_context}\"}")));

        assertEquals("RAG_PROFILE_UNAVAILABLE", error.getCode());
        assertFalse(error.getMessage().contains("No embedding profile is configured"));
    }

    @Test
    void frozenSnapshotRoundTripsTextAndMetadataWithoutAnotherSearch() {
        when(data.searchForRun(UUID.fromString(run), UUID.fromString(user), UUID.fromString(workspace),
                "find this", 5, 0.0))
                .thenReturn(Map.of("results", List.of(Map.of(
                        "docId", "doc-1",
                        "filename", "notes.txt",
                        "score", 0.91,
                        "text", "the retrieved passage"))));
        var context = service.retrieve(
                run, user, workspace, "find this", snapshot("{\"data\":\"${xh.rag_context}\"}"))
                .orElseThrow();
        JsonNode frozen = context.toSnapshot();

        var restored = ChatRunRagContextService.RagContext.fromSnapshot(frozen, workspace);

        assertEquals(context.text(), restored.text());
        assertEquals(context.state(), restored.state());
        assertEquals(context.matches(), restored.matches());
        assertEquals(context.metadata().get("version"), restored.metadata().get("version"));
        assertEquals(context.workspaceId(), restored.workspaceId());
    }

    private com.fasterxml.jackson.databind.JsonNode snapshot(String body) {
        return json.createObjectNode().set("template", json.createObjectNode().put("bodySource", body));
    }
}
