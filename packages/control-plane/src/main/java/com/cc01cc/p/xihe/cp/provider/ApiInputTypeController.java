package com.cc01cc.p.xihe.cp.provider;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/api-input-types")
public class ApiInputTypeController {

    @org.springframework.beans.factory.annotation.Autowired
    private ApiRequestValidator validator;

    private final ApiInputTypeService apiTypes;
    private final TemplateProbeService probes;

    public ApiInputTypeController(ApiInputTypeService apiTypes, TemplateProbeService probes) {
        this.apiTypes = apiTypes;
        this.probes = probes;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public Map<String, Object> list() {
        return Map.of("types", apiTypes.list());
    }

    /**
     * task-1206: the same pre-dispatch validation route also carries the "试发" action
     * ({@code dryRun=true}), so no new public path is added. Without {@code dryRun} the
     * response is byte-identical to the validation-only contract.
     */
    @PreAuthorize("isAuthenticated()")
    @org.springframework.web.bind.annotation.PostMapping("/{apiTypeId}/versions/{version}/validate")
    public Object validate(@org.springframework.web.bind.annotation.PathVariable String apiTypeId,
                           @org.springframework.web.bind.annotation.PathVariable int version,
                           @org.springframework.web.bind.annotation.RequestBody Map<String, String> request) {
        if (request == null || request.get("bodySource") == null) {
            throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.invalid("bodySource is required");
        }
        if (isDryRun(request.get("dryRun"))) {
            String connectionId = request.get("connectionId");
            String model = request.get("model");
            if (connectionId == null || connectionId.isBlank()) {
                throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.invalid(
                        "connectionId is required for a probe");
            }
            if (model == null || model.isBlank()) {
                throw com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.invalid(
                        "model is required for a probe");
            }
            return probes.probe(connectionId, apiTypeId, version, request.get("bodySource"), model);
        }
        return validator.validate(apiTypeId, version, request.get("bodySource"));
    }

    private static boolean isDryRun(String value) {
        return value != null && ("true".equalsIgnoreCase(value) || "1".equals(value));
    }
}
