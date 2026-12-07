package com.cc01cc.p.xihe.cp.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/** Fetches a workspace's AGENTS.md from the Runtime so CP no longer reads the host filesystem. */
@Component
public class RuntimeContextSourceClient {

    private static final Logger logger = LoggerFactory.getLogger(RuntimeContextSourceClient.class);

    /**
     * PLAN-0382 T1.2 (spec §3 wire table): three-state source read.
     *
     * <ul>
     *   <li>{@link SourceReadKind#CONTENT} — HTTP 200 with file content (an empty
     *       string is a legal empty file, {@code l1_status=ok});</li>
     *   <li>{@link SourceReadKind#ABSENT} — HTTP 200 {@code found:false}, the
     *       PLAN-0427 absence fact ({@code l1_status=missing}, legal, never an error);</li>
     *   <li>{@link SourceReadKind#ERROR} — transport failure ({@code httpStatus == null})
     *       or an HTTP/parse failure. Per the frozen wire table: transport or 5xx map to
     *       {@code unavailable}, 4xx (and malformed 200 bodies) map to {@code failed}.</li>
     * </ul>
     */
    public enum SourceReadKind { CONTENT, ABSENT, ERROR }

    public record SourceRead(SourceReadKind kind, String content, Integer httpStatus) {
        public static SourceRead content(String value) {
            return new SourceRead(SourceReadKind.CONTENT, value, null);
        }

        public static SourceRead absent() {
            return new SourceRead(SourceReadKind.ABSENT, "", null);
        }

        public static SourceRead error(Integer status) {
            return new SourceRead(SourceReadKind.ERROR, "", status);
        }

        /** spec §3 wire→status mapping for the two failure branches. */
        public String failureStatus() {
            return (httpStatus == null || httpStatus >= 500) ? "unavailable" : "failed";
        }
    }

    public record DirectoryEntry(String name, String path, boolean directory, boolean symlink) { }

    public record DirectoryRead(List<DirectoryEntry> entries, String status, Integer httpStatus) {
        public DirectoryRead {
            entries = List.copyOf(entries == null ? List.of() : entries);
        }
    }

    /**
     * PLAN-0382 T1.2/T1.4: bounded retry — at most ONE immediate retry, only for
     * transport failures and 5xx (4xx never retried). No backoff sleep: the CP
     * package rule forbids new {@code Thread.sleep}/fixed waits, so the retry is
     * immediate and logged (see review/ruling-2026-10-01.md addendum).
     */
    private static final int MAX_ATTEMPTS = 2;

    /** Frozen single-file source path for the workspace-root AGENTS.md (PLAN-0340). */
    static final String AGENTS_FILE_PATH = "AGENTS.md";

    private final RestClient restClient;
    private final String runtimeUrl;
    private final String serviceToken;

    public RuntimeContextSourceClient(RestClient restClient,
                                      @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
                                      @Value("${cp.agent-api-token:dev-token-not-secure}") String serviceToken) {
        this.restClient = restClient;
        this.runtimeUrl = runtimeUrl;
        this.serviceToken = serviceToken;
    }

    public SourceRead readAgents(String workspaceId) {
        return readFile(workspaceId, AGENTS_FILE_PATH);
    }

    /** task-2090: read the working-root AGENTS.md from one explicit declared root. */
    public SourceRead readAgents(String workspaceId, String rootId) {
        return readFile(workspaceId, rootId, AGENTS_FILE_PATH);
    }

    /**
     * PLAN-0627 M1: generalized bounded workspace-relative text read.
     *
     * <p>Same three-state wire contract and retry policy as {@link #readAgents}
     * (it is the same Runtime route, only the path is parameterized). The nested
     * AGENTS.md resolver calls it once per ancestor candidate, so callers must
     * pass an already validated workspace-relative path (no absolute paths, no
     * {@code ..} segment, no drive letter).
     */
    public SourceRead readFile(String workspaceId, String relativePath) {
        return readFileInternal(workspaceId, null, relativePath, null);
    }

    /**
     * task-2090: root-scoped bounded read. The Runtime route requires {@code rootId}; an absent
     * identifier fails closed in CP before any workspace-scoped fallback can occur.
     */
    public SourceRead readFile(String workspaceId, String rootId, String relativePath) {
        return readFileInternal(workspaceId, rootId, relativePath, null);
    }

