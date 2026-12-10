package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceTaskService;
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

/**
 * task-1649: workspace task panel and session execution slice.
 *
 * <p>The workspace read face is membership-gated; writes use the existing workspace-content atom
 * until the dedicated workspace-task atom is registered. The session face resolves the session
 * through the established {@code SessionReadAccess} rule before returning linked task rows.</p>
 */
@RestController
@RequestMapping("/api/v1")
public class WorkspaceTaskController {

    private final WorkspaceTaskService tasks;

    public WorkspaceTaskController(WorkspaceTaskService tasks) {
        this.tasks = tasks;
    }

    @GetMapping("/workspaces/{workspaceId}/tasks")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> list(@PathVariable String workspaceId) {
        try {
            List<WorkspaceTaskService.TaskView> rows =
                    tasks.listWorkspace(TenantContext.getUserId(), uuid(workspaceId, "workspaceId"));
            return ResponseEntity.ok(Map.of("tasks", rows));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PostMapping("/workspaces/{workspaceId}/tasks")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> create(@PathVariable String workspaceId,
                                    @RequestBody(required = false) CreateTaskRequest request) {
        try {
            WorkspaceTaskService.TaskView view = tasks.create(
                    TenantContext.getUserId(), uuid(workspaceId, "workspaceId"),
                    input(request));
            return ResponseEntity.status(HttpStatus.CREATED).body(view);
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @GetMapping("/workspaces/{workspaceId}/tasks/{taskId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> get(@PathVariable String workspaceId, @PathVariable String taskId) {
        try {
            return ResponseEntity.ok(tasks.get(TenantContext.getUserId(),
                    uuid(workspaceId, "workspaceId"), uuid(taskId, "taskId")));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PatchMapping("/workspaces/{workspaceId}/tasks/{taskId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> update(@PathVariable String workspaceId, @PathVariable String taskId,
                                    @RequestBody(required = false) PatchTaskRequest request) {
        try {
            return ResponseEntity.ok(applyPatch(TenantContext.getUserId(),
                    uuid(workspaceId, "workspaceId"), uuid(taskId, "taskId"), request));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @DeleteMapping("/workspaces/{workspaceId}/tasks/{taskId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> delete(@PathVariable String workspaceId, @PathVariable String taskId,
                                    @RequestParam long expectedRevision) {
        try {
            return ResponseEntity.ok(tasks.delete(TenantContext.getUserId(),
                    uuid(workspaceId, "workspaceId"), uuid(taskId, "taskId"), expectedRevision));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @GetMapping("/sessions/{sessionId}/workspace-tasks")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:read")
    public ResponseEntity<?> listForSession(@PathVariable String sessionId) {
        try {
            List<WorkspaceTaskService.TaskView> rows = tasks.listSession(
                    TenantContext.getUserId(), uuid(sessionId, "sessionId"));
            return ResponseEntity.ok(Map.of("tasks", rows));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @PostMapping("/workspaces/{workspaceId}/tasks/{taskId}/executions")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> addExecution(@PathVariable String workspaceId,
                                          @PathVariable String taskId,
                                          @RequestBody(required = false) LinkExecutionRequest request) {
        try {
            WorkspaceTaskService.ExecutionInput input = request == null
                    ? new WorkspaceTaskService.ExecutionInput(null, null, null)
                    : new WorkspaceTaskService.ExecutionInput(
                            request.sessionId(), request.runId(), request.agentPrincipalId());
            return ResponseEntity.ok(tasks.addExecution(TenantContext.getUserId(),
                    uuid(workspaceId, "workspaceId"), uuid(taskId, "taskId"), input));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    @DeleteMapping("/workspaces/{workspaceId}/tasks/{taskId}/executions/{linkId}")
    @PreAuthorize("isAuthenticated()")
    @PolicyChecked(atom = "action:WRITE_WORKSPACE_CONTENT")
    public ResponseEntity<?> retireExecution(@PathVariable String workspaceId,
                                             @PathVariable String taskId,
                                             @PathVariable String linkId) {
        try {
            return ResponseEntity.ok(tasks.retireExecution(TenantContext.getUserId(),
                    uuid(workspaceId, "workspaceId"), uuid(taskId, "taskId"),
                    uuid(linkId, "linkId")));
        } catch (CpApiException error) {
            return problem(error);
        }
    }

    private Object applyPatch(String userId, UUID workspaceId, UUID taskId,
                              PatchTaskRequest request) {
        if (request == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "request body is required");
        }
        if ("update".equals(request.action())) {
            if (request.expectedRevision() == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "expectedRevision is required");
            }
            return tasks.updateDetails(userId, workspaceId, taskId,
                    request.expectedRevision(), input(request.task()));
        }
        if ("start".equals(request.action())) {
            return tasks.start(userId, workspaceId, taskId, requiredRevision(request));
        }
        if ("complete".equals(request.action())) {
            return tasks.complete(userId, workspaceId, taskId, requiredRevision(request));
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "action must be update, start, or complete");
    }

    private long requiredRevision(PatchTaskRequest request) {
        if (request.expectedRevision() == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "expectedRevision is required");
        }
        return request.expectedRevision();
    }

    private WorkspaceTaskService.TaskInput input(CreateTaskRequest request) {
        if (request == null) {
            return null;
        }
        return input(new TaskFields(
                request.subject(), request.description(), request.acceptanceCriteria(),
                request.ownerKind(), request.ownerPrincipalId(), request.ownerName(),
                request.blockedBy(), request.refs()));
    }

    private WorkspaceTaskService.TaskInput input(TaskFields fields) {
        if (fields == null) {
            return null;
        }
        return new WorkspaceTaskService.TaskInput(
                fields.subject(), fields.description(), fields.acceptanceCriteria(),
                fields.ownerKind(), fields.ownerPrincipalId(), fields.ownerName(),
                fields.blockedBy(),
                fields.refs() == null ? null : fields.refs().stream()
                        .map(ref -> new WorkspaceTaskService.TaskRef(ref.kind(), ref.id()))
                        .toList());
    }

    private ResponseEntity<?> problem(CpApiException error) {
        return ProblemDetailsHandler.problemResponse(
                error.getStatus(), error.getCode(), error.getMessage());
    }

    private UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " must be a UUID");
        }
    }

    public record TaskRefPayload(String kind, String id) {}

    public record TaskFields(
            String subject,
            String description,
            String acceptanceCriteria,
            String ownerKind,
            String ownerPrincipalId,
            String ownerName,
            List<String> blockedBy,
            List<TaskRefPayload> refs) {}

    public record CreateTaskRequest(
            String subject,
            String description,
            String acceptanceCriteria,
            String ownerKind,
            String ownerPrincipalId,
            String ownerName,
            List<String> blockedBy,
            List<TaskRefPayload> refs) {}

    public record PatchTaskRequest(String action, Long expectedRevision, TaskFields task) {}

    public record LinkExecutionRequest(String sessionId, String runId, String agentPrincipalId) {}
}
