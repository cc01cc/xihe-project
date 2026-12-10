package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AgentActingUserContextResolver;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadContainer;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadNotebook;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import com.cc01cc.p.xihe.cp.scratchpad.repository.ScratchpadContainerRepository;
import com.cc01cc.p.xihe.cp.scratchpad.repository.ScratchpadNotebookRepository;
import com.cc01cc.p.xihe.cp.trigger.HumanNotificationStore;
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

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-2205: list/read/disclosure shape for one container with independent notebooks.
 */
class ScratchpadServiceTest extends AbstractReusableIntegrationTest {

    private static final UUID OWNER_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OWNER_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID CONTAINER_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID NOTEBOOK_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final String BODY = "line one\nline two\n";

    private ScratchpadContainerRepository unitContainers;
    private ScratchpadNotebookRepository unitNotebooks;
    private JdbcTemplate unitJdbc;
    private AuditLogger unitAudit;
    private HumanNotificationStore unitNotifications;
    private AgentActingUserContextResolver unitActingUsers;
    private ScratchpadService unitService;

    @BeforeEach
    void setUpUnit() {
        unitContainers = mock(ScratchpadContainerRepository.class);
        unitNotebooks = mock(ScratchpadNotebookRepository.class);
        unitJdbc = mock(JdbcTemplate.class);
        unitAudit = mock(AuditLogger.class);
        unitNotifications = mock(HumanNotificationStore.class);
        unitActingUsers = mock(AgentActingUserContextResolver.class);
        unitService = new ScratchpadService(unitContainers, unitNotebooks,
                mock(ScratchpadWriteService.class), unitJdbc, unitAudit,
                unitNotifications, unitActingUsers);
    }

    @Test
    void listReturnsIndependentNotebooksAndAnEmptyContainerBeforeFirstCreate() {
        ScratchpadContainer container = container(OWNER_A);
        when(unitContainers.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(container));
        when(unitNotebooks.findByContainerIdAndArchivedAtIsNullOrderByUpdatedAtDesc(
                CONTAINER_ID)).thenReturn(List.of(
                        notebook(OWNER_A, NOTEBOOK_ID, "first", 2, "body one\n"),
                        notebook(OWNER_A, UUID.randomUUID(), "second", 4, "body two\n")));

        Map<String, Object> result = unitService.list(
                ScratchpadService.OWNER_USER, OWNER_A, false);

        assertEquals(CONTAINER_ID, result.get("containerId"));
        assertEquals(2, ((List<?>) result.get("notebooks")).size());
        assertEquals("first", ((Map<?, ?>) ((List<?>) result.get("notebooks")).getFirst())
                .get("title"));
    }

    @Test
    void emptyListDoesNotInventANotebookId() {
        when(unitContainers.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.empty());

        Map<String, Object> result = unitService.list(
                ScratchpadService.OWNER_USER, OWNER_A, false);

        assertEquals(null, result.get("containerId"));
        assertEquals(0, ((List<?>) result.get("notebooks")).size());
    }

    @Test
    void readUsesTheRequestedNotebookRevision() {
        ScratchpadContainer container = container(OWNER_A);
        ScratchpadNotebook notebook = notebook(OWNER_A, NOTEBOOK_ID, "selected", 7, BODY);
        when(unitContainers.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(container));
        when(unitNotebooks.findByIdAndContainerId(NOTEBOOK_ID, CONTAINER_ID))
                .thenReturn(Optional.of(notebook));

        Map<String, Object> result = unitService.read(
                ScratchpadService.OWNER_USER, OWNER_A, NOTEBOOK_ID, Map.of("mode", "lines"));

        assertEquals("selected", result.get("title"));
        assertEquals(7L, result.get("revision"));
        assertEquals("1\tline one\n2\tline two", result.get("text"));
    }

