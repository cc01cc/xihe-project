package com.cc01cc.p.xihe.cp.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.Optional;

/**
 * CP-only proxy for reading workspace files through the Runtime. CP never
 * opens WorkspaceStorage directly.
 */
@Component
public class RuntimeWorkspaceFileClient {

    /** Workspace file-tool payload cap; Chat attachments use a separate contract. */
    public static final long MAX_WORKSPACE_FILE_BYTES = 64L * 1024 * 1024;

    private static final Logger logger = LoggerFactory.getLogger(RuntimeWorkspaceFileClient.class);

    private final RestClient restClient;
    private final String runtimeUrl;
    private final String serviceToken;

    public RuntimeWorkspaceFileClient(RestClient restClient,
                                       @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
                                       @Value("${cp.runtime-inbound-token:}") String serviceToken) {
        this.restClient = restClient;
        this.runtimeUrl = runtimeUrl;
        this.serviceToken = serviceToken;
    }

    public Optional<String> readText(String workspaceId, String path) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            RuntimeInboundAuth.apply(headers, serviceToken);
            Map<String, Object> body = Map.of("path", path);
            var response = restClient.post()
                    .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/files/read")
                    .headers(requestHeaders -> requestHeaders.addAll(headers))
                    .body(body)
                    .retrieve()
                    .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                return Optional.empty();
            }
            Object content = response.getBody().get("content");
            return content == null ? Optional.empty() : Optional.of(content.toString());
        } catch (Exception e) {
            logger.warn("Runtime file read failed workspaceId={} path={}: {}",
                    workspaceId, path, e.getMessage());
            return Optional.empty();
        }
    }

    /** task-2089: write into one explicit declared root (Runtime requires rootId). */
    public boolean writeBinary(String workspaceId, String rootId, String path, byte[] data) {
        if (rootId == null || rootId.isBlank()) {
            logger.warn("Runtime file write rejected without rootId workspaceId={} path={}",
                    workspaceId, path);
            return false;
        }
        if (data.length > MAX_WORKSPACE_FILE_BYTES) {
            logger.warn("Runtime file write rejected before transport workspaceId={} path={} size={}",
                    workspaceId, path, data.length);
            return false;
        }
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            RuntimeInboundAuth.apply(headers, serviceToken);
            String uri = runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId
                    + "/files/write/" + org.springframework.web.util.UriUtils.encodePathSegment(
                            path, java.nio.charset.StandardCharsets.UTF_8);
            uri += "?rootId=" + org.springframework.web.util.UriUtils.encodeQueryParam(
                    rootId, java.nio.charset.StandardCharsets.UTF_8);
            var response = restClient.post()
                    .uri(uri)
                    .headers(requestHeaders -> requestHeaders.addAll(headers))
                    .body(data)
                    .retrieve()
                    .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
            return response.getStatusCode().is2xxSuccessful();
        } catch (Exception e) {
            logger.warn("Runtime file write failed workspaceId={} path={}: {}",
                    workspaceId, path, e.getMessage());
            return false;
        }
    }

    public boolean deleteFile(String workspaceId, String rootId, String path) {
        if (rootId == null || rootId.isBlank()) {
            logger.warn("Runtime file delete rejected without rootId workspaceId={} path={}",
                    workspaceId, path);
            return false;
        }
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            RuntimeInboundAuth.apply(headers, serviceToken);
            Map<String, Object> body = Map.of("path", path, "rootId", rootId);
            var response = restClient.post()
                    .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/files/delete")
                    .headers(requestHeaders -> requestHeaders.addAll(headers))
                    .body(body)
                    .retrieve()
                    .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
            return response.getStatusCode().is2xxSuccessful();
        } catch (Exception e) {
            logger.warn("Runtime file delete failed workspaceId={} path={}: {}",
                    workspaceId, path, e.getMessage());
            return false;
        }
    }
}
