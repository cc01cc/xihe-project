package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.InstanceOwner;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.repository.InstanceOwnerRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentOwnerResolverTest {

    private final AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final InstanceOwnerRepository owners = mock(InstanceOwnerRepository.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final AuthzContext authz = mock(AuthzContext.class);
    private final AgentOwnerResolver resolver = new AgentOwnerResolver(
            principals, users, jdbc, owners, audit, new ObjectMapper(), authz);

    @Test
    void creatorWhoIsAnActiveHumanWinsBeforeAnyFallback() {
        UUID creator = UUID.randomUUID();
        when(users.findUsableHumanById(creator)).thenReturn(Optional.of(user(creator)));

        assertEquals(creator, resolver.resolveForCreation(creator, UUID.randomUUID()));
        verify(jdbc, never()).query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any());
    }

    @Test
    void aNonHumanOrDisabledCreatorFallsToTheNearestActiveOrgParent() {
        UUID creator = UUID.randomUUID();
        UUID parent = UUID.randomUUID();
        when(users.findUsableHumanById(creator)).thenReturn(Optional.empty());
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any()))
                .thenReturn(List.of(parent));
        when(users.findUsableHumanById(parent)).thenReturn(Optional.of(user(parent)));

        assertEquals(parent, resolver.resolveForCreation(creator, null));
    }

    @Test
    void noActiveHumanAnywhereRefusesCreation() {
        when(users.findUsableHumanById(any())).thenReturn(Optional.empty());
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any()))
                .thenReturn(List.of());
        when(owners.findById(InstanceOwner.SINGLETON_ID)).thenReturn(Optional.empty());

        var refused = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> resolver.resolveForCreation(UUID.randomUUID(), UUID.randomUUID()));
        assertEquals("AGENT_OWNER_UNRESOLVED", refused.getCode());
    }

    @Test
    void onlyInstanceSuperMayTransferAndTheOldOwnerCannotBeReusedAsTheNewOne() {
        UUID actor = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        UUID newOwner = UUID.randomUUID();
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(principalId);
        principal.setAgentOwnerUserId(UUID.randomUUID());
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));
        when(users.findUsableHumanById(newOwner)).thenReturn(Optional.of(user(newOwner)));

        var refused = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> resolver.transfer(actor, principalId, newOwner));
        assertEquals("AGENT_OWNER_TRANSFER_FORBIDDEN", refused.getCode());

        when(authz.isInstanceSuper(actor)).thenReturn(true);
        when(principals.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
        AgentPrincipal saved = resolver.transfer(actor, principalId, newOwner);
        assertEquals(newOwner, saved.getAgentOwnerUserId());
        verify(audit).recordDurableChange(org.mockito.ArgumentMatchers.eq(actor.toString()),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("agent_ownership_transferred"),
                org.mockito.ArgumentMatchers.eq("agent_principal"),
                org.mockito.ArgumentMatchers.eq(principalId.toString()),
                org.mockito.ArgumentMatchers.anyString());
        assertTrue(saved.getAgentOwnerUserId().equals(newOwner),
                "the transfer persists the resolved active human owner");
        verify(principals).saveAndFlush(principal);
    }

    @Test
    void transferRefusesANonActiveTargetOrSelfOwnership() {
        UUID actor = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        UUID disabledTarget = UUID.randomUUID();
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(principalId);
        when(authz.isInstanceSuper(actor)).thenReturn(true);
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));
        when(users.findUsableHumanById(disabledTarget)).thenReturn(Optional.empty());

        var refused = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> resolver.transfer(actor, principalId, disabledTarget));
        assertEquals("AGENT_OWNER_INVALID", refused.getCode());

        var selfRefused = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> resolver.transfer(actor, principalId, principalId));
        assertEquals("AGENT_OWNER_INVALID", selfRefused.getCode());
    }

    private static User user(UUID id) {
        User user = new User();
        user.setId(id);
        user.setStatus(com.cc01cc.p.xihe.cp.auth.entity.UserStatus.ACTIVE);
        return user;
    }
}
