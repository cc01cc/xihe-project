package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.Instant;

/**
 * task-1708: the bounded subscription management face. The service, not this controller, owns the
 * self/manage atom distinction because one route serves both owner scopes.
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/automation/subscriptions")
public class TriggerSubscriptionController {

    private final TriggerSubscriptionService subscriptions;
    private final ObjectMapper objectMapper;

    public TriggerSubscriptionController(TriggerSubscriptionService subscriptions,
                                         ObjectMapper objectMapper) {
        this.subscriptions = subscriptions;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:AUTOMATION_SELF_MANAGE")
    public ResponseEntity<?> list(@PathVariable String workspaceId) {
        try {
            List<SubscriptionResponse> rows =
                    subscriptions.listForCaller(uuid(workspaceId, "workspaceId"),
                            caller()).stream().map(this::response).toList();
            return ResponseEntity.ok(Map.of("subscriptions", rows));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PostMapping
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:AUTOMATION_SELF_MANAGE")
    public ResponseEntity<?> create(@PathVariable String workspaceId,
                                    @RequestBody(required = false) CreateRequest request) {
        if (request == null) {
            return problem(new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request body is required"));
        }
        try {
            TriggerSubscriptionService.SubscriptionView row =
                    subscriptions.createForCaller(uuid(workspaceId, "workspaceId"), caller(),
                            request.ownerPrincipalKind(), request.ownerPrincipalId(),
                            eventType(request.eventType()), tree(request.filter()),
                            actionKind(request.actionKind()), tree(request.actionSpec()));
            return ResponseEntity.status(HttpStatus.CREATED).body(response(row));
        } catch (CpApiException error) {
            return problem(error);
        } catch (IllegalArgumentException invalid) {
            return problem(new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    invalid.getMessage()));
        }
    }

    @PatchMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:AUTOMATION_SELF_MANAGE")
    public ResponseEntity<?> update(@PathVariable String workspaceId, @PathVariable String id,
                                    @RequestBody(required = false) UpdateRequest request) {
        if (request == null || request.expectedRevision() == null) {
            return problem(new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request body with expectedRevision is required"));
        }
        try {
            TriggerSubscriptionService.SubscriptionView row =
                    subscriptions.updateForCaller(uuid(workspaceId, "workspaceId"),
                            uuid(id, "id"), caller(), request.ownerPrincipalKind(),
                            request.ownerPrincipalId(), optionalEventType(request.eventType()),
                            tree(request.filter()), optionalActionKind(request.actionKind()),
                            tree(request.actionSpec()), request.enabled(),
                            request.expectedRevision());
            return ResponseEntity.ok(response(row));
        } catch (CpApiException error) {
            return problem(error);
        } catch (IllegalArgumentException invalid) {
            return problem(new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    invalid.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:AUTOMATION_SELF_MANAGE")
    public ResponseEntity<?> disable(@PathVariable String workspaceId, @PathVariable String id,
                                     @RequestParam(name = "expectedRevision") int expectedRevision) {
        try {
            subscriptions.disableForCaller(uuid(workspaceId, "workspaceId"), uuid(id, "id"),
                    caller(), expectedRevision);
            return ResponseEntity.noContent().build();
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    private UUID caller() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Authentication context is required");
        }
        return uuid(userId, "userId");
    }

    private SubscriptionResponse response(TriggerSubscriptionService.SubscriptionView view) {
        return new SubscriptionResponse(view.id(), view.workspaceId(),
                view.ownerPrincipalKind(), view.ownerPrincipalId(), view.eventType(),
                jsonMap(view.filter()), view.handlerKind(), view.actionKind(),
                jsonMap(view.actionSpec()), view.enabled(), view.enabledSince(), view.revision(),
                view.createdByPrincipalKind(), view.createdByPrincipalId());
    }

    private ObjectNode tree(Map<String, Object> value) {
        return value == null ? null : objectMapper.valueToTree(value);
    }

    private Map<String, Object> jsonMap(ObjectNode node) {
        return node == null
                ? Map.of()
                : objectMapper.convertValue(node, new TypeReference<Map<String, Object>>() { });
    }

    private static TriggerTypes.EventType eventType(String value) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "eventType is required");
        }
        try {
            return TriggerTypes.EventType.fromWire(value);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    invalid.getMessage());
        }
    }

    private static TriggerTypes.EventType optionalEventType(String value) {
        return value == null || value.isBlank() ? null : eventType(value);
    }

    private static TriggerTypes.ActionKind actionKind(String value) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "actionKind is required");
        }
        try {
            return TriggerTypes.ActionKind.fromWire(value);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    invalid.getMessage());
        }
    }

    private static TriggerTypes.ActionKind optionalActionKind(String value) {
        return value == null || value.isBlank() ? null : actionKind(value);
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
        return error.getRequestId() == null
                ? ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                error.getMessage())
                : ProblemDetailsHandler.problemResponse(error.getStatus(), error.getCode(),
                error.getMessage(), error.getRequestId());
    }

    public record CreateRequest(
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            String eventType,
            Map<String, Object> filter,
            String actionKind,
            Map<String, Object> actionSpec) {
    }

    public record UpdateRequest(
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            String eventType,
            Map<String, Object> filter,
            String actionKind,
            Map<String, Object> actionSpec,
            Boolean enabled,
            Integer expectedRevision) {
    }

    public record SubscriptionResponse(
            UUID id,
            UUID workspaceId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            String eventType,
            Map<String, Object> filter,
            String handlerKind,
            String actionKind,
            Map<String, Object> actionSpec,
            boolean enabled,
            Instant enabledSince,
            int revision,
            String createdByPrincipalKind,
            UUID createdByPrincipalId) {
    }
}