    private SourceRead readFileInternal(String workspaceId, String rootId, String relativePath,
                                        Integer maxBytes) {
        String path = relativePath == null || relativePath.isBlank() ? AGENTS_FILE_PATH : relativePath;
        if (rootId == null || rootId.isBlank()) {
            return SourceRead.error(400);
        }
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.setBearerAuth(serviceToken);
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("path", path);
                body.put("rootId", rootId);
                if (maxBytes != null) {
                    body.put("max_bytes", maxBytes);
                }
                ResponseEntity<Map<String, Object>> response = restClient.post()
                        .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/files/read")
                        .headers(requestHeaders -> requestHeaders.addAll(headers))
                        .body(body)
                        .retrieve()
                        .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
                if (!response.getStatusCode().is2xxSuccessful()) {
                    int code = response.getStatusCode().value();
                    if (code >= 500 && attempt < MAX_ATTEMPTS) {
                        logger.warn("Runtime file read 5xx, retrying workspaceId={} rootId={} path={} status={}",
                                workspaceId, rootId, path, code);
                        continue;
                    }
                    return SourceRead.error(code);
                }
                Map<String, Object> payload = response.getBody();
                if (payload == null) {
                    return SourceRead.error(200);
                }
                Object found = payload.get("found");
                Object content = payload.get("content");
                if (Boolean.FALSE.equals(found)) {
                    return SourceRead.absent();
                }
                if (content != null) {
                    // 200 with content: found=true (new Runtime) or the found key
                    // absent (Runtime < PLAN-0427, mixed deployment) — both are
                    // a legal read (spec §5 mixed rule: content ⇒ ok).
                    return SourceRead.content(content.toString());
                }
                if (Boolean.TRUE.equals(found)) {
                    return SourceRead.content("");
                }
                // 200 body without found/content keys: malformed contract.
                return SourceRead.error(200);
            } catch (HttpStatusCodeException httpError) {
                int code = httpError.getStatusCode().value();
                if (code >= 500 && attempt < MAX_ATTEMPTS) {
                    logger.warn("Runtime file read 5xx, retrying workspaceId={} rootId={} path={} status={}",
                            workspaceId, rootId, path, code);
                    continue;
                }
                return SourceRead.error(code);
            } catch (Exception e) {
                if (attempt < MAX_ATTEMPTS) {
                    logger.warn("Runtime file read transport error, retrying workspaceId={} rootId={} path={}: {}",
                            workspaceId, rootId, path, e.getMessage());
                    continue;
                }
                logger.warn("Runtime file read failed workspaceId={} rootId={} path={}: {}",
                        workspaceId, rootId, path, e.getMessage());
                return SourceRead.error(null);
            }
        }
        // Unreachable: the loop always returns on the final attempt.
        return SourceRead.error(null);
    }

    /** Reads one directory from the existing Runtime route; malformed responses fail closed. */
    public DirectoryRead listDirectory(String workspaceId, String relativePath) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.setBearerAuth(serviceToken);
                Map<String, Object> body = Map.of("path", relativePath);
                ResponseEntity<Map<String, Object>> response = restClient.post()
                        .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/files/list")
                        .headers(requestHeaders -> requestHeaders.addAll(headers))
                        .body(body)
                        .retrieve()
                        .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
                int code = response.getStatusCode().value();
                if (!response.getStatusCode().is2xxSuccessful()) {
                    if (code >= 500 && attempt < MAX_ATTEMPTS) {
                        logger.warn("Runtime directory list 5xx, retrying workspaceId={} status={}", workspaceId, code);
                        continue;
                    }
                    return new DirectoryRead(List.of(), code >= 500 ? "unavailable" : "failed", code);
                }
                Object rawEntries = response.getBody() == null ? null : response.getBody().get("entries");
                if (!(rawEntries instanceof List<?> entries)) {
                    return new DirectoryRead(List.of(), "failed", code);
                }
                List<DirectoryEntry> parsed = new ArrayList<>();
                for (Object raw : entries) {
                    if (!(raw instanceof Map<?, ?> entry)
                            || !(entry.get("name") instanceof String name) || name.isBlank()
                            || !(entry.get("path") instanceof String path) || path.isBlank()
                            || !(entry.get("is_dir") instanceof Boolean directory)
                            || !(entry.get("is_symlink") instanceof Boolean symlink)) {
                        return new DirectoryRead(List.of(), "failed", code);
                    }
                    parsed.add(new DirectoryEntry(name, path, directory, symlink));
                }
                return new DirectoryRead(parsed, "ready", code);
            } catch (HttpStatusCodeException httpError) {
                int code = httpError.getStatusCode().value();
                if (code >= 500 && attempt < MAX_ATTEMPTS) {
                    logger.warn("Runtime directory list 5xx, retrying workspaceId={} status={}", workspaceId, code);
                    continue;
                }
                return new DirectoryRead(List.of(), code >= 500 ? "unavailable" : "failed", code);
            } catch (Exception error) {
                if (attempt < MAX_ATTEMPTS) {
                    logger.warn("Runtime directory list transport error, retrying workspaceId={} exceptionType={}",
                            workspaceId, error.getClass().getSimpleName());
                    continue;
                }
                logger.warn("Runtime directory list unavailable workspaceId={} exceptionType={}",
                        workspaceId, error.getClass().getSimpleName());
                return new DirectoryRead(List.of(), "unavailable", null);
            }
        }
        return new DirectoryRead(List.of(), "unavailable", null);
    }

    /** task-2090: list one directory inside an explicit declared root. */
    public DirectoryRead listDirectory(String workspaceId, String rootId, String relativePath) {
        if (rootId == null || rootId.isBlank()) {
            return new DirectoryRead(List.of(), "failed", 400);
        }
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.setBearerAuth(serviceToken);
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("path", relativePath);
                body.put("rootId", rootId);
                ResponseEntity<Map<String, Object>> response = restClient.post()
                        .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/files/list")
                        .headers(requestHeaders -> requestHeaders.addAll(headers))
                        .body(body)
                        .retrieve()
                        .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
                int code = response.getStatusCode().value();
                if (!response.getStatusCode().is2xxSuccessful()) {
                    if (code >= 500 && attempt < MAX_ATTEMPTS) {
                        logger.warn("Runtime directory list 5xx, retrying workspaceId={} rootId={} status={}",
                                workspaceId, rootId, code);
                        continue;
                    }
                    return new DirectoryRead(List.of(), code >= 500 ? "unavailable" : "failed", code);
                }
                Object rawEntries = response.getBody() == null ? null : response.getBody().get("entries");
                if (!(rawEntries instanceof List<?> entries)) {
                    return new DirectoryRead(List.of(), "failed", code);
                }
                List<DirectoryEntry> parsed = new ArrayList<>();
                for (Object raw : entries) {
                    if (!(raw instanceof Map<?, ?> entry)
                            || !(entry.get("name") instanceof String name) || name.isBlank()
                            || !(entry.get("path") instanceof String path) || path.isBlank()
                            || !(entry.get("is_dir") instanceof Boolean directory)
                            || !(entry.get("is_symlink") instanceof Boolean symlink)) {
                        return new DirectoryRead(List.of(), "failed", code);
                    }
                    parsed.add(new DirectoryEntry(name, path, directory, symlink));
                }
                return new DirectoryRead(parsed, "ready", code);
            } catch (HttpStatusCodeException httpError) {
                int code = httpError.getStatusCode().value();
                if (code >= 500 && attempt < MAX_ATTEMPTS) {
                    logger.warn("Runtime directory list 5xx, retrying workspaceId={} rootId={} status={}",
                            workspaceId, rootId, code);
                    continue;
                }
                return new DirectoryRead(List.of(), code >= 500 ? "unavailable" : "failed", code);
            } catch (Exception error) {
                if (attempt < MAX_ATTEMPTS) {
                    logger.warn("Runtime directory list transport error, retrying workspaceId={} rootId={} exceptionType={}",
                            workspaceId, rootId, error.getClass().getSimpleName());
                    continue;
                }
                logger.warn("Runtime directory list unavailable workspaceId={} rootId={} exceptionType={}",
                        workspaceId, rootId, error.getClass().getSimpleName());
                return new DirectoryRead(List.of(), "unavailable", null);
            }
        }
        return new DirectoryRead(List.of(), "unavailable", null);
    }

    /** PLAN-0340: branch + short HEAD for L1b; empty when non-git or unreachable. Same bounded retry as {@link #readAgents}. */
    public java.util.Optional<Map<String, Object>> readGitFacts(String workspaceId) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpHeaders headers = new HttpHeaders();
                headers.setBearerAuth(serviceToken);
                var response = restClient.get()
                        .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/git-facts")
                        .headers(requestHeaders -> requestHeaders.addAll(headers))
                        .retrieve()
                        .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
                if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                    int code = response.getStatusCode().value();
                    if (code >= 500 && attempt < MAX_ATTEMPTS) {
                        logger.warn("Runtime git-facts 5xx, retrying workspaceId={} status={}", workspaceId, code);
                        continue;
                    }
                    return java.util.Optional.empty();
                }
                return java.util.Optional.of(response.getBody());
            } catch (HttpStatusCodeException httpError) {
                int code = httpError.getStatusCode().value();
                if (code >= 500 && attempt < MAX_ATTEMPTS) {
                    logger.warn("Runtime git-facts 5xx, retrying workspaceId={} status={}", workspaceId, code);
                    continue;
                }
                return java.util.Optional.empty();
            } catch (Exception e) {
                if (attempt < MAX_ATTEMPTS) {
                    logger.warn("Runtime git-facts transport error, retrying workspaceId={}: {}",
                            workspaceId, e.getMessage());
                    continue;
                }
                logger.warn("Runtime git-facts failed workspaceId={}: {}", workspaceId, e.getMessage());
                return java.util.Optional.empty();
            }
        }
        return java.util.Optional.empty();
    }

    /**
     * task-2090: root-scoped environment/Git facts.
     *
     * <p>The existing {@code git-facts} route is workspace-scoped and must not be relabelled as a
     * different root. This method derives the Git facts from the explicit root's own files through
     * the already root-aware read route; platform/shell remain unknown unless Runtime exposes them
     * independently. Missing/unreadable files return an empty optional so CP can fail closed to
     * {@code unavailable}.
     */
    public java.util.Optional<Map<String, Object>> readGitFacts(String workspaceId, String rootId) {
        SourceRead headRead = readFileInternal(workspaceId, rootId, ".git/HEAD", 4_096);
        if (headRead.kind() == SourceReadKind.ERROR) {
            return java.util.Optional.empty();
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("rootId", rootId);
        facts.put("cwd", ".");
        facts.put("platform", null);
        facts.put("shell", null);
        facts.put("executableDirs", List.of("."));
        facts.put("source", "runtime_root_read");
        facts.put("observedAt", java.time.Instant.now().toString());
        if (headRead.kind() == SourceReadKind.ABSENT) {
            facts.put("isRepository", false);
            facts.put("branch", "");
            facts.put("head", "");
            return java.util.Optional.of(facts);
        }

        String head = headRead.content() == null ? "" : headRead.content().strip();
        String branch = "";
        String commit = "";
        if (head.startsWith("ref: ")) {
            String ref = head.substring("ref: ".length()).strip();
            branch = ref.startsWith("refs/heads/") ? ref.substring("refs/heads/".length()) : ref;
            commit = readRef(workspaceId, rootId, ref);
            if (commit.isBlank()) {
                commit = readPackedRef(workspaceId, rootId, ref);
            }
        } else if (!head.isBlank()) {
            branch = "HEAD";
            commit = head;
        }
        facts.put("isRepository", true);
        facts.put("branch", branch);
        facts.put("head", shortHead(commit));
        return java.util.Optional.of(facts);
    }

    private String readRef(String workspaceId, String rootId, String ref) {
        SourceRead read = readFileInternal(workspaceId, rootId, ".git/" + ref, 4_096);
        return read.kind() == SourceReadKind.CONTENT && read.content() != null
                ? read.content().strip() : "";
    }

    private String readPackedRef(String workspaceId, String rootId, String ref) {
        SourceRead read = readFileInternal(workspaceId, rootId, ".git/packed-refs", 65_536);
        if (read.kind() != SourceReadKind.CONTENT || read.content() == null) {
            return "";
        }
        for (String line : read.content().split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.startsWith("#") || trimmed.isBlank()) {
                continue;
            }
            String[] parts = trimmed.split("\\s+", 2);
            if (parts.length == 2 && ref.equals(parts[1])) {
                return parts[0];
            }
        }
        return "";
    }

    private static String shortHead(String commit) {
        String normalized = commit == null ? "" : commit.strip();
        return normalized.length() <= 12 ? normalized : normalized.substring(0, 12);
    }
}
