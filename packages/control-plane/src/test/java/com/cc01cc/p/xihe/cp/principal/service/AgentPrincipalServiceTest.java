package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AuthService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.policy.DeclaredAtomAuthority;
import com.cc01cc.p.xihe.cp.policy.GrantDefaultService;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantabilityGuard;
import com.cc01cc.p.xihe.cp.policy.OrgUnitGrantsTestFixture;
import com.cc01cc.p.xihe.cp.policy.PresetGrantMaterializer;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentPrincipalServiceTest {
    private final UUID actor = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private AgentPrincipalRepository principals;
    private WorkspaceAgentRepository bindings;
    private AuthorizationGrantRepository grants;
    private AuthService authService;
    private WorkspaceService workspaceService;
    private GrantIntersectionEvaluator evaluator;
    private AuditLogger audit;
    private AuthzContext authz;
    private com.cc01cc.p.xihe.cp.policy.RequesterAuthority requesterAuthority;
    private com.cc01cc.p.xihe.cp.principal.service.AgentLifecycleService lifecycle;
    private AgentPrincipalService service;
    @BeforeEach
    void setUp() {
        principals = mock(AgentPrincipalRepository.class);
        bindings = mock(WorkspaceAgentRepository.class);
        grants = mock(AuthorizationGrantRepository.class);
        authService = mock(AuthService.class);
        workspaceService = mock(WorkspaceService.class);
        evaluator = mock(GrantIntersectionEvaluator.class);
        audit = mock(AuditLogger.class);
        authz = mock(AuthzContext.class);
        requesterAuthority = mock(com.cc01cc.p.xihe.cp.policy.RequesterAuthority.class);
        when(requesterAuthority.holdsActionAtom(any(java.util.UUID.class), anyString(),
                anyString(), nullable(java.util.UUID.class))).thenReturn(false);
        when(requesterAuthority.holdsActionAtom(any(java.util.UUID.class), anyString(),
                nullable(java.util.UUID.class))).thenReturn(false);
        when(requesterAuthority.holdsActionAtom(any(java.util.UUID.class),
                org.mockito.ArgumentMatchers.eq(
                        com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry.ACTION_AGENT_OWNER_STOP),
                anyString(), nullable(java.util.UUID.class)))
                .thenAnswer(invocation -> {
                    java.util.UUID actorId = invocation.getArgument(0);
                    String resource = invocation.getArgument(2);
                    String prefix = com.cc01cc.p.xihe.cp.policy.ResourceNamespaces.AGENT_PREFIX;
                    if (resource == null || !resource.startsWith(prefix)) {
                        return false;
                    }
                    return principals.findById(java.util.UUID.fromString(
                                    resource.substring(prefix.length())))
                            .map(row -> actorId.equals(row.getAgentOwnerUserId()))
                            .orElse(false);
                });
        when(authService.userExists(any())).thenReturn(true);
        when(workspaceService.isWorkspaceMember(any(), any())).thenReturn(true);
        when(grants.findScopedGrants(any(), any(), any(), any())).thenReturn(List.of());
        when(evaluator.union(any())).thenReturn(Set.of());
        when(evaluator.parse(any())).thenReturn(Set.of());
        when(bindings.findByIdPrincipalId(any())).thenReturn(List.of());
        when(principals.findByIdForUpdate(any()))
                .thenAnswer(invocation -> principals.findById(invocation.getArgument(0)));
        service = service();
        lifecycle = lifecycleFor(service);
        service.setLifecycleCollaborators(lifecycle,
                mock(com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository.class),
                mock(com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository.class),
                mock(com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.class),
                mock(com.cc01cc.p.xihe.cp.chat.ChatRunCancellationService.class),
                mock(com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService.class),
                mock(com.cc01cc.p.xihe.cp.chat.SseEmitterManager.class));
    }
    @Test
    @DisplayName("disable writes exactly one durable audit row and a second disable adds none")
    void disableIsAuditedAndIdempotent() {
        AgentPrincipal principal = createdPrincipal("to-disable");
        when(principals.findById(principal.getId())).thenReturn(Optional.of(principal));
        assertTrue(service.disablePrincipal(actor.toString(), principal.getId()),
                "first disable changes the state");
        assertNotNull(principal.getDisabledAt(), "disabled_at is the state source: non-NULL = disabled");
        verify(audit, times(1)).recordDurableChange(eq(actor.toString()), isNull(),
                eq("agent_principal_disabled"), eq("agent_principal"), eq(principal.getId().toString()),
                anyString());
        assertFalse(service.disablePrincipal(actor.toString(), principal.getId()),
                "an already-disabled row answers false (idempotent, no error)");
        verify(audit, times(1)).recordDurableChange(anyString(), any(), eq("agent_principal_disabled"),
                anyString(), anyString(), anyString());
    }
    @Test
    @DisplayName("enable clears disabled_at, writes agent_principal_enabled, and is idempotent")
    void enableClearsStateAndIsAuditedSymmetricToDisable() {
        AgentPrincipal principal = createdPrincipal("to-enable");
        principal.setDisabledAt(Instant.now().minusSeconds(60));
        when(principals.findById(principal.getId())).thenReturn(Optional.of(principal));
        assertTrue(service.enablePrincipal(actor.toString(), principal.getId()),
                "enable revives a disabled principal");
        assertNull(principal.getDisabledAt(), "NULL is the active state; no second status column exists");
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(audit, times(1)).recordDurableChange(eq(actor.toString()), isNull(),
                eq("agent_principal_enabled"), eq("agent_principal"), eq(principal.getId().toString()),
                detail.capture());
        assertTrue(detail.getValue().contains("enabledAt"),
                "the enable audit row carries its own timestamp field");
        assertFalse(service.enablePrincipal(actor.toString(), principal.getId()),
                "an already-active row answers false (idempotent)");
        verify(audit, times(1)).recordDurableChange(anyString(), any(), eq("agent_principal_enabled"),
                anyString(), anyString(), anyString());
        verify(audit, never()).recordDurableChange(anyString(), any(), eq("agent_principal_disabled"),
                anyString(), anyString(), anyString());
    }
    @Test
    @DisplayName("the run-admission entry refuses a disabled principal and admits it again after enable")
    void admissionRefusesWhenDisabledAndPassesAfterEnable() {
        AgentPrincipal principal = createdPrincipal("admission");
        when(principals.findById(principal.getId())).thenReturn(Optional.of(principal));
        when(bindings.findById(any())).thenReturn(Optional.of(new WorkspaceAgent(
                principal.getId().toString(), workspaceId.toString(), new ObjectMapper().createArrayNode())));
        service.disablePrincipal(actor.toString(), principal.getId());
        CpApiException refused = assertThrows(CpApiException.class,
                () -> service.requireActiveWorkspaceBinding(principal.getId().toString(),
                        workspaceId.toString()));
        assertEquals(HttpStatus.CONFLICT, refused.getStatus(),
                "a disabled principal is a state conflict, not a permission problem");
        assertEquals("AGENT_PRINCIPAL_DISABLED", refused.getCode());
        service.enablePrincipal(actor.toString(), principal.getId());
        assertDoesNotThrow(() -> service.requireActiveWorkspaceBinding(principal.getId().toString(),
                        workspaceId.toString()),
                "after enable the same admission entry passes again (counter-proof 4)");
    }
    @Test
    @DisplayName("disabling principal A leaves sibling B in the same workspace admitted and unchanged")
    void disablingOnePrincipalDoesNotAffectItsSibling() {
        AgentPrincipal agentA = createdPrincipal("agent-a");
        AgentPrincipal agentB = createdPrincipal("agent-b");
        when(principals.findById(agentA.getId())).thenReturn(Optional.of(agentA));
        when(principals.findById(agentB.getId())).thenReturn(Optional.of(agentB));
        when(bindings.findById(any())).thenReturn(Optional.of(new WorkspaceAgent(
                agentA.getId().toString(), workspaceId.toString(), new ObjectMapper().createArrayNode())));
        service.disablePrincipal(actor.toString(), agentA.getId());
        assertNotNull(agentA.getDisabledAt(), "A is disabled");
        assertNull(agentB.getDisabledAt(), "B's state is untouched");
        assertDoesNotThrow(() -> service.requireActiveWorkspaceBinding(agentB.getId().toString(),
                        workspaceId.toString()),
                "B keeps passing the very admission gate A now fails (no collateral damage)");
        verify(audit, times(1)).recordDurableChange(anyString(), any(), eq("agent_principal_disabled"),
                anyString(), eq(agentA.getId().toString()), anyString());
        verify(audit, never()).recordDurableChange(anyString(), any(), eq("agent_principal_disabled"),
                anyString(), eq(agentB.getId().toString()), anyString());
    }
    @Test
    @DisplayName("enable reuses the disable/PATCH authority union: an outsider is refused")
    void enableRequiresTheSameAuthorityAsDisable() {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.randomUUID());
        principal.setId(UUID.randomUUID());
        principal.setName("someone-elses-agent");
        principal.setCreatedByUserId(UUID.randomUUID().toString());
        principal.setDisabledAt(Instant.now().minusSeconds(30));
        when(principals.findById(principal.getId())).thenReturn(Optional.of(principal));
        when(requesterAuthority.holdsActionAtom(any(java.util.UUID.class), anyString(),
                anyString(), nullable(java.util.UUID.class))).thenReturn(false);
        CpApiException refused = assertThrows(CpApiException.class,
                () -> service.enablePrincipal(actor.toString(), principal.getId()));
        assertEquals(HttpStatus.FORBIDDEN, refused.getStatus());
        assertEquals("AGENT_LIFECYCLE_FORBIDDEN", refused.getCode());
        assertNotNull(principal.getDisabledAt(), "a refused enable must not change the row");
    }
    @Test
    @DisplayName("enable on an unknown principal answers the same 404 disable answers")
    void enableOnUnknownPrincipalIs404() {
        UUID unknown = UUID.randomUUID();
        when(principals.findById(unknown)).thenReturn(Optional.empty());
        CpApiException notFound = assertThrows(CpApiException.class,
                () -> service.enablePrincipal(actor.toString(), unknown));
        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatus());
        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", notFound.getCode());
    }
    @Test
    @DisplayName("delegation consent: owner may write it and one durable audit row is written")
    void ownerWritesDelegationConsentWithDurableAudit() {
        AgentPrincipal principal = createdPrincipal("delegation-consent-owner");
        when(principals.findById(principal.getId())).thenReturn(Optional.of(principal));
        AgentPrincipalService.PrincipalSettings settings = service.applyPrincipalSettings(
                actor.toString(), principal.getId(), consentPatch(false));
        assertFalse(settings.acceptsDelegation());
        assertFalse(principal.isAcceptsDelegation());
        verify(audit, times(1)).recordDurableChange(eq(actor.toString()), isNull(),
                eq("agent_principal_delegation_consent_updated"), eq("agent_principal"),
                eq(principal.getId().toString()), anyString());
    }
    @Test
    @DisplayName("delegation consent: instance manager may write it and one durable audit row is written")
    void instanceManagerWritesDelegationConsentWithDurableAudit() {
        AgentPrincipal principal = createdPrincipal("delegation-consent-admin");
        UUID administrator = UUID.randomUUID();
        principal.setAgentOwnerUserId(UUID.randomUUID());
        principal.setCreatedByUserId(UUID.randomUUID().toString());
        when(principals.findById(principal.getId())).thenReturn(Optional.of(principal));
        when(requesterAuthority.holdsActionAtom(eq(administrator),
                eq(com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS),
                isNull())).thenReturn(true);
        AgentPrincipalService.PrincipalSettings settings = service(requesterAuthority)
                .applyPrincipalSettings(
                administrator.toString(), principal.getId(), consentPatch(false));
        assertFalse(settings.acceptsDelegation());
        assertFalse(principal.isAcceptsDelegation());
        verify(audit, times(1)).recordDurableChange(eq(administrator.toString()), isNull(),
                eq("agent_principal_delegation_consent_updated"), eq("agent_principal"),
                eq(principal.getId().toString()), anyString());
    }
    @Test
    @DisplayName("delegation consent: ordinary member and the Agent itself are refused without writing")
    void nonOwnerCannotWriteDelegationConsent() {
        AgentPrincipal principal = createdPrincipal("delegation-consent-non-owner");
        principal.setAgentOwnerUserId(UUID.randomUUID());
        principal.setCreatedByUserId(UUID.randomUUID().toString());
        when(principals.findById(principal.getId())).thenReturn(Optional.of(principal));
        CpApiException memberRefused = assertThrows(CpApiException.class,
                () -> service.applyPrincipalSettings(UUID.randomUUID().toString(), principal.getId(),
                        consentPatch(false)));
        assertEquals(HttpStatus.FORBIDDEN, memberRefused.getStatus());
        assertEquals("AGENT_PRINCIPAL_MANAGE_FORBIDDEN", memberRefused.getCode());
        assertTrue(principal.isAcceptsDelegation());
        CpApiException agentRefused = assertThrows(CpApiException.class,
                () -> service.applyPrincipalSettings(principal.getId().toString(), principal.getId(),
                        consentPatch(false)));
        assertEquals(HttpStatus.FORBIDDEN, agentRefused.getStatus());
        assertEquals("AGENT_PRINCIPAL_MANAGE_FORBIDDEN", agentRefused.getCode());
        assertTrue(principal.isAcceptsDelegation());
        verify(audit, never()).recordDurableChange(anyString(), any(),
                eq("agent_principal_delegation_consent_updated"), anyString(), anyString(), anyString());
    }
    private static AgentPrincipalService.PrincipalSettingsPatch consentPatch(boolean accepts) {
        return new AgentPrincipalService.PrincipalSettingsPatch(
                null, false, null, false, null, false,
                null, false, null, false, null, false, null, false, accepts);
    }
    private AgentPrincipal createdPrincipal(String name) {
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(actor);
        principal.setId(UUID.randomUUID());
        principal.setName(name);
        principal.setCreatedByUserId(actor.toString());
        principal.setAgentOwnerUserId(actor);
        return principal;
    }
    private com.cc01cc.p.xihe.cp.principal.service.AgentLifecycleService lifecycleFor(
            AgentPrincipalService ownerService) {
        com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository runs =
                mock(com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository.class);
        com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository participants =
                mock(com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository.class);
        com.cc01cc.p.xihe.cp.auth.AgentRunTokenService tokens =
                mock(com.cc01cc.p.xihe.cp.auth.AgentRunTokenService.class);
        com.cc01cc.p.xihe.cp.chat.ChatRunCancellationService cancellations =
                mock(com.cc01cc.p.xihe.cp.chat.ChatRunCancellationService.class);
        com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService wakes =
                mock(com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService.class);
        com.cc01cc.p.xihe.cp.chat.SseEmitterManager sse =
                mock(com.cc01cc.p.xihe.cp.chat.SseEmitterManager.class);
        com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository scheduledTasks =
                mock(com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository.class);
        com.cc01cc.p.xihe.cp.trigger.TriggerDeliveryStore triggerDeliveries =
                mock(com.cc01cc.p.xihe.cp.trigger.TriggerDeliveryStore.class);
        com.cc01cc.p.xihe.cp.scheduled.CalendarReminderProjectionService calendarReminders =
                mock(com.cc01cc.p.xihe.cp.scheduled.CalendarReminderProjectionService.class);
        com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrenceLookup.AgentCreatedEvents
                calendarEvents = mock(
                        com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrenceLookup
                                .AgentCreatedEvents.class);
        when(runs.findByAgentPrincipalIdAndStatusIn(any(), any())).thenReturn(List.of());
        when(participants.findByPrincipalKindAndPrincipalId(any(), any())).thenReturn(List.of());
        when(scheduledTasks.findByAgentPrincipalIdAndStatusIn(any(), any())).thenReturn(List.of());
        when(calendarEvents.liveEventIdsCreatedByAgent(any())).thenReturn(List.of());
        return new com.cc01cc.p.xihe.cp.principal.service.AgentLifecycleService(
                principals, runs, participants,
                mock(com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository.class),
                tokens, cancellations, wakes, scheduledTasks,
                triggerDeliveries, calendarReminders, calendarEvents, sse, authz,
                requesterAuthority, audit, new ObjectMapper(),
                mock(org.springframework.transaction.PlatformTransactionManager.class));
    }
    private AgentPrincipalService service() {
        return service(new DeclaredAtomAuthority());
    }
    private AgentPrincipalService service(
            com.cc01cc.p.xihe.cp.policy.RequesterAuthority authority) {
        GrantPresetRepository roles = mock(GrantPresetRepository.class);
        GrantPreset fixtureRole = new GrantPreset(UUID.randomUUID(), "USER", "User", "fixture", true);
        when(roles.findByName(any())).thenReturn(Optional.of(fixtureRole));
        when(roles.findById(any())).thenReturn(Optional.of(fixtureRole));
        when(roles.findByIdForUpdate(any())).thenReturn(Optional.of(fixtureRole));
        return new AgentPrincipalService(principals, grants, authService, workspaceService,
                mock(GrantDefaultService.class), bindings, evaluator, audit, new ObjectMapper(),
                mock(AgentTemplateService.class), authz,
                mock(GrantPresetBindingRepository.class), roles,
                mock(GrantPresetAtomRepository.class), mock(PresetGrantMaterializer.class),
                authority, mock(GrantabilityGuard.class),
                mock(InstanceOwnerRepository.class), OrgUnitGrantsTestFixture.withoutRows(),
                AgentPrincipalTestSupport.ownerResolver(),
                new com.cc01cc.p.xihe.cp.principal.service.AgentAvailabilityGuard(principals, bindings,
                        mock(GrantPresetBindingRepository.class)),
                mock(com.cc01cc.p.xihe.cp.calendar.CalendarIdentitySupport.class));
    }
}
