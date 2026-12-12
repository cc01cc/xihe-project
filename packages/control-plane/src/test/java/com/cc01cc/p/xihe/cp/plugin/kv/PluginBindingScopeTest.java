package com.cc01cc.p.xihe.cp.plugin.kv;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PluginBindingScopeTest extends AbstractPluginKvIntegrationTest {
    private static final String NS = "default";
    @Test
    void missingTokenIsUnauthorized() {
        SeededBinding binding = seedEnabledBinding();
        ResponseEntity<String> response = get(kvPath(binding, NS + "/any"), null);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertEquals("AUTHORIZATION_REQUIRED", code(response));
    }
    @Test
    void garbageTokenIsUnauthorized() {
        SeededBinding binding = seedEnabledBinding();
        ResponseEntity<String> response = get(kvPath(binding, NS + "/any"), "not-a-jwt");
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertEquals("AUTHORIZATION_REQUIRED", code(response));
    }
    @Test
    void expiredTokenIsUnauthorized() {
        SeededBinding binding = seedEnabledBinding();
        ResponseEntity<String> response = get(kvPath(binding, NS + "/any"), expiredToken(binding));
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertEquals("AUTHORIZATION_REQUIRED", code(response));
    }
    @Test
    void internalServiceTokenIsForbiddenNotAuthorized() {
        SeededBinding binding = seedEnabledBinding();
        ResponseEntity<String> response = get(kvPath(binding, NS + "/any"), internalServiceToken);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertFalse(response.getBody() == null || response.getBody().contains("items"));
    }
    @Test
    void aTokenMintedForAnotherBindingIsForbidden() {
        SeededBinding mine = seedEnabledBinding();
        SeededBinding other = seedEnabledBinding();
        ResponseEntity<String> response = get(kvPath(other, NS + "/any"), token(mine));
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals(PluginKvService.CODE_GRANT_DENIED, code(response));
    }
    @Test
    void aTokenMintedForAnotherPluginVersionIsForbidden() {
        SeededBinding binding = seedEnabledBinding();
        String wrongPlugin = token(binding, "official.somebody-else", binding.digest());
        String wrongDigest = token(binding, binding.pluginId(), "sha256:0000000000000000");
        assertEquals(HttpStatus.FORBIDDEN, get(kvPath(binding, NS + "/any"), wrongPlugin).getStatusCode());
        assertEquals(PluginKvService.CODE_GRANT_DENIED,
                code(get(kvPath(binding, NS + "/any"), wrongPlugin)));
        assertEquals(HttpStatus.FORBIDDEN, get(kvPath(binding, NS + "/any"), wrongDigest).getStatusCode());
        assertEquals(PluginKvService.CODE_GRANT_DENIED,
                code(get(kvPath(binding, NS + "/any"), wrongDigest)));
    }
    @Test
    void everyNonEnabledStateIsForbidden() {
        for (String state : List.of("pending", "degraded", "suspended", "disabled")) {
            SeededBinding binding = seedBinding(state);
            ResponseEntity<String> response = get(kvPath(binding, NS + "/any"), token(binding));
            assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), "state " + state);
            assertEquals(PluginKvService.CODE_BINDING_INACTIVE, code(response), "state " + state);
        }
    }
    @Test
    void aDeletedBindingIsForbidden() {
        SeededBinding binding = seedEnabledBinding();
        jdbcTemplate.update("DELETE FROM plugin_bindings WHERE id = ?", binding.bindingId());
        ResponseEntity<String> response = get(kvPath(binding, NS + "/any"), token(binding));
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals(PluginKvService.CODE_BINDING_INACTIVE, code(response));
    }
    @Test
    void forbiddenAnswersDoNotRevealWhetherTheKeyExists() {
        SeededBinding suspended = seedBinding("suspended");
        jdbcTemplate.update("INSERT INTO plugin_kv (binding_id, namespace, key, value)"
                + " VALUES (?, 'default', 'stored', '{\"secret\":true}'::jsonb)",
                suspended.bindingId());
        ResponseEntity<String> existing = get(kvPath(suspended, NS + "/stored"), token(suspended));
        ResponseEntity<String> missing = get(kvPath(suspended, NS + "/absent"), token(suspended));
        assertEquals(existing.getStatusCode(), missing.getStatusCode());
        assertEquals(code(existing), code(missing));
        assertFalse(existing.getBody() != null && existing.getBody().contains("secret"),
                "a 403 must not carry stored data");
    }
    @Test
    void writeAndDeleteAndListAreScopeCheckedToo() {
        SeededBinding mine = seedEnabledBinding();
        SeededBinding other = seedEnabledBinding();
        assertEquals(HttpStatus.FORBIDDEN,
                put(kvPath(other, NS + "/k"), token(mine), putBody("{\"n\":1}")).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN,
                delete(kvPath(other, NS + "/k"), token(mine)).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, get(kvPath(other, NS), token(mine)).getStatusCode());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plugin_kv WHERE binding_id = ?", Integer.class,
                other.bindingId()));
    }
    @Test
    void anEnabledBindingWithAMatchingTokenIsAllowed() {
        SeededBinding binding = seedEnabledBinding();
        String path = kvPath(binding, NS + "/control");
        assertEquals(HttpStatus.OK, put(path, token(binding), putBody("{\"n\":1}")).getStatusCode());
        assertEquals(HttpStatus.OK, get(path, token(binding)).getStatusCode());
    }
}
