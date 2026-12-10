package com.cc01cc.p.xihe.cp.workspace.service;


import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.policy.PathKey;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WorkspaceProbeSupport — split out of {@link WorkspaceService} (task-1266 第 1 波 1b).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
public class WorkspaceProbeSupport {
    private final WorkspaceService s;

    public WorkspaceProbeSupport(WorkspaceService s) {
        this.s = s;
    }

    public Map<String, Object> capabilitySnapshot(Workspace workspace) {
        if (!"direct_attach".equals(workspace.getStorageMode())) {
            return Map.of(
                    "contractVersion", "v1",
                    "backendKind", "docker",
                    "backendRevision", "builtin",
                    "maturity", "stable",
                    "executionMode", "docker",
                    "available", true);
        }
        try {
            return probeDirectAttachSnapshot("direct_attach", workspace.getHostPath(),
                    workspace.getExecutionMode());
        } catch (CpApiException e) {
            WorkspaceService.logger.warn("DIRECT_ATTACH_CAPABILITY_UNAVAILABLE workspaceId={} executionMode={} code={}",
                    workspace.getId(), workspace.getExecutionMode(), e.getCode());
            return Map.of(
                    "contractVersion", "v1",
                    "backendKind", workspace.getExecutionMode(),
                    "backendRevision", "builtin",
                    "maturity", "experimental",
                    "executionMode", workspace.getExecutionMode(),
                    "available", false,
                    "reason", e.getCode());
        }
    }

