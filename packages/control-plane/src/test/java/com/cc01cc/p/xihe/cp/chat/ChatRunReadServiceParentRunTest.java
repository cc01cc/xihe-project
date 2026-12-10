package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunTransportAttemptRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.domain.Pageable;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** task-2279: the nested-run read face exposes the durable parent link. */
class ChatRunReadServiceParentRunTest {

    private static final String SESSION = "11111111-1111-1111-1111-111111111111";
    private static final String PARENT = "22222222-2222-2222-2222-222222222222";

    @Test
    void listSessionRunsProjectsParentRunId() {
        ChatRunRepository runs = Mockito.mock(ChatRunRepository.class);
        ChatRun child = new ChatRun("33333333-3333-3333-3333-333333333333", SESSION,
                "user-1", "ws-1", "idem-child", "hash", "provider", "model",
                "workspace", "succeeded");
        child.setParentRunId(PARENT);
        ChatRun root = new ChatRun("44444444-4444-4444-4444-444444444444", SESSION,
                "user-1", "ws-1", "idem-root", "hash", "provider", "model",
                "workspace", "succeeded");
        when(runs.findBySessionIdOrderByCreatedAtDescIdDesc(eq(SESSION), any(Pageable.class)))
                .thenReturn(List.of(child, root));
        ChatRunReadService service = new ChatRunReadService(
                runs,
                Mockito.mock(ChatRunTransportAttemptRepository.class),
                Mockito.mock(ApprovalService.class),
                Mockito.mock(MessageRepository.class),
                Mockito.mock(ConfigService.class),
                new ObjectMapper());

        Map<String, Object> body = service.listSessionRuns(SESSION, 0, 100);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("runs");
        assertEquals(PARENT, items.get(0).get("parentRunId"));
        assertNull(items.get(1).get("parentRunId"));
    }
}
