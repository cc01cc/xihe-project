package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.JwtTokenProvider;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.MediaType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UserNotificationHttpTest extends AbstractIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private AuditLogger auditLogger;
    @Autowired private HumanNotificationStore notifications;
    @Autowired private PlatformTransactionManager transactionManager;

    private UUID recipientId;
    private UUID otherUserId;
    private String recipientToken;
    private String otherUserToken;

    @BeforeEach
    void users() {
        AuthResponse recipient = register("notice-recipient");
        AuthResponse otherUser = register("notice-other");
        recipientId = UUID.fromString(recipient.getUser().getId());
        otherUserId = UUID.fromString(otherUser.getUser().getId());
        recipientToken = token(recipient);
        otherUserToken = token(otherUser);
    }

    @Test
    void inboxIsDerivedFromAuthenticatedRecipientAndReadStateIsPrivate() {
        UUID first = insertNotice(recipientId, otherUserId, Instant.parse("2026-12-06T01:00:00Z"));
        UUID second = insertNotice(recipientId, otherUserId, Instant.parse("2026-12-06T02:00:00Z"));
        UUID otherNotice = insertNotice(otherUserId, recipientId, Instant.parse("2026-12-06T03:00:00Z"));

        Map<?, ?> firstPage = getJson("/api/v1/user-notifications/security-access?limit=1",
                recipientToken);
        assertEquals(2, ((Number) firstPage.get("unreadCount")).intValue());
        assertNotNull(firstPage.get("nextCursor"));
        Map<?, ?> firstItem = item(firstPage);
        assertEquals(second.toString(), firstItem.get("id"));
        assertEquals("agent_owner_access", firstItem.get("notificationType"));
        assertEquals(otherUserId.toString(), firstItem.get("actorUserId"));
        assertEquals("memory", firstItem.get("resourceType"));
        assertEquals("allowed", firstItem.get("result"));
        assertFalse(firstPage.toString().contains("protected-body"));
        assertFalse(firstPage.toString().contains("api-key-secret"));

        String cursor = String.valueOf(firstPage.get("nextCursor"));
        Map<?, ?> secondPage = getJson(
                "/api/v1/user-notifications/security-access?limit=1&cursor=" + cursor,
                recipientToken);
        assertEquals(2, ((Number) secondPage.get("unreadCount")).intValue());
        assertEquals(first.toString(), item(secondPage).get("id"));
        assertFalse(secondPage.toString().contains(otherNotice.toString()));

        assertEquals(HttpStatus.NOT_FOUND, markRead(first, otherUserToken).getStatusCode());
        assertEquals(HttpStatus.NO_CONTENT, markRead(second, recipientToken).getStatusCode());
        assertEquals(HttpStatus.NO_CONTENT, markRead(second, recipientToken).getStatusCode());

        Map<?, ?> unreadPage = getJson(
                "/api/v1/user-notifications/security-access?unreadOnly=true", recipientToken);
        assertEquals(1, ((Number) unreadPage.get("unreadCount")).intValue());
        assertEquals(first.toString(), item(unreadPage).get("id"));
    }

    @Test
    void missingAndOtherRecipientsNoticesHaveTheSameReadResponse() {
        UUID ownedNotice = insertNotice(recipientId, otherUserId, Instant.now());
        UUID foreignNotice = insertNotice(otherUserId, recipientId, Instant.now());

        ResponseEntity<String> foreign = markRead(foreignNotice, recipientToken);
        ResponseEntity<String> missing = markRead(UUID.randomUUID(), recipientToken);
        assertEquals(HttpStatus.NOT_FOUND, foreign.getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
        assertTrue(foreign.getBody().contains("\"code\":\"NOTIFICATION_NOT_FOUND\""));
        assertTrue(missing.getBody().contains("\"code\":\"NOTIFICATION_NOT_FOUND\""));
        assertEquals(HttpStatus.NO_CONTENT, markRead(ownedNotice, recipientToken).getStatusCode());
    }

    @Test
    void cursorAndLimitAreValidated() {
        assertEquals(HttpStatus.BAD_REQUEST, get(
                "/api/v1/user-notifications/security-access?limit=101", recipientToken)
                .getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, get(
                "/api/v1/user-notifications/security-access?cursor=invalid", recipientToken)
                .getStatusCode());
    }

    @Test
    void inboxSupportsInstanceAdminAccessNotices() {
        UUID noticeId = insertNotice("instance_admin_access", recipientId, otherUserId,
                Instant.parse("2026-12-06T04:00:00Z"));

        Map<?, ?> page = getJson("/api/v1/user-notifications/security-access", recipientToken);
        Map<?, ?> item = item(page);
        assertEquals(noticeId.toString(), item.get("id"));
        assertEquals("instance_admin_access", item.get("notificationType"));
        assertNull(item.get("agentPrincipalId"));
    }

    @Test
    void noticeInsertParticipatesInTheCallerTransaction() {
        assertThrows(IllegalStateException.class, () -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> {
                    UUID auditId = auditLogger.recordDurableChange(
                            otherUserId.toString(), null, "agent_owner_data_access",
                            "memory", "memory-rollback", "targetUserId=" + recipientId
                                    + " reason=review request result=allowed", null);
                    notifications.insertSecurityAccess(auditId, recipientId,
                            "agent_owner_access", otherUserId, null, "memory", "memory-rollback",
                            "review request", Instant.now());
                    throw new IllegalStateException("rollback test transaction");
                }));
        Integer notificationRows = jdbc.queryForObject("""
                SELECT COUNT(*) FROM human_notifications
                WHERE recipient_user_id = ? AND security_resource_id = 'memory-rollback'
                """, Integer.class, recipientId);
        assertEquals(0, notificationRows);
        Integer auditRows = jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_logs
                WHERE user_id = ? AND action = 'agent_owner_data_access'
                  AND resource_id = 'memory-rollback'
                """, Integer.class, otherUserId);
        assertEquals(0, auditRows);
    }

    private UUID insertNotice(UUID recipient, UUID actor, Instant accessedAt) {
        return insertNotice("agent_owner_access", recipient, actor, accessedAt);
    }

    private UUID insertNotice(String notificationType, UUID recipient, UUID actor,
                              Instant accessedAt) {
        UUID auditId = auditLogger.recordDurableChange(actor.toString(), null,
                "agent_owner_data_access", "memory", "memory-private-1",
                "targetUserId=" + recipient
                        + " reason=review request result=allowed body=protected-body apiKey=api-key-secret",
                null);
        UUID noticeId = notifications.insertSecurityAccess(auditId, recipient,
                notificationType, actor, null, "memory", "memory-private-1",
                "review request", accessedAt);
        assertEquals(noticeId, notifications.insertSecurityAccess(auditId, recipient,
                notificationType, actor, null, "memory", "memory-private-1",
                "review request", accessedAt));
        return noticeId;
    }

    private AuthResponse register(String label) {
        String email = "notification-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        ResponseEntity<AuthResponse> response = restClient.postForEntity(
                url("/api/v1/auth/register"),
                new RegisterRequest(email, TestDataFactory.PASSWORD, label), AuthResponse.class);
        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private String token(AuthResponse user) {
        return jwtTokenProvider.createAccessToken(user.getUser().getId(),
                user.getUser().getEmail(), 0);
    }

    private Map<?, ?> getJson(String path, String token) {
        ResponseEntity<Map> response = restClient.exchange(url(path), HttpMethod.GET,
                new HttpEntity<>(headers(token)), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private ResponseEntity<String> get(String path, String token) {
        return restClient.exchange(url(path), HttpMethod.GET, new HttpEntity<>(headers(token)),
                String.class);
    }

    private ResponseEntity<String> markRead(UUID noticeId, String token) {
        return restClient.exchange(url("/api/v1/user-notifications/security-access/"
                        + noticeId + "/read"),
                HttpMethod.PUT, new HttpEntity<>(headers(token)), String.class);
    }

    private HttpHeaders headers(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
        return headers;
    }

    private static Map<?, ?> item(Map<?, ?> page) {
        return ((java.util.List<Map<?, ?>>) page.get("items")).getFirst();
    }
}