    @Test
    void archivedNotebookIsNotReadable() {
        ScratchpadContainer container = container(OWNER_A);
        ScratchpadNotebook archived = notebook(OWNER_A, NOTEBOOK_ID, "archived", 3, BODY);
        archived.setArchivedAt(Instant.now());
        when(unitContainers.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(container));
        when(unitNotebooks.findByIdAndContainerId(NOTEBOOK_ID, CONTAINER_ID))
                .thenReturn(Optional.of(archived));

        CpApiException error = assertThrows(CpApiException.class, () -> unitService.read(
                ScratchpadService.OWNER_USER, OWNER_A, NOTEBOOK_ID, Map.of("mode", "lines")));

        assertEquals("SCRATCHPAD_NOTEBOOK_NOT_FOUND", error.getCode());
    }

    @Test
    void agentOverviewListsNotebooksWithoutABody() {
        UUID agentId = UUID.randomUUID();
        ScratchpadContainer container = container(OWNER_A);
        when(unitActingUsers.resolveForPrincipal(agentId)).thenReturn(Optional.of(
                new AgentActingUserContextResolver.ActingUserContext(
                        OWNER_A, agentId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())));
        when(unitContainers.findByOwner(ScratchpadService.OWNER_USER, OWNER_A))
                .thenReturn(Optional.of(container));
        when(unitNotebooks.findByContainerIdAndArchivedAtIsNullOrderByUpdatedAtDesc(
                CONTAINER_ID)).thenReturn(List.of(
                        notebook(OWNER_A, NOTEBOOK_ID, "agent-visible", 1, BODY)));

        Map<String, Object> result = unitService.runAgentTool(
                "scratchpad_overview", agentId, UUID.randomUUID(), Map.of());

        assertFalse(result.toString().contains(BODY));
        assertEquals(NOTEBOOK_ID,
                ((Map<?, ?>) ((List<?>) result.get("notebooks")).getFirst()).get("id"));
    }

    @Test
    void adminReadAuditsAndNotifiesTheContainerOwner() {
        ScratchpadNotebook notebook = notebook(OWNER_B, NOTEBOOK_ID, "owner text", 3, BODY);
        ScratchpadContainer container = container(OWNER_B);
        when(unitNotebooks.findById(NOTEBOOK_ID)).thenReturn(Optional.of(notebook));
        when(unitContainers.findById(CONTAINER_ID)).thenReturn(Optional.of(container));
        when(unitAudit.recordDurableChange(
                OWNER_A.toString(), null, "scratchpad_admin_read",
                "scratchpad_notebook", NOTEBOOK_ID.toString(), "reason=incident review"))
                .thenReturn(NOTEBOOK_ID);

        Map<String, Object> result = unitService.adminRead(
                NOTEBOOK_ID, "incident review", OWNER_A.toString());

        assertEquals(BODY, result.get("bodyMarkdown"));
        verify(unitNotifications).insertSecurityAccess(
                eq(NOTEBOOK_ID), eq(OWNER_B), eq("instance_admin_access"), eq(OWNER_A), isNull(),
                eq("scratchpad_notebook"), eq(NOTEBOOK_ID.toString()), eq("incident review"),
                any(Instant.class));
        verify(unitAudit).recordDurableChange(
                eq(OWNER_A.toString()), isNull(), eq("scratchpad_admin_read"),
                eq("scratchpad_notebook"), eq(NOTEBOOK_ID.toString()),
                contains("reason=incident review"));
        assertFalse(result.toString().contains("scratchpad_admin_read"));
    }

    @Test
    void adminReadRequiresAReasonBeforeAnyRead() {
        CpApiException invalid = assertThrows(CpApiException.class,
                () -> unitService.adminRead(NOTEBOOK_ID, " ", OWNER_A.toString()));

        assertEquals("INVALID_REQUEST", invalid.getCode());
        verify(unitNotebooks, never()).findById(any());
        verify(unitAudit, never()).recordDurableChange(
                anyString(), any(), anyString(), anyString(), anyString(), anyString());
    }

    private static ScratchpadContainer container(UUID owner) {
        ScratchpadContainer container = new ScratchpadContainer();
        container.setId(CONTAINER_ID);
        container.setOwnerPrincipalType(ScratchpadService.OWNER_USER);
        container.setOwnerPrincipalId(owner);
        container.setHomeScope(ScratchpadService.HOME_SCOPE_INSTANCE);
        return container;
    }

