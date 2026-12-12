package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class McpBudgetChargeService {
    private static final Logger logger = LoggerFactory.getLogger(McpBudgetChargeService.class);
    static final String STDIO_SERVER_NAME = "__stdio__";
    static final String CODE_SESSION_PATH_REQUIRED = "MCP_BUDGET_SESSION_PATH_REQUIRED";
    private static final int MAX_PATH_NODES = 64;
    private final McpBudgetRecordService budgetRecords;
    private final SessionRepository sessions;
    private final ObjectMapper objectMapper;
    public McpBudgetChargeService(McpBudgetRecordService budgetRecords, SessionRepository sessions,
                                  ObjectMapper objectMapper) {
        this.budgetRecords = budgetRecords;
        this.sessions = sessions;
        this.objectMapper = objectMapper;
    }
    public static McpBudgetChargeService noOp() {
        return new McpBudgetChargeService(null, null, null) {
            @Override
            public ResponseEntity<String> run(UUID operationItemId, String workspaceId,
                                              String serverId, String leafSessionId, String runId,
                                              String principalId, String requestBody,
                                              Supplier<ResponseEntity<String>> sender) {
                return sender.get();
            }
            @Override
            public void releaseOnConfirmedTermination(UUID operationItemId, boolean confirmed) {
            }
        };
    }
    public record Charge(UUID operationItemId, String serverName,
                         McpBudgetTypes.Estimate estimate) {
    }
    public ResponseEntity<String> run(UUID operationItemId, String workspaceId, String serverId,
                                      String leafSessionId, String runId, String principalId,
                                      String requestBody, Supplier<ResponseEntity<String>> sender) {
        return run(operationItemId, workspaceId, serverId, leafSessionId, runId, principalId,
                requestBody, false, true, sender);
    }
    public ResponseEntity<String> run(UUID operationItemId, String workspaceId, String serverId,
                                      String leafSessionId, String runId, String principalId,
                                      String requestBody, boolean workspaceScope,
                                      boolean hasApplicationSession,
                                      Supplier<ResponseEntity<String>> sender) {
        if (!workspaceScope && !hasApplicationSession) {
            throw missingSession();
        }
        if (budgetRecords == null) {
            return sender.get();
        }
        Charge charge = begin(operationItemId, workspaceId, serverId, leafSessionId, runId,
                principalId, requestBody, workspaceScope);
        try {
            ResponseEntity<String> response = sender.get();
            complete(charge, response);
            return response;
        } catch (RuntimeException dispatchFailure) {
            abort(charge, dispatchFailure);
            throw dispatchFailure;
        }
    }
    public Charge begin(UUID operationItemId, String workspaceId, String serverId,
                        String leafSessionId, String runId, String principalId, String requestBody) {
        return begin(operationItemId, workspaceId, serverId, leafSessionId, runId, principalId,
                requestBody, false);
    }
    private Charge begin(UUID operationItemId, String workspaceId, String serverId,
                         String leafSessionId, String runId, String principalId,
                         String requestBody, boolean workspaceScope) {
        if (operationItemId == null) {
            throw new IllegalStateException("budget charge requires an operation item id");
        }
        String server = serverId == null || serverId.isBlank() ? STDIO_SERVER_NAME : serverId;
        UUID workspace;
        McpBudgetSessionPath path;
        try {
            workspace = requireUuid(workspaceId, "workspace");
            if (workspaceScope && (principalId == null || principalId.isBlank())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "A user principal is required for workspace budget attribution");
            }
            path = workspaceScope
                    ? McpBudgetSessionPath.workspace(workspaceId)
                    : sessionPath(leafSessionId);
        } catch (CpApiException rejection) {
            budgetRecords.recordRejected(operationItemId, uuidOrNull(workspaceId), server,
                    uuidOrNull(principalId), uuidOrNull(runId), uuidOrNull(leafSessionId), null,
                    CODE_SESSION_PATH_REQUIRED.equals(rejection.getCode())
                            ? McpBudgetTypes.LEVEL_SESSION : McpBudgetTypes.LEVEL_WORKSPACE,
                    rejection.getCode());
            throw rejection;
        }
        McpBudgetTypes.Estimate estimate =
                new McpBudgetTypes.Estimate(1L, 0L, byteSize(requestBody));
        budgetRecords.reserve(operationItemId, workspace, server, uuidOrNull(principalId),
                uuidOrNull(runId), path, estimate);
        return new Charge(operationItemId, server, estimate);
    }
    public void complete(Charge charge, ResponseEntity<String> response) {
        if (charge == null || response == null) {
            return;
        }
        int status = response.getStatusCode().value();
        String body = response.getBody();
        if (status >= 200 && status < 300 && !isToolError(body)) {
            budgetRecords.settle(charge.operationItemId(),
                    new McpBudgetTypes.Estimate(1L, 0L, byteSize(body)));
            return;
        }
        if (status >= 500) {
            logger.warn("[MCP_BUDGET] event=held_pending_termination status={} server={} "
                            + "operationItemId={}",
                    status, charge.serverName(), charge.operationItemId());
            return;
        }
        budgetRecords.release(charge.operationItemId(), "failed");
    }
    public void abort(Charge charge, RuntimeException failure) {
        if (charge == null) {
            return;
        }
        logger.warn("[MCP_BUDGET] event=released_on_dispatch_error server={} operationItemId={} "
                        + "failureType={}",
                charge.serverName(), charge.operationItemId(),
                failure == null ? "-" : failure.getClass().getSimpleName());
        releaseQuietly(charge.operationItemId(), "failed");
    }
    public void releaseOnConfirmedTermination(UUID operationItemId, boolean confirmed) {
        if (operationItemId == null || !confirmed) {
            return;
        }
        releaseQuietly(operationItemId, "timeout");
    }
    private void releaseQuietly(UUID operationItemId, String outcome) {
        try {
            budgetRecords.release(operationItemId, outcome);
        } catch (CpApiException notFound) {
            if (!"MCP_BUDGET_RESERVATION_NOT_FOUND".equals(notFound.getCode())) {
                throw notFound;
            }
        }
    }
    public McpBudgetSessionPath sessionPath(String leafSessionId) {
        UUID leaf = uuidOrNull(leafSessionId);
        if (leaf == null) {
            throw missingSession();
        }
        Deque<UUID> chain = new ArrayDeque<>();
        Set<UUID> seen = new HashSet<>();
        UUID cursor = leaf;
        while (cursor != null && chain.size() < MAX_PATH_NODES && seen.add(cursor)) {
            chain.addFirst(cursor);
            Session row = sessions.findById(cursor).orElse(null);
            cursor = row == null ? null : row.getSpawnedFromSessionId();
        }
        StringBuilder text = new StringBuilder();
        for (UUID node : chain) {
            if (text.length() > 0) {
                text.append('/');
            }
            text.append(node);
        }
        return McpBudgetSessionPath.parse(text.toString());
    }
    private static CpApiException missingSession() {
        return new CpApiException(HttpStatus.BAD_REQUEST, CODE_SESSION_PATH_REQUIRED,
                "This MCP call has no session attribution. Send it from a chat session "
                        + "(X-Session-Id) so its budget usage can be attributed.");
    }
    private boolean isToolError(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        try {
            JsonNode result = objectMapper.readTree(body).path("result");
            return result.isObject() && result.path("isError").asBoolean(false);
        } catch (Exception notJson) {
            return false;
        }
    }
    private static long byteSize(String text) {
        return text == null ? 0L : text.getBytes(StandardCharsets.UTF_8).length;
    }
    private static UUID requireUuid(String raw, String what) {
        UUID value = uuidOrNull(raw);
        if (value == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A valid " + what + " id is required to charge MCP budget");
        }
        return value;
    }
    private static UUID uuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException notUuid) {
            return null;
        }
    }
}
