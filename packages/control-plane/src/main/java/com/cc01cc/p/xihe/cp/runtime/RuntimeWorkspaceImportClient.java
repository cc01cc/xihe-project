package com.cc01cc.p.xihe.cp.runtime;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.cc01cc.p.xihe.cp.importjob.entity.WorkspaceImport;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

@Component
public class RuntimeWorkspaceImportClient {
    private static final Logger logger = LoggerFactory.getLogger(RuntimeWorkspaceImportClient.class);

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String runtimeUrl;
    private final String serviceToken;

    public RuntimeWorkspaceImportClient(
            RestClient restClient,
            ObjectMapper objectMapper,
            @Value("${cp.mcp.runtime-url:http://localhost:12633}") String runtimeUrl,
            @Value("${cp.agent-api-token:dev-token-not-secure}") String serviceToken) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.runtimeUrl = runtimeUrl;
        this.serviceToken = serviceToken;
    }

    public Optional<Map<String, Object>> start(WorkspaceImport record) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("importId", record.getId().toString());
        body.put("sourcePath", record.getSourcePath());
        try {
            body.put("excludeRules", objectMapper.readValue(
                    record.getExcludeRules(), new TypeReference<java.util.List<String>>() { }));
        } catch (Exception error) {
            logger.warn("Invalid import exclude rules importId={} reason={}", record.getId(), error.getMessage());
            body.put("excludeRules", java.util.List.of());
        }
        return post("/internal/v1/runtime/workspaces/" + record.getWorkspaceId() + "/imports", body);
    }

    public Optional<Map<String, Object>> status(String workspaceId, String importId) {
        try {
            HttpHeaders headers = headers();
            return Optional.ofNullable(restClient.get()
                    .uri(runtimeUrl + "/internal/v1/runtime/workspaces/" + workspaceId + "/imports/" + importId)
                    .headers(requestHeaders -> requestHeaders.addAll(headers))
                    .retrieve()
                    .toEntity(new ParameterizedTypeReference<Map<String, Object>>() { })
                    .getBody());
        } catch (Exception error) {
            logger.warn("Runtime import status unavailable workspaceId={} importId={} reason={}", workspaceId, importId, error.getMessage());
            return Optional.empty();
        }
    }

    public Optional<Map<String, Object>> cancel(String workspaceId, String importId) {
        return post("/internal/v1/runtime/workspaces/" + workspaceId + "/imports/" + importId + "/cancel", Map.of());
    }

    public Optional<Map<String, Object>> listSourceDirectory(String path) {
        try {
            return Optional.ofNullable(restClient.post()
                    .uri(runtimeUrl + "/internal/v1/runtime/source-directory")
                    .headers(requestHeaders -> requestHeaders.addAll(headers()))
                    .body(Map.of("path", path))
                    .retrieve()
                    .toEntity(new ParameterizedTypeReference<Map<String, Object>>() { })
                    .getBody());
        } catch (RestClientResponseException error) {
            HttpStatus status = HttpStatus.resolve(error.getStatusCode().value());
            if (status != null && status.is4xxClientError()) {
                try {
                    Map<String, Object> problem = objectMapper.readValue(error.getResponseBodyAsString(),
                            new TypeReference<Map<String, Object>>() { });
                    if (problem.get("code") instanceof String code && problem.get("detail") instanceof String detail) {
                        throw new CpApiException(status, code, detail);
                    }
                } catch (CpApiException problem) {
                    throw problem;
                } catch (Exception malformed) {
                    logger.warn("Malformed Runtime source-directory problem", malformed);
                }
            }
            logger.warn("Runtime source-directory request failed status={}", error.getStatusCode());
            return Optional.empty();
        } catch (Exception error) {
            logger.warn("Runtime source-directory request unavailable", error);
            return Optional.empty();
        }
    }

    private Optional<Map<String, Object>> post(String path, Map<String, Object> body) {
        try {
            return Optional.ofNullable(restClient.post()
                    .uri(runtimeUrl + path)
                    .headers(requestHeaders -> requestHeaders.addAll(headers()))
                    .body(body)
                    .retrieve()
                    .toEntity(new ParameterizedTypeReference<Map<String, Object>>() { })
                    .getBody());
        } catch (Exception error) {
            logger.warn("Runtime import request unavailable path={} reason={}", path, error.getMessage());
            return Optional.empty();
        }
    }

    private HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(serviceToken);
        return headers;
    }
}
