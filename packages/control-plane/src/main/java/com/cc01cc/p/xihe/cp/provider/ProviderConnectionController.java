package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Map;
import java.util.List;

@RestController
@RequestMapping("/api/v1/provider-connections")
public class ProviderConnectionController {

    private static final Logger logger = LoggerFactory.getLogger(ProviderConnectionController.class);

    private final ProviderConnectionService connections;
    private final ProviderCatalogService catalog;
    private final ProviderVerificationFinalizer verificationFinalizer;

    public ProviderConnectionController(
            ProviderConnectionService connections,
            ProviderCatalogService catalog,
            ProviderVerificationFinalizer verificationFinalizer) {
        this.connections = connections;
        this.catalog = catalog;
        this.verificationFinalizer = verificationFinalizer;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping
    public ResponseEntity<?> listConnections() {
        return ResponseEntity.ok(Map.of("connections", connections.listVisible()));
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping
    public ResponseEntity<?> create(@RequestBody ConnectionRequest request) {
        try {
            ResponseEntity<?> rejected = validateType(request, request.providerId());
            if (rejected != null) {
                return rejected;
            }
            var created = connections.create(request.toInput(), request.typeId(), request.typeVersion());
            return ResponseEntity.status(HttpStatus.CREATED).body(connections.view(created));
        } catch (ProviderConnectionService.KeyInvalidException e) {
            logger.warn("Provider connection create rejected errorCode={}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_KEY_INVALID", e.getMessage());
        } catch (ProviderConnectionService.KeyConflictException e) {
            logger.warn("Provider connection create rejected errorCode={}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.CONFLICT, "PROVIDER_CONNECTION_KEY_CONFLICT", e.getMessage());
        } catch (ProviderConnectionService.LabelConflictException e) {
            logger.warn("Provider connection create rejected errorCode={}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.CONFLICT, "CONNECTION_LABEL_EXISTS", e.getMessage(),
                    Map.of("field", "label"));
        } catch (ProviderConnectionService.LabelInvalidException e) {
            logger.warn("Provider connection create rejected errorCode={}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID", e.getMessage(),
                    Map.of("field", "label"));
        } catch (ProviderConnectionService.ModelDiscoveryUrlInvalidException e) {
            logger.warn("Provider connection create rejected errorCode={}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID", e.getMessage(),
                    Map.of("field", "modelDiscoveryUrl"));
        } catch (IllegalArgumentException e) {
            if (e instanceof com.cc01cc.p.xihe.cp.config.CpApiException domainFailure) {
                throw domainFailure;
            }
            logger.warn("Provider connection create rejected errorCode={}", e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID", e.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PatchMapping("/{connectionId}")
    public ResponseEntity<?> update(
            @PathVariable String connectionId,
            @RequestBody ConnectionRequest request) {
        try {
            ResponseEntity<?> rejected = validateType(request,
                    connections.requireVisible(connectionId).getProviderId());
            if (rejected != null) {
                return rejected;
            }
            tools.jackson.databind.JsonNode ref = request.connectionDefaultTemplateRef() == null ? null
                    : new tools.jackson.databind.ObjectMapper().valueToTree(request.connectionDefaultTemplateRef());
            var updated = connections.updateType(connectionId, request.toInput(), request.typeId(), request.typeVersion(),
                    request.expectedRevision(), ref, Boolean.TRUE.equals(request.confirmedTypeChange()));
            return ResponseEntity.ok(connections.view(updated));
        } catch (ProviderConnectionService.KeyInvalidException e) {
            logger.warn("Provider connection update rejected connectionId={} errorCode={}",
                    connectionId, e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_KEY_INVALID", e.getMessage());
        } catch (ProviderConnectionService.KeyImmutableException e) {
            logger.warn("Provider connection update rejected connectionId={} errorCode={}",
                    connectionId, e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.CONFLICT, "PROVIDER_CONNECTION_KEY_IMMUTABLE", e.getMessage());
        } catch (ProviderConnectionService.LabelConflictException e) {
            logger.warn("Provider connection update rejected connectionId={} errorCode={}",
                    connectionId, e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.CONFLICT, "CONNECTION_LABEL_EXISTS", e.getMessage(),
                    Map.of("field", "label"));
        } catch (ProviderConnectionService.LabelInvalidException e) {
            logger.warn("Provider connection update rejected connectionId={} errorCode={}",
                    connectionId, e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID", e.getMessage(),
                    Map.of("field", "label"));
        } catch (ProviderConnectionService.ModelDiscoveryUrlInvalidException e) {
            logger.warn("Provider connection update rejected connectionId={} errorCode={}",
                    connectionId, e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID", e.getMessage(),
                    Map.of("field", "modelDiscoveryUrl"));
        } catch (IllegalArgumentException e) {
            if (e instanceof com.cc01cc.p.xihe.cp.config.CpApiException domainFailure) {
                throw domainFailure;
            }
            logger.warn("Provider connection update rejected connectionId={} errorCode={}",
                    connectionId, e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID", e.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/{connectionId}/verify")
    public ResponseEntity<?> verify(@PathVariable String connectionId) {
        try {
            var verified = connections.verify(connectionId);
            if ("READY".equals(verified.getStatus())) {
                try {
                    verificationFinalizer.finalizeAfterVerify(verified);
                } catch (RuntimeException finalizationFailure) {
                    // Verification already committed READY. A defaults write is a best-effort
                    // follow-up and must not turn a successful provider probe into an error.
                    logger.warn("Provider verify defaults finalization failed connectionId={} "
                                    + "errorType={}", connectionId,
                            finalizationFailure.getClass().getSimpleName());
                }
            }
            return ResponseEntity.ok(Map.of(
                    "connection", connections.view(verified),
                    "models", List.of()));
        } catch (IllegalArgumentException e) {
            if (e instanceof com.cc01cc.p.xihe.cp.config.CpApiException domainFailure) {
                throw domainFailure;
            }
            logger.warn("Provider connection verify rejected connectionId={} errorCode={}",
                    connectionId, e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID", e.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{connectionId}/api-type-change-impact")
    public ResponseEntity<?> impact(@PathVariable String connectionId, @RequestParam String apiTypeId,
                                    @RequestParam int version) {
        return ResponseEntity.ok(connections.typeImpact(connectionId, apiTypeId, version));
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/{connectionId}/delete-impact")
    public ResponseEntity<?> deleteImpact(@PathVariable String connectionId) {
        try {
            return ResponseEntity.ok(connections.deleteImpact(connectionId));
        } catch (IllegalArgumentException e) {
            if (e instanceof com.cc01cc.p.xihe.cp.config.CpApiException domainFailure) {
                throw domainFailure;
            }
            logger.warn("Provider connection delete impact rejected connectionId={} errorCode={}",
                    connectionId, e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID", e.getMessage());
        }
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/{connectionId}")
    public ResponseEntity<?> delete(@PathVariable String connectionId) {
        try {
            connections.delete(connectionId);
            return ResponseEntity.noContent().build();
        } catch (ProviderConnectionService.SessionBlockedException e) {
            logger.warn("Provider connection delete blocked connectionId={} sessionCount={}",
                    e.getConnectionId(), e.getSessionCount());
            return ProblemDetailsHandler.problemResponse(HttpStatus.CONFLICT, "CONNECTION_IN_USE", e.getMessage(),
                    Map.of("sessionCount", e.getSessionCount(), "connectionId", e.getConnectionId()));
        } catch (IllegalArgumentException e) {
            if (e instanceof com.cc01cc.p.xihe.cp.config.CpApiException domainFailure) {
                throw domainFailure;
            }
            logger.warn("Provider connection delete rejected connectionId={} errorCode={}",
                    connectionId, e.getMessage());
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_INVALID", e.getMessage());
        }
    }

    private ResponseEntity<?> validateType(ConnectionRequest request, String providerId) {
        if (request.operation() != null && !request.operation().isMissingNode()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "PROVIDER_CONNECTION_INVALID", "Operation is read-only");
        }
        boolean hasId = request.apiTypeId() != null && !request.apiTypeId().isMissingNode();
        boolean hasVersion = request.apiTypeVersion() != null && !request.apiTypeVersion().isMissingNode();
        if (!hasId && !hasVersion) {
            return null;
        }
        if (!hasId || !hasVersion || !request.apiTypeId().isTextual()
                || !request.apiTypeVersion().isIntegralNumber()
                || !request.apiTypeVersion().canConvertToInt()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "Complete non-null API Type pair is required");
        }
        String id = request.apiTypeId().asText();
        int version = request.apiTypeVersion().asInt();
        try {
            catalog.supportedPair(providerId, id, version);
        } catch (IllegalArgumentException e) {
            if (e instanceof com.cc01cc.p.xihe.cp.config.CpApiException domainFailure) {
                throw domainFailure;
            }
            logger.warn("Provider connection Type rejected provider={}", providerId);
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "PROVIDER_API_TYPE_UNSUPPORTED", "Unsupported provider API Type pair");
        }
        return null;
    }

    public record ConnectionRequest(
            String providerId,
            String label,
            String scope,
            @JsonInclude(JsonInclude.Include.NON_NULL) String apiKey,
            String baseUrl,
            String modelDiscovery,
            List<String> manualModels,
            Boolean enabled,
            JsonNode connectionKey,
            JsonNode apiTypeId,
            JsonNode apiTypeVersion,
            JsonNode operation,
            Long expectedRevision,
            Map<String, Object> connectionDefaultTemplateRef,
            Boolean confirmedTypeChange,
            String credentialId,
            Integer maxInflight,
            Integer maxQueue,
            Long windowTokenBudget,
            Integer windowSeconds,
            JsonNode modelLimits,
            String modelDiscoveryUrl,
            Map<String, String> transportHeaders,
            CapabilityOverrideRequest capabilityOverride,
            JsonNode proxySelection) {
        public ConnectionRequest(String providerId, String label, String scope, String apiKey, String baseUrl,
                                  String modelDiscovery, List<String> manualModels, Boolean enabled,
                                  JsonNode connectionKey, JsonNode apiTypeId, JsonNode apiTypeVersion, JsonNode operation) {
            this(providerId, label, scope, apiKey, baseUrl, modelDiscovery, manualModels, enabled,
                    connectionKey, apiTypeId, apiTypeVersion, operation, null, null, null, null,
                    null, null, null, null, null, null, null, null, null);
        }

        String typeId() {
            return apiTypeId == null ? null : apiTypeId.asText();
        }

        /**
         * PLAN-0622 M1.5: {@code absent} keeps the rows, {@code null} and {@code []} clear them, any
         * array replaces them wholesale. A malformed entry is a 400, never a silent skip.
         */
        private List<ProviderConnectionService.ModelLimitInput> parsedModelLimits() {
            if (modelLimits == null) {
                return null;
            }
            if (modelLimits.isNull()) {
                return List.of();
            }
            if (!modelLimits.isArray()) {
                throw new IllegalArgumentException("modelLimits must be an array");
            }
            List<ProviderConnectionService.ModelLimitInput> limits = new java.util.ArrayList<>();
            for (JsonNode entry : modelLimits) {
                if (!entry.isObject()) {
                    throw new IllegalArgumentException("modelLimits entries must be objects");
                }
                limits.add(new ProviderConnectionService.ModelLimitInput(
                        textOrNull(entry, "provider"), textOrNull(entry, "model"),
                        intOrNull(entry, "maxInflight"), longOrNull(entry, "windowTokenBudget"),
                        intOrNull(entry, "windowSeconds")));
            }
            return limits;
        }

        private static String textOrNull(JsonNode entry, String field) {
            JsonNode value = entry.get(field);
            return value == null || value.isNull() ? null : value.asText();
        }

        private static Integer intOrNull(JsonNode entry, String field) {
            JsonNode value = entry.get(field);
            if (value == null || value.isNull()) {
                return null;
            }
            if (!value.canConvertToInt()) {
                throw new IllegalArgumentException(field + " must be an integer");
            }
            return value.asInt();
        }

        private static Long longOrNull(JsonNode entry, String field) {
            JsonNode value = entry.get(field);
            if (value == null || value.isNull()) {
                return null;
            }
            if (!value.isIntegralNumber()) {
                throw new IllegalArgumentException(field + " must be an integer");
            }
            return value.asLong();
        }

        Integer typeVersion() {
            return apiTypeVersion == null ? null : apiTypeVersion.asInt();
        }
        ProviderConnectionService.ConnectionInput toInput() {
            String key = null;
            if (connectionKey != null && !connectionKey.isMissingNode()) {
                if (connectionKey.isNull()) {
                    throw new ProviderConnectionService.KeyInvalidException(
                            "Connection key must not be null");
                }
                if (!connectionKey.isTextual()) {
                    throw new ProviderConnectionService.KeyInvalidException(
                            "Connection key must be a string");
                }
                key = connectionKey.asText();
            }
            return new ProviderConnectionService.ConnectionInput(
                    providerId, label, scope, apiKey, baseUrl, modelDiscovery, manualModels,
                    enabled, key, credentialId, maxInflight, maxQueue, windowTokenBudget, windowSeconds,
                    parsedModelLimits(), modelDiscoveryUrl, transportHeaders,
                    capabilityOverride == null ? null : capabilityOverride.toInput(),
                    proxySelectionValue());
        }

        /**
         * Absent keeps the stored choice; JSON null clears back to inherit; a string is the
         * persisted {@code direct|proxy:<key>} form. The empty string is the service-level clear
         * sentinel, so "absent" and "explicit null" stay distinguishable across PATCH.
         */
        private String proxySelectionValue() {
            if (proxySelection == null || proxySelection.isMissingNode()) {
                return null;
            }
            if (proxySelection.isNull()) {
                return "";
            }
            if (!proxySelection.isTextual()) {
                throw new IllegalArgumentException("proxySelection must be a string or null");
            }
            return proxySelection.asText();
        }
    }

    public record CapabilityOverrideRequest(
            Boolean streaming, Boolean tools, Boolean vision, String evidence) {
        ProviderConnectionService.CapabilityOverrideInput toInput() {
            return new ProviderConnectionService.CapabilityOverrideInput(
                    streaming, tools, vision, evidence);
        }
    }
}
