package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/instance/mcp/budget-caps")
public class McpBudgetCapController {
    private final McpBudgetCapService service;
    private final McpBudgetRecordService budgetRecords;

    public McpBudgetCapController(McpBudgetCapService service, McpBudgetRecordService budgetRecords) {
        this.service = service;
        this.budgetRecords = budgetRecords;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    public List<McpBudgetCapService.CapView> list(@RequestParam String scopeKind,
                                                  @RequestParam(required = false) UUID scopeId) {
        return service.list(scopeKind, scopeId);
    }

    @PutMapping
    @PreAuthorize("isAuthenticated()")
    public McpBudgetCapService.CapView put(@RequestBody(required = false) CapRequest request) {
        if (request == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "A cap is required");
        }
        return service.put(request);
    }

    /**
     * task-1866: read-only snapshot for one scope and server. The scope resolver reuses the
     * dispatch provenance path; the budget service joins the same counters, so effective/used/remaining
     * cannot disagree with reservation.
     */
    @GetMapping("/snapshot")
    @PreAuthorize("isAuthenticated()")
    public McpBudgetTypes.Snapshot snapshot(@RequestParam String scopeKind,
                                            @RequestParam(required = false) UUID scopeId,
                                            @RequestParam String serverName) {
        McpBudgetScope scope = service.resolveScope(scopeKind, scopeId);
        if (McpBudgetTypes.LEVEL_INSTANCE.equals(scope.kind())) {
            return budgetRecords.instanceSnapshot(serverName);
        }
        return budgetRecords.detailedSnapshot(scope.workspaceId(), serverName, scope.runId(), scope.path());
    }

    public record CapRequest(String scopeKind, UUID scopeId, String serverName,
                             Long maxCalls, Long maxTokens, Long maxBytes, Integer softPct,
                             String period, Integer depthLimit, Integer runFanoutLimit) {
    }
}
