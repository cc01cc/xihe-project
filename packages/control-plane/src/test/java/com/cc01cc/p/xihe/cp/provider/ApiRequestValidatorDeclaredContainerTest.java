package com.cc01cc.p.xihe.cp.provider;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1078 requirement 7: {@link ApiRequestValidator} must take the conversation container from the
 * API Type declaration ({@code requestShape}), not from a type-name guess.
 *
 * <p>The old rule -- a hard-coded two-id switch between {@code input} and {@code messages} --
 * accepted one name pair. Both halves are pinned here: acceptance of the declared container, and rejection of the
 * top-level array the declaration does not name. The second half is what stops a fix that quietly
 * accepts both shapes (card requirement 5).</p>
 */
class ApiRequestValidatorDeclaredContainerTest {

    private static final String RESPONSES = "openai-responses";

    private final ApiInputTypeService types = new ApiInputTypeService(
            new com.fasterxml.jackson.databind.ObjectMapper());
    private final ApiRequestValidator validator = new ApiRequestValidator(types);

    @Test
    void containerIsDerivedFromEveryChatDeclaration() {
        assertEquals("messages", containerOf("openai-chat-completions"));
        assertEquals("messages", containerOf("anthropic-messages"));
        assertEquals("input", containerOf(RESPONSES));
    }

    @Test
    void declarationWithoutConversationPathHasNoContainerAndIsNotGuessed() {
        assertNull(ApiRequestValidator.conversationContainer("model, parameters"),
                "a declaration that names no message array must yield no container (explicit failure path)");
        assertNull(ApiRequestValidator.conversationContainer("model, output.choices"),
                "response-side paths must not be mistaken for the request container");
    }

    @Test
    void responsesAcceptsTheDeclaredContainer() {
        ApiRequestValidator.Result result = validator.validate(RESPONSES, 1,
                "{\"model\":\"${xh.model}\",\"input\":[{\"role\":\"user\","
                        + "\"content\":\"${xh.user_input}\"}]}");
        assertTrue(result.valid(), "declared shape must be publishable: " + result.diagnostics());
    }

    @Test
    void responsesRejectsTheTopLevelContainerTheDeclarationDoesNotName() {
        ApiRequestValidator.Result result = validator.validate(RESPONSES, 1,
                "{\"model\":\"${xh.model}\",\"messages\":[{\"role\":\"user\",\"content\":\"${xh.user_input}\"}]}");
        assertFalse(result.valid(), "accepting both containers would be the forbidden relaxation");
        assertTrue(codes(result).contains("INVALID_REQUEST_SHAPE"),
                "must fail as a shape problem, got " + result.diagnostics());
    }

    @Test
    void historySlotMustSitInsideTheDeclaredContainer() {
        assertTrue(validator.validate(RESPONSES, 1, "{\"model\":\"${xh.model}\",\"input\":["
                + "{\"role\":\"system\",\"content\":\"${xh.agent_instructions}\"},\"${xh.conversation_history}\","
                + "{\"role\":\"user\",\"content\":\"${xh.user_input}\"}]}").valid(),
                "the history slot is legal at its declared container path");
        ApiRequestValidator.Result stray = validator.validate(RESPONSES, 1,
                "{\"model\":\"${xh.model}\",\"messages\":[\"${xh.conversation_history}\","
                        + "{\"role\":\"user\",\"content\":\"${xh.user_input}\"}]}");
        assertFalse(stray.valid(), "a slot outside the declared container is not a legal position");
        assertTrue(codes(stray).contains("INVALID_VARIABLE_POSITION"),
                "the history slot must be rejected positionally, got " + stray.diagnostics());
    }

    @Test
    void ragSlotFollowsTheResponsesShapeRuleNotTheRenamedId() {
        assertTrue(validator.validate(RESPONSES, 1, "{\"model\":\"${xh.model}\",\"input\":["
                + "{\"role\":\"user\",\"content\":\"${xh.rag_context}\"}]}").valid(),
                "the Responses shape accepts RAG at input[i].content; selection must be by shape, "
                        + "so the renamed id keeps that rule");
        assertFalse(validator.validate(RESPONSES, 1, "{\"model\":\"${xh.model}\",\"input\":["
                + "{\"role\":\"system\",\"content\":\"${xh.rag_context}\"}]}").valid(),
                "only user/assistant/tool records carry a RAG-bearing position");
    }

    @Test
    void otherChatTypesKeepTheirExistingContainerRules() {
        assertTrue(validator.validate("openai-chat-completions", 1,
                "{\"model\":\"${xh.model}\",\"messages\":[{\"role\":\"user\",\"content\":\"${xh.user_input}\"}]}").valid());
        assertFalse(validator.validate("openai-chat-completions", 1,
                "{\"model\":\"${xh.model}\",\"input\":{\"messages\":[{\"role\":\"user\","
                        + "\"content\":\"${xh.user_input}\"}]}}").valid(),
                "a nested container must not become legal for openai just because another type uses one");
        assertTrue(validator.validate(RESPONSES, 1,
                "{\"model\":\"${xh.model}\",\"input\":[{\"role\":\"user\",\"content\":\"${xh.user_input}\"}]}").valid());
        assertTrue(validator.validate("anthropic-messages", 1,
                "{\"model\":\"${xh.model}\",\"max_tokens\":4096,\"messages\":[{\"role\":\"user\","
                        + "\"content\":\"${xh.user_input}\"}]}").valid());
    }

    private String containerOf(String type) {
        return ApiRequestValidator.conversationContainer(
                String.valueOf(types.require(type, 1).get("requestShape")));
    }

    private static List<String> codes(ApiRequestValidator.Result result) {
        return result.diagnostics().stream().map(ApiRequestValidator.Diagnostic::code).toList();
    }
}
