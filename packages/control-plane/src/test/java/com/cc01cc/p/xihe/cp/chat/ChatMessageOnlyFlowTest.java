package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** task-1673: omitted TO is message-only; explicit TO=[] keeps D-1273; TO on no-agent stays 400. */
class ChatMessageOnlyFlowTest {

    @Test
    void omittedTargetSelectionIsAnOrdinaryMessageEvenWithoutAgents() {
        ChatMessageOnlyFlow.Routing routing = ChatMessageOnlyFlow.route(null, null, false, false);

        assertTrue(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }

    @Test
    void explicitEmptySelectionKeepsItsSuppressedRunSemantics() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of(), null, true, false);

        assertFalse(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }

    @Test
    void explicitTargetsWithoutAnAgentStillRequireARecipient() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of("participant-1"), null, false, false);

        assertFalse(routing.ordinaryMessage());
        assertTrue(routing.recipientCheckRequired());
    }

    @Test
    void explicitAgentRunWithAResolvedRecipientIsNotBlocked() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of("participant-1"), null, false, true);

        assertFalse(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }
}
