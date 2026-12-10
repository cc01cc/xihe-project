package com.cc01cc.p.xihe.cp.provider.service;


import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ApiRequestValidator;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-2199 / WUI-014: publishing a non-chat template must not be blocked by the chat-only
 * validator. Chat still delegates; non-chat accepts exactly one strict JSON object.
 */
class ApiRequestTemplateServicePublishValidationTest {

    private final ObjectMapper json = new ObjectMapper();
    private final ApiInputTypeService types = mock(ApiInputTypeService.class);
    private final ApiRequestValidator validator = mock(ApiRequestValidator.class);
    private final ApiRequestTemplateService service = new ApiRequestTemplateService(
            null, null, null, null, json, types, validator, null, null,
            mock(RequesterAuthority.class),
            com.cc01cc.p.xihe.cp.support.TestInstanceIdentity.mock());

    @Test
    void chatStillUsesTheShapeValidator() {
        when(types.operation("openai-chat-completions", 1)).thenReturn("chat");
        when(validator.validate("openai-chat-completions", 1, "{}"))
                .thenReturn(new ApiRequestValidator.Result(false,
                        List.of(new ApiRequestValidator.Diagnostic(
                                "INVALID_REQUEST_SHAPE", "$.messages", "must be an array"))));

        assertThat(service.publishedBodyValid("openai-chat-completions", 1, "{}")).isFalse();
    }

    @Test
    void embeddingPublishesAJsonObjectWithoutTheChatValidator() {
        when(types.operation("openai-embeddings", 1)).thenReturn("embedding");

        assertThat(service.publishedBodyValid(
                "openai-embeddings", 1, "{\"input\":\"${xh.user_input}\"}")).isTrue();
    }

    @Test
    void nonChatRejectsInvalidJson() {
        when(types.operation("openai-embeddings", 1)).thenReturn("embedding");

        assertThat(service.publishedBodyValid("openai-embeddings", 1, "{\"input\":")).isFalse();
        assertThat(service.publishedBodyValid("openai-embeddings", 1, "[]")).isFalse();
    }
}
