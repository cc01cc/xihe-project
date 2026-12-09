package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** task-1673: omitted TO is message-only; explicit TO=[] keeps D-1273; TO on no-agent stays 400. */
class ChatMessageOnlyFlowTest {

    @Test
    void omittedTargetSelectionIsAnOrdinaryMessageEvenWithoutAgents() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(null, false, false, false, false);

        assertTrue(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }

    @Test
    void explicitEmptySelectionKeepsItsSuppressedRunSemantics() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of(), true, false, false, false);

        assertFalse(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }

    @Test
    void explicitTargetsWithoutAnAgentStillRequireARecipient() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of("participant-1"), false, false, false, false);

        assertFalse(routing.ordinaryMessage());
        assertTrue(routing.recipientCheckRequired());
    }

    @Test
    void explicitAgentRunWithAResolvedRecipientIsNotBlocked() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of("participant-1"), false, true, false, false);

        assertFalse(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }

    @Test
    void humanOnlyTargetsRemainValidWithoutAnAgentRecipient() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(List.of("human-1"), false, false, true, false);

        assertFalse(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }

    @Test
    void ccOnlySelectionRidesAnAcceptedRun() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(null, false, true, false, true);

        assertFalse(routing.ordinaryMessage(),
                "CC observers need a Run to carry the notify round");
        assertFalse(routing.recipientCheckRequired());
    }

    @Test
    void ccWithoutAnAgentRecipientKeepsMessageOnlyShape() {
        ChatMessageOnlyFlow.Routing routing =
                ChatMessageOnlyFlow.route(null, false, false, false, true);

        assertTrue(routing.ordinaryMessage());
        assertFalse(routing.recipientCheckRequired());
    }
}