    public Map<String, Object> preflightDirectAttach(String storageMode, String hostPath,
            String executionMode) {
        String requested = storageMode == null || storageMode.isBlank() ? "direct_attach" : storageMode;
        String normalizedStorageMode = s.creation.normalizeStorageMode(requested);
        if (!"direct_attach".equals(normalizedStorageMode)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_STORAGE_MODE",
                    "capability preflight only supports storageMode=direct_attach");
        }
        String normalizedExecutionMode = s.creation.normalizeExecutionMode(executionMode, normalizedStorageMode);
        String normalizedHostPath = s.creation.normalizeHostPath(hostPath, normalizedStorageMode);
        final Map<String, Object> snapshot;
        try {
            snapshot = probeDirectAttachSnapshotWithRetry(normalizedStorageMode,
                    normalizedHostPath, normalizedExecutionMode);
        } catch (CpApiException e) {
            // task-1575: a Runtime 4xx is a PATH verdict, not a service outage. Keep its
            // 400 INVALID_HOST_PATH (which names the offending hostPath) instead of folding it
            // into 502 RUNTIME_UNAVAILABLE, so the UI never tells the user to restart a healthy
            // Runtime after they picked a directory that does not exist / is not a directory /
            // is not accessible. Only transport, parse and 5xx failures stay service-class.
            if (e.getStatus().is4xxClientError()) {
                throw e;
            }
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_GATEWAY,
                    "RUNTIME_UNAVAILABLE",
                    "Runtime capability probe is unavailable",
                    e);
        }
        Map<String, Object> body = new LinkedHashMap<>(snapshot);
        body.put("checkedAt", Instant.now().toString());
        return body;
    }

    Map<String, Object> probeDirectAttach(String storageMode, String hostPath, String executionMode) {
        Map<String, Object> snapshot = probeDirectAttachSnapshotWithRetry(storageMode, hostPath,
                executionMode);
        if (!Boolean.TRUE.equals(snapshot.get("available"))) {
            String reason = snapshot.get("reason") instanceof String value ? value : "CAPABILITY_UNAVAILABLE";
            throw new CpApiException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "DIRECT_ATTACH_UNAVAILABLE",
                    "direct attach backend is unavailable: " + reason);
        }
        return snapshot;
    }

    Map<String, Object> probeDirectAttachSnapshotWithRetry(String storageMode,
            String hostPath, String executionMode) {
        Map<String, Object> snapshot = probeDirectAttachSnapshot(storageMode, hostPath,
                executionMode);
        for (int attempt = 1; attempt < WorkspaceService.DIRECT_ATTACH_PROBE_ATTEMPTS
                && isTransientProbeTimeout(snapshot); attempt++) {
            WorkspaceService.logger.warn("DIRECT_ATTACH_PROBE_TRANSIENT_TIMEOUT executionMode={} attempt={} reason={}",
                    executionMode, attempt, snapshot.get("reason"));
            snapshot = probeDirectAttachSnapshot(storageMode, hostPath, executionMode);
        }
        return snapshot;
    }

    boolean isTransientProbeTimeout(Map<String, Object> snapshot) {
        if (Boolean.TRUE.equals(snapshot.get("available"))) {
            return false;
        }
        Object reason = snapshot.get("reason");
        return reason instanceof String text && text.startsWith(WorkspaceService.SANDBOX_PROBE_TIMEOUT_REASON);
    }

    Map<String, Object> probeDirectAttachSnapshot(String storageMode, String hostPath,
            String executionMode) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            com.cc01cc.p.xihe.cp.runtime.RuntimeInboundAuth.apply(headers, s.runtimeInboundToken);
            Map<String, String> body = Map.of(
                    "storageMode", storageMode,
                    // task-1164: the Runtime's path grammar rejects the canonical drive root `c:`
                    // (Rust `is_absolute()` is false there) with 400, which used to surface as
                    // 502 RUNTIME_UNAVAILABLE. Restore the root separator ONLY on this outbound
                    // hop; comparisons and stored values stay on PathKey.lexical.
                    "hostPath", PathKey.runtimeHostPath(hostPath),
                    "executionMode", executionMode);
            ResponseEntity<String> response = s.restClient.post()
                    .uri(s.runtimeUrl + "/internal/v1/runtime/capabilities/direct-attach/probe")
                    .headers(requestHeaders -> requestHeaders.addAll(headers))
                    .body(body)
                    .retrieve()
                    .toEntity(String.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                WorkspaceService.logger.error("DIRECT_ATTACH_PROBE_REJECTED executionMode={} status={}",
                        executionMode, response.getStatusCode());
                throw new CpApiException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "DIRECT_ATTACH_PROBE_FAILED",
                        "Runtime direct-attach probe was rejected");
            }
            final JsonNode root;
            try {
                root = s.objectMapper.readTree(response.getBody());
            } catch (JacksonException e) {
                WorkspaceService.logger.error("DIRECT_ATTACH_PROBE_INVALID_RESPONSE executionMode={} reason={}",
                        executionMode, e.getMessage(), e);
                throw new CpApiException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "DIRECT_ATTACH_PROBE_FAILED",
                        "Runtime direct-attach probe returned invalid JSON");
            }
            return s.objectMapper.convertValue(root, new TypeReference<Map<String, Object>>() {});
        } catch (CpApiException e) {
            throw e;
        } catch (HttpClientErrorException e) {
            // task-1575: the Runtime probe rejects a bad hostPath with 4xx (INVALID_REQUEST today);
            // that is a path verdict. Preserve the class as 400 INVALID_HOST_PATH and name the
            // hostPath so the caller can attribute it to the exact root, instead of shipping 502.
            throw probePathRejected(hostPath, executionMode, e);
        } catch (RuntimeException e) {
            WorkspaceService.logger.error("DIRECT_ATTACH_PROBE_FAILED executionMode={} reason={}", executionMode, e.getMessage(), e);
            throw new CpApiException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "DIRECT_ATTACH_PROBE_FAILED",
                    "Runtime direct-attach probe failed");
        }
    }

    private CpApiException probePathRejected(String hostPath, String executionMode,
            HttpClientErrorException e) {
        String runtimeCode = null;
        String runtimeDetail = null;
        try {
            JsonNode problem = s.objectMapper.readTree(e.getResponseBodyAsString());
            if (problem != null && problem.path("code").isTextual()) {
                runtimeCode = problem.path("code").asText();
            }
            if (problem != null && problem.path("detail").isTextual()) {
                runtimeDetail = problem.path("detail").asText();
            }
        } catch (JacksonException ignored) {
            // Body unreadable: the status alone still proves this is a path verdict, not an outage.
        }
        WorkspaceService.logger.warn(
                "DIRECT_ATTACH_PROBE_PATH_REJECTED executionMode={} hostPath={} status={} runtimeCode={}",
                executionMode, hostPath, e.getStatusCode(), runtimeCode);
        String upstream = runtimeDetail == null || runtimeDetail.isBlank()
                ? "Runtime rejected the hostPath"
                : runtimeDetail;
        return new CpApiException(
                HttpStatus.BAD_REQUEST,
                "INVALID_HOST_PATH",
                "hostPath " + hostPath + " is not a usable directory: " + upstream);
    }

    String normalizeProfile(String profile) {
        String normalized = profile == null || profile.isBlank()
                ? "coding" : profile.trim().toLowerCase(java.util.Locale.ROOT);
        if (!WorkspaceService.ALLOWED_PROFILES.contains(normalized)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_PROFILE",
                    "profile must be one of: strict, coding, isolated");
        }
        return normalized;
    }

    String normalizeImage(String image) {
        String normalized = image == null || image.isBlank() ? WorkspaceService.DEFAULT_IMAGE : image.trim();
        if (!WorkspaceService.ALLOWED_IMAGES.contains(normalized)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_IMAGE",
                    "image must be one of the allowlisted images: xihe/workspace:latest");
        }
        return normalized;
    }

    String normalizeProfileForExecution(String profile, String executionMode) {
        if (!"docker".equals(executionMode) && profile != null && !profile.isBlank()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_PROFILE",
                    "profile is only allowed for docker execution");
        }
        return normalizeProfile(profile);
    }

    String normalizeImageForExecution(String image, String executionMode) {
        if (!"docker".equals(executionMode) && image != null && !image.isBlank()) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_IMAGE",
                    "image is only allowed for docker execution");
        }
        return normalizeImage(image);
    }
}
