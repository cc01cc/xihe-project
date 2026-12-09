package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;

import java.util.Map;
import java.util.Set;

/**
 * The MCP layer refuses unknown / retired fields before dispatch: the notebook tool set replaced
 * the multi-note verbs, and an old client argument shape must read as INVALID_ARGUMENTS rather
 * than being half-interpreted by the service.
 */
public final class ScratchpadMcpArguments {

    private static final Set<String> APPEND_FIELDS =
            Set.of("notebookId", "revision", "operationKey", "body", "ttlDays");
    private static final Set<String> CREATE_FIELDS =
            Set.of("title", "body", "ttlDays", "operationKey");
    private static final Set<String> REPLACE_FIELDS =
            Set.of("notebookId", "revision", "operationKey",
                    "startLine", "endLine", "body", "ttlDays");
    private static final Set<String> CLEAR_FIELDS =
            Set.of("notebookId", "revision", "operationKey", "ttlDays");
    private static final Set<String> IMPORT_FIELDS =
            Set.of("notebookId", "revision", "operationKey", "fileId", "ttlDays");
    private static final Set<String> READ_FIELDS = Set.of(
            "notebookId", "mode", "fromLine", "fromParagraph", "maxLines", "maxParagraphs",
            "everyN", "query", "cursorRevision", "cursorLine", "cursorParagraph");

    private ScratchpadMcpArguments() {
    }

    public static Map<String, Object> parse(ObjectMapper mapper, String body, String toolName) {
        try {
            JsonNode args = mapper.readTree(body).path("params").path("arguments");
            if (!args.isObject()) {
                throw invalid("Scratchpad tool arguments must be a JSON object");
            }
            Map<String, Object> values = mapper.convertValue(args, new TypeReference<>() { });
            Set<String> allowed = allowedFields(toolName);
            if (!allowed.containsAll(values.keySet())) {
                throw invalid("Scratchpad tool arguments contain unsupported fields");
            }
            return values;
        } catch (JacksonException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                    "Tool arguments must be valid JSON", error);
        }
    }

    private static Set<String> allowedFields(String toolName) {
        return switch (toolName) {
            case "scratchpad_create" -> CREATE_FIELDS;
            case "scratchpad_append" -> APPEND_FIELDS;
            case "scratchpad_replace_range" -> REPLACE_FIELDS;
            case "scratchpad_clear" -> CLEAR_FIELDS;
            case "scratchpad_import" -> IMPORT_FIELDS;
            case "scratchpad_read" -> READ_FIELDS;
            case "scratchpad_overview" -> Set.of();
            default -> throw invalid("Unknown Scratchpad tool");
        };
    }

    private static CpApiException invalid(String message) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS", message);
    }
}
