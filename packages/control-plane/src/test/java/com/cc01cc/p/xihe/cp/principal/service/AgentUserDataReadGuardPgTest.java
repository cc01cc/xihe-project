package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.agent.AgentUserDataConsentController;
import com.cc01cc.p.xihe.cp.agent.AgentUserDataConsentService;
import com.cc01cc.p.xihe.cp.agent.AgentUserDataConsentStore;
import com.cc01cc.p.xihe.cp.agent.AgentUserDataReadGuard;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication;
import com.cc01cc.p.xihe.cp.auth.RunTokenContext;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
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
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentUserDataReadGuardPgTest extends AbstractReusableIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private AgentUserDataConsentStore consents;
    @Autowired private AgentUserDataConsentService consentService;
    @Autowired private AgentUserDataReadGuard readGuard;
    @Autowired private HumanNotificationStore notifications;

    private User targetUser;
    private User otherUser;
    private User agentOwner;
    private AgentPrincipal agent;
    private String targetToken;
    private String otherToken;

    @BeforeEach
    void createActors() {
        targetUser = createUser("consent-target");
        otherUser = createUser("consent-other");
        agentOwner = createUser("consent-owner");
        agent = createAgent(agentOwner);
        targetToken = token(targetUser);
        otherToken = token(otherUser);
    }

    @Test
    void consentRoutesAreUserOwnedAndScopedToOneAgentResource() {
        Instant expiresAt = Instant.now().plusSeconds(3600);
        Map<String, Object> body = Map.of(
                "resourceType", "memory",
                "resourceId", "memory-1",
                "expiresAt", expiresAt.toString());
        ResponseEntity<Map> granted = exchange(HttpMethod.PUT, consentPath(), body, targetToken,
                Map.class);
        assertEquals(HttpStatus.OK, granted.getStatusCode());
        UUID consentId = UUID.fromString(String.valueOf(granted.getBody().get("consentId")));

        Map<?, ?> targetList = getConsentList(targetToken);
        assertEquals(1, ((List<?>) targetList.get("items")).size());
        assertFalse(targetList.toString().contains(targetUser.getId().toString()));
        assertTrue(((List<?>) getConsentList(otherToken).get("items")).isEmpty());

        ResponseEntity<String> foreignRevoke = exchange(HttpMethod.DELETE,
                consentPath() + "/" + consentId, null, otherToken, String.class);
        ResponseEntity<String> missingRevoke = exchange(HttpMethod.DELETE,
                consentPath() + "/" + UUID.randomUUID(), null, otherToken, String.class);
        assertEquals(HttpStatus.NOT_FOUND, foreignRevoke.getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, missingRevoke.getStatusCode());
        assertEquals(HttpStatus.NO_CONTENT, exchange(HttpMethod.DELETE,
                consentPath() + "/" + consentId, null, targetToken, String.class).getStatusCode());
        assertNotNull(((Map<?, ?>) ((List<?>) getConsentList(targetToken).get("items"))
                .getFirst()).get("revokedAt"));
    }

    @Test
    void consentRequestCannotChooseAnotherTargetUser() {
        Map<String, Object> body = Map.of(
                "targetUserId", otherUser.getId().toString(),
                "resourceType", "memory",
                "resourceId", "memory-1",
                "expiresAt", Instant.now().plusSeconds(3600).toString());
        ResponseEntity<String> response = exchange(HttpMethod.PUT, consentPath(), body,
                targetToken, String.class);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertTrue(consentService.list(targetUser.getId(), agent.getId()).items().isEmpty());
    }

    @Test
    void nonOwnerCannotReadProtectedContent() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS);
        AtomicBoolean read = new AtomicBoolean();
        AgentUserDataReadGuard.ReadRequest request = new AgentUserDataReadGuard.ReadRequest(
                targetUser.getId(), agent.getId(), "memory", "memory-1",
                otherUser.getId(), AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS, null);
        assertThrows(RuntimeException.class, () -> readGuard.read(request, () -> {
            read.set(true);
            return "protected";
        }));
        assertFalse(read.get());
        assertEquals(0, countNotices());
        assertEquals(0, countOwnerAccessAudits());
    }

    @Test
    void agentRunAuthenticationCannotGrantConsentForItsSessionOwner() {
        TenantContext.setUserId(targetUser.getId().toString());
        SecurityContextHolder.getContext().setAuthentication(AgentRunTokenAuthentication.of(
                new RunTokenContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                        null, agent.getId())));
        try {
            assertThrows(RuntimeException.class, () -> new AgentUserDataConsentController(
                    consentService).grant(agent.getId(), null));
            assertTrue(consentService.list(targetUser.getId(), agent.getId()).items().isEmpty());
        } finally {
            SecurityContextHolder.clearContext();
            TenantContext.clear();
        }
    }

    @Test
    void consentPolicyRequiresAnUnexpiredUnrevokedExactResourceGrant() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT);
        AgentUserDataReadGuard.ReadRequest request = readRequest(
                AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT, null);
        AtomicBoolean read = new AtomicBoolean();
        assertThrows(RuntimeException.class, () -> readGuard.read(request, () -> {
            read.set(true);
            return "protected";
        }));
        assertFalse(read.get());

        AgentUserDataConsentService.ConsentView consent = consentService.grant(
                targetUser.getId(), agent.getId(),
                new AgentUserDataConsentService.ConsentRequest("memory", "memory-1",
                        Instant.now().plusSeconds(3600)));
        assertEquals("protected", readGuard.read(request, () -> "protected"));
        assertEquals(1, countNotices());
        assertEquals(1, countOwnerAccessAudits());

        AtomicBoolean anotherUserRead = new AtomicBoolean();
        AgentUserDataReadGuard.ReadRequest crossUserRequest =
                new AgentUserDataReadGuard.ReadRequest(otherUser.getId(), agent.getId(),
                        "memory", "memory-1", agentOwner.getId(),
                        AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT, null);
        assertThrows(RuntimeException.class, () -> readGuard.read(crossUserRequest, () -> {
            anotherUserRead.set(true);
            return "protected";
        }));
        assertFalse(anotherUserRead.get());
        AgentUserDataReadGuard.ReadRequest anotherResourceRequest =
                new AgentUserDataReadGuard.ReadRequest(targetUser.getId(), agent.getId(),
                        "memory", "memory-2", agentOwner.getId(),
                        AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT, null);
        assertThrows(RuntimeException.class, () -> readGuard.read(
                anotherResourceRequest, () -> "protected"));

        consentService.revoke(targetUser.getId(), agent.getId(), consent.consentId());
        AtomicBoolean revokedRead = new AtomicBoolean();
        assertThrows(RuntimeException.class, () -> readGuard.read(request, () -> {
            revokedRead.set(true);
            return "protected";
        }));
        assertFalse(revokedRead.get());

        AgentUserDataConsentStore.ConsentRow notYetActive = consents.grant(
                targetUser.getId(), agent.getId(), "memory", "memory-future",
                Instant.now().plusSeconds(3600));
        jdbc.update("""
                UPDATE agent_user_data_consents
                SET granted_at = CURRENT_TIMESTAMP + INTERVAL '1 second',
                    expires_at = CURRENT_TIMESTAMP + INTERVAL '2 seconds'
                WHERE id = ?
                """, notYetActive.consentId());
        assertFalse(consents.hasValidConsent(targetUser.getId(), agent.getId(), "memory",
                "memory-future"));
    }

    @Test
    void ownerPoliciesAndBreakGlassReasonAreEnforcedBeforeReading() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_METADATA_ONLY);
        AtomicBoolean metadataRead = new AtomicBoolean();
        assertThrows(RuntimeException.class, () -> readGuard.read(
                readRequest(AgentPrincipal.CONTENT_VISIBILITY_OWNER_METADATA_ONLY, null), () -> {
                    metadataRead.set(true);
                    return "protected";
                }));
        assertFalse(metadataRead.get());

        AgentUserDataReadGuard.ReadRequest missingReason = readRequest(
                AgentPrincipal.CONTENT_VISIBILITY_BREAK_GLASS_ONLY, null);
        assertThrows(RuntimeException.class, () -> readGuard.read(missingReason, () -> "protected"));

        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_BREAK_GLASS_ONLY);
        AtomicBoolean missingAtomRead = new AtomicBoolean();
        assertThrows(RuntimeException.class, () -> readGuard.read(
                readRequest(AgentPrincipal.CONTENT_VISIBILITY_BREAK_GLASS_ONLY,
                        "authorized incident review"), () -> {
                    missingAtomRead.set(true);
                    return "protected";
                }));
        assertFalse(missingAtomRead.get());
        grantBreakGlass();
        String reason = "incident review Bearer abc.def.ghi";
        assertEquals("protected", readGuard.read(readRequest(
                AgentPrincipal.CONTENT_VISIBILITY_BREAK_GLASS_ONLY, reason), () -> "protected"));
        HumanNotificationStore.SecurityAccessRow notice = notifications.securityAccessPage(
                targetUser.getId(), false, null, 10).getFirst();
        assertEquals("incident review ***redacted***", notice.reason());
        assertFalse(notice.reason().contains("abc.def.ghi"));
        assertEquals(agent.getId(), notice.agentPrincipalId());
        assertEquals("memory-1", notice.resourceId());
    }

    /**
     * task-1920/task-2001: the calendar projector asks the same facts without a body supplier.
     * `authorize` must refuse exactly where `read` refuses and must never write the audit row or
     * the security-access notice when it allows; list reads rely on that.
     */
    @Test
    void authorizeEvaluatesTheSamePolicyWithoutWritingAuditOrNotice() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_METADATA_ONLY);
        int auditBefore = countOwnerAccessAudits();
        int noticesBefore = countNotices();
        assertThrows(RuntimeException.class,
                () -> readGuard.authorize(readRequest(
                        AgentPrincipal.CONTENT_VISIBILITY_OWNER_METADATA_ONLY, null)));

        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS);
        readGuard.authorize(readRequest(
                AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS, null));
        assertEquals(auditBefore, countOwnerAccessAudits(),
                "evaluate-only must not write the durable owner-access audit row");
        assertEquals(noticesBefore, countNotices(),
                "evaluate-only must not write the security-access notice");
    }

    @Test
    void failedResourceReadWritesNeitherAuditNorNotice() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS);
        int auditBefore = countOwnerAccessAudits();
        int noticesBefore = countNotices();
        assertThrows(IllegalStateException.class, () -> readGuard.read(
                readRequest(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS, null),
                () -> {
                    throw new IllegalStateException("resource read failed");
                }));
        assertEquals(auditBefore, countOwnerAccessAudits());
        assertEquals(noticesBefore, countNotices());
    }

    @Test
    void notificationPersistenceFailureRollsBackAuditAndWithholdsContent() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS);
        int auditBefore = countOwnerAccessAudits();
        int noticesBefore = countNotices();
        jdbc.execute("""
                CREATE FUNCTION task1998_reject_owner_notice() RETURNS trigger AS $$
                BEGIN
                    IF NEW.audit_log_id IS NOT NULL THEN
                        RAISE EXCEPTION 'task1998 notice persistence failure';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql
                """);
        jdbc.execute("""
                CREATE TRIGGER task1998_reject_owner_notice
                BEFORE INSERT ON human_notifications
                FOR EACH ROW EXECUTE FUNCTION task1998_reject_owner_notice()
                """);
        try {
            assertThrows(RuntimeException.class, () -> readGuard.read(
                    readRequest(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS, null),
                    () -> "protected"));
        } finally {
            jdbc.execute("DROP TRIGGER task1998_reject_owner_notice ON human_notifications");
            jdbc.execute("DROP FUNCTION task1998_reject_owner_notice()");
        }
        assertEquals(auditBefore, countOwnerAccessAudits());
        assertEquals(noticesBefore, countNotices());
    }

    private AgentUserDataReadGuard.ReadRequest readRequest(String policy, String reason) {
        return new AgentUserDataReadGuard.ReadRequest(targetUser.getId(), agent.getId(),
                "memory", "memory-1", agentOwner.getId(), policy, reason);
    }

    private void grantBreakGlass() {
        jdbc.update("""
                INSERT INTO grants (
                    id, granter_type, granter_id, subject_type, subject_id, permissions,
                    source, scope_type, read_state
                ) VALUES (?, 'user', ?, 'user', ?,
                          jsonb_build_array(jsonb_build_object(
                              'actionClass', 'AGENT_OWNER_BREAK_GLASS', 'resource', '*')),
                          'assigned', 'instance', 'read')
                """, UUID.randomUUID(), agentOwner.getId(), agentOwner.getId());
    }

    private void setPolicy(String policy) {
        jdbc.update("UPDATE agent_principals SET content_visibility_policy = ? WHERE id = ?",
                policy, agent.getId());
    }

    private int countNotices() {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM human_notifications
                WHERE recipient_user_id = ? AND agent_principal_id = ?
                """, Integer.class, targetUser.getId(), agent.getId());
        return count == null ? 0 : count;
    }

    private int countOwnerAccessAudits() {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_logs
                WHERE user_id = ? AND action = 'agent_owner_data_access'
                """, Integer.class, agentOwner.getId());
        return count == null ? 0 : count;
    }

    private Map<?, ?> getConsentList(String token) {
        ResponseEntity<Map> response = exchange(HttpMethod.GET, consentPath(), null, token, Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        return response.getBody();
    }

    private String consentPath() {
        return "/api/v1/agent-principals/" + agent.getId() + "/user-data-consents";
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

    private User createUser(String prefix) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        return users.saveAndFlush(new User(prefix + "-" + unique + "@test.local",
                "hash", prefix + "-" + unique));
    }

    private AgentPrincipal createAgent(User owner) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setName("consent-agent-" + UUID.randomUUID().toString().substring(0, 8));
        principal.setCreatedByUserId(owner.getId().toString());
        principal.setAgentOwnerUserId(owner.getId());
        principal.setOrigin(AgentPrincipal.ORIGIN_USER);
        return principals.saveAndFlush(principal);
    }

    private String token(User user) {
        return jwtTokenProvider.createAccessToken(user.getId().toString(), user.getEmail(),
                user.getTokenVersion());
    }
}
