package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.auth.repository.UserLayoutPreferenceRepository;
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

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** task-1867: the real HTTP surface, including stale revisions and cross-user isolation. */
class UserLayoutHttpTest extends AbstractIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private UserLayoutPreferenceRepository layouts;
    @Autowired private WorkspaceFixture workspaceFixture;

    private UUID userId;
    private String token;

    @BeforeEach
    void fixture() {
        User user = users.saveAndFlush(new User(
                "layout-" + UUID.randomUUID() + "@test.com", "hash", "Layout test"));
        userId = user.getId();
        token = TestDataFactory.createGlobalToken(userId.toString(), user.getEmail(), "USER", 0);
    }

    @AfterEach
    void cleanup() {
        layouts.deleteAll();
        if (userId != null) {
            users.deleteById(userId);
        }
    }

    @Test
    void defaultReadIsRevisionZeroAndPatchIncrementsRevision() {
        ResponseEntity<Map> defaults = exchange(HttpMethod.GET, "/api/v1/user-layouts/global", null, token);
        assertEquals(HttpStatus.OK, defaults.getStatusCode());
        assertEquals(0, defaults.getBody().get("revision"));
        assertEquals(List.of(), defaults.getBody().get("sessionOrder"));

        ResponseEntity<Map> created = exchange(HttpMethod.PATCH, "/api/v1/user-layouts/global",
                Map.of("expectedRevision", 0, "navWidth", 310,
                        "sessionOrder", List.of("b", "a")), token);
        assertEquals(HttpStatus.OK, created.getStatusCode(), String.valueOf(created.getBody()));
        assertEquals(1, created.getBody().get("revision"));
        assertEquals(310, created.getBody().get("navWidth"));
        assertEquals(List.of("b", "a"), created.getBody().get("sessionOrder"));
        assertNull(created.getBody().get("treeWidth"));

        ResponseEntity<Map> second = exchange(HttpMethod.PATCH, "/api/v1/user-layouts/global",
                Map.of("expectedRevision", 1, "treeWidth", 250), token);
        assertEquals(HttpStatus.OK, second.getStatusCode());
        assertEquals(2, second.getBody().get("revision"));
        assertEquals(310, second.getBody().get("navWidth"), "unsubmitted fields keep their value");
        assertEquals(250, second.getBody().get("treeWidth"));
    }

    @Test
    void staleRevisionAnswers409WithTheCurrentRevision() {
        exchange(HttpMethod.PATCH, "/api/v1/user-layouts/global",
                Map.of("expectedRevision", 0, "navWidth", 300), token);

        ResponseEntity<Map> stale = exchange(HttpMethod.PATCH, "/api/v1/user-layouts/global",
                Map.of("expectedRevision", 0, "treeWidth", 240), token);

        assertEquals(HttpStatus.CONFLICT, stale.getStatusCode());
        assertEquals("LAYOUT_REVISION_CONFLICT", stale.getBody().get("code"));
        assertEquals(1, stale.getBody().get("currentRevision"));
    }

    @Test
    void anotherUserCannotReadOrChangeThisUsersGlobalLayout() {
        exchange(HttpMethod.PATCH, "/api/v1/user-layouts/global",
                Map.of("expectedRevision", 0, "navWidth", 333), token);
        User other = users.saveAndFlush(new User(
                "layout-other-" + UUID.randomUUID() + "@test.com", "hash", "Other"));
        String otherToken = TestDataFactory.createGlobalToken(
                other.getId().toString(), other.getEmail(), "USER", 0);
        try {
            ResponseEntity<Map> own = exchange(HttpMethod.GET, "/api/v1/user-layouts/global", null, token);
            assertEquals(333, own.getBody().get("navWidth"));
            ResponseEntity<Map> otherRead = exchange(HttpMethod.GET, "/api/v1/user-layouts/global", null,
                    otherToken);
            assertEquals(0, otherRead.getBody().get("revision"));
            assertNull(otherRead.getBody().get("navWidth"));
        } finally {
            users.deleteById(other.getId());
        }
    }

    @Test
    void workspaceLayoutRequiresMembership() {
        User owner = users.saveAndFlush(new User(
                "layout-owner-" + UUID.randomUUID() + "@test.com", "hash", "Owner"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Layout workspace",
                owner.getId().toString());
        try {
            ResponseEntity<Map> outsider = exchange(HttpMethod.GET,
                    "/api/v1/user-layouts/workspaces/" + workspace.getId(), null, token);
            assertEquals(HttpStatus.NOT_FOUND, outsider.getStatusCode());
            assertEquals("WORKSPACE_NOT_FOUND", outsider.getBody().get("code"));
            ResponseEntity<Map> outsiderPatch = exchange(HttpMethod.PATCH,
                    "/api/v1/user-layouts/workspaces/" + workspace.getId(),
                    Map.of("expectedRevision", 0, "navWidth", 300), token);
            assertEquals(HttpStatus.NOT_FOUND, outsiderPatch.getStatusCode());
        } finally {
            users.deleteById(owner.getId());
        }
    }

    @Test
    void workspaceLayoutIsScopedToTheUserAndWorkspace() {
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Layout own workspace", userId.toString());
        ResponseEntity<Map> created = exchange(HttpMethod.PATCH,
                "/api/v1/user-layouts/workspaces/" + workspace.getId(),
                Map.of("expectedRevision", 0, "dockWidth", 400), token);
        assertEquals(HttpStatus.OK, created.getStatusCode(), String.valueOf(created.getBody()));
        assertEquals(1, created.getBody().get("revision"));
        assertEquals(workspace.getId().toString(), created.getBody().get("workspaceId"));

        ResponseEntity<Map> global = exchange(HttpMethod.GET, "/api/v1/user-layouts/global", null, token);
        assertEquals(0, global.getBody().get("revision"),
                "a workspace preference must not leak into the global preference");
    }

    @Test
    void legacyLayoutConfigKeysAreNoLongerWritable() {
        ResponseEntity<Map> response = exchange(HttpMethod.PUT,
                "/api/v1/config/user/user-preference",
                Map.of("layout.global", "{\"navOpen\":true}"), token);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("INVALID_REQUEST", response.getBody().get("code"));
    }

    private ResponseEntity<Map> exchange(HttpMethod method, String path, Object body, String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearer);
        headers.setContentType(MediaType.APPLICATION_JSON);
        // PATCH is not supported by HttpURLConnection; use the JDK client for this route family.
        com.cc01cc.p.xihe.cp.support.TestRestClient client = new com.cc01cc.p.xihe.cp.support.TestRestClient(
                new org.springframework.http.client.JdkClientHttpRequestFactory());
        client.setFailOnServerErrorsOnly();
        return client.exchange(url(path), method, new HttpEntity<>(body, headers), Map.class);
    }
}
