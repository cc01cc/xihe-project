package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.agent.OwnerContentDisclosure;
import com.cc01cc.p.xihe.cp.agent.AgentUserDataConsentService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.trigger.HumanNotificationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2001 negative gate: the disclosure service is the one place that answers whether a
 * protected row's body may cross a partition, and it must fail closed on every missing fact.
 *
 * <p>The gate is deliberately about the merge point, not about a single controller. A future
 * memory or notebook owner-read route must call {@link OwnerContentDisclosure#read} (which writes
 * the one audit and notice) or {@link OwnerContentDisclosure#project} (which writes nothing); a
 * route that returns content directly is expected to trip the structural probe at the bottom of
 * this class. Until such a route exists, the probe proves that no production controller returns
 * another subject's memory/notebook body.</p>
 */
class OwnerDisclosureMergeGateTest extends AbstractReusableIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private OwnerContentDisclosure disclosure;
    @Autowired private AgentUserDataConsentService consentService;
    @Autowired private HumanNotificationStore notifications;

    private User owner;
    private User target;
    private User other;
    private AgentPrincipal agent;

    @BeforeEach
    void fixture() {
        owner = createUser("disclosure-owner");
        target = createUser("disclosure-target");
        other = createUser("disclosure-other");
        agent = createAgent(owner);
        agent.setDataPartition(AgentPrincipal.DATA_PARTITION_ACTING_USER);
        principals.saveAndFlush(agent);
    }

    @Test
    void ownPartitionIgnoresThePolicyAndItsBodyNeedsNoEvidence() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_METADATA_ONLY);
        int auditsBefore = ownerAccessAudits();
        int noticesBefore = notices();

        OwnerContentDisclosure.ResourceFact ownRow = fact(target.getId(), agent.getId(), "memory",
                "memory-own");
        assertEquals("body", disclosure.read(ownRow, target.getId(), () -> "body"));
        assertTrue(disclosure.mayReadBody(ownRow, target.getId()));
        assertEquals(OwnerContentDisclosure.Decision.visible(),
                disclosure.project(ownRow, target.getId()));

        assertEquals(auditsBefore, ownerAccessAudits(),
                "a subject reading its own partition is not an Agent-owner access");
        assertEquals(noticesBefore, notices());
    }

    @Test
    void metadataOnlyShowsTheRowButNeverRunsTheBodySupplier() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_METADATA_ONLY);
        OwnerContentDisclosure.ResourceFact row = fact(target.getId(), agent.getId(), "memory",
                "memory-metadata");

        assertTrue(disclosure.mayListMetadata(row, owner.getId()));
        OwnerContentDisclosure.Decision projected = disclosure.project(row, owner.getId());
        assertTrue(projected.masked());
        assertFalse(projected.hidden());
        assertEquals("owner_metadata_only", projected.maskedReason());

        AtomicBoolean bodyRead = new AtomicBoolean();
        CpApiException denied = assertThrows(CpApiException.class,
                () -> disclosure.read(row, owner.getId(), () -> {
                    bodyRead.set(true);
                    return "secret body";
                }));
        assertEquals(403, denied.getStatus().value());
        assertEquals("AGENT_OWNER_CONTENT_FORBIDDEN", denied.getCode());
        assertFalse(bodyRead.get(), "the supplier must not run for a metadata-only policy");
        OwnerContentDisclosure.ReadResult<String> masked = disclosure.readOrMask(
                row, owner.getId(), () -> {
                    bodyRead.set(true);
                    return "secret body";
                });
        assertTrue(masked.decision().masked());
        assertEquals("owner_metadata_only", masked.decision().maskedReason());
        assertNull(masked.content());
        assertFalse(bodyRead.get(), "readOrMask must not run the body supplier when masked");
        assertEquals(0, ownerAccessAudits());
        assertEquals(0, notices());
    }

    @Test
    void consentAllowsExactlyOneAuditedReadWithOneNotice() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT);
        OwnerContentDisclosure.ResourceFact row = fact(target.getId(), agent.getId(), "memory",
                "memory-consent");
        consentService.grant(target.getId(), agent.getId(),
                new AgentUserDataConsentService.ConsentRequest("memory", "memory-consent",
                        Instant.now().plusSeconds(3600)));

        // Projection asks the same facts without evidence; it must not consume or write.
        assertTrue(disclosure.mayListMetadata(row, owner.getId()));
        assertTrue(disclosure.mayReadBody(row, owner.getId()));
        assertEquals(0, ownerAccessAudits());
        assertEquals(0, notices());

        OwnerContentDisclosure.ReadResult<String> result =
                disclosure.readOrMask(row, owner.getId(), () -> "body");
        assertFalse(result.decision().masked());
        assertEquals("body", result.content());
        assertEquals(1, ownerAccessAudits());
        assertEquals(1, notices());

        HumanNotificationStore.SecurityAccessRow notice = notifications.securityAccessPage(
                target.getId(), false, null, 10).getFirst();
        assertEquals("memory", notice.resourceType());
        assertEquals("memory-consent", notice.resourceId());
        assertEquals(agent.getId(), notice.agentPrincipalId());
        assertEquals(owner.getId(), notice.actorUserId());
        assertFalse(notice.reason().contains("body"));
    }

    @Test
    void aConsentForOneUserOrResourceCannotReadAnother() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT);
        consentService.grant(target.getId(), agent.getId(),
                new AgentUserDataConsentService.ConsentRequest("memory", "memory-target",
                        Instant.now().plusSeconds(3600)));

        OwnerContentDisclosure.ResourceFact otherUser = fact(other.getId(), agent.getId(),
                "memory", "memory-target");
        AtomicBoolean otherBody = new AtomicBoolean();
        assertThrows(CpApiException.class,
                () -> disclosure.read(otherUser, owner.getId(), () -> {
                    otherBody.set(true);
                    return "other";
                }));
        assertFalse(otherBody.get());

        OwnerContentDisclosure.ResourceFact otherResource = fact(target.getId(), agent.getId(),
                "memory", "memory-other");
        assertThrows(CpApiException.class,
                () -> disclosure.read(otherResource, owner.getId(), () -> "other"));
        assertEquals(0, ownerAccessAudits());
        assertEquals(0, notices());
    }

    @Test
    void resourceTypeCannotBeSwappedAcrossConsumers() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT);
        consentService.grant(target.getId(), agent.getId(),
                new AgentUserDataConsentService.ConsentRequest("calendar_event",
                        "calendar-1", Instant.now().plusSeconds(3600)));

        OwnerContentDisclosure.ResourceFact memoryRow = fact(target.getId(), agent.getId(),
                "memory", "calendar-1");
        assertFalse(disclosure.mayReadBody(memoryRow, owner.getId()));
        assertThrows(CpApiException.class,
                () -> disclosure.read(memoryRow, owner.getId(), () -> "calendar body"));
        assertEquals(0, ownerAccessAudits());
        assertEquals(0, notices());
    }

    @Test
    void breakGlassNeedsAReasonBeforeTheBodyOrEvidence() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_BREAK_GLASS_ONLY);
        OwnerContentDisclosure.ResourceFact row = fact(target.getId(), agent.getId(), "memory",
                "memory-break-glass");

        AtomicBoolean bodyRead = new AtomicBoolean();
        CpApiException missingReason = assertThrows(CpApiException.class,
                () -> disclosure.read(row, owner.getId(), () -> {
                    bodyRead.set(true);
                    return "body";
                }));
        assertEquals("AGENT_OWNER_BREAK_GLASS_REASON_REQUIRED", missingReason.getCode());
        assertFalse(bodyRead.get());
        assertEquals(0, ownerAccessAudits());
        assertEquals(0, notices());
    }

    @Test
    void unknownPolicyFailsClosedEvenForTheOwner() {
        jdbc.execute("""
                ALTER TABLE agent_principals
                DROP CONSTRAINT ck_agent_principals_content_visibility_policy
                """);
        jdbc.update("UPDATE agent_principals SET content_visibility_policy = ? WHERE id = ?",
                "future_policy_shape", agent.getId());
        OwnerContentDisclosure.ResourceFact row = fact(target.getId(), agent.getId(), "memory",
                "memory-unknown-policy");

        CpApiException denied = assertThrows(CpApiException.class,
                () -> disclosure.project(row, owner.getId()));
        assertEquals("OWNER_CONTENT_DISCLOSURE_FORBIDDEN", denied.getCode());
        assertThrows(CpApiException.class,
                () -> disclosure.mayListMetadata(row, owner.getId()));
        assertThrows(CpApiException.class,
                () -> disclosure.mayReadBody(row, owner.getId()));
        assertThrows(CpApiException.class,
                () -> disclosure.read(row, owner.getId(), () -> "body"));
        assertThrows(CpApiException.class,
                () -> disclosure.readOrMask(row, owner.getId(), () -> "body"));
        assertEquals(0, ownerAccessAudits());
        assertEquals(0, notices());
    }

    @Test
    void missingServerFactNeverBecomesAnAllow() {
        OwnerContentDisclosure.ResourceFact missingOwner =
                new OwnerContentDisclosure.ResourceFact(null, agent.getId(), "memory",
                        "memory-missing-owner", null);
        OwnerContentDisclosure.ResourceFact missingAgent =
                new OwnerContentDisclosure.ResourceFact(target.getId(), null, "memory",
                        "memory-missing-agent", null);
        OwnerContentDisclosure.ResourceFact missingType =
                new OwnerContentDisclosure.ResourceFact(target.getId(), agent.getId(), null,
                        "memory-missing-type", null);

        assertThrows(CpApiException.class, () -> disclosure.project(missingOwner, owner.getId()));
        assertThrows(CpApiException.class, () -> disclosure.project(missingAgent, owner.getId()));
        assertThrows(CpApiException.class, () -> disclosure.project(missingType, owner.getId()));
        assertEquals(0, ownerAccessAudits());
        assertEquals(0, notices());
    }

    @Test
    void workspaceAndPrincipalPartitionsStayOutsideOwnerDisclosure() {
        agent.setDataPartition(AgentPrincipal.DATA_PARTITION_WORKSPACE);
        principals.saveAndFlush(agent);
        OwnerContentDisclosure.ResourceFact row = fact(target.getId(), agent.getId(), "memory",
                "memory-workspace");

        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS);
        assertEquals(OwnerContentDisclosure.Decision.notVisible(),
                disclosure.project(row, owner.getId()));

        agent.setDataPartition(AgentPrincipal.DATA_PARTITION_PRINCIPAL);
        principals.saveAndFlush(agent);
        assertEquals(OwnerContentDisclosure.Decision.notVisible(),
                disclosure.project(row, owner.getId()));
        assertEquals(0, ownerAccessAudits());
        assertEquals(0, notices());
    }

    /** Self-proving structural probe for the route -> projection -> disclosure chain. */
    @Test
    void ownerReadRoutesUseTheSingleDisclosureMergePoint() throws IOException {
        assertMethodContains("agent/AgentPrincipalMemoryController.java", "read",
                "ownerContentDisclosure.readOrMask");
        assertMethodContains("scratchpad/ScratchpadController.java", "read",
                "ownerContentDisclosure.readOrMask");
        assertMethodContains("calendar/CalendarController.java", "readOne",
                "ownerRead.readOne");
        assertMethodContains("calendar/CalendarOwnerReadService.java", "readOne",
                "identity.projectSingle");
        assertMethodContains("calendar/CalendarIdentitySupport.java", "projectSingle",
                "ownerDisclosure.readOwnerContent");
        assertMethodContains("calendaraccess/CalendarOwnerDisclosureAdapter.java",
                "readOwnerContent", "disclosure.readOrMask");
    }

    @Test
    void aDirectBodyReturnFailsTheStructuralGate() {
        String bypass = """
                @GetMapping("/{memoryId}")
                public ResponseEntity<?> read(String memoryId) {
                    return ResponseEntity.ok(Map.of("content", row.getContent()));
                }
                """;
        assertFalse(ownerReadMethodUsesDisclosure("read", bypass),
                "a controller returning a body without the disclosure call must turn the gate red");
    }

    private static void assertMethodContains(String relativeFile, String method,
                                             String expectedCall) throws IOException {
        Path source = Path.of("src/main/java/com/cc01cc/p/xihe/cp")
                .resolve(relativeFile);
        String sourceText = Files.readString(source);
        assertTrue(ownerReadMethodUsesDisclosure(method, sourceText),
                relativeFile + "#" + method + " must use the disclosure merge point");
        assertTrue(methodBody(sourceText, method).contains(expectedCall),
                relativeFile + "#" + method + " is missing " + expectedCall);
    }

    private static boolean ownerReadMethodUsesDisclosure(String method, String source) {
        String body = methodBody(source, method);
        return body.contains("readOrMask") || body.contains("readOwnerContent")
                || body.contains("projectSingle") || body.contains("ownerRead.readOne");
    }

    private static String methodBody(String source, String method) {
        int start = source.indexOf(" " + method + "(");
        if (start < 0) {
            return "";
        }
        int open = source.indexOf('{', start);
        if (open < 0) {
            return "";
        }
        int depth = 0;
        for (int index = open; index < source.length(); index++) {
            char current = source.charAt(index);
            if (current == '{') {
                depth++;
            } else if (current == '}' && --depth == 0) {
                return source.substring(start, index + 1);
            }
        }
        return "";
    }

    private OwnerContentDisclosure.ResourceFact fact(UUID userId, UUID principalId,
                                                      String resourceType, String resourceId) {
        return new OwnerContentDisclosure.ResourceFact(userId, principalId, resourceType,
                resourceId, null);
    }

    private void setPolicy(String policy) {
        jdbc.update("UPDATE agent_principals SET content_visibility_policy = ? WHERE id = ?",
                policy, agent.getId());
    }

    private int notices() {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM human_notifications
                WHERE recipient_user_id = ? AND agent_principal_id = ?
                """, Integer.class, target.getId(), agent.getId());
        return count == null ? 0 : count;
    }

    private int ownerAccessAudits() {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_logs
                WHERE user_id = ? AND action = 'agent_owner_data_access'
                """, Integer.class, owner.getId());
        return count == null ? 0 : count;
    }

    private User createUser(String prefix) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        return users.saveAndFlush(new User(prefix + "-" + unique + "@test.local",
                "hash", prefix + "-" + unique));
    }

    private AgentPrincipal createAgent(User agentOwner) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setName("disclosure-agent-" + UUID.randomUUID().toString().substring(0, 8));
        principal.setCreatedByUserId(agentOwner.getId().toString());
        principal.setAgentOwnerUserId(agentOwner.getId());
        principal.setOrigin(AgentPrincipal.ORIGIN_USER);
        return principals.saveAndFlush(principal);
    }
}
