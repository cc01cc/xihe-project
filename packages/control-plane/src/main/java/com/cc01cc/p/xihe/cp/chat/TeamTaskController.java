package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
public class TeamTaskController {
    private final TeamTaskService teamTasks;
    public TeamTaskController(TeamTaskService teamTasks) {
        this.teamTasks = teamTasks;
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/sessions/{sessionId}/team-tasks")
    public ResponseEntity<Map<String, Object>> board(@PathVariable String sessionId) {
        TeamTaskService.BoardView view =
                teamTasks.boardView(sessionId, TenantContext.getUserId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("teamRootSessionId", view.teamRootSessionId());
        body.put("tasks", view.tasks().stream().map(this::row).toList());
        return ResponseEntity.ok(body);
    }
    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/sessions/{sessionId}/team-tasks/{taskId}")
    public ResponseEntity<Map<String, Object>> one(
            @PathVariable String sessionId, @PathVariable String taskId) {
        TeamTaskService.TeamTaskView task =
                teamTasks.getForRead(sessionId, TenantContext.getUserId(), taskId);
        return ResponseEntity.ok(row(task));
    }
    private Map<String, Object> row(TeamTaskService.TeamTaskView task) {
        return task.toWire();
    }
}
