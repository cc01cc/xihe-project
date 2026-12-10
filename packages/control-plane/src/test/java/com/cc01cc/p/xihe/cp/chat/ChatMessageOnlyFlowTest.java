package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2197: the effective TO set is the only reason a send creates a Run. Empty (absent default,
 * explicit clear, or no @Agent) is a plain conversation message; a non-empty selection still needs
 * an enabled Agent recipient unless every target is a HUMAN notification.
 *
 * <p>task-2278: an empty TO records the message only and must not rewrite the stored default.</p>
 */
class ChatMessageOnlyFlowTest {

    @Test
    void emptyEffectiveTargetsAreAnOrdinaryMessage() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of(), true, false, false);

        assertTrue(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }

    @Test
    void absentTargetsAreAnOrdinaryMessage() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(null, true, false, false);

        assertTrue(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }

    @Test
    void explicitTargetsWithoutAnAgentStillRequireARecipient() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of(UUID.randomUUID()), false, false, false);

        assertFalse(routing.ordinaryMessage());
        assertTrue(routing.recipientCheckRequired());
    }

    @Test
    void explicitAgentRunWithAResolvedRecipientIsNotBlocked() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of(UUID.randomUUID()), true, false, false);

        assertFalse(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }

    @Test
    void humanOnlyTargetsRemainValidWithoutAnAgentRecipient() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of(UUID.randomUUID()), false, true, false);

        assertFalse(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }
}