    private static ScratchpadNotebook notebook(
            UUID owner, UUID id, String title, long revision, String body) {
        ScratchpadNotebook notebook = new ScratchpadNotebook();
        notebook.setId(id);
        notebook.setContainerId(CONTAINER_ID);
        notebook.setTitle(title);
        notebook.setBodyMarkdown(body);
        notebook.setRevision(revision);
        notebook.setTtlDays((short) 7);
        notebook.setExpiresAt(Instant.now().plus(1, ChronoUnit.DAYS));
        return notebook;
    }

    private static final String NOTE_BODY = "owner-notebook-body-2205";
    private static final String NOTE_SECRET = "owner-notebook-secret-2205";

    @Autowired private JdbcTemplate integrationJdbc;
    @Autowired private JwtTokenProvider jwtTokenProvider;

    private UUID ownerId;
    private String ownerToken;
    private String adminToken;

    @BeforeEach
    void adminReadActors() {
        AuthResponse owner = register("scratchpad-owner");
        ownerId = UUID.fromString(owner.getUser().getId());
        ownerToken = token(owner);
        adminToken = seededAdminToken();
    }

    @Test
    void adminReadHttpReturnsBodyButOwnerNoticeCarriesNoSecret() {
        UUID containerId = UUID.randomUUID();
        UUID notebookId = UUID.randomUUID();
        integrationJdbc.update("""
                INSERT INTO scratchpad_containers (
                    id, owner_principal_type, owner_principal_id, home_scope
                ) VALUES (?, 'user', ?, 'instance')
                """, containerId, ownerId);
        integrationJdbc.update("""
                INSERT INTO scratchpad_notebooks (
                    id, container_id, title, body_markdown, revision,
                    ttl_days, expires_at
                ) VALUES (?, ?, 'owner notebook', ?, 0, 7, now() + interval '7 days')
                """, notebookId, containerId, NOTE_BODY + " " + NOTE_SECRET);

        ResponseEntity<Map> read = exchange(HttpMethod.GET,
                "/api/v1/scratchpad/notebooks/" + notebookId
                        + "/admin-read?reason=incident+review",
                null, adminToken, Map.class);

        assertEquals(HttpStatus.OK, read.getStatusCode());
        assertEquals(NOTE_BODY + " " + NOTE_SECRET, read.getBody().get("bodyMarkdown"));

        Map<?, ?> ownerPage = getJson("/api/v1/user-notifications/security-access", ownerToken);
        List<?> ownerItems = (List<?>) ownerPage.get("items");
        assertEquals(1, ownerItems.size());
        Map<?, ?> notice = (Map<?, ?>) ownerItems.getFirst();
        assertEquals("scratchpad_notebook", notice.get("resourceType"));
        assertEquals(notebookId.toString(), notice.get("resourceId"));
        assertFalse(ownerPage.toString().contains(NOTE_BODY));
        assertFalse(ownerPage.toString().contains(NOTE_SECRET));
    }

    private String seededAdminToken() {
        var admin = integrationJdbc.queryForMap(
                "SELECT id, email, token_version FROM users WHERE email = 'admin@xihe.local'");
        return jwtTokenProvider.createAccessToken(
                String.valueOf(admin.get("id")), String.valueOf(admin.get("email")),
                ((Number) admin.get("token_version")).intValue());
    }

    private AuthResponse register(String label) {
        String email = "scratchpad-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, label), AuthResponse.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        return response.getBody();
    }

    private String token(AuthResponse user) {
        return jwtTokenProvider.createAccessToken(user.getUser().getId(),
                user.getUser().getEmail(), 0);
    }

    private Map<?, ?> getJson(String path, String token) {
        ResponseEntity<Map> response = exchange(HttpMethod.GET, path, null, token, Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        return response.getBody();
    }

    private <T> ResponseEntity<T> exchange(HttpMethod method, String path, Object body,
                                           String token, Class<T> responseType) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return restClient.exchange(url(path), method, new HttpEntity<>(body, headers), responseType);
    }
}
