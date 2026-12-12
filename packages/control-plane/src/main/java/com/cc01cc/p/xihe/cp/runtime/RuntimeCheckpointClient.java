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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class RuntimeCheckpointClient {
    private static final Logger logger = LoggerFactory.getLogger(RuntimeCheckpointClient.class);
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
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final String runtimeUrl;
    private final String serviceToken;
    public RuntimeCheckpointClient(
            @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
            @Value("${cp.runtime-inbound-token:}") String serviceToken) {
        this.runtimeUrl = runtimeUrl;
        this.serviceToken = serviceToken;
    }
    public CaptureResult capture(String workspaceId, String rootId, String runId, String actor,
                                 String callId, boolean abnormal) {
        if (isBlank(workspaceId) || isBlank(rootId) || isBlank(runId)) {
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
                        null, List.of(), List.of(), null, errorReason(status, response.body()));
            }
            if (status == 404) {
                return new CaptureResult(Outcome.NOT_FOUND, runId, false, null, null, null,
                        null, List.of(), List.of(), null, errorReason(status, response.body()));
            }
            if (status == 503) {
                return new CaptureResult(Outcome.UNAVAILABLE, runId, false, null, null, null,
                        null, List.of(), List.of(), null, errorReason(status, response.body()));
            }
            if (status / 100 != 2) {
                return new CaptureResult(Outcome.TRANSPORT, runId, false, null, null, null,
                        null, List.of(), List.of(), null, errorReason(status, response.body()));
            }
            Map<String, Object> body = parseBody(response.body());
            return new CaptureResult(Outcome.OK,
                    stringValue(body, "runId") == null ? runId : stringValue(body, "runId"),
                    Boolean.TRUE.equals(body.get("noChange")),
                    stringValue(body, "sliceRef"), stringValue(body, "commit"),
                    stringValue(body, "capturedAt"), stringValue(body, "state"),
                    parseChangedFiles(body.get("changedFiles")),
                    parseStringList(body.get("opaqueNestedRepos")),
                    stringValue(body, "predecessor"), null,
                    stringValue(body, "rootId"),
                    parseStringList(body.get("nestedRepos")));
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_capture_unreachable workspaceId={} runId={} error={}",
                    workspaceId, runId, e.getMessage());
            return transportCapture(runId, "unreachable");
        }
    }
    public GcResult gc(String workspaceId) {
        if (isBlank(workspaceId)) {
            return new GcResult(Outcome.TRANSPORT, Map.of(), "invalid_request");
        }
        String url = baseUrl(workspaceId) + "/gc";
        try {
            HttpResponse<String> response = send("gc", url, Map.of(), GC_TIMEOUT);
            int status = response.statusCode();
            if (status / 100 != 2) {
                return new GcResult(Outcome.TRANSPORT, Map.of(), errorReason(status, response.body()));
            }
            Map<String, Object> body = parseBody(response.body());
            Map<String, Object> counts = body.get("counts") instanceof Map<?, ?> nested
                    ? toObjectMap(nested) : body;
            return new GcResult(Outcome.OK, counts, null);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_gc_unreachable workspaceId={} error={}",
                    workspaceId, e.getMessage());
            return new GcResult(Outcome.TRANSPORT, Map.of(), "unreachable");
        }
    }
    public CleanupResult cleanup(String workspaceId, List<String> rootIds) {
        if (isBlank(workspaceId)) {
            return new CleanupResult(Outcome.INVALID_REQUEST, false, "invalid_request", Map.of());
        }
        String url = baseUrl(workspaceId) + "/cleanup";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("rootIds", rootIds == null ? List.of() : rootIds);
        try {
            HttpResponse<String> response = send("cleanup", url, payload, CLEANUP_TIMEOUT);
            int status = response.statusCode();
            Map<String, Object> problem = status / 100 == 2 ? Map.of() : parseBody(response.body());
            if (status / 100 != 2) {
                Outcome outcome = status == 409
                        && "CHECKPOINT_BUSY".equals(stringValue(problem, "code"))
                        ? Outcome.CLEANUP_BUSY : failureOutcome(status, problem);
                return new CleanupResult(outcome, false, errorReason(status, response.body()), problem);
            }
            Map<String, Object> body = parseBody(response.body());
            return new CleanupResult(Outcome.OK, Boolean.TRUE.equals(body.get("removed")), null, Map.of());
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_cleanup_unreachable "
                            + "workspaceId={} error={}", workspaceId, e.getMessage());
            return new CleanupResult(Outcome.TRANSPORT, false, "unreachable", Map.of());
        }
    }
    public RevertPreview previewRevert(String workspaceId, String rootId, String sliceRef) {
        if (isBlank(workspaceId) || isBlank(rootId) || isBlank(sliceRef)) {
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
                Map<String, Object> problem = parseBody(response.body());
                return new RevertPreview(failureOutcome(status, problem), null, null, List.of(),
                        false, problem, errorReason(status, response.body()), List.of());
            }
            Map<String, Object> body = parseBody(response.body());
            return new RevertPreview(Outcome.OK, stringValue(body, "sliceRef"),
                    parsePreviewCounts(body.get("counts")), parsePreviewEntries(body.get("entries")),
                    Boolean.TRUE.equals(body.get("truncated")), Map.of(), null,
                    parseNestedRepoAffected(body.get("nestedRepoAffected")));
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
        if (isBlank(workspaceId) || isBlank(rootId) || isBlank(sliceRef)) {
            return transportRevert("invalid_request");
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
                Map<String, Object> problem = parseBody(response.body());
                return new RevertResult(failureOutcome(status, problem), null, null, List.of(), 0L,
                        List.of(), List.of(), problem, errorReason(status, response.body()));
            }
            Map<String, Object> body = parseBody(response.body());
            return new RevertResult(Outcome.OK, stringValue(body, "sliceRef"),
                    parseExecuteCounts(body.get("counts")), parseExecuteEntries(body.get("entries")),
                    longValue(body.get("durationMs")), parseStringList(body.get("suspects")),
                    parseNestedRepoAffected(body.get("nestedRepoAffected")), Map.of(), null);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_revert_unreachable "
                            + "workspaceId={} sliceRef={} error={}",
                    workspaceId, sliceRef, e.getMessage());
            return transportRevert("unreachable");
        }
    }
    public BlobResult checkpointBlob(String workspaceId, String rootId, String sliceRef, String path) {
        if (isBlank(workspaceId) || isBlank(rootId) || isBlank(sliceRef) || isBlank(path)) {
            return new BlobResult(Outcome.INVALID_REQUEST, path, sliceRef, null, "invalid_request", Map.of());
        }
        String url = baseUrl(workspaceId) + "/blob?sliceRef=" + encodeQuery(sliceRef)
                + "&path=" + encodeQuery(path) + "&rootId=" + encodeQuery(rootId);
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
            Map<String, Object> problem = parseBody(response.body());
            return new BlobResult(failureOutcome(status, problem), path, sliceRef, null,
                    errorReason(status, response.body()), problem);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_blob_unreachable "
                            + "workspaceId={} sliceRef={} error={}",
                    workspaceId, sliceRef, e.getMessage());
            return new BlobResult(Outcome.TRANSPORT, path, sliceRef, null, "unreachable", Map.of());
        }
    }
    public GitStatusResult workspaceGitStatus(String workspaceId) {
        if (isBlank(workspaceId)) {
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
                Map<String, Object> problem = parseBody(response.body());
                return new GitStatusResult(failureOutcome(status, problem), false, List.of(),
                        errorReason(status, response.body()));
            }
            Map<String, Object> body = parseBody(response.body());
            return new GitStatusResult(Outcome.OK, Boolean.TRUE.equals(body.get("isRepository")),
                    parseGitStatusEntries(body.get("entries")), null);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_git_status_unreachable workspaceId={} error={}",
                    workspaceId, e.getMessage());
            return new GitStatusResult(Outcome.TRANSPORT, false, List.of(), "unreachable");
        }
    }
    public GitDiffResult workspaceGitDiff(String workspaceId, List<String> paths) {
        if (isBlank(workspaceId)) {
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
                Map<String, Object> problem = parseBody(response.body());
                return new GitDiffResult(failureOutcome(status, problem), false, null, false, 0,
                        errorReason(status, response.body()));
            }
            Map<String, Object> body = parseBody(response.body());
            Object rawPatch = body.get("patch");
            return new GitDiffResult(Outcome.OK, Boolean.TRUE.equals(body.get("isRepository")),
                    rawPatch instanceof String patch ? patch : "", Boolean.TRUE.equals(body.get("truncated")),
                    intValue(body.get("patchBytes")), null);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_git_diff_unreachable workspaceId={} error={}",
                    workspaceId, e.getMessage());
            return new GitDiffResult(Outcome.TRANSPORT, false, null, false, 0, "unreachable");
        }
    }
    public GitLogResult workspaceGitLog(String workspaceId, int limit, List<String> paths, String range) {
        if (isBlank(workspaceId)) {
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
                Map<String, Object> problem = parseBody(response.body());
                return new GitLogResult(failureOutcome(status, problem), false, List.of(), false,
                        errorReason(status, response.body()));
            }
            Map<String, Object> body = parseBody(response.body());
            return new GitLogResult(Outcome.OK, Boolean.TRUE.equals(body.get("isRepository")),
                    parseGitLogEntries(body.get("entries")),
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
            query.append(query.isEmpty() ? "" : "&").append("range=").append(encodeQuery(range));
        }
        if (paths != null) {
            for (String path : paths) {
                if (isBlank(path)) {
                    continue;
                }
                query.append(query.isEmpty() ? "" : "&").append("path=").append(encodeQuery(path));
            }
        }
        return query.isEmpty() ? "" : "?" + query;
    }
    public Optional<List<NestedRepoItem>> nestedReposProbe(String workspaceId) {
        if (isBlank(workspaceId)) {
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
                    parseBody(response.body()).get("items"),
                    new TypeReference<List<NestedRepoItem>>() {});
            return items == null ? Optional.empty() : Optional.of(items);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_nested_repos_unreachable workspaceId={} error={}",
                    workspaceId, e.getMessage());
            return Optional.empty();
        }
    }
    public Optional<List<NestedRepoItem>> classifyNestedRepos(String workspaceId, List<String> paths) {
        if (isBlank(workspaceId) || paths == null || paths.isEmpty()) {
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
                    parseBody(response.body()).get("items"),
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
    private RevertResult transportRevert(String reason) {
        return new RevertResult(Outcome.TRANSPORT, null, null, List.of(), 0L, List.of(), List.of(),
                Map.of(), reason);
    }
    private List<NestedRepoAffected> parseNestedRepoAffected(Object raw) {
        if (!(raw instanceof List<?> items)) {
            return List.of();
        }
        List<NestedRepoAffected> parsed = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            parsed.add(new NestedRepoAffected(
                    map.get("repoPath") == null ? "" : String.valueOf(map.get("repoPath")),
                    map.get("kind") == null ? "" : String.valueOf(map.get("kind")),
                    Boolean.TRUE.equals(map.get("dirty")),
                    Boolean.TRUE.equals(map.get("headMoved"))));
        }
        return parsed;
    }
    private static Outcome failureOutcome(int status, Map<String, Object> problem) {
        if (status == 404) {
            return Outcome.NOT_FOUND;
        }
        if (status == 400) {
            return Outcome.INVALID_REQUEST;
        }
        if (status == 409) {
            String code = stringValue(problem, "code");
            if (code == null) {
                return Outcome.TRANSPORT;
            }
            return switch (code) {
                case "CHECKPOINT_NOT_SEALED" -> Outcome.NOT_SEALED;
                case "CHECKPOINT_TYPE_CHANGES_UNACKNOWLEDGED" -> Outcome.TYPE_CHANGES_UNACKNOWLEDGED;
                case "CHECKPOINT_RESTORE_LOCKED" -> Outcome.RESTORE_LOCKED;
                case "NESTED_REPO_DIRTY" -> Outcome.NESTED_REPO_DIRTY;
                case "NESTED_REPO_UNCONFIRMED" -> Outcome.NESTED_REPO_UNCONFIRMED;
                default -> Outcome.TRANSPORT;
            };
        }
        if (status == 413) {
            return Outcome.TOO_LARGE;
        }
        if (status == 503) {
            return Outcome.UNAVAILABLE;
        }
        return Outcome.TRANSPORT;
    }
    private static PreviewCounts parsePreviewCounts(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return new PreviewCounts(0, 0, 0);
        }
        return new PreviewCounts(intValue(map.get("restore")), intValue(map.get("delete")),
                intValue(map.get("typeConflict")));
    }
    private static ExecuteCounts parseExecuteCounts(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return new ExecuteCounts(0, 0, 0);
        }
        return new ExecuteCounts(intValue(map.get("restored")), intValue(map.get("deleted")),
                intValue(map.get("failed")));
    }
    private static List<PreviewEntry> parsePreviewEntries(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<PreviewEntry> entries = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                entries.add(new PreviewEntry(asString(map.get("path")), asString(map.get("action")),
                        asString(map.get("state")), asString(map.get("reason"))));
            }
        }
        return List.copyOf(entries);
    }
    private static List<ExecuteEntry> parseExecuteEntries(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<ExecuteEntry> entries = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                entries.add(new ExecuteEntry(asString(map.get("path")), asString(map.get("outcome")),
                        asString(map.get("reason"))));
            }
        }
        return List.copyOf(entries);
    }
    private static List<GitStatusEntry> parseGitStatusEntries(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<GitStatusEntry> entries = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                String status = asString(map.get("status"));
                String path = asString(map.get("path"));
                if (status != null || path != null) {
                    entries.add(new GitStatusEntry(status, path));
                }
            }
        }
        return List.copyOf(entries);
    }
    private static List<GitLogEntry> parseGitLogEntries(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<GitLogEntry> entries = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> entry = toObjectMap(map);
                Object subject = entry.get("subject");
                entries.add(new GitLogEntry(
                        asString(entry.get("hash")), asString(entry.get("shortHash")),
                        asString(entry.get("author")), asString(entry.get("committedAt")),
                        subject instanceof String text ? text : null));
            }
        }
        return List.copyOf(entries);
    }
    private static List<String> parseStringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (Object item : list) {
            String value = asString(item);
            if (value != null) {
                values.add(value);
            }
        }
        return List.copyOf(values);
    }
    private static int intValue(Object raw) {
        return raw instanceof Number number ? number.intValue() : 0;
    }
    private static long longValue(Object raw) {
        return raw instanceof Number number ? number.longValue() : 0L;
    }
    private static String encodeQuery(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }
    private static String errorReason(int status, String body) {
        try {
            Map<String, Object> parsed = OBJECT_MAPPER.readValue(
                    body == null || body.isBlank() ? "{}" : body,
                    new TypeReference<Map<String, Object>>() {});
            Object reason = parsed.get("reason");
            if (reason instanceof String value && !value.isBlank()) {
                return value;
            }
            Object code = parsed.get("code");
            if (code instanceof String value && !value.isBlank()) {
                return value;
            }
        } catch (Exception e) {
            logger.debug("[LIFECYCLE] service=cp event=runtime_checkpoint_error_reason_unparsable "
                    + "status={} failureType={}", status, e.getClass().getName());
        }
        return "http_" + status;
    }
    private Map<String, Object> parseBody(String body) {
        try {
            if (body == null || body.isBlank()) {
                return Map.of();
            }
            return OBJECT_MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=runtime_checkpoint_body_unparsable error={}", e.getMessage());
            return Map.of();
        }
    }
    private static List<ChangedFile> parseChangedFiles(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<ChangedFile> files = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                String status = asString(map.get("status"));
                String path = asString(map.get("path"));
                if (status != null || path != null) {
                    files.add(new ChangedFile(status, path));
                }
            }
        }
        return List.copyOf(files);
    }
    private static Map<String, Object> toObjectMap(Map<?, ?> raw) {
        Map<String, Object> mapped = new LinkedHashMap<>();
        raw.forEach((key, value) -> mapped.put(String.valueOf(key), value));
        return mapped;
    }
    private static String stringValue(Map<String, Object> body, String key) {
        return asString(body.get(key));
    }
    private static String asString(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
