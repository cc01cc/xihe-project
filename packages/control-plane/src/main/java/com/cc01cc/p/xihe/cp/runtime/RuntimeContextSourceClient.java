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

@Component
public class RuntimeContextSourceClient {
    private static final Logger logger = LoggerFactory.getLogger(RuntimeContextSourceClient.class);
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
    private static final int MAX_ATTEMPTS = 2;
    static final String AGENTS_FILE_PATH = "AGENTS.md";
    private final RestClient restClient;
    private final String runtimeUrl;
    private final String serviceToken;
    public RuntimeContextSourceClient(RestClient restClient,
                                      @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
                                      @Value("${cp.runtime-inbound-token:}") String serviceToken) {
        this.restClient = restClient;
        this.runtimeUrl = runtimeUrl;
        this.serviceToken = serviceToken;
    }
    public SourceRead readAgents(String workspaceId, String rootId) {
        return readFile(workspaceId, rootId, AGENTS_FILE_PATH);
    }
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
                RuntimeInboundAuth.apply(headers, serviceToken);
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
                    return SourceRead.content(content.toString());
                }
                if (Boolean.TRUE.equals(found)) {
                    return SourceRead.content("");
                }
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
        return SourceRead.error(null);
    }
    public DirectoryRead listDirectory(String workspaceId, String relativePath) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                RuntimeInboundAuth.apply(headers, serviceToken);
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
    public DirectoryRead listDirectory(String workspaceId, String rootId, String relativePath) {
        if (rootId == null || rootId.isBlank()) {
            return new DirectoryRead(List.of(), "failed", 400);
        }
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                RuntimeInboundAuth.apply(headers, serviceToken);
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
    public java.util.Optional<Map<String, Object>> readGitFacts(String workspaceId) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpHeaders headers = new HttpHeaders();
                RuntimeInboundAuth.apply(headers, serviceToken);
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
