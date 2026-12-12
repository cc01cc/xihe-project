package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigWorkspaceDefaultLayerTest extends AbstractIntegrationTest {
    @Autowired
    private com.cc01cc.p.xihe.cp.config.JwtTokenProvider jwtTokenProvider;
    @Autowired
    private com.cc01cc.p.xihe.cp.integration.WorkspaceFixture workspaceFixture;
    @Autowired
    private ConfigService configService;
    private HttpHeaders authHeaders(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }
    private String userToken() {
        ResponseEntity<Map> reg = restClient.postForEntity(
            url("/api/v1/auth/register"),
            Map.of("email", "wsdef-user-" + System.nanoTime() + "@test.com",
                "password", TestDataFactory.PASSWORD, "name", "WsDefUser"),
            Map.class);
        assertEquals(HttpStatus.CREATED, reg.getStatusCode());
        return (String) reg.getBody().get("accessToken");
    }
    private String adminToken() {
        ResponseEntity<Map> login = restClient.postForEntity(
            url("/api/v1/auth/login"),
            Map.of("identifier", "admin@xihe.local", "password", DataSeeder.seededAdminPassword()),
            Map.class);
        assertEquals(HttpStatus.OK, login.getStatusCode());
        String token = (String) login.getBody().get("accessToken");
        assertNotNull(token);
        return token;
    }
    @Test
    void put_rejectsCallerWithoutAtom() {
        ResponseEntity<Map> resp = restClient.exchange(
            url("/api/v1/config/workspace-default/rag"), HttpMethod.PUT,
            new HttpEntity<>(Map.of("topK", "7"), authHeaders(userToken())), Map.class);
        assertEquals(HttpStatus.FORBIDDEN, resp.getStatusCode());
    }
    @Test
    void put_adminWithAtom_succeedsAndLayerIsReadable() {
        String admin = adminToken();
        ResponseEntity<Map> put = restClient.exchange(
            url("/api/v1/config/workspace-default/job-policy"), HttpMethod.PUT,
            new HttpEntity<>(Map.of("defaultTimeoutSecs", "70"), authHeaders(admin)), Map.class);
        assertEquals(HttpStatus.OK, put.getStatusCode());
        ResponseEntity<Map> layerView = restClient.exchange(
            url("/api/v1/config/job-policy?layer=workspace-default"), HttpMethod.GET,
            new HttpEntity<>(authHeaders(userToken())), Map.class);
        assertEquals(HttpStatus.OK, layerView.getStatusCode());
        assertEquals("70", layerView.getBody().get("defaultTimeoutSecs"));
        String user = userToken();
        ResponseEntity<Map> effective = restClient.exchange(
            url("/api/v1/config/job-policy"), HttpMethod.GET,
            new HttpEntity<>(authHeaders(user)), Map.class);
        assertEquals(HttpStatus.OK, effective.getStatusCode());
        assertEquals("70", effective.getBody().get("defaultTimeoutSecs"));
    }
    @Test
    void put_modelDomainsAnswer400DomainNotWorkspaceWritable_onThisLayer() {
        String admin = adminToken();
        for (String domain : java.util.List.of("model-config", "embedding", "rag")) {
            ResponseEntity<Map> resp = restClient.exchange(
                url("/api/v1/config/workspace-default/" + domain), HttpMethod.PUT,
                new HttpEntity<>(Map.of("anything", "x"), authHeaders(admin)), Map.class);
            assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode(), domain);
            assertEquals("DOMAIN_NOT_WORKSPACE_WRITABLE", resp.getBody().get("code"), domain);
        }
    }
    @Test
    void put_nonWritableDomain_answers400DomainNotWorkspaceWritable() {
        ResponseEntity<Map> resp = restClient.exchange(
            url("/api/v1/config/workspace-default/logging"), HttpMethod.PUT,
            new HttpEntity<>(Map.of("logLevel", "DEBUG"), authHeaders(adminToken())), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertEquals("DOMAIN_NOT_WORKSPACE_WRITABLE", resp.getBody().get("code"));
    }
    @Test
    void put_apiRequestTemplatesDomain_isRejectedEvenThoughExplicitOnly() {
        ResponseEntity<Map> resp = restClient.exchange(
            url("/api/v1/config/workspace-default/model-config"), HttpMethod.PUT,
            new HttpEntity<>(Map.of("connectionDefaultTemplates", "{}"), authHeaders(adminToken())),
            Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertEquals("DOMAIN_NOT_WORKSPACE_WRITABLE", resp.getBody().get("code"));
    }
    @Test
    void put_contextTemplatesDomain_isRetired() {
        ResponseEntity<Map> resp = restClient.exchange(
            url("/api/v1/config/workspace-default/context-templates"), HttpMethod.PUT,
            new HttpEntity<>(Map.of(), authHeaders(adminToken())), Map.class);
        assertEquals(HttpStatus.GONE, resp.getStatusCode());
        assertEquals("CONTEXT_TEMPLATE_CONFIG_RETIRED", resp.getBody().get("code"));
    }
    @Test
    void put_contextTemplatesDomain_isRetiredBeforeBodyValidation() {
        ResponseEntity<Map> resp = restClient.exchange(
            url("/api/v1/config/workspace-default/context-templates"), HttpMethod.PUT,
            new HttpEntity<>(Map.of("anything", "x"), authHeaders(adminToken())), Map.class);
        assertEquals(HttpStatus.GONE, resp.getStatusCode());
        assertEquals("CONTEXT_TEMPLATE_CONFIG_RETIRED", resp.getBody().get("code"));
    }
    @Test
    void delete_contextTemplatesWorkspaceDefaultKey_isRetired() {
        String admin = adminToken();
        restClient.exchange(
            url("/api/v1/config/workspace-default/context-templates"), HttpMethod.PUT,
            new HttpEntity<>(Map.of(), authHeaders(admin)), Map.class);
        ResponseEntity<Map> resp = restClient.exchange(
            url("/api/v1/config/workspace-default/context-templates/templates"), HttpMethod.DELETE,
            new HttpEntity<>(authHeaders(admin)), Map.class);
        assertEquals(HttpStatus.GONE, resp.getStatusCode());
        assertEquals("CONTEXT_TEMPLATE_CONFIG_RETIRED", resp.getBody().get("code"));
    }
    @Test
    void delete_clearsRow_andChainInheritsAgain() {
        String admin = adminToken();
        restClient.exchange(url("/api/v1/config/instance/job-policy"), HttpMethod.PUT,
            new HttpEntity<>(Map.of("defaultTimeoutSecs", "30"), authHeaders(admin)), Map.class);
        restClient.exchange(url("/api/v1/config/workspace-default/job-policy"), HttpMethod.PUT,
            new HttpEntity<>(Map.of("defaultTimeoutSecs", "70"), authHeaders(admin)), Map.class);
        ResponseEntity<Map> hit = restClient.exchange(
            url("/api/v1/config/job-policy"), HttpMethod.GET,
            new HttpEntity<>(authHeaders(userToken())), Map.class);
        assertEquals("70", hit.getBody().get("defaultTimeoutSecs"));
        ResponseEntity<Map> del = restClient.exchange(
            url("/api/v1/config/workspace-default/job-policy/defaultTimeoutSecs"), HttpMethod.DELETE,
            new HttpEntity<>(authHeaders(admin)), Map.class);
        assertEquals(HttpStatus.OK, del.getStatusCode());
        ResponseEntity<Map> after = restClient.exchange(
            url("/api/v1/config/job-policy"), HttpMethod.GET,
            new HttpEntity<>(authHeaders(userToken())), Map.class);
        assertEquals("30", after.getBody().get("defaultTimeoutSecs"));
    }
    @Test
    void delete_rejectsCallerWithoutAtom() {
        ResponseEntity<Map> resp = restClient.exchange(
            url("/api/v1/config/workspace-default/rag/topK"), HttpMethod.DELETE,
            new HttpEntity<>(authHeaders(userToken())), Map.class);
        assertEquals(HttpStatus.FORBIDDEN, resp.getStatusCode());
    }
    @Test
    void meta_layerViewsExposeWorkspaceDefaultProvenance() {
        String admin = adminToken();
        restClient.exchange(url("/api/v1/config/workspace-default/job-policy"), HttpMethod.PUT,
            new HttpEntity<>(Map.of("defaultTimeoutSecs", "70"), authHeaders(admin)), Map.class);
        ResponseEntity<Map> meta = restClient.exchange(
            url("/api/v1/config/job-policy/meta?layer=workspace-default"), HttpMethod.GET,
            new HttpEntity<>(authHeaders(admin)), Map.class);
        assertEquals(HttpStatus.OK, meta.getStatusCode());
        assertTrue(meta.getBody().get("keys") instanceof java.util.List);
        java.util.List<Map<String, Object>> keys = (java.util.List<Map<String, Object>>) meta.getBody().get("keys");
        Map<String, Object> jobRow = keys.stream()
            .filter(k -> "defaultTimeoutSecs".equals(k.get("key"))).findFirst().orElseThrow();
        assertEquals("workspace-default", jobRow.get("source"));
        String token = userToken();
        String workspaceId = workspaceFixture.createOwnedWorkspace("wsdef meta ws",
            jwtTokenProvider.getUserIdFromToken(token)).getId().toString();
        HttpHeaders headers = authHeaders(token);
        headers.set("X-Workspace-Id", workspaceId);
        ResponseEntity<Map> wsMeta = restClient.exchange(
            url("/api/v1/workspaces/" + workspaceId + "/config/job-policy/meta?layer=workspace"),
            HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, wsMeta.getStatusCode());
        java.util.List<Map<String, Object>> wsKeys =
            (java.util.List<Map<String, Object>>) wsMeta.getBody().get("keys");
        Map<String, Object> wsTopK = wsKeys.stream()
            .filter(k -> "defaultTimeoutSecs".equals(k.get("key"))).findFirst().orElseThrow();
        assertEquals("workspace-default", wsTopK.get("source"));
    }
}
