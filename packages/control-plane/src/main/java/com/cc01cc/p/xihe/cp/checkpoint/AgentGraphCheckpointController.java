package com.cc01cc.p.xihe.cp.checkpoint;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Internal service-Bearer API for CP-owned LangGraph checkpoint data. */
@RestController
@RequestMapping("/internal/v1/agent/checkpoints")
public class AgentGraphCheckpointController {

    private final AgentGraphCheckpointService service;

    /**
     * task-142: the Problem Details body this face answers with must carry the rejection branch
     * ({@code CpApiException#getExtra()}). The three-argument {@code problemResponse} overload drops
     * {@code extra}, so every handler here routes through the overload that publishes it; without it
     * the split codes would be distinguishable in the log but not on the wire, which was the whole
     * point of the card.
     */
    private static ResponseEntity<Map<String, Object>> problem(CpApiException e) {
        return ProblemDetailsHandler.problemResponse(
                e.getStatus(), e.getCode(), e.getMessage(), e.getExtra());
    }

    public AgentGraphCheckpointController(AgentGraphCheckpointService service) {
        this.service = service;
    }

    @PostMapping("/lineages")
    public ResponseEntity<?> createLineage(@RequestBody AgentGraphCheckpointService.LineageRequest request) {
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(service.createLineage(request));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @GetMapping("/lineages/{threadId}")
    public ResponseEntity<?> getLineage(
            @PathVariable String threadId,
            @RequestParam String sessionId,
            @RequestParam String userId,
            @RequestParam String workspaceId,
            @RequestParam(required = false) String sourceRunId,
            @RequestParam(required = false) String probeId) {
        try {
            return ResponseEntity.ok(service.getLineage(
                    threadId, new AgentGraphCheckpointService.LineageLookupRequest(
                            sessionId, userId, workspaceId, sourceRunId, probeId)));
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PutMapping("/{threadId}/checkpoints")
    public ResponseEntity<?> putCheckpoint(
            @PathVariable String threadId,
            @RequestBody AgentGraphCheckpointService.PutCheckpointRequest request) {
        try {
            service.putCheckpoint(threadId, request);
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @GetMapping("/{threadId}/checkpoints/{checkpointId}")
    public ResponseEntity<?> getCheckpoint(
            @PathVariable String threadId,
            @PathVariable String checkpointId,
            @RequestParam String sessionId,
            @RequestParam String userId,
            @RequestParam String workspaceId,
            @RequestParam(defaultValue = "") String checkpointNs) {
        try {
            AgentGraphCheckpointService.CheckpointView checkpoint = service.getCheckpoint(
                    threadId, new AgentGraphCheckpointService.OwnerRequest(sessionId, userId, workspaceId),
                    checkpointNs, checkpointId);
            if (checkpoint == null) {
                return ProblemDetailsHandler.problemResponse(
                        HttpStatus.NOT_FOUND, "CHECKPOINT_NOT_FOUND", "Checkpoint is unavailable");
            }
            return ResponseEntity.ok(checkpoint);
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @GetMapping("/{threadId}/checkpoints")
    public ResponseEntity<?> listCheckpoints(
            @PathVariable String threadId,
            @RequestParam String sessionId,
            @RequestParam String userId,
            @RequestParam String workspaceId,
            @RequestParam(defaultValue = "") String checkpointNs,
            @RequestParam(required = false) String beforeCheckpointId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String filterSource,
            @RequestParam(required = false) Integer filterStep) {
        try {
            List<AgentGraphCheckpointService.CheckpointView> checkpoints = service.listCheckpoints(
                    threadId, new AgentGraphCheckpointService.OwnerRequest(sessionId, userId, workspaceId),
                    checkpointNs, beforeCheckpointId, limit, filterSource, filterStep);
            return ResponseEntity.ok(checkpoints);
        } catch (CpApiException e) {
            return problem(e);
        }
    }

    @PostMapping("/{threadId}/writes")
    public ResponseEntity<?> putWrites(
            @PathVariable String threadId,
            @RequestBody AgentGraphCheckpointService.PutWritesRequest request) {
        try {
            service.putWrites(threadId, request);
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            if ("CHECKPOINT_NOT_VISIBLE_RETRY".equals(e.getCode())) {
                Object retryAfterMs = e.getExtra().get("retryAfterMs");
                String retryAfterSeconds = retryAfterMs instanceof Number number
                        ? Integer.toString(Math.max(1, (int) Math.ceil(number.doubleValue() / 1000.0)))
                        : "1";
                return ProblemDetailsHandler.problemResponse(
                        e.getStatus(), e.getCode(), e.getMessage(),
                        Map.of("Retry-After", retryAfterSeconds), e.getExtra());
            }
            return problem(e);
        }
    }

    @DeleteMapping("/{threadId}")
    public ResponseEntity<?> deleteThread(
            @PathVariable String threadId,
            @RequestBody AgentGraphCheckpointService.OwnerRequest request) {
        try {
            service.deleteThread(threadId, request);
            return ResponseEntity.noContent().build();
        } catch (CpApiException e) {
            return problem(e);
        }
    }
}
