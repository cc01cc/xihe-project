package com.cc01cc.p.xihe.cp.plugin.records;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.plugin.kv.PluginKvTokenService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;

@TestPropertySource(properties = {
        "cp.plugin.enabled=true",
        "cp.plugin.advisory-lock=false"
})
public abstract class AbstractPluginRecordsIntegrationTest extends AbstractIntegrationTest {
    @Value("${cp.jwt.secret:xihe-cp-jwt-secret-key-change-in-production}")
    protected String jwtSecret;
    @Value("${cp.agent-api-token:dev-token-not-secure}")
    protected String internalServiceToken;
    @Autowired
    protected JdbcTemplate jdbcTemplate;
    @Autowired
    protected ObjectMapper objectMapper;
    protected PluginKvTokenService tokenService;
    protected static final String MANIFEST = """
            {"storage":{"collections":[
              {"name":"notes","docBytesMax":4096,
               "fields":[{"name":"status","type":"string"},{"name":"name","type":"string"},
                         {"name":"n","type":"number"},{"name":"when","type":"date"}],
               "indexes":[{"name":"uniq_status","fields":["status"],"unique":true}]},
              {"name":"tags","fields":[{"name":"label","type":"string"}]}
            ]}}""";
    @BeforeEach
    void initTokenService() {
        tokenService = new PluginKvTokenService(jwtSecret);
    }
    protected SeededBinding seedBinding(String state) {
        return seedBindingWithManifest(state, MANIFEST);
    }
    protected SeededBinding seedBindingWithManifest(String state, String manifestJson) {
        UUID workspaceId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO workspaces (id, name) VALUES (?, ?)",
                workspaceId, "records-ws-" + workspaceId);
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String pluginId = "official.records-test-" + suffix;
        String digest = "sha256:" + suffix;
        jdbcTemplate.update("INSERT INTO plugins (id, digest, version, state, source, manifest)"
                        + " VALUES (?, ?, '1.0.0', 'enabled', 'builtin', ?::jsonb)",
                pluginId, digest, manifestJson);
        UUID bindingId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO plugin_bindings (id, plugin_id, digest, version,"
                        + " workspace_id, state) VALUES (?, ?, ?, '1.0.0', ?, ?)",
                bindingId, pluginId, digest, workspaceId, state);
        return new SeededBinding(bindingId, pluginId, digest, workspaceId);
    }
    protected SeededBinding seedEnabledBinding() {
        return seedBinding("enabled");
    }
    protected String token(SeededBinding binding) {
        return tokenService.issue(binding.bindingId(), binding.pluginId(), binding.digest(),
                "records");
    }
    protected String token(SeededBinding binding, String pluginId, String digest) {
        return tokenService.issue(binding.bindingId(), pluginId, digest, "records");
    }
    protected String recordsPath(SeededBinding binding, String tail) {
        return "/internal/v1/plugin-bindings/" + binding.bindingId() + "/records/" + tail;
    }
    protected ResponseEntity<String> get(String path, String token) {
        return send(HttpMethod.GET, path, token, null, null);
    }
    protected ResponseEntity<String> post(String path, String token, String body) {
        return send(HttpMethod.POST, path, token, body, null);
    }
    protected ResponseEntity<String> put(String path, String token, String body) {
        return send(HttpMethod.PUT, path, token, body, null);
    }
    protected ResponseEntity<String> delete(String path, String token) {
        return send(HttpMethod.DELETE, path, token, null, null);
    }
    protected ResponseEntity<String> send(HttpMethod method, String path, String token, String body,
            String ifMatch) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON,
                MediaType.valueOf("application/problem+json")));
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (ifMatch != null) {
            headers.set("If-Match", ifMatch);
        }
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
    }
    protected JsonNode json(ResponseEntity<String> response) {
        return objectMapper.readTree(response.getBody());
    }
    protected String code(ResponseEntity<String> response) {
        JsonNode body = json(response);
        return body.has("code") ? body.get("code").asText() : "<no code>";
    }
    protected String body(String rawJsonDocument) {
        return "{\"doc\":" + rawJsonDocument + "}";
    }
    protected int storedRows(SeededBinding binding, String collection) {
        Integer rows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM plugin_records WHERE binding_id = ? AND collection = ?",
                Integer.class, binding.bindingId(), collection);
        return rows == null ? 0 : rows;
    }
    protected record SeededBinding(UUID bindingId, String pluginId, String digest, UUID workspaceId) {
    }
}
