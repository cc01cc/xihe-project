package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunTransportAttemptRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-2088: the public Run status carries only the safe half of the frozen working-root snapshot.
 */
class ChatRunReadServiceWorkingRootTest {

    private static final String RUN_ID = "77777777-7777-4777-8777-777777777777";
    private static final String SESSION_ID = "88888888-8888-4888-8888-888888888888";
    private static final String USER_ID = "99999999-9999-4999-8999-999999999999";
    private static final String WORKSPACE_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    private static final UUID ROOT_ID = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    private static final String PRIVATE_HOST_PATH = "H:/private/working-root";
    private static final Instant RESOLVED_AT = Instant.parse("2026-12-08T01:02:03Z");

    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final ApprovalService approvals = mock(ApprovalService.class);
    private final ConfigService config = mock(ConfigService.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ChatRunReadService service = new ChatRunReadService(
            runs,
            mock(ChatRunTransportAttemptRepository.class),
            approvals,
            mock(MessageRepository.class),
            config,
            objectMapper);

    @Test
    void snapshotProjectsRootIdSourceAndResolvedAtOnly() {
        ChatRun run = durableRow();
        run.getWorkingRoot().setRootId(ROOT_ID);
        run.getWorkingRoot().setHostPath(PRIVATE_HOST_PATH);
        run.getWorkingRoot().setSource("workspace_default");
        run.getWorkingRoot().setResolvedAt(RESOLVED_AT);
        serve(run);

        Map<String, Object> body = status();
        Map<?, ?> workingRoot = (Map<?, ?>) body.get("workingRoot");

        assertEquals(ROOT_ID.toString(), workingRoot.get("rootId"));
        assertEquals("workspace_default", workingRoot.get("source"));
        assertEquals(RESOLVED_AT.toString(), workingRoot.get("resolvedAt"));
        assertEquals(Set.of("rootId", "source", "resolvedAt"), workingRoot.keySet());
    }

    @Test
    void historicalRunWithoutSnapshotProjectsNull() {
        ChatRun historical = durableRow();
        serve(historical);

        Map<String, Object> body = status();

        assertTrue(body.containsKey("workingRoot"),
                "the key stays present so absence is an explicit fact");
        assertNull(body.get("workingRoot"),
                "a Run predating the working-root snapshot must not invent a root");
    }

    @Test
    void privateHostPathNeverCrossesThePublicRunReadBoundary() throws Exception {
        ChatRun run = durableRow();
        run.getWorkingRoot().setRootId(ROOT_ID);
        run.getWorkingRoot().setHostPath(PRIVATE_HOST_PATH);
        run.getWorkingRoot().setSource("continuation");
        run.getWorkingRoot().setResolvedAt(RESOLVED_AT);
        serve(run);

        String encoded = objectMapper.writeValueAsString(status());

        assertFalse(encoded.contains("hostPath"),
                "the public projection must not expose a hostPath field");
        assertFalse(encoded.contains(PRIVATE_HOST_PATH),
                "the CP-private absolute host path must not appear anywhere in the response");
    }

    private ChatRun durableRow() {
        ChatRun run = new ChatRun();
        run.setId(UUID.fromString(RUN_ID));
        run.setSessionId(SESSION_ID);
        run.setUserId(USER_ID);
        run.setWorkspaceId(WORKSPACE_ID);
        run.setOrigin("user_submission");
        run.setStatus("running");
        return run;
    }

    private void serve(ChatRun run) {
        when(runs.findById(run.getId())).thenReturn(Optional.of(run));
        when(approvals.findActiveForRun(RUN_ID, USER_ID, WORKSPACE_ID)).thenReturn(List.of());
        when(config.effective(ChatRunReadService.AGENT_RUNTIME_DOMAIN,
                UUID.fromString(USER_ID), UUID.fromString(WORKSPACE_ID)))
                .thenReturn(new ConfigService.EffectiveConfig(
                        ChatRunReadService.AGENT_RUNTIME_DOMAIN, "rev-1", "user", Map.of()));
    }

    private Map<String, Object> status() {
        return service.getStatus(UUID.fromString(RUN_ID), RUN_ID, USER_ID, WORKSPACE_ID);
    }
}
