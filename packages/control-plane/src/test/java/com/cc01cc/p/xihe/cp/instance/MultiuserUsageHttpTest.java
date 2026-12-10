package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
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

    @Test
    void meUsageReportsNonZeroSessionsFilesAndHarnessBytes() {
        UUID workspaceId = workspaces.memberWorkspacesOf(user)
                .stream().findFirst().orElseThrow().getId();
        jdbc.update("INSERT INTO sessions (id, workspace_id, user_id, title, archived,"
                        + " created_at, updated_at, config_snapshot)"
                        + " VALUES (?, ?, ?, ?, false, now(), now(), '{}'::jsonb)",
                UUID.randomUUID(), workspaceId, user, "usage session");

        String sha256 = sha256(new byte[] {1, 2, 3, 4});
        UUID blobId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        jdbc.update("INSERT INTO blob_objects (id, sha256, size_bytes, mime_type,"
                        + " storage_backend, storage_root_id, storage_key, storage_format,"
                        + " status, verified_at, created_at)"
                        + " VALUES (?, ?, 4096, 'application/octet-stream', 'local',"
                        + " 'default', ?, 1, 'committed', now(), now())",
                blobId, sha256, "objects/" + blobId);
        jdbc.update("INSERT INTO files (id, blob_id, owner_user_id, workspace_id, filename,"
                        + " kind, status, metadata, created_at)"
                        + " VALUES (?, ?, ?, ?, 'usage.bin', 'generated', 'active',"
                        + " '{}'::jsonb, now())",
                fileId, blobId, user, workspaceId);

        UUID sourceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID linkId = UUID.randomUUID();
        jdbc.update("INSERT INTO harness_sources (id, workspace_id, source_kind, source_id,"
                        + " label, owner_user_id, visibility, created_at)"
                        + " VALUES (?, ?, 'dsh', ?, 'DSH usage', ?, 'private', now())",
                sourceId, workspaceId, "usage-source-" + sourceId, user);
        jdbc.update("INSERT INTO harness_sessions (id, workspace_id, source_id,"
                        + " source_session_id, source_hash, owner_user_id, visibility, created_at)"
                        + " VALUES (?, ?, ?, ?, 'hash', ?, 'private', now())",
                sessionId, workspaceId, sourceId, "usage-session-" + sessionId, user);
        jdbc.update("INSERT INTO harness_events (id, workspace_id, session_id, source_event_id,"
                        + " sequence, content_hash, created_at)"
                        + " VALUES (?, ?, ?, ?, 1, 'event-hash', now())",
                eventId, workspaceId, sessionId, "usage-event-" + eventId);
        jdbc.update("INSERT INTO harness_attachment_links (id, workspace_id, harness_event_id,"
                        + " file_id, source_kind, source_ref, original_name, mime_type,"
                        + " size_bytes, status, created_at)"
                        + " VALUES (?, ?, ?, ?, 'file_path', 'usage/path', 'usage.bin',"
                        + " 'application/octet-stream', 8192, 'materialized', now())",
                linkId, workspaceId, eventId, fileId);

        ResponseEntity<Map> mine = exchange(HttpMethod.GET, "/api/v1/me/usage", token(user));
        assertEquals(HttpStatus.OK, mine.getStatusCode(), String.valueOf(mine.getBody()));
        assertEquals(1, mine.getBody().get("workspaces"));
        assertEquals(1, mine.getBody().get("activeSessions"));
        assertEquals(4096L, ((Number) mine.getBody().get("blobBytes")).longValue());
        assertEquals(8192L, ((Number) mine.getBody().get("harnessImportBytes")).longValue());
    }

    private UUID saveHuman(String suffix) {
        User saved = users.saveAndFlush(new User(
                suffix + "-" + UUID.randomUUID() + "@usage.test", "hash", suffix));
        return saved.getId();
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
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
