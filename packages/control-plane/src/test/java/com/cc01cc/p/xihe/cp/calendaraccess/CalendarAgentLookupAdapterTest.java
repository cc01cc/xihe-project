package com.cc01cc.p.xihe.cp.calendaraccess;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.entity.UserStatus;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * D-2002: a calendar proposal must use the frozen owner field. The creator is provenance only and
 * an inactive owner must fail closed rather than fall back to the creator.
 */
class CalendarAgentLookupAdapterTest {

    private final AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CalendarAgentLookupAdapter adapter =
            new CalendarAgentLookupAdapter(principals, users);

    @Test
    void createdByIsProvenanceOnlyAndTheFrozenOwnerWins() {
        UUID principalId = UUID.randomUUID();
        UUID creator = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, creator, owner);
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));
        when(users.findById(owner)).thenReturn(Optional.of(user(owner)));

        assertEquals(owner, adapter.find(principalId).orElseThrow().ownerUserId());
    }

    @Test
    void aMissingOrInactiveOwnerIsNullAndNeverTheCreator() {
        UUID principalId = UUID.randomUUID();
        UUID creator = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, creator, null);
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));
        when(users.findById(any())).thenReturn(Optional.empty());

        var ref = adapter.find(principalId).orElseThrow();
        assertEquals(principalId, ref.id());
        assertNull(ref.ownerUserId(), "an ownerless principal must not borrow the creator");

        principal.setAgentOwnerUserId(UUID.randomUUID());
        assertNull(adapter.find(principalId).orElseThrow().ownerUserId(),
                "an owner row that is not ACTIVE must fail closed");
    }

    @Test
    void disabledFlagIsCarriedIndependentlyOfOwnerResolution() {
        UUID principalId = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, UUID.randomUUID(), UUID.randomUUID());
        principal.setDisabledAt(java.time.Instant.now());
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));
        when(users.findById(principal.getAgentOwnerUserId()))
                .thenReturn(Optional.of(user(principal.getAgentOwnerUserId())));

        var ref = adapter.find(principalId).orElseThrow();
        assertTrue(ref.disabled());
        assertEquals(principal.getAgentOwnerUserId(), ref.ownerUserId());
    }

    private static AgentPrincipal principal(UUID id, UUID creator, UUID owner) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(id);
        principal.setCreatedByUserId(creator.toString());
        principal.setAgentOwnerUserId(owner);
        return principal;
    }

    private static User user(UUID id) {
        User user = new User();
        user.setId(id);
        user.setStatus(UserStatus.ACTIVE);
        return user;
    }
}
