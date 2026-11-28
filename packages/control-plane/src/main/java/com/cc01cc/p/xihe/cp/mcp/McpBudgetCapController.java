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
@PreAuthorize("@requesterAuthority.holdsCapabilityAtom('instance:admin')")
public class McpBudgetCapController {
    private final McpBudgetCapService service;

    public McpBudgetCapController(McpBudgetCapService service) {
        this.service = service;
    }

    @GetMapping
    public List<McpBudgetCapService.CapView> list(@RequestParam String scopeKind,
                                                  @RequestParam UUID scopeId) {
        return service.list(scopeKind, scopeId);
    }

    @PutMapping
    public McpBudgetCapService.CapView put(@RequestBody(required = false) CapRequest request) {
        if (request == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "A cap is required");
        }
        return service.put(request);
    }

    public record CapRequest(String scopeKind, UUID scopeId, String serverName,
                             Long maxCalls, Long maxTokens, Long maxBytes, Integer softPct) {
    }
}
