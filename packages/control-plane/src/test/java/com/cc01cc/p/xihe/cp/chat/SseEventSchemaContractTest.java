package com.cc01cc.p.xihe.cp.chat;

import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validates Control Plane session SSE payloads against the single-source contract
 * {@code spec/protocol/event-stream.schema.json}.
 */
class SseEventSchemaContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path SCHEMA_PATH = Path.of("..", "..", "spec", "protocol", "event-stream.schema.json");

    @Test
    void cpSsePayloadsConformToSingleSourceSchema() throws Exception {
        String schemaText = Files.readString(SCHEMA_PATH);
        JsonNode rootSchema = MAPPER.readTree(schemaText);
        assertTrue(rootSchema.path("$defs").has("token"));
        assertTrue(rootSchema.path("$defs").has("derived_state_changed"));

        SchemaRegistry registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
        Schema schema = registry.getSchema(schemaText, InputFormat.JSON);

        List<String> validFrames = List.of(
                """
                {"type":"token","content":"hello","hint":"text","runId":"r-1"}
                """,
                """
                {"type":"tool_call","tool":"read_file","arguments":{"path":"README.md"},"toolCallId":"tc-1","run_id":"r-1"}
                """,
                """
                {"type":"tool_result","tool":"read_file","result":"ok","toolCallId":"tc-1","status":"completed"}
                """,
                """
                {"type":"approval_request","requestId":"req-1","runId":"r-1","sessionId":"s-1","tool":"run_shell","state":"pending","replayed":false}
                """,
                """
                {"type":"derived_state_changed","sessionId":"s-2","runId":"r-2","state":"active","at":"2026-12-10T16:00:00Z"}
                """,
                """
                {"type":"error","code":"INTERNAL_ERROR","requestId":"rq-1","runId":"r-1","retryable":false,"outcome":"error"}
                """,
                """
                {"type":"done","requestId":"rq-1","runId":"r-1","outcome":"completed","synthetic":false}
                """
        );

        for (String frame : validFrames) {
            List<Error> errors = schema.validate(frame, InputFormat.JSON);
            assertEquals(List.of(), errors, () -> "Schema rejected valid CP frame: " + frame + " -> " + errors);
        }

        // Negative probe: derived_state_changed missing required "at" or invalid error/token
        List<Error> invalidToken = schema.validate("{\"type\":\"token\",\"hint\":\"text\"}", InputFormat.JSON);
        assertFalse(invalidToken.isEmpty(), "token without content must fail schema validation");
    }
}
