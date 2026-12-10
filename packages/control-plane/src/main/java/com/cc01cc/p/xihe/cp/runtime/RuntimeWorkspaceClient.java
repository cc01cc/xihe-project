package com.cc01cc.p.xihe.cp.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Thin client for the Runtime's targeted workspace status and cleanup routes. */
@Component
public class RuntimeWorkspaceClient {

    private static final Logger logger = LoggerFactory.getLogger(RuntimeWorkspaceClient.class);

    private final RestClient restClient;
    private final String runtimeUrl;
    private final String serviceToken;

    public RuntimeWorkspaceClient(RestClient restClient,
                                  @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
                                  @Value("${cp.runtime-inbound-token:}") String serviceToken) {
        this.restClient = restClient;
        this.runtimeUrl = runtimeUrl;
        this.serviceToken = serviceToken;
    }

    /** Reads the Runtime-owned materialization status for one workspace. */
    public Optional<Map<String, Object>> fetchStatus(String workspaceId) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
            RuntimeInboundAuth.apply(headers, serviceToken);
            ResponseEntityWrap<Map<String, Object>> response = invoke(
                    restClient.get()
                            .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/status")
                            .headers(requestHeaders -> requestHeaders.addAll(headers))
                            .retrieve()
                            .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { }),
                    "fetchStatus");
            if (response.isNotFound() || response.body() == null) {
                return Optional.empty();
            }
            return Optional.of(response.body());
        } catch (Exception e) {
            logger.warn("Runtime status fetch failed workspaceId={} reason={}", workspaceId, e.getMessage());
            return Optional.empty();
        }
    }

    public boolean deleteSandbox(String workspaceId) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("workspaceId", workspaceId);
        return invokeBool("deleteSandbox", "/internal/v1/runtime/workspaces/delete", body);
    }

    /**
     * PLAN-0470: richer status outcome for the environment adapter — 404/null
     * is an explicit {@code unbound}, transport/unknown failure is
     * {@code unreachable}, everything else carries the Runtime body.
     */
    public record RuntimeStatusResult(Map<String, Object> body, boolean unbound, boolean unreachable) {}

    public RuntimeStatusResult fetchStatusDetailed(String workspaceId) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
            RuntimeInboundAuth.apply(headers, serviceToken);
            ResponseEntityWrap<Map<String, Object>> response = invoke(
                    restClient.get()
                            .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/status")
                            .headers(requestHeaders -> requestHeaders.addAll(headers))
                            .retrieve()
                            .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { }),
                    "fetchStatusDetailed");
            if (response.isNotFound() || response.body() == null) {
                return new RuntimeStatusResult(null, true, false);
            }
            return new RuntimeStatusResult(response.body(), false, false);
        } catch (HttpClientErrorException.NotFound e) {
            return new RuntimeStatusResult(null, true, false);
        } catch (Exception e) {
            logger.warn("Runtime status fetch failed workspaceId={} reason={}", workspaceId, e.getMessage());
            return new RuntimeStatusResult(null, false, true);
        }
    }

    /**
     * PLAN-0470: async materialize trigger. Runtime Problem {@code code/detail}
     * are preserved verbatim so callers can pass 409 conflicts through.
     */
    public record MaterializeResult(Integer httpStatus, Map<String, Object> body,
                                    String problemCode, String problemDetail, boolean unreachable) {}

    public MaterializeResult materialize(String workspaceId) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            RuntimeInboundAuth.apply(headers, serviceToken);
            ResponseEntity<Map> response = restClient.post()
                    .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/materialize")
                    .headers(requestHeaders -> requestHeaders.addAll(headers))
                    .body(Map.of())
                    .retrieve()
                    .toEntity(Map.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                logger.warn("Runtime materialize rejected workspaceId={} status={}",
                        workspaceId, response.getStatusCode());
                return new MaterializeResult(response.getStatusCode().value(), null,
                        "RUNTIME_REJECTED", "Runtime rejected the materialize request", false);
            }
            return new MaterializeResult(
                    response.getStatusCode().value(), response.getBody(), null, null, false);
        } catch (HttpClientErrorException e) {
            Map<String, Object> problem = problemBody(e);
            String code = problem != null && problem.get("code") instanceof String c
                    ? c
                    : "RUNTIME_ERROR";
            String detail = problem != null && problem.get("detail") instanceof String d
                    ? d
                    : e.getMessage();
            logger.warn("Runtime materialize problem workspaceId={} status={} code={}",
                    workspaceId, e.getStatusCode(), code);
            return new MaterializeResult(e.getStatusCode().value(), null, code, detail, false);
        } catch (Exception e) {
            logger.warn("Runtime materialize failed workspaceId={}: {}", workspaceId, e.getMessage());
            return new MaterializeResult(null, null, null, null, true);
        }
    }

    /**
     * PLAN-0391: release the Workspace's execution resources over the Runtime
     * internal channel. Returns backend-neutral facts
     * ({@code released}/{@code cleaned}/{@code cleanupFailed}); Runtime Problem
     * {@code code/detail} are preserved so 409 conflicts pass through unchanged.
     */
    public record ReleaseResult(Integer httpStatus, Map<String, Object> body,
                                String problemCode, String problemDetail, boolean unreachable) {}

    public ReleaseResult release(String workspaceId, String releaseOperationId) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            RuntimeInboundAuth.apply(headers, serviceToken);
            Map<String, String> body = new LinkedHashMap<>();
            body.put("releaseOperationId", releaseOperationId);
            ResponseEntity<Map> response = restClient.post()
                    .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/release")
                    .headers(requestHeaders -> requestHeaders.addAll(headers))
                    .body(body)
                    .retrieve()
                    .toEntity(Map.class);
            if (!response.getStatusCode().is2xxSuccessful()) {
                logger.warn("Runtime release rejected workspaceId={} status={}",
                        workspaceId, response.getStatusCode());
                return new ReleaseResult(response.getStatusCode().value(), null,
                        "RUNTIME_REJECTED", "Runtime rejected the release request", false);
            }
            return new ReleaseResult(
                    response.getStatusCode().value(), response.getBody(), null, null, false);
        } catch (HttpClientErrorException e) {
            Map<String, Object> problem = problemBody(e);
            String code = problem != null && problem.get("code") instanceof String c
                    ? c
                    : "RUNTIME_ERROR";
            String detail = problem != null && problem.get("detail") instanceof String d
                    ? d
                    : e.getMessage();
            logger.warn("Runtime release problem workspaceId={} status={} code={}",
                    workspaceId, e.getStatusCode(), code);
            return new ReleaseResult(e.getStatusCode().value(), null, code, detail, false);
        } catch (Exception e) {
            logger.warn("Runtime release failed workspaceId={}: {}", workspaceId, e.getMessage());
            return new ReleaseResult(null, null, null, null, true);
        }
    }

    /**
     * PLAN-0641 T7.5 (BL-260) 方向 (a)：CP 把 direct_attach 工作区的 hostPath + roots
     * 推给 Runtime 登记（幂等覆盖；不 materialize 沙盒）。失败只 WARN 并返回 false，
     * 由调用方按 best-effort 处理（绝不因运行期路由元数据失败而回滚业务事务）。
     */
    public boolean registerWorkspace(String workspaceId, String workspacePath,
                                     String executionMode, List<Map<String, String>> roots) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workspaceId", workspaceId);
        body.put("workspacePath", workspacePath);
        body.put("executionMode", executionMode);
        body.put("roots", roots);
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            RuntimeInboundAuth.apply(headers, serviceToken);
            ResponseEntityWrap<Map<String, Object>> response = invoke(
                    restClient.post()
                            .uri(runtimeUrl + "/internal/v1/runtime/workspaces")
                            .headers(requestHeaders -> requestHeaders.addAll(headers))
                            .body(body)
                            .retrieve()
                            .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { }),
                    "registerWorkspace");
            boolean accepted = response.status() != null && response.status().is2xxSuccessful();
            logger.info("Runtime workspace registration workspaceId={} roots={} accepted={}",
                    workspaceId, roots.size(), accepted);
            return accepted;
        } catch (Exception e) {
            logger.warn("Runtime workspace registration failed workspaceId={} roots={} reason={}",
                    workspaceId, roots.size(), e.getMessage());
            return false;
        }
    }

    private boolean invokeBool(String op, String path, Map<String, String> body) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            RuntimeInboundAuth.apply(headers, serviceToken);
            ResponseEntityWrap<Map<String, Object>> response = invoke(
                    restClient.post()
                            .uri(runtimeUrl + path)
                            .headers(requestHeaders -> requestHeaders.addAll(headers))
                            .body(body)
                            .retrieve()
                            .toEntity(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { }),
                    op);
            return response.status() != null && response.status().is2xxSuccessful();
        } catch (Exception e) {
            logger.warn("Runtime {} failed path={} reason={}", op, path, e.getMessage());
            return false;
        }
    }

    private static <T> ResponseEntityWrap<T> invoke(
            org.springframework.http.ResponseEntity<T> responseEntity,
            String op) {
        if (responseEntity == null) {
            return new ResponseEntityWrap<>(null, null);
        }
        return new ResponseEntityWrap<>(responseEntity.getBody(), responseEntity.getStatusCode());
    }

    private static Map<String, Object> problemBody(RestClientResponseException error) {
        if (error instanceof HttpClientErrorException clientError) {
            try {
                return clientError.getResponseBodyAs(Map.class);
            } catch (RuntimeException ignored) {
                // Fall through to raw-body decoding below.
            }
        }
        try {
            return new tools.jackson.databind.ObjectMapper().readValue(
                    error.getResponseBodyAsByteArray(), new tools.jackson.core.type.TypeReference<>() { });
        } catch (RuntimeException ignored) {
            try {
                return new tools.jackson.databind.ObjectMapper().readValue(
                        error.getResponseBodyAsByteArray(),
                        new tools.jackson.core.type.TypeReference<Map<String, Object>>() { });
            } catch (Exception second) {
                return null;
            }
        }
    }

    private record ResponseEntityWrap<T>(T body, org.springframework.http.HttpStatusCode status) {
        boolean isNotFound() {
            return status != null && status.value() == 404;
        }
    }
}
