package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * MULTIUSER-001 HTTP reads: the instance overview is administrator-only; the self usage route
 * derives the principal from the token and never accepts a client-supplied owner.
 */
class MultiuserUsageHttpTest extends AbstractIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private GrantPresetRepository presets;
    @Autowired private GrantPresetBindingRepository bindings;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private WorkspaceFixture workspaces;
    @Autowired private JdbcTemplate jdbc;

    private UUID admin;
    private UUID user;

    @BeforeEach
    void fixture() {
        jdbc.update("DELETE FROM grant_preset_bindings WHERE scope_type = 'instance'");
        admin = saveHuman("admin");
        user = saveHuman("user");
        UUID roleId = presets.findByName(SystemGrantPresetCatalog.ADMIN).orElseThrow().getId();
        bindings.saveAndFlush(new GrantPresetBinding(roleId, "user", admin,
                AccessScope.INSTANCE, null, admin));
        materializer.materializeSubject("user", admin, admin, null);
        workspaces.createOwnedWorkspace("usage", user.toString());
    }

    @AfterEach
    void clear() {
        jdbc.update("DELETE FROM grant_preset_bindings WHERE subject_id IN (?, ?)", admin, user);
    }

    @Test
    void instanceOverviewRequiresAdminAndReportsAuthoritativeCounts() {
        ResponseEntity<Map> forbidden = exchange(HttpMethod.GET, "/api/v1/instance/user-usage",
                token(user));
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());

        ResponseEntity<Map> allowed = exchange(HttpMethod.GET, "/api/v1/instance/user-usage",
                token(admin));
        assertEquals(HttpStatus.OK, allowed.getStatusCode(), String.valueOf(allowed.getBody()));
        assertEquals("authoritative", allowed.getBody().get("source"));
        assertEquals(0, ((Map<?, ?>) allowed.getBody().get("limits")).get("maxUsers"));
    }

    @Test
    void meUsageCountsTheCallersWorkspaceAndKeepsUnlimitedDefaults() {
        ResponseEntity<Map> mine = exchange(HttpMethod.GET, "/api/v1/me/usage", token(user));
        assertEquals(HttpStatus.OK, mine.getStatusCode(), String.valueOf(mine.getBody()));
        assertEquals("authoritative", mine.getBody().get("source"));
        assertEquals(1, mine.getBody().get("workspaces"));
        assertEquals(0, mine.getBody().get("activeSessions"));
        assertEquals(0, mine.getBody().get("blobBytes"));
        assertEquals(0, mine.getBody().get("harnessImportBytes"));
        assertEquals(0, ((Map<?, ?>) mine.getBody().get("limits")).get("maxUsers"));
    }

    private UUID saveHuman(String suffix) {
        User saved = users.saveAndFlush(new User(
                suffix + "-" + UUID.randomUUID() + "@usage.test", "hash", suffix));
        return saved.getId();
    }

    private String token(UUID userId) {
        User user = users.findById(userId).orElseThrow();
        return TestDataFactory.createGlobalToken(userId.toString(), user.getEmail(), "USER", 0);
    }

    private ResponseEntity<Map> exchange(HttpMethod method, String path, String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearer);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restClient.exchange(url(path), method, new HttpEntity<>(headers), Map.class);
    }
}
