package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.User;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.UserRepository;
import com.cc01cc.p.xihe.cp.service.AgentPrincipalService;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * The first-run binding route on the real HTTP, security, controller, service and PostgreSQL path.
 *
 * <p>The test class owns the three seeded subject names but creates its rows directly: the subject
 * rows are the only input this route needs, and bypassing the full content seed keeps each case's
 * fixture bounded. The owner is the seeded administrator, which is also the durable instance owner.</p>
 */
class FirstRunProviderBindingHttpTest extends AbstractIntegrationTest {

    private static final String PATH = "/api/v1/bootstrap/first-run-provider/bind-agents";
    private static final String PROVIDER = "deepseek";
    private static final String MODEL = "deepseek-flash";
    private static final List<String> SUBJECT_NAMES = subjectNames();

    @Autowired
    private AgentPrincipalRepository principals;

    @Autowired
    private UserRepository users;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private AgentPrincipalService agentPrincipalService;

    private User owner;
    private String ownerToken;

    @BeforeEach
    void seedSubjectsAndLogin() {
        restClient.setLenientStatusHandling(true);
        owner = users.findByEmail("admin@xihe.local").orElseThrow();
        removeSeededSubjects();
        for (String name : SUBJECT_NAMES) {
            AgentPrincipal principal = new AgentPrincipal();
            principal.setName(name);
            principal.setCreatedByUserId(owner.getId().toString());
            principals.saveAndFlush(principal);
        }
        ownerToken = login("admin@xihe.local", DataSeeder.seededAdminPassword());
    }

    @AfterEach
    void removeFixtures() {
        if (owner != null) {
            jdbc.update("UPDATE instance_owner SET owner_user_id = CAST(? AS UUID),"
                            + " assigned_at = NOW() WHERE id = 1",
                    owner.getId().toString());
        }
        removeSeededSubjects();
    }

    @Test
    void anonymousCallerIsRejectedBeforeTheBindingServiceRuns() {
        ResponseEntity<Map> response = bind(null, PROVIDER);

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertUnbound();
    }

    @Test
    void authenticatedNonOwnerIsRejectedWithoutChangingTheSeededSubjects() {
        Actor nonOwner = registerActor("first-run-binding-non-owner", "NonOwner");

        ResponseEntity<Map> response = bind(nonOwner.token(), PROVIDER);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), "body: " + response.getBody());
        assertEquals("NOT_INSTANCE_OWNER", response.getBody().get("code"));
        assertUnbound();
    }

    @Test
    void originalFirstRunAccountIsForbiddenAfterOwnershipMoves() {
        Actor newOwner = registerActor("first-run-binding-new-owner", "NewOwner");
        jdbc.update("UPDATE instance_owner SET owner_user_id = CAST(? AS UUID),"
                        + " assigned_at = NOW() WHERE id = 1",
                newOwner.id());

        ResponseEntity<Map> response = bind(ownerToken, PROVIDER);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), "body: " + response.getBody());
        assertEquals("NOT_INSTANCE_OWNER", response.getBody().get("code"));
        assertUnbound();
    }

    @Test
    void unknownProviderIsAStableClientErrorAndWritesNothing() {
        ResponseEntity<Map> response = bind(ownerToken, "not-a-provider");

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), "body: " + response.getBody());
        assertEquals("INVALID_REQUEST", response.getBody().get("code"));
        assertTrue(String.valueOf(response.getBody().get("detail")).contains("not-a-provider"));
        assertUnbound();
    }

    @Test
    void ownerBindsAllSeededSubjectsAndASecondCallIsIdempotent() {
        ResponseEntity<Map> first = bind(ownerToken, PROVIDER);

        assertEquals(HttpStatus.OK, first.getStatusCode(), "body: " + first.getBody());
        assertEquals(3, number(first.getBody().get("updated")));
        assertEquals(PROVIDER, first.getBody().get("providerId"));
        assertBound();

        ResponseEntity<Map> replay = bind(ownerToken, PROVIDER);

        assertEquals(HttpStatus.OK, replay.getStatusCode(), "body: " + replay.getBody());
        assertEquals(0, number(replay.getBody().get("updated")));
        assertBound();
    }

    @Test
    void aFailureAfterTheFirstSubjectRollsBackEveryBinding() {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 2) {
                throw new IllegalStateException("forced failure after the first subject");
            }
            return invocation.callRealMethod();
        }).when(agentPrincipalService).applyPrincipalSettings(anyString(), any(UUID.class),
                any(AgentPrincipalService.PrincipalSettingsPatch.class));

        RestClientResponseException failure = assertThrows(RestClientResponseException.class,
                () -> bind(ownerToken, PROVIDER));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR.value(), failure.getStatusCode().value());
        assertEquals(2, calls.get(), "the first subject was written, then the second call failed");
        assertUnbound();
    }

    private ResponseEntity<Map> bind(String token, String providerId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return restClient.exchange(url(PATH), HttpMethod.POST,
                new HttpEntity<>(Map.of("providerId", providerId), headers), Map.class);
    }

    private String login(String identifier, String password) {
        ResponseEntity<Map> login = restClient.postForEntity(url("/api/v1/auth/login"),
                Map.of("identifier", identifier, "password", password), Map.class);
        assertEquals(HttpStatus.OK, login.getStatusCode(), "login failed: " + login.getBody());
        assertNotNull(login.getBody());
        return String.valueOf(login.getBody().get("accessToken"));
    }

    private Actor registerActor(String prefix, String name) {
        String email = prefix + "-" + System.nanoTime() + "@test.com";
        ResponseEntity<Map> registration = restClient.postForEntity(url("/api/v1/auth/register"),
                Map.of("email", email, "password", TestDataFactory.PASSWORD, "name", name), Map.class);
        assertEquals(HttpStatus.CREATED, registration.getStatusCode(),
                "registration failed: " + registration.getBody());
        assertNotNull(registration.getBody());
        Map<?, ?> user = (Map<?, ?>) registration.getBody().get("user");
        assertNotNull(user, "registration must return the created user: " + registration.getBody());
        return new Actor(String.valueOf(user.get("id")),
                String.valueOf(registration.getBody().get("accessToken")));
    }

    private void assertBound() {
        List<AgentPrincipal> subjects = seededSubjects();
        assertEquals(3, subjects.size());
        assertTrue(subjects.stream().allMatch(principal ->
                PROVIDER.equals(principal.getDefaultModelProvider())
                        && MODEL.equals(principal.getDefaultModelName())));
    }

    private void assertUnbound() {
        List<AgentPrincipal> subjects = seededSubjects();
        assertEquals(3, subjects.size());
        assertTrue(subjects.stream().allMatch(principal ->
                principal.getDefaultModelProvider() == null
                        && principal.getDefaultModelName() == null));
    }

    private List<AgentPrincipal> seededSubjects() {
        return principals.findByCreatedByUserId(owner.getId().toString()).stream()
                .filter(principal -> SUBJECT_NAMES.contains(principal.getName()))
                .toList();
    }

    private void removeSeededSubjects() {
        principals.deleteAll(seededSubjects());
        principals.flush();
    }

    private static int number(Object value) {
        return value instanceof Number number ? number.intValue() : -1;
    }

    private static List<String> subjectNames() {
        List<String> names = new ArrayList<>();
        names.add(FirstRunContentSeeder.LEAD_NAME);
        names.addAll(FirstRunContentSeeder.WORKER_NAMES);
        return List.copyOf(names);
    }

    private record Actor(String id, String token) {
    }
}
