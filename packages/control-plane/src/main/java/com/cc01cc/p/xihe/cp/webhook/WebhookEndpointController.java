package com.cc01cc.p.xihe.cp.webhook;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.trigger.TriggerTypes;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** Management is a user/workspace face; the ingress route is the only public webhook surface. */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/automation/webhook-endpoints")
public class WebhookEndpointController {

    private final WebhookEndpointService service;
    private final ObjectMapper objectMapper;

    public WebhookEndpointController(WebhookEndpointService service,
                                     ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    @PostMapping
    @PolicyChecked(atom = "action:AUTOMATION_MANAGE")
    public ResponseEntity<?> create(@PathVariable String workspaceId,
                                    @RequestBody(required = false) CreateRequest request) {
        if (request == null) {
            return problem(new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request body is required"));
        }
        try {
            WebhookEndpointService.CreatedEndpointView created = service.create(
                    uuid(workspaceId, "workspaceId"), caller(),
                    TriggerTypes.ActionKind.fromWire(request.actionKind()),
                    actionSpec(request.actionSpec()));
            return ResponseEntity.status(HttpStatus.CREATED).body(new CreateResponse(
                    created.endpoint().id(), created.endpoint().subscriptionId(),
                    created.endpoint().workspaceId(), created.endpoint().enabled(),
                    created.secret()));
        } catch (CpApiException error) {
            return problem(error);
        } catch (IllegalArgumentException invalid) {
            return problem(new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    invalid.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    @PolicyChecked(atom = "action:AUTOMATION_MANAGE")
    public ResponseEntity<?> disable(@PathVariable String workspaceId,
                                     @PathVariable String id) {
        try {
            WebhookEndpointService.EndpointView endpoint = service.disable(
                    uuid(workspaceId, "workspaceId"), uuid(id, "id"), caller());
            return ResponseEntity.ok(Map.of(
                    "id", endpoint.id().toString(),
                    "subscriptionId", endpoint.subscriptionId().toString(),
                    "workspaceId", endpoint.workspaceId().toString(),
                    "enabled", endpoint.enabled()));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    private ObjectNode actionSpec(Map<String, Object> value) {
        if (value == null) {
            return objectMapper.createObjectNode();
        }
        return objectMapper.valueToTree(value);
    }

    private static UUID caller() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Authentication context is required");
        }
        return uuid(userId, "userId");
    }

    private static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " must be a UUID");
        }
    }

    private static ResponseEntity<Map<String, Object>> problem(CpApiException error) {
        return ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                error.getMessage());
    }

    public record CreateRequest(String actionKind, Map<String, Object> actionSpec) {
    }

    public record CreateResponse(
            UUID id,
            UUID subscriptionId,
            UUID workspaceId,
            boolean enabled,
            String secret) {
    }
}
