package com.cc01cc.p.xihe.cp.provider;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ApiRequestValidatorOperationDispatchTest {

    private final ApiInputTypeService types = new ApiInputTypeService(
            new tools.jackson.databind.ObjectMapper());
    private final ApiRequestValidator validator = new ApiRequestValidator(types);

    @Test
    void embeddingAcceptsStrictJsonObjects() {
        ApiRequestValidator.Result result = validator.validate(
                "openai-embeddings", 1, "{\"model\":\"${xh.model}\",\"input\":\"${xh.user_input}\"}");

        assertTrue(result.valid(), "embedding object should validate: " + result.diagnostics());
        assertTrue(result.diagnostics().isEmpty());
    }

    @Test
    void embeddingRejectsMalformedJsonAndNonObjects() {
        ApiRequestValidator.Result malformed = validator.validate("openai-embeddings", 1, "{\"input\":");
        ApiRequestValidator.Result array = validator.validate("openai-embeddings", 1, "[]");
        ApiRequestValidator.Result scalar = validator.validate("openai-embeddings", 1, "\"input\"");
        ApiRequestValidator.Result duplicateKey =
                validator.validate("openai-embeddings", 1, "{\"input\":\"one\",\"input\":\"two\"}");

        assertFalse(malformed.valid());
        assertEquals("INVALID_JSON", malformed.diagnostics().getFirst().code());
        assertFalse(duplicateKey.valid());
        assertEquals("INVALID_JSON", duplicateKey.diagnostics().getFirst().code());
        assertFalse(array.valid());
        assertEquals("INVALID_REQUEST_SHAPE", array.diagnostics().getFirst().code());
        assertFalse(scalar.valid());
        assertEquals("INVALID_REQUEST_SHAPE", scalar.diagnostics().getFirst().code());
    }

    @Test
    void chatStillRequiresItsDeclaredConversationShape() {
        ApiRequestValidator.Result invalid = validator.validate("openai-chat-completions", 1, "{}");
        ApiRequestValidator.Result valid = validator.validate(
                "openai-chat-completions", 1,
                "{\"model\":\"${xh.model}\",\"messages\":[{\"role\":\"user\",\"content\":\"${xh.user_input}\"}]}");

        assertFalse(invalid.valid());
        assertTrue(invalid.diagnostics().stream().anyMatch(
                diagnostic -> diagnostic.code().equals("INVALID_REQUEST_SHAPE")));
        assertTrue(valid.valid(), "chat request should retain declared-shape validation");
    }

    @Test
    void unknownOperationsReturnAnExplicitUnsupportedDiagnostic() {
        ApiInputTypeService unsupportedTypes = mock(ApiInputTypeService.class);
        when(unsupportedTypes.contains("speech", 1)).thenReturn(true);
        when(unsupportedTypes.operation("speech", 1)).thenReturn("transcription");

        ApiRequestValidator.Result result =
                new ApiRequestValidator(unsupportedTypes).validate("speech", 1, "{}");

        assertFalse(result.valid());
        assertEquals(List.of("API_TYPE_OPERATION_UNSUPPORTED"),
                result.diagnostics().stream().map(ApiRequestValidator.Diagnostic::code).toList());
    }
}
