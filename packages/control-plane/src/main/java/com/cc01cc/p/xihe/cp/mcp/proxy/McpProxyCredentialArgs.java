package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;

/** task-1264: the argument parser for the CP-owned {@code acquire_credential} tool. */
public final class McpProxyCredentialArgs {

    private McpProxyCredentialArgs() {
    }

    public static String extract(ObjectMapper objectMapper, String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode credentialId = root.path("params").path("arguments").path("credentialId");
            if (!credentialId.isTextual() || credentialId.textValue().isBlank()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                        "acquire_credential requires a credentialId argument");
            }
            String raw = credentialId.textValue().trim();
            if (raw.startsWith(ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX)) {
                raw = raw.substring(ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX.length());
            }
            return raw;
        } catch (JacksonException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENTS",
                    "Tool arguments must be valid JSON", e);
        }
    }
}
