package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.entity.TerminalSandbox;
import com.cc01cc.p.xihe.cp.repository.TerminalSandboxRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * task-1726 (D-1985): record the Runtime-owned terminal lifecycle observed in a
 * successful MCP tool result.
 *
 * <p>This is deliberately a projection: it never provisions, never authorizes
 * file access and never maps the MXC agent user to an XH member. A failure to
 * record must not fail the tool call, so callers invoke it best-effort.</p>
 */
@Service
public class TerminalSandboxRegistry {

    private static final Logger logger = LoggerFactory.getLogger(TerminalSandboxRegistry.class);
    private static final Pattern CLOSED_TERMINAL =
            Pattern.compile("closed\\s+(term-[A-Za-z0-9-]+)");

    private final TerminalSandboxRepository repository;
    private final ObjectMapper objectMapper;

    public TerminalSandboxRegistry(TerminalSandboxRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void observe(McpInvocation invocation, String toolName, String responseBody) {
        if ("terminal_start".equals(toolName)) {
            recordStart(invocation, responseBody);
        } else if ("terminal_close".equals(toolName)) {
            recordClose(responseBody);
        }
    }

    private void recordStart(McpInvocation invocation, String responseBody) {
        JsonNode payload = jsonPayload(responseBody);
        if (payload == null) {
            return;
        }
        String terminalId = text(payload, "terminalId");
        String sandboxId = text(payload, "sandboxId");
        String ephemeralWorkspacePath = text(payload, "ephemeralWorkspacePath");
        if (terminalId == null || sandboxId == null || ephemeralWorkspacePath == null) {
            logger.warn("[LIFECYCLE] service=cp event=terminal_start_unparsed invocationId={}",
                    invocation.getId());
            return;
        }
        String resultRunId = text(payload, "runId");
        if (resultRunId != null && invocation.getRunId() != null
                && !resultRunId.equals(invocation.getRunId())) {
            logger.warn(
                    "[LIFECYCLE] service=cp event=terminal_run_mismatch invocationId={} resultRunId={}",
                    invocation.getId(), resultRunId);
            return;
        }
        Optional<TerminalSandbox> existing = repository.findByTerminalId(terminalId);
        if (existing.isPresent()
                && TerminalSandbox.STATUS_RELEASED.equals(existing.get().getStatus())) {
            return;
        }
        TerminalSandbox row = existing.orElseGet(TerminalSandbox::new);
        if (row.getId() == null) {
            row.setId(UUID.randomUUID());
        }
        row.setTerminalId(terminalId);
        row.setSandboxId(sandboxId);
        row.setEphemeralWorkspacePath(ephemeralWorkspacePath);
        row.setRunId(uuid(invocation.getRunId()));
        row.setSessionId(uuid(invocation.getSessionId()));
        row.setWorkspaceId(uuid(invocation.getWorkspaceId()));
        row.setUserId(uuid(invocation.getUserId()));
        row.setAgentUserName(text(payload, "agentUserName"));
        row.setAgentUserSid(text(payload, "agentUserSid"));
        row.setStatus(TerminalSandbox.STATUS_ACTIVE);
        row.setStartedAt(Instant.now());
        repository.save(row);
    }

    private void recordClose(String responseBody) {
        String terminalId = closedTerminalId(responseBody);
        if (terminalId == null) {
            return;
        }
        repository.findByTerminalId(terminalId).ifPresent(row -> {
            if (TerminalSandbox.STATUS_RELEASED.equals(row.getStatus())) {
                return;
            }
            row.setStatus(TerminalSandbox.STATUS_RELEASED);
            row.setReleasedAt(Instant.now());
            repository.save(row);
        });
    }

    /**
     * Accepts both `result.structuredContent` and the older MCP text-content
     * carriage. Returns the first object payload; never a whole response.
     */
    JsonNode jsonPayload(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode result = root.path("result");
            if (result.isMissingNode() || result.isNull()) {
                result = root;
            }
            JsonNode structured = result.path("structuredContent");
            if (structured.isObject()) {
                return structured;
            }
            JsonNode content = result.path("content");
            if (content.isArray()) {
                for (JsonNode block : content) {
                    String text = block.path("text").asText("");
                    JsonNode parsed = parseJsonObject(text);
                    if (parsed != null) {
                        return parsed;
                    }
                }
            }
            return result.isObject() ? result : null;
        } catch (Exception error) {
            logger.warn("[LIFECYCLE] service=cp event=terminal_result_parse_failed failureType={}",
                    error.getClass().getSimpleName());
            return null;
        }
    }

    String closedTerminalId(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        JsonNode payload = jsonPayload(responseBody);
        if (payload != null) {
            String fromJson = text(payload, "terminalId");
            if (fromJson != null) {
                return fromJson;
            }
        }
        Matcher matcher = CLOSED_TERMINAL.matcher(responseBody);
        return matcher.find() ? matcher.group(1) : null;
    }

    private JsonNode parseJsonObject(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            JsonNode parsed = objectMapper.readTree(text);
            return parsed.isObject() ? parsed : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    private static UUID uuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
