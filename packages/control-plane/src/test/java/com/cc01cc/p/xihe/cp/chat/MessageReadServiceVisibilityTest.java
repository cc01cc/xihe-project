package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * PLAN-0630 M5b / D3: a wake instruction is persisted as the Run's user Message so the model sees
 * it, but it is not a user turn. {@link Message#VISIBILITY_INTERNAL} keeps it out of the single
 * public read entry ({@code listVisibleMessages}) while dispatch still reads its content.
 */
class MessageReadServiceVisibilityTest {

    private static final String SESSION_ID = "11111111-1111-1111-1111-111111111111";
    private static final String WORKSPACE_ID = "22222222-2222-2222-2222-222222222222";
    private static final String BRANCH_ID = "33333333-3333-3333-3333-333333333333";
    private static final String RUN_ID = "44444444-4444-4444-4444-444444444444";

    private MessageRepository messageRepository;
    private MessageReadService service;

    @BeforeEach
    void setUp() {
        messageRepository = Mockito.mock(MessageRepository.class);
        service = new MessageReadService(
                messageRepository,
                Mockito.mock(ChatRunRepository.class),
                Mockito.mock(McpInvocationService.class),
                Mockito.mock(JobStateService.class),
                Mockito.mock(BranchPathService.class),
                new ObjectMapper(),
                com.cc01cc.p.xihe.cp.chat.SessionReadMemoryGuard.disabled());
    }

    private static Message message(MessageRole role, String content, String visibility) {
        Message message = new Message(SESSION_ID, role, content);
        message.setId(UUID.randomUUID());
        message.setRunId(RUN_ID);
        message.setBranchId(BRANCH_ID);
        message.setVisibility(visibility);
        return message;
    }

    @Test
    void internal_wake_instruction_is_hidden_from_the_conversation_list() {
        Message userTurn = message(MessageRole.USER, "please answer", Message.VISIBILITY_USER);
        Message wake = message(MessageRole.USER,
                "[mention wake wake:mention:44444444-4444-4444-4444-444444444444] respond to the conversation.",
                Message.VISIBILITY_INTERNAL);
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc(SESSION_ID))
                .thenReturn(List.of(userTurn, wake));

        BranchPathService.BranchVisibility visibility =
                new BranchPathService.BranchVisibility(BRANCH_ID, Map.of());

        List<Map<String, Object>> listed =
                service.listVisibleMessages(SESSION_ID, WORKSPACE_ID, BRANCH_ID, visibility);

        assertEquals(1, listed.size());
        assertEquals("please answer", listed.get(0).get("content"));
        assertTrue(listed.stream().noneMatch(row -> String.valueOf(row.get("content")).contains("mention wake")));
    }

    /**
     * PLAN-0761 (BL-555): the reasoning field projects onto the public message view and is
     * omitted (not null) for Messages written before V150 — the same "absent ⇒ no thinking
     * block" contract the UI already has for toolCalls.
     */
    @Test
    void reasoning_projects_only_when_present() {
        Message withReasoning = message(MessageRole.ASSISTANT, "answer", Message.VISIBILITY_USER);
        withReasoning.setReasoning("thinking about the answer");
        Message withoutReasoning = message(MessageRole.ASSISTANT, "older answer", Message.VISIBILITY_USER);
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc(SESSION_ID))
                .thenReturn(List.of(withReasoning, withoutReasoning));

        BranchPathService.BranchVisibility visibility =
                new BranchPathService.BranchVisibility(BRANCH_ID, Map.of());

        List<Map<String, Object>> listed =
                service.listVisibleMessages(SESSION_ID, WORKSPACE_ID, BRANCH_ID, visibility);

        assertEquals(2, listed.size());
        assertEquals("thinking about the answer", listed.get(0).get("reasoning"));
        assertTrue(!listed.get(1).containsKey("reasoning"),
                "pre-V150 rows must omit reasoning instead of sending null");
    }

    /**
     * task-988: the durable snapshot stores a bounded preview string, so the read side exposes
     * {@code resultTruncated} instead of forcing every client to sniff the marker, and normalizes
     * the older CP JSON bound marker into the same readable text.
     */
    @Test
    void tool_result_truncation_is_exposed_and_legacy_marker_is_normalized() {
        Message current = message(MessageRole.ASSISTANT, "answer", Message.VISIBILITY_USER);
        current.setToolCalls("""
                {"version":1,"truncated":false,"total":2,"calls":[
                  {"id":"c1","name":"read_file","arguments":"{}","status":"completed",
                   "result":"head\\n[truncated: first 3800 of 9000 chars]","startedAt":"2026-11-24T00:00:00Z"},
                  {"id":"c2","name":"execute_command","arguments":"{}","status":"completed",
                   "result":"{\\"__xihe_truncated__\\":true,\\"__chars__\\":5000,\\"__prefix__\\":\\"head\\"}"}
                ]}
                """);
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc(SESSION_ID))
                .thenReturn(List.of(current));

        BranchPathService.BranchVisibility visibility =
                new BranchPathService.BranchVisibility(BRANCH_ID, Map.of());

        List<Map<String, Object>> listed =
                service.listVisibleMessages(SESSION_ID, WORKSPACE_ID, BRANCH_ID, visibility);

        assertEquals(1, listed.size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> calls = (List<Map<String, Object>>) listed.get(0).get("toolCalls");
        assertEquals(2, calls.size());
        assertEquals(true, calls.get(0).get("resultTruncated"), "explicit marker must surface a flag");
        assertEquals(true, calls.get(1).get("resultTruncated"));
        assertEquals("head\n[truncated: first 4 of 5000 chars]", calls.get(1).get("result"));
        assertEquals(5000, calls.get(1).get("resultBytes"));
    }

    @Test
    void tool_calls_revalidate_entity_refs_and_keep_numeric_refs() {
        Message current = message(MessageRole.ASSISTANT, "answer", Message.VISIBILITY_USER);
        current.setToolCalls("""
                {"version":1,"truncated":false,"total":1,"calls":[
                  {"id":"c1","name":"team_task_get","arguments":"{}","status":"completed",
                   "result":"{\\"refs\\":4}","startedAt":"2026-11-24T00:00:00Z",
                   "entityRefs":[
                     {"kind":"task","id":"22222222-2222-2222-2222-222222222222",
                      "workspaceId":"11111111-1111-1111-1111-111111111111","label":"Fix login"},
                     {"kind":"file","id":"src/secret.ts"},
                     {"kind":"run","id":"https://example.invalid"}]}
                ]}
                """);
        when(messageRepository.findBySessionIdOrderByCreatedAtAsc(SESSION_ID))
                .thenReturn(List.of(current));

        BranchPathService.BranchVisibility visibility =
                new BranchPathService.BranchVisibility(BRANCH_ID, Map.of());

        List<Map<String, Object>> listed =
                service.listVisibleMessages(SESSION_ID, WORKSPACE_ID, BRANCH_ID, visibility);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> calls = (List<Map<String, Object>>) listed.get(0).get("toolCalls");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> refs = (List<Map<String, Object>>) calls.get(0).get("entityRefs");
        assertEquals(1, refs.size());
        assertEquals("task", refs.get(0).get("kind"));
        assertEquals("{\"refs\":4}", calls.get(0).get("result"));
        assertTrue(!calls.get(0).toString().contains("src/secret.ts"));
        assertTrue(!calls.get(0).toString().contains("example.invalid"));
    }
}
