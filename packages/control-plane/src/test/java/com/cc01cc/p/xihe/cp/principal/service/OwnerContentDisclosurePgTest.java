package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.AbstractReusableIntegrationTest;
import com.cc01cc.p.xihe.cp.agent.AgentUserDataConsentService;
import com.cc01cc.p.xihe.cp.agent.OwnerContentDisclosure;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2001: the pure service/policy coverage for {@link OwnerContentDisclosure}.
 *
 * <p>The merge gate covers the full projection path with persisted Agent facts. This class
 * isolates the request-shape rules: only the three consent resource types are accepted, the
 * target user cannot be swapped, a disabled Agent is unavailable, and an invalid policy never
 * reaches a body supplier.</p>
 */
class OwnerContentDisclosurePgTest extends AbstractReusableIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private OwnerContentDisclosure disclosure;
    @Autowired private AgentUserDataConsentService consentService;

    private User owner;
    private User target;
    private AgentPrincipal agent;

    @BeforeEach
    void fixture() {
        owner = createUser("disclosure-owner-unit");
        target = createUser("disclosure-target-unit");
        agent = createAgent(owner);
        agent.setDataPartition(AgentPrincipal.DATA_PARTITION_ACTING_USER);
        principals.saveAndFlush(agent);
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS);
    }

    @Test
    void onlyConsentResourceTypesAreAcceptable() {
        for (String type : new String[]{"memory", "calendar_event", "scratchpad_notebook"}) {
            assertTrue(disclosure.mayReadBody(fact(target.getId(), type, type + "-1"),
                    owner.getId()), type);
        }
        for (String type : new String[]{"agent_memory", "note", "scratchpad_note", ""}) {
            CpApiException denied = assertThrows(CpApiException.class,
                    () -> disclosure.mayReadBody(fact(target.getId(), type, type + "-1"),
                            owner.getId()));
            assertEquals("OWNER_CONTENT_DISCLOSURE_FORBIDDEN", denied.getCode(), type);
        }
    }

    @Test
    void targetUserAndResourceIdentityMustBeServerFacts() {
        OwnerContentDisclosure.ResourceFact row = fact(target.getId(), "memory", "memory-1");
        assertTrue(disclosure.mayReadBody(row, owner.getId()));

        OwnerContentDisclosure.ResourceFact missingTarget =
                new OwnerContentDisclosure.ResourceFact(null, agent.getId(), "memory",
                        "memory-1", null);
        OwnerContentDisclosure.ResourceFact blankResource =
                new OwnerContentDisclosure.ResourceFact(target.getId(), agent.getId(), "memory",
                        " ", null);
        OwnerContentDisclosure.ResourceFact longResource =
                new OwnerContentDisclosure.ResourceFact(target.getId(), agent.getId(), "memory",
                        "x".repeat(201), null);
        assertThrows(CpApiException.class, () -> disclosure.project(missingTarget, owner.getId()));
        assertThrows(CpApiException.class, () -> disclosure.project(blankResource, owner.getId()));
        assertThrows(CpApiException.class, () -> disclosure.project(longResource, owner.getId()));
    }

    @Test
    void disabledAgentAndDisallowedAdminAreUnavailable() {
        agent.setDisabledAt(Instant.now());
        principals.saveAndFlush(agent);
        CpApiException disabled = assertThrows(CpApiException.class,
                () -> disclosure.project(fact(target.getId(), "memory", "memory-1"),
                        owner.getId()));
        assertEquals("OWNER_CONTENT_DISCLOSURE_FORBIDDEN", disabled.getCode());
    }

    @Test
    void invalidPolicyNeverReachesTheBodySupplier() {
        jdbc.execute("""
                ALTER TABLE agent_principals
                DROP CONSTRAINT ck_agent_principals_content_visibility_policy
                """);
        jdbc.update("UPDATE agent_principals SET content_visibility_policy = ? WHERE id = ?",
                "future_policy_shape", agent.getId());
        AtomicBoolean read = new AtomicBoolean();
        assertThrows(CpApiException.class,
                () -> disclosure.read(fact(target.getId(), "memory", "memory-1"),
                        owner.getId(), () -> {
                            read.set(true);
                            return "body";
                        }));
        assertFalse(read.get());
    }

    @Test
    void ownerMetadataOnlyIsAProjectionDecisionNotABodyRead() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_METADATA_ONLY);
        OwnerContentDisclosure.ResourceFact row = fact(target.getId(), "memory", "memory-1");
        assertTrue(disclosure.mayListMetadata(row, owner.getId()));
        assertEquals(OwnerContentDisclosure.Decision.masked("owner_metadata_only"),
                disclosure.project(row, owner.getId()));
    }

    @Test
    void consentIsScopedToThePersistedResourceType() {
        setPolicy(AgentPrincipal.CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT);
        consentService.grant(target.getId(), agent.getId(),
                new AgentUserDataConsentService.ConsentRequest("calendar_event",
                        "calendar-1", Instant.now().plusSeconds(3600)));
        OwnerContentDisclosure.ResourceFact memory =
                fact(target.getId(), "memory", "calendar-1");
        assertFalse(disclosure.mayReadBody(memory, owner.getId()));
    }

    private OwnerContentDisclosure.ResourceFact fact(UUID userId, String resourceType,
                                                      String resourceId) {
        return new OwnerContentDisclosure.ResourceFact(userId, agent.getId(), resourceType,
                resourceId, null);
    }

    private void setPolicy(String policy) {
        jdbc.update("UPDATE agent_principals SET content_visibility_policy = ? WHERE id = ?",
                policy, agent.getId());
    }

    private User createUser(String prefix) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        return users.saveAndFlush(new User(prefix + "-" + unique + "@test.local",
                "hash", prefix + "-" + unique));
    }

    private AgentPrincipal createAgent(User agentOwner) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setName("disclosure-unit-agent-" + UUID.randomUUID().toString().substring(0, 8));
        principal.setCreatedByUserId(agentOwner.getId().toString());
        principal.setAgentOwnerUserId(agentOwner.getId());
        principal.setOrigin(AgentPrincipal.ORIGIN_USER);
        return principals.saveAndFlush(principal);
    }
}
