package com.cc01cc.p.xihe.cp.runtime;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class RuntimeCheckpointClient {
    static final Logger logger = LoggerFactory.getLogger(RuntimeCheckpointClient.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration CAPTURE_TIMEOUT = Duration.ofSeconds(12);
    private static final Duration PREVIEW_TIMEOUT = Duration.ofSeconds(12);
    private static final Duration REVERT_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration BLOB_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration GIT_STATUS_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration GIT_DIFF_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration GIT_LOG_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration GC_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration CLEANUP_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration NESTED_REPOS_TIMEOUT = Duration.ofSeconds(15);
    public enum Outcome {
        OK, NOT_FOUND, UNAVAILABLE, TRANSPORT,
        NOT_SEALED, TYPE_CHANGES_UNACKNOWLEDGED, RESTORE_LOCKED, CLEANUP_BUSY,
        INVALID_REQUEST, TOO_LARGE,
        NESTED_REPO_DIRTY,
        NESTED_REPO_UNCONFIRMED
    }
    public record ChangedFile(String status, String path) {}
    public record CaptureResult(Outcome outcome, String runId, boolean noChange, String sliceRef,
                                String commit, String capturedAt, String state,
                                List<ChangedFile> changedFiles, List<String> opaqueNestedRepos,
                                String predecessor, String reason, String rootId,
                                List<String> nestedRepos) {
        public CaptureResult(Outcome outcome, String runId, boolean noChange, String sliceRef,
                             String commit, String capturedAt, String state,
                             List<ChangedFile> changedFiles, List<String> opaqueNestedRepos,
                             String predecessor, String reason) {
            this(outcome, runId, noChange, sliceRef, commit, capturedAt, state, changedFiles,
                    opaqueNestedRepos, predecessor, reason, null, List.of());
        }
    }
    public record NestedRepoItem(String path, String type, boolean declared) {}
    public record GcResult(Outcome outcome, Map<String, Object> counts, String reason) {}
    public record CleanupResult(Outcome outcome, boolean removed, String reason,
                                Map<String, Object> problem) {}
    public record PreviewEntry(String path, String action, String state, String reason) {}
    public record PreviewCounts(int restore, int delete, int typeConflict) {}
    public record NestedRepoAffected(String repoPath, String kind, boolean dirty,
                                     boolean headMoved) {}
    public record RevertPreview(Outcome outcome, String sliceRef, PreviewCounts counts,
                                List<PreviewEntry> entries, boolean truncated,
                                Map<String, Object> problem, String reason,
                                List<NestedRepoAffected> nestedRepoAffected) {}
    public record ExecuteEntry(String path, String outcome, String reason) {}
    public record ExecuteCounts(int restored, int deleted, int failed) {}
    public record RevertResult(Outcome outcome, String sliceRef, ExecuteCounts counts,
                               List<ExecuteEntry> entries, long durationMs, List<String> suspects,
                               List<NestedRepoAffected> nestedRepoAffected,
                               Map<String, Object> problem, String reason) {}
    public record BlobResult(Outcome outcome, String path, String sliceRef, String content,
                             String reason, Map<String, Object> problem) {}
    public record GitStatusEntry(String status, String path) {}
    public record GitStatusResult(Outcome outcome, boolean isRepository,
                                  List<GitStatusEntry> entries, String reason) {}
    public record GitLogEntry(String hash, String shortHash, String author, String committedAt,
                              String subject) {}
    public record GitDiffResult(Outcome outcome, boolean isRepository, String patch,
                                boolean truncated, int patchBytes, String reason) {}
    public record GitLogResult(Outcome outcome, boolean isRepository, List<GitLogEntry> entries,
                               boolean truncated, String reason) {}
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .build();
    static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final String runtimeUrl;
    private RuntimeCheckpointClientSupport support;
    private final String serviceToken;
    public RuntimeCheckpointClient(
            @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
            @Value("${cp.runtime-inbound-token:}") String serviceToken) {
        this.runtimeUrl = runtimeUrl;
        this.support = new RuntimeCheckpointClientSupport(
                this);
        this.serviceToken = serviceToken;
    }
    public CaptureResult capture(String workspaceId, String rootId, String runId, String actor,
                                 String callId, boolean abnormal) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId) || RuntimeCheckpointClientSupport.isBlank(rootId) || RuntimeCheckpointClientSupport.isBlank(runId)) {
            return transportCapture(runId, "invalid_request");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", runId);
        payload.put("actor", actor);
        payload.put("callId", callId);
        payload.put("abnormal", abnormal);
        payload.put("rootId", rootId);
        String url = baseUrl(workspaceId) + "/capture";
        try {
            HttpResponse<String> response = send("capture", url, payload, CAPTURE_TIMEOUT);
            int status = response.statusCode();
            if (status == 400) {
                return new CaptureResult(Outcome.INVALID_REQUEST, runId, false, null, null, null,
                        null, List.of(), List.of(), null, RuntimeCheckpointClientSupport.errorReason(status, response.body()));
            }
            if (status == 404) {
                return new CaptureResult(Outcome.NOT_FOUND, runId, false, null, null, null,
                        null, List.of(), List.of(), null, RuntimeCheckpointClientSupport.errorReason(status, response.body()));
            }
            if (status == 503) {
                return new CaptureResult(Outcome.UNAVAILABLE, runId, false, null, null, null,
                        null, List.of(), List.of(), null, RuntimeCheckpointClientSupport.errorReason(status, response.body()));
            }
            if (status / 100 != 2) {
                return new CaptureResult(Outcome.TRANSPORT, runId, false, null, null, null,
                        null, List.of(), List.of(), null, RuntimeCheckpointClientSupport.errorReason(status, response.body()));
            }
            Map<String, Object> body = support.parseBody(response.body());
            return new CaptureResult(Outcome.OK,
                    RuntimeCheckpointClientSupport.stringValue(body, "runId") == null ? runId : RuntimeCheckpointClientSupport.stringValue(body, "runId"),
                    Boolean.TRUE.equals(body.get("noChange")),
                    RuntimeCheckpointClientSupport.stringValue(body, "sliceRef"), RuntimeCheckpointClientSupport.stringValue(body, "commit"),
                    RuntimeCheckpointClientSupport.stringValue(body, "capturedAt"), RuntimeCheckpointClientSupport.stringValue(body, "state"),
                    RuntimeCheckpointClientSupport.parseChangedFiles(body.get("changedFiles")),
                    RuntimeCheckpointClientSupport.parseStringList(body.get("opaqueNestedRepos")),
                    RuntimeCheckpointClientSupport.stringValue(body, "predecessor"), null,
                    RuntimeCheckpointClientSupport.stringValue(body, "rootId"),
                    RuntimeCheckpointClientSupport.parseStringList(body.get("nestedRepos")));
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_capture_unreachable workspaceId={} runId={} error={}",
                    workspaceId, runId, e.getMessage());
            return transportCapture(runId, "unreachable");
        }
    }
    public GcResult gc(String workspaceId) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId)) {
            return new GcResult(Outcome.TRANSPORT, Map.of(), "invalid_request");
        }
        String url = baseUrl(workspaceId) + "/gc";
        try {
            HttpResponse<String> response = send("gc", url, Map.of(), GC_TIMEOUT);
            int status = response.statusCode();
            if (status / 100 != 2) {
                return new GcResult(Outcome.TRANSPORT, Map.of(), RuntimeCheckpointClientSupport.errorReason(status, response.body()));
            }
            Map<String, Object> body = support.parseBody(response.body());
            Map<String, Object> counts = body.get("counts") instanceof Map<?, ?> nested
                    ? RuntimeCheckpointClientSupport.toObjectMap(nested) : body;
            return new GcResult(Outcome.OK, counts, null);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_gc_unreachable workspaceId={} error={}",
                    workspaceId, e.getMessage());
            return new GcResult(Outcome.TRANSPORT, Map.of(), "unreachable");
        }
    }
    public CleanupResult cleanup(String workspaceId, List<String> rootIds) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId)) {
            return new CleanupResult(Outcome.INVALID_REQUEST, false, "invalid_request", Map.of());
        }
        String url = baseUrl(workspaceId) + "/cleanup";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("rootIds", rootIds == null ? List.of() : rootIds);
        try {
            HttpResponse<String> response = send("cleanup", url, payload, CLEANUP_TIMEOUT);
            int status = response.statusCode();
            Map<String, Object> problem = status / 100 == 2 ? Map.of() : support.parseBody(response.body());
            if (status / 100 != 2) {
                Outcome outcome = status == 409
                        && "CHECKPOINT_BUSY".equals(RuntimeCheckpointClientSupport.stringValue(problem, "code"))
                        ? Outcome.CLEANUP_BUSY : RuntimeCheckpointClientSupport.failureOutcome(status, problem);
                return new CleanupResult(outcome, false, RuntimeCheckpointClientSupport.errorReason(status, response.body()), problem);
            }
            Map<String, Object> body = support.parseBody(response.body());
            return new CleanupResult(Outcome.OK, Boolean.TRUE.equals(body.get("removed")), null, Map.of());
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_cleanup_unreachable "
                            + "workspaceId={} error={}", workspaceId, e.getMessage());
            return new CleanupResult(Outcome.TRANSPORT, false, "unreachable", Map.of());
        }
    }
    public RevertPreview previewRevert(String workspaceId, String rootId, String sliceRef) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId) || RuntimeCheckpointClientSupport.isBlank(rootId) || RuntimeCheckpointClientSupport.isBlank(sliceRef)) {
            return transportPreview("invalid_request");
        }
        String url = baseUrl(workspaceId) + "/revert/preview";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sliceRef", sliceRef);
        payload.put("rootId", rootId);
        try {
            HttpResponse<String> response = send("revert_preview", url, payload, PREVIEW_TIMEOUT);
            int status = response.statusCode();
            if (status / 100 != 2) {
                Map<String, Object> problem = support.parseBody(response.body());
                return new RevertPreview(RuntimeCheckpointClientSupport.failureOutcome(status, problem), null, null, List.of(),
                        false, problem, RuntimeCheckpointClientSupport.errorReason(status, response.body()), List.of());
            }
            Map<String, Object> body = support.parseBody(response.body());
            return new RevertPreview(Outcome.OK, RuntimeCheckpointClientSupport.stringValue(body, "sliceRef"),
                    RuntimeCheckpointClientSupport.parsePreviewCounts(body.get("counts")), RuntimeCheckpointClientSupport.parsePreviewEntries(body.get("entries")),
                    Boolean.TRUE.equals(body.get("truncated")), Map.of(), null,
                    support.parseNestedRepoAffected(body.get("nestedRepoAffected")));
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_revert_preview_unreachable "
                            + "workspaceId={} sliceRef={} error={}",
                    workspaceId, sliceRef, e.getMessage());
            return transportPreview("unreachable");
        }
    }
    public RevertResult revert(String workspaceId, String rootId, String sliceRef,
                               List<String> acknowledgeTypeChanges, boolean force,
                               List<String> acknowledgeNestedRepos) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId) || RuntimeCheckpointClientSupport.isBlank(rootId) || RuntimeCheckpointClientSupport.isBlank(sliceRef)) {
            return support.transportRevert("invalid_request");
        }
        String url = baseUrl(workspaceId) + "/revert";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sliceRef", sliceRef);
        payload.put("rootId", rootId);
        payload.put("acknowledgeTypeChanges",
                acknowledgeTypeChanges == null ? List.of() : acknowledgeTypeChanges);
        if (force) {
            payload.put("force", true);
        }
        if (acknowledgeNestedRepos != null && !acknowledgeNestedRepos.isEmpty()) {
            payload.put("acknowledgeNestedRepos", acknowledgeNestedRepos);
        }
        try {
            HttpResponse<String> response = send("revert_execute", url, payload, REVERT_TIMEOUT);
            int status = response.statusCode();
            if (status / 100 != 2) {
                Map<String, Object> problem = support.parseBody(response.body());
                return new RevertResult(RuntimeCheckpointClientSupport.failureOutcome(status, problem), null, null, List.of(), 0L,
                        List.of(), List.of(), problem, RuntimeCheckpointClientSupport.errorReason(status, response.body()));
            }
            Map<String, Object> body = support.parseBody(response.body());
            return new RevertResult(Outcome.OK, RuntimeCheckpointClientSupport.stringValue(body, "sliceRef"),
                    RuntimeCheckpointClientSupport.parseExecuteCounts(body.get("counts")), RuntimeCheckpointClientSupport.parseExecuteEntries(body.get("entries")),
                    RuntimeCheckpointClientSupport.longValue(body.get("durationMs")), RuntimeCheckpointClientSupport.parseStringList(body.get("suspects")),
                    support.parseNestedRepoAffected(body.get("nestedRepoAffected")), Map.of(), null);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_revert_unreachable "
                            + "workspaceId={} sliceRef={} error={}",
                    workspaceId, sliceRef, e.getMessage());
            return support.transportRevert("unreachable");
        }
    }
    public BlobResult checkpointBlob(String workspaceId, String rootId, String sliceRef, String path) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId) || RuntimeCheckpointClientSupport.isBlank(rootId)
                || RuntimeCheckpointClientSupport.isBlank(sliceRef) || RuntimeCheckpointClientSupport.isBlank(path)) {
            return new BlobResult(Outcome.INVALID_REQUEST, path, sliceRef, null, "invalid_request", Map.of());
        }
        String url = baseUrl(workspaceId) + "/blob?sliceRef=" + RuntimeCheckpointClientSupport.encodeQuery(sliceRef)
                + "&path=" + RuntimeCheckpointClientSupport.encodeQuery(path) + "&rootId=" + RuntimeCheckpointClientSupport.encodeQuery(rootId);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header(RuntimeInboundAuth.HEADER, serviceToken)
                    .header("Accept", "text/plain")
                    .GET()
                    .timeout(BLOB_TIMEOUT)
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status / 100 == 2) {
                return new BlobResult(Outcome.OK, path, sliceRef, response.body(), null, Map.of());
            }
            Map<String, Object> problem = support.parseBody(response.body());
            return new BlobResult(RuntimeCheckpointClientSupport.failureOutcome(status, problem), path, sliceRef, null,
                    RuntimeCheckpointClientSupport.errorReason(status, response.body()), problem);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_blob_unreachable "
                            + "workspaceId={} sliceRef={} error={}",
                    workspaceId, sliceRef, e.getMessage());
            return new BlobResult(Outcome.TRANSPORT, path, sliceRef, null, "unreachable", Map.of());
        }
    }
    public GitStatusResult workspaceGitStatus(String workspaceId) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId)) {
            return new GitStatusResult(Outcome.INVALID_REQUEST, false, List.of(), "invalid_request");
        }
        String url = runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/git-status";
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header(RuntimeInboundAuth.HEADER, serviceToken)
                    .header("Accept", "application/json")
                    .GET()
                    .timeout(GIT_STATUS_TIMEOUT)
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status / 100 != 2) {
                Map<String, Object> problem = support.parseBody(response.body());
                return new GitStatusResult(RuntimeCheckpointClientSupport.failureOutcome(status, problem), false, List.of(),
                        RuntimeCheckpointClientSupport.errorReason(status, response.body()));
            }
            Map<String, Object> body = support.parseBody(response.body());
            return new GitStatusResult(Outcome.OK, Boolean.TRUE.equals(body.get("isRepository")),
                    RuntimeCheckpointClientSupport.parseGitStatusEntries(body.get("entries")), null);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_git_status_unreachable workspaceId={} error={}",
                    workspaceId, e.getMessage());
            return new GitStatusResult(Outcome.TRANSPORT, false, List.of(), "unreachable");
        }
    }
    public GitDiffResult workspaceGitDiff(String workspaceId, List<String> paths) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId)) {
            return new GitDiffResult(Outcome.INVALID_REQUEST, false, null, false, 0, "invalid_request");
        }
        String url = runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/git-diff"
                + gitQuery(paths, null, null);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header(RuntimeInboundAuth.HEADER, serviceToken)
                    .header("Accept", "application/json")
                    .GET()
                    .timeout(GIT_DIFF_TIMEOUT)
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status / 100 != 2) {
                Map<String, Object> problem = support.parseBody(response.body());
                return new GitDiffResult(RuntimeCheckpointClientSupport.failureOutcome(status, problem), false, null, false, 0,
                        RuntimeCheckpointClientSupport.errorReason(status, response.body()));
            }
            Map<String, Object> body = support.parseBody(response.body());
            Object rawPatch = body.get("patch");
            return new GitDiffResult(Outcome.OK, Boolean.TRUE.equals(body.get("isRepository")),
                    rawPatch instanceof String patch ? patch : "", Boolean.TRUE.equals(body.get("truncated")),
                    RuntimeCheckpointClientSupport.intValue(body.get("patchBytes")), null);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_git_diff_unreachable workspaceId={} error={}",
                    workspaceId, e.getMessage());
            return new GitDiffResult(Outcome.TRANSPORT, false, null, false, 0, "unreachable");
        }
    }
    public GitLogResult workspaceGitLog(String workspaceId, int limit, List<String> paths, String range) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId)) {
            return new GitLogResult(Outcome.INVALID_REQUEST, false, List.of(), false, "invalid_request");
        }
        String url = runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/git-log"
                + gitQuery(paths, range, limit);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header(RuntimeInboundAuth.HEADER, serviceToken)
                    .header("Accept", "application/json")
                    .GET()
                    .timeout(GIT_LOG_TIMEOUT)
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status / 100 != 2) {
                Map<String, Object> problem = support.parseBody(response.body());
                return new GitLogResult(RuntimeCheckpointClientSupport.failureOutcome(status, problem), false, List.of(), false,
                        RuntimeCheckpointClientSupport.errorReason(status, response.body()));
            }
            Map<String, Object> body = support.parseBody(response.body());
            return new GitLogResult(Outcome.OK, Boolean.TRUE.equals(body.get("isRepository")),
                    RuntimeCheckpointClientSupport.parseGitLogEntries(body.get("entries")),
                    Boolean.TRUE.equals(body.get("truncated")), null);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_git_log_unreachable workspaceId={} error={}",
                    workspaceId, e.getMessage());
            return new GitLogResult(Outcome.TRANSPORT, false, List.of(), false, "unreachable");
        }
    }
    private static String gitQuery(List<String> paths, String range, Integer limit) {
        StringBuilder query = new StringBuilder();
        if (limit != null) {
            query.append("limit=").append(limit);
        }
        if (range != null && !range.isBlank()) {
            query.append(query.isEmpty() ? "" : "&").append("range=").append(RuntimeCheckpointClientSupport.encodeQuery(range));
        }
        if (paths != null) {
            for (String path : paths) {
                if (RuntimeCheckpointClientSupport.isBlank(path)) {
                    continue;
                }
                query.append(query.isEmpty() ? "" : "&").append("path=").append(RuntimeCheckpointClientSupport.encodeQuery(path));
            }
        }
        return query.isEmpty() ? "" : "?" + query;
    }
    public Optional<List<NestedRepoItem>> nestedReposProbe(String workspaceId) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId)) {
            return Optional.empty();
        }
        String url = runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/nested-repos";
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header(RuntimeInboundAuth.HEADER, serviceToken)
                    .header("Accept", "application/json")
                    .GET()
                    .timeout(NESTED_REPOS_TIMEOUT)
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                logger.warn("[LIFECYCLE] service=cp event=runtime_nested_repos_http_error workspaceId={} status={}",
                        workspaceId, response.statusCode());
                return Optional.empty();
            }
            List<NestedRepoItem> items = OBJECT_MAPPER.convertValue(
                    support.parseBody(response.body()).get("items"),
                    new TypeReference<List<NestedRepoItem>>() {});
            return items == null ? Optional.empty() : Optional.of(items);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_nested_repos_unreachable workspaceId={} error={}",
                    workspaceId, e.getMessage());
            return Optional.empty();
        }
    }
    public Optional<List<NestedRepoItem>> classifyNestedRepos(String workspaceId, List<String> paths) {
        if (RuntimeCheckpointClientSupport.isBlank(workspaceId) || paths == null || paths.isEmpty()) {
            return Optional.empty();
        }
        String url = runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/nested-repos/classify";
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("paths", paths);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header(RuntimeInboundAuth.HEADER, serviceToken)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(OBJECT_MAPPER.writeValueAsString(payload)))
                    .timeout(NESTED_REPOS_TIMEOUT)
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                logger.warn("[LIFECYCLE] service=cp event=runtime_nested_repos_classify_http_error workspaceId={} status={}",
                        workspaceId, response.statusCode());
                return Optional.empty();
            }
            List<NestedRepoItem> items = OBJECT_MAPPER.convertValue(
                    support.parseBody(response.body()).get("items"),
                    new TypeReference<List<NestedRepoItem>>() {});
            return items == null ? Optional.empty() : Optional.of(items);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_nested_repos_classify_unreachable workspaceId={} error={}",
                    workspaceId, e.getMessage());
            return Optional.empty();
        }
    }
    private HttpResponse<String> send(String operation, String url, Map<String, Object> payload,
                                      Duration timeout) throws Exception {        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header(RuntimeInboundAuth.HEADER, serviceToken)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(OBJECT_MAPPER.writeValueAsString(payload)))
                .timeout(timeout)
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2 && response.statusCode() != 404
                && response.statusCode() != 409 && response.statusCode() != 503) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_http_error op={} status={}",
                    operation, response.statusCode());
        }
        return response;
    }
    private String baseUrl(String workspaceId) {
        return runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/checkpoints";
    }
    private CaptureResult transportCapture(String runId, String reason) {
        return new CaptureResult(Outcome.TRANSPORT, runId, false, null, null, null, null,
                List.of(), List.of(), null, reason);
    }
    private RevertPreview transportPreview(String reason) {
        return new RevertPreview(Outcome.TRANSPORT, null, null, List.of(), false, Map.of(), reason,
                List.of());
    }
}
