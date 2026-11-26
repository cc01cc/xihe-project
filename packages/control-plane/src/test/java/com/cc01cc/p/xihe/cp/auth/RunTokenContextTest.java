package com.cc01cc.p.xihe.cp.auth;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1231 counterproofs, decision-table form.
 *
 * <p>These are the three cases the Lead asked for, expressed at the exact granularity the
 * controller uses ({@code McpProxyController.authorize()} calls {@link RunTokenContext#covers}):
 * a token minted for run-in-W1 must not act as W2, must not act as another session, and must
 * still work when the caller declares nothing. The HTTP wiring is one call site; the HTTP-level
 * reading needs a compiled stack and is listed in the evidence as pending.</p>
 */
class RunTokenContextTest {

    private final UUID sessionId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final RunTokenContext context = new RunTokenContext(
            UUID.randomUUID(), UUID.randomUUID(), sessionId, workspaceId, null);

    /** ① token(W1) + X-Workspace-Id: W2 => 403 RUN_CONTEXT_MISMATCH. */
    @Test
    void anotherWorkspaceIsNotCovered() {
        assertFalse(context.covers(UUID.randomUUID().toString(), null));
        assertFalse(context.covers(UUID.randomUUID().toString(), sessionId.toString()));
    }

    /** ② token + X-Session-Id: <another session> => 403. */
    @Test
    void anotherSessionIsNotCovered() {
        assertFalse(context.covers(null, UUID.randomUUID().toString()));
        assertFalse(context.covers(workspaceId.toString(), UUID.randomUUID().toString()));
    }

    /** ③ token + no declaration => 200 and executed in the token's context (not "reject all"). */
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
