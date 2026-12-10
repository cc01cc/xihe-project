package com.cc01cc.p.xihe.cp.auth.service;


import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.policy.AccessScope;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.SystemGrantPresetCatalog;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MULTIUSER-001: lifecycle and quota rules on real PostgreSQL through the production services.
 *
 * <p>The V247 trigger is part of the fixture truth: every Agent has an ACTIVE human owner. An
 * account delete therefore has to transfer ownership before it writes {@code users}, otherwise the
 * database would answer with a raw FK error. These tests assert the business code instead.</p>
 */
class UserLifecycleIntegrationTest extends AbstractIntegrationTest {

    @Autowired private UserLifecycleService lifecycle;
    @Autowired private UserRepository users;
    @Autowired private AgentPrincipalRepository principals;
    @Autowired private GrantPresetRepository presets;
    @Autowired private GrantPresetBindingRepository bindings;
    @Autowired private PresetGrantMaterializer materializer;
    @Autowired private WorkspaceMembershipService memberships;
    @Autowired private WorkspaceFixture workspaces;
    @Autowired private com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository workspaceAgents;
    @Autowired private ChatRunRepository chatRuns;
    @Autowired private SessionRepository sessions;
    @Autowired private SessionParticipantRepository sessionParticipants;
    @Autowired private ScheduledTaskRepository scheduledTasks;
    @Autowired private AgentRunTokenService runTokens;
    @Autowired private JdbcTemplate jdbc;

    private UUID actor;
    private UUID target;

    @BeforeEach
    void fixture() {
        jdbc.update("DELETE FROM grant_preset_bindings WHERE scope_type = 'instance'");
        jdbc.update("UPDATE instance_owner SET owner_user_id = NULL, assigned_at = NULL, assigned_by = NULL");
        actor = saveHuman("actor");
        target = saveHuman("target");
    }

    @AfterEach
    void clear() {
        jdbc.update("DELETE FROM grant_preset_bindings WHERE subject_id IN (?, ?)", actor, target);
    }

