package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;

import java.util.Map;
import java.util.Set;

public final class ScratchpadMcpArguments {

    private static final Set<String> WRITE_FIELDS = Set.of("noteId", "revision", "title", "body", "refs");
    private static final Set<String> READ_FIELDS = Set.of("noteId");
    private static final Set<String> SEARCH_FIELDS = Set.of("query", "limit");

    private ScratchpadMcpArguments() {
    }

    public static Map<String, Object> parse(ObjectMapper mapper, String body, String toolName) {
        try {
            JsonNode args = mapper.readTree(body).path("params").path("arguments");
            if (!args.isObject()) {
                throw invalid("Scratchpad tool arguments must be a JSON object");
            }
            Map<String, Object> values = mapper.convertValue(args, new TypeReference<>() { });
            Set<String> allowed = switch (toolName) {
                case "scratchpad_write" -> WRITE_FIELDS;
                case "scratchpad_read" -> READ_FIELDS;
                case "scratchpad_search" -> SEARCH_FIELDS;
                default -> Set.of();
            };
            if (!allowed.containsAll(values.keySet())) {
                throw invalid("Scratchpad tool arguments contain unsupported fields");
            }
            return values;
        } catch (JsonProcessingException error) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                    "Tool arguments must be valid JSON", error);
        }
    }

    private static CpApiException invalid(String message) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS", message);
    }
}
