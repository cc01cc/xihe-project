package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.event.EventKeys;
import com.cc01cc.p.xihe.cp.event.WorkspaceEvent;
import com.cc01cc.p.xihe.cp.event.WorkspaceEventManager;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Runtime-to-CP ingress for normalized Workspace events. */
@RestController
@RequestMapping("/internal/v1/runtime/workspaces")
public class RuntimeWorkspaceEventController {

    private final WorkspaceService workspaceService;
    private final WorkspaceEventManager eventManager;
    private final RuntimeWorkspaceEventIngressService ingress;

    public RuntimeWorkspaceEventController(
            WorkspaceService workspaceService,
            WorkspaceEventManager eventManager,
            RuntimeWorkspaceEventIngressService ingress) {
        this.workspaceService = workspaceService;
        this.eventManager = eventManager;
        this.ingress = ingress;
    }

    @PostMapping("/{workspaceId}/events")
    public ResponseEntity<?> publish(
            @PathVariable String workspaceId,
            @RequestBody PublishWorkspaceEventRequest request) {
        workspaceService.requireActiveWorkspace(workspaceId);
        if (request == null || request.kind() == null || request.source() == null) {
            throw new CpApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "kind and source are required");
        }
        if (!"runtime".equals(request.source())) {
            throw new CpApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "source must be runtime");
        }
        if (EventKeys.FILE_CHANGED.key().equals(request.kind())) {
            UUID eventFactId = ingress.registerFileChanged(
                    workspaceId,
                    new RuntimeWorkspaceEventIngressService.FileEvent(
                            request.sourceEventId(),
                            request.rootId(),
                            request.path(),
                            request.changeType()));
            WorkspaceEvent event = publishSseHint(workspaceId, request);
            return accepted(workspaceId, event, eventFactId);
        }
        if (EventKeys.SNAPSHOT_REQUIRED.key().equals(request.kind())) {
            WorkspaceEvent event = publishSseHint(workspaceId, request);
            return accepted(workspaceId, event, null);
        }
        throw new CpApiException(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "Unsupported Workspace event kind");
    }

    private WorkspaceEvent publishSseHint(
            String workspaceId,
            PublishWorkspaceEventRequest request) {
        return eventManager.publish(
                workspaceId,
                request.rootId(),
                request.kind(),
                request.path(),
                request.changeType(),
                request.source(),
                request.reason(),
                request.status());
    }

    private static ResponseEntity<?> accepted(
            String workspaceId,
            WorkspaceEvent event,
            UUID eventFactId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("accepted", true);
        body.put("workspaceId", workspaceId);
        body.put("sequence", event.sequence());
        if (eventFactId != null) {
            body.put("eventId", eventFactId.toString());
        }
        return ResponseEntity.accepted().body(body);
    }

    /**
     * PLAN-0639 M7 (VM14): {@code rootId} carries the Runtime's
     * deepest-declared-root attribution of the relative {@code path}. Absent means
     * the primary root (legacy single-root senders), so the ingress stays
     * backward compatible.
     *
     * <p>task-1713: {@code sourceEventId} is the Runtime's durable identity for a
     * {@code file_changed} fact and must stay stable across every retry.</p>
     */
    public record PublishWorkspaceEventRequest(
            String kind,
            String path,
            String changeType,
            String source,
            String reason,
            String status,
            String rootId,
            String sourceEventId) {
    }
}
