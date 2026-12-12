package com.cc01cc.p.xihe.cp.auth;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunTokenContextTest {
    private final UUID sessionId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final RunTokenContext context = new RunTokenContext(
            UUID.randomUUID(), UUID.randomUUID(), sessionId, workspaceId, null);
    @Test
    void anotherWorkspaceIsNotCovered() {
        assertFalse(context.covers(UUID.randomUUID().toString(), null));
        assertFalse(context.covers(UUID.randomUUID().toString(), sessionId.toString()));
    }
    @Test
    void anotherSessionIsNotCovered() {
        assertFalse(context.covers(null, UUID.randomUUID().toString()));
        assertFalse(context.covers(workspaceId.toString(), UUID.randomUUID().toString()));
    }
    @Test
    void absentDeclarationsAreCovered() {
        assertTrue(context.covers(null, null));
        assertEquals(workspaceId.toString(), context.workspaceText());
    }
    @Test
    void matchingDeclarationsAreCovered() {
        assertTrue(context.covers(workspaceId.toString(), sessionId.toString()));
        assertTrue(context.covers(workspaceId.toString(), null));
        assertTrue(context.covers(null, sessionId.toString()));
    }
    @Test
    void workspacelessRunCoversNoDeclaredWorkspaceButReportsNone() {
        RunTokenContext workspaceless = new RunTokenContext(
                context.tokenId(), context.runId(), sessionId, null, null);
        assertNull(workspaceless.workspaceText());
        assertFalse(workspaceless.covers(workspaceId.toString(), null));
        assertTrue(workspaceless.covers(null, sessionId.toString()));
    }
}