    @Test
    void orgRemovalCannotBypassTheInstanceOwnerGuard() {
        jdbc.update("UPDATE instance_owner SET owner_user_id = ?, assigned_at = now() WHERE id = 1", target);
        grantInstanceRole(actor, SystemGrantPresetCatalog.SUPER_ADMIN);

        CpApiException refused = assertThrows(CpApiException.class,
                () -> lifecycle.deactivateForOrgRemoval(actor.toString(), target));

        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertEquals("INSTANCE_OWNER_PROTECTED", refused.getCode());
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL",
                Integer.class, target), "the refused org-door call must not disable the owner");
    }

    @Test
    void lastAdminGuardAppliesToTheOrgDoorToo() {
        grantInstanceRole(target, SystemGrantPresetCatalog.ADMIN);
        // The actor is deliberately not an instance administrator: through the HTTP door a
        // last-admin removal is unreachable (the caller is an administrator, so removing another
        // one still leaves the caller). This direct-service probe exercises the guard branch.
        jdbc.update("DELETE FROM grant_preset_bindings WHERE subject_type = 'user'"
                + " AND subject_id = ? AND scope_type = 'instance'", actor);

        CpApiException refused = assertThrows(CpApiException.class,
                () -> lifecycle.deactivateForOrgRemoval(actor.toString(), target));

        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertEquals("LAST_ADMIN", refused.getCode());
    }

    @Test
    void workspaceOwnerMustTransferAndTheRefusalCarriesTheBlockingWorkspace() {
        UUID workspaceId = workspaces.createOwnedWorkspace("lifecycle", target.toString()).getId();

        CpApiException refused = assertThrows(CpApiException.class,
                () -> lifecycle.softDelete(actor.toString(), target));

        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertEquals("WORKSPACE_OWNER_MUST_TRANSFER", refused.getCode());
        assertEquals(List.of(workspaceId), refused.getExtra().get("workspaceIds"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL",
                Integer.class, target), "a refused delete must not write the terminal columns");
    }

    @Test
    void afterWorkspaceTransferTheAccountCanBeDeletedAndLeavesNoOwner() {
        UUID workspaceId = workspaces.createOwnedWorkspace("lifecycle", target.toString()).getId();
        assertTrue(memberships.members(workspaceId).stream()
                .anyMatch(member -> member.userId().equals(target)));

        workspaces.bindWorkspaceRole(workspaceId, actor, WorkspaceRole.OWNER);
        workspaces.unbindWorkspaceRole(workspaceId, target);
        assertEquals(actor, memberships.ownerOf(workspaceId).orElseThrow());

        lifecycle.softDelete(actor.toString(), target);

        assertFalse(memberships.members(workspaceId).stream()
                .anyMatch(member -> member.userId().equals(target)));
        assertEquals(1, memberships.countOwners(workspaceId));
        assertEquals(actor, memberships.ownerOf(workspaceId).orElseThrow());
    }

    @Test
    void anOwnedWorkspaceAgentBlocksDeletionUntilOwnershipIsTransferred() {
        AgentPrincipal agent = new AgentPrincipal();
        agent.setName("agent-" + UUID.randomUUID());
        agent.setCreatedByUserId(target.toString());
        agent.setAgentOwnerUserId(target);
        UUID agentId = principals.saveAndFlush(agent).getId();
        // Keep workspace ownership out of the fixture: the workspace-owner guard precedes the
        // Agent-owner guard, and this case is specifically about the latter.
        UUID workspaceId = workspaces.createOwnedWorkspace("lifecycle", actor.toString()).getId();
        var binding = new com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent(
                agentId.toString(), workspaceId.toString(),
                tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode());
        workspaceAgents.saveAndFlush(binding);

        CpApiException refused = assertThrows(CpApiException.class,
                () -> lifecycle.softDelete(actor.toString(), target));

        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertEquals("AGENT_OWNER_MUST_TRANSFER", refused.getCode());
        AgentPrincipal saved = principals.findById(agentId).orElseThrow();
        assertFalse(saved.getDisabledAt() != null, "a refused lifecycle call must not disable the Agent");
        assertEquals(target, saved.getAgentOwnerUserId());

        // A second human is required by V247's owner trigger; the actor alone is the deleting admin,
        // not necessarily an Agent Owner, so the fixture transfers to a fresh ACTIVE account.
        UUID replacement = saveHuman("replacement");
        saved.setAgentOwnerUserId(replacement);
        principals.saveAndFlush(saved);
        lifecycle.softDelete(actor.toString(), target);
        assertNotNull(principals.findById(agentId).orElseThrow().getAgentOwnerUserId(),
                "after the explicit transfer the Agent keeps a usable owner");
    }

    @Test
    void personalAgentIsDisabledInTheSameTransactionAsTheAccount() {
        AgentPrincipal personal = new AgentPrincipal();
        personal.setName("personal-" + UUID.randomUUID());
        personal.setCreatedByUserId(target.toString());
        personal.setAgentOwnerUserId(target);
        UUID personalId = principals.saveAndFlush(personal).getId();

        lifecycle.softDelete(actor.toString(), target);

        AgentPrincipal saved = principals.findById(personalId).orElseThrow();
        assertNotNull(saved.getDisabledAt(), "the personal Agent is disabled with its creator account");
        assertEquals(actor, saved.getAgentOwnerUserId(), "the owner is replaced before disabling");
    }

    @Test
    void accountDisableUsesTheAgentLifecycleWriterAndLeavesWorkspaceAgentsAlone() {
        UUID workspaceId = workspaces.createOwnedWorkspace("lifecycle", actor.toString()).getId();

        AgentPrincipal personal = personalAgent(target, "personal");
        UUID personalId = personal.getId();
        Session personalSession = newSession(workspaceId, target);
        bindAgentParticipant(personalSession, personalId);
        ChatRun personalRun = newRunningRun(personalSession, target, personalId);
        AgentRunTokenService.IssuedToken personalToken = runTokens.issue(personalRun.getId(),
                UUID.fromString(personalRun.getSessionId()), workspaceId, personalId,
                AgentRunTokenService.ISSUER_DISPATCH);
        assertEquals(AgentRunTokenService.Status.VALID, runTokens.verify(personalToken.token()).status());

        ScheduledTask scheduled = ScheduledTask.create();
        scheduled.setWorkspaceId(workspaceId);
        scheduled.setUserId(target);
        scheduled.setAgentPrincipalId(personalId);
        scheduled.setTriggerKind(ScheduledTask.TRIGGER_INTERVAL);
        scheduled.setIntervalSeconds(60);
        scheduled.setTimezone("UTC");
        scheduled.setTargetKind(ScheduledTask.TARGET_PARTICIPANT_WAKE);
        scheduled.setTargetSessionId(personalSession.getId());
        scheduled.setPayload(JsonNodeFactory.instance.objectNode()
                .put("participantId", personalId.toString()));
        scheduled.setStatus(ScheduledTask.STATUS_SCHEDULED);
        scheduled.setEnabled(true);
        scheduled.setOrigin(ScheduledTask.ORIGIN_SYSTEM);
        scheduled.setNextFireAt(Instant.now().minusSeconds(30));
        scheduledTasks.saveAndFlush(scheduled);

        AgentPrincipal workspaceScoped = new AgentPrincipal();
        workspaceScoped.setName("workspace-scoped-" + UUID.randomUUID());
        workspaceScoped.setCreatedByUserId(target.toString());
        workspaceScoped.setAgentOwnerUserId(actor);
        UUID workspaceScopedId = principals.saveAndFlush(workspaceScoped).getId();
        workspaceAgents.saveAndFlush(new WorkspaceAgent(workspaceScopedId.toString(),
                workspaceId.toString(), new ObjectMapper().createArrayNode()));
        Session workspaceSession = newSession(workspaceId, target);
        bindAgentParticipant(workspaceSession, workspaceScopedId);
        ChatRun workspaceRun = newRunningRun(workspaceSession, target, workspaceScopedId);
        AgentRunTokenService.IssuedToken workspaceToken = runTokens.issue(workspaceRun.getId(),
                UUID.fromString(workspaceRun.getSessionId()), workspaceId, workspaceScopedId,
                AgentRunTokenService.ISSUER_DISPATCH);

        lifecycle.changeStatus(actor.toString(), target, UserStatus.DISABLED);

        assertEquals(AgentRunTokenService.Status.REVOKED,
                runTokens.verify(personalToken.token()).status(),
                "the personal Agent's live run token is revoked by the account disable");
        assertEquals("cancelled",
                chatRuns.findById(personalRun.getId()).orElseThrow().getStatus(),
                "the personal Agent's in-flight run reaches the cancel terminal state");
        ScheduledTask cancelled = scheduledTasks.findById(scheduled.getId()).orElseThrow();
        assertEquals(ScheduledTask.STATUS_CANCELLED, cancelled.getStatus());
        assertFalse(cancelled.isEnabled(), "a cancelled wake time source is never scanned again");
        assertFalse(scheduledTasks.findDueEnabled(Instant.now()).stream()
                        .anyMatch(row -> row.getId().equals(scheduled.getId())),
                "the disabled account's wake row cannot produce another run");

        assertEquals(AgentRunTokenService.Status.VALID,
                runTokens.verify(workspaceToken.token()).status(),
                "workspace-scoped Agents keep their own lifecycle");
        assertEquals("running",
                chatRuns.findById(workspaceRun.getId()).orElseThrow().getStatus());
        assertNull(principals.findById(workspaceScopedId).orElseThrow().getDisabledAt(),
                "a workspace Agent owned by another human is not part of the personal cascade");
    }

    private AgentPrincipal personalAgent(UUID creatorAndOwner, String prefix) {
        AgentPrincipal agent = new AgentPrincipal();
        agent.setName(prefix + "-" + UUID.randomUUID());
        agent.setCreatedByUserId(creatorAndOwner.toString());
        agent.setAgentOwnerUserId(creatorAndOwner);
        return principals.saveAndFlush(agent);
    }

    private Session newSession(UUID workspaceId, UUID owner) {
        Session session = new Session(workspaceId.toString(), owner.toString(),
                "lifecycle-" + UUID.randomUUID());
        session.setId(UUID.randomUUID());
        session.setConfigSnapshot(new ObjectMapper().createObjectNode());
        return sessions.saveAndFlush(session);
    }

    private void bindAgentParticipant(Session session, UUID agentPrincipalId) {
        SessionParticipant participant = new SessionParticipant(session.getId(),
                SessionParticipant.KIND_AGENT, agentPrincipalId, SessionParticipant.ROLE_MEMBER, 10,
                SessionParticipant.WAKE_ALL_MESSAGES, SessionParticipant.RESPOND_ALWAYS);
        participant.setDeliveryDefaults(new String[] {SessionParticipant.DELIVERY_TO});
        sessionParticipants.saveAndFlush(participant);
    }

    private ChatRun newRunningRun(Session session, UUID owner, UUID agentPrincipalId) {
        UUID runId = UUID.randomUUID();
        ChatRun run = new ChatRun(runId.toString(), session.getId().toString(), owner.toString(),
                session.getWorkspaceId(), "idem-" + runId, "0".repeat(64), "openai",
                "gpt-test", "none", "running");
        run.setAgentPrincipalId(agentPrincipalId);
        return chatRuns.saveAndFlush(run);
    }

    private UUID saveHuman(String suffix) {
        User user = users.saveAndFlush(new User(
                suffix + "-" + UUID.randomUUID() + "@lifecycle.test", "hash", suffix));
        return user.getId();
    }

    private void grantInstanceRole(UUID userId, String roleName) {
        UUID roleId = presets.findByName(roleName).orElseThrow().getId();
        bindings.saveAndFlush(new GrantPresetBinding(roleId, "user", userId,
                AccessScope.INSTANCE, null, userId));
        materializer.materializeSubject("user", userId, userId, null);
    }
}
