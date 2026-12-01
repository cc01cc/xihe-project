package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.provider.ProviderModelDescriptorService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * {@code GET /api/v1/models} — CP-owned provider model catalog.
 *
 * <p>task-1736: the Agent is not a model-discovery broker. CP enumerates only
 * the connections visible to the caller, applies the shared outbound URL
 * policy, and sends a credential only to the connection's bound origin.</p>
 */
@RestController
public class ModelsProxyController {

    private final ProviderModelDescriptorService descriptorService;

    public ModelsProxyController(ProviderModelDescriptorService descriptorService) {
        this.descriptorService = descriptorService;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/models")
    public ResponseEntity<Map<String, Object>> listModels() {
        return ResponseEntity.ok(descriptorService.scopedModelCatalog(
                TenantContext.getUserId(), TenantContext.getWorkspaceId()));
    }
}
