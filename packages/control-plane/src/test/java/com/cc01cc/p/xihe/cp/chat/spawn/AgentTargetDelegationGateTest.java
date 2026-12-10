package com.cc01cc.p.xihe.cp.chat.spawn;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1889: the target-side gate is independent of the caller's CLONE/spawn grant. It answers only
 * "does this Agent accept being named as a spawn target", and a refusal must be distinguishable from
 * a caller-grant refusal by code and durable audit detail.
 */
class AgentTargetDelegationGateTest {

    private static final String USER = "user-1";
    private static final String WS = "66666666-6666-6666-6666-666666666666";
    private static final String SESSION = "55555555-5555-5555-5555-555555555555";
    private static final String RUN = "11111111-1111-1111-1111-111111111111";
    private static final String TOOL_CALL = "33333333-3333-3333-3333-333333333333";
    private static final String CALLER = "77777777-7777-7777-7777-777777777777";

    private AgentPrincipalRepository principals;
    private AuditLogger audit;
    private AgentTargetDelegationGate gate;

    @BeforeEach
    void setUp() {
        principals = mock(AgentPrincipalRepository.class);
        audit = mock(AuditLogger.class);
        gate = new AgentTargetDelegationGate(principals, audit, new ObjectMapper());
    }

    @Test
    void acceptedTargetIsAllowedWithoutAudit() {
        AgentPrincipal target = target(true);

        gate.requireTargetAccepts(target.getId().toString(), USER, WS, SESSION, RUN, TOOL_CALL, CALLER);

        verify(audit, never()).recordDurableChange(any(), any(), any(), any(), any(), any());
    }

    @Test
    void refusedTargetWritesOneDurableRowAndThrowsTargetRefused() {
        AgentPrincipal target = target(false);

        AgentTargetRefusedException thrown = assertThrows(AgentTargetRefusedException.class,
                () -> gate.requireTargetAccepts(target.getId().toString(), USER, WS, SESSION, RUN,
                        TOOL_CALL, CALLER));

        assertEquals(AgentTargetDelegationGate.TARGET_REFUSED, thrown.getCode());
        verify(audit).recordDurableChange(eq(USER), eq(WS), eq("agent_spawn_refused"),
                eq("chat_session"), eq(SESSION), contains("\"reason\":\"target_refused\""));
    }

    @Test
    void inTransactionVariantCarriesDetailWithoutWritingInsideTheTransaction() {
        AgentPrincipal target = target(false);

        AgentTargetRefusedException thrown = assertThrows(AgentTargetRefusedException.class,
                () -> gate.requireTargetAcceptsWithoutAudit(target.getId().toString(), USER, WS,
                        SESSION, RUN, TOOL_CALL, CALLER));

        assertEquals(AgentTargetDelegationGate.TARGET_REFUSED, thrown.getCode());
        assertNotNull(thrown.auditDetail());
        assertTrue(thrown.auditDetail().contains("\"errorCode\":\"TARGET_REFUSED\""));
        assertTrue(thrown.auditDetail().contains("\"targetPrincipalId\":\"" + target.getId() + "\""));
        verify(audit, never()).recordDurableChange(any(), any(), any(), any(), any(), any());
    }

    @Test
    void missingTargetIsAPrincipalLookupMiss() {
        when(principals.findById(any())).thenReturn(Optional.empty());

        CpApiException thrown = assertThrows(CpApiException.class, () -> gate.requireTargetAccepts(
                "99999999-9999-4999-8999-999999999999", USER, WS, SESSION, RUN, TOOL_CALL, CALLER));

        assertEquals("AGENT_PRINCIPAL_NOT_FOUND", thrown.getCode());
    }

    private AgentPrincipal target(boolean accepts) {
        AgentPrincipal target = new AgentPrincipal();
        target.setId(UUID.randomUUID());
        target.setName("target");
        target.setAcceptsDelegation(accepts);
        when(principals.findById(target.getId())).thenReturn(Optional.of(target));
        return target;
    }

}
