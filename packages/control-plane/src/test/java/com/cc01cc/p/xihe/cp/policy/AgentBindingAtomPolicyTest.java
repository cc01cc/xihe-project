package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.repository.GrantPresetAtomRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * task-1659: the agent binding gate is resource-aware. The action-only table lookup is not enough:
 * an agent may hold `credential_use` only for one exact credential, and the workspace cap must
 * compare the whole `(action, resource)` pair.
 */
class AgentBindingAtomPolicyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String READ = AtomNames.action(ToolFaceRegistry.ACTION_READ);
    private static final UUID ROLE = UUID.randomUUID();
    private static final UUID PRINCIPAL = UUID.randomUUID();
    private static final UUID WORKSPACE = UUID.randomUUID();

    private final AgentBindingAtomPolicy policy = new AgentBindingAtomPolicy(
            mock(GrantPresetAtomRepository.class), mock(GrantabilityGuard.class), caps());

    @Test
    void exactCredentialUseIsAgentBindable() {
        String resource = "credential:" + UUID.randomUUID();

        assertDoesNotThrow(() -> policy.assertAgentBindable(
                List.of(row("credential_use", resource))));
        assertEquals(true, policy.canBindToAgentPrincipal(
                List.of(row("action:credential_use", resource))));
    }

    @Test
    void wildcardPartialAndMissingCredentialResourcesAreRefused() {
        for (String resource : List.of("credential:*", "credential:ab*", "*", "")) {
            CpApiException refused = assertThrows(CpApiException.class,
                    () -> policy.assertAgentBindable(List.of(row("credential_use", resource))),
                    "resource must be rejected: '" + resource + "'");
            assertEquals("AGENT_PRINCIPAL_FORBIDDEN_ATOMS", refused.getCode());
        }
    }

    @Test
    void revealAndManageStayForbidden() {
        for (String action : List.of("credential_reveal", "credential_manage")) {
            CpApiException refused = assertThrows(CpApiException.class,
                    () -> policy.assertAgentBindable(List.of(
                            row(action, "credential:" + UUID.randomUUID()))));
            assertEquals("AGENT_PRINCIPAL_FORBIDDEN_ATOMS", refused.getCode());
        }
    }

    @Test
    void capComparesResourcesNotOnlyActionNames() {
        CapResolver resolver = caps();
        AgentBindingAtomPolicy scopedPolicy = new AgentBindingAtomPolicy(
                mock(GrantPresetAtomRepository.class), mock(GrantabilityGuard.class), resolver);
        String source = "fs:" + WORKSPACE + "/src";
        String docs = "fs:" + WORKSPACE + "/docs";
        org.mockito.Mockito.when(resolver.resolveCapFor(PRINCIPAL, WORKSPACE))
                .thenReturn(cap(READ, source));

        assertDoesNotThrow(() -> scopedPolicy.assertWithinCap(PRINCIPAL,
                List.of(row("read", source)), WORKSPACE));
        CpApiException refused = assertThrows(CpApiException.class,
                () -> scopedPolicy.assertWithinCap(PRINCIPAL,
                        List.of(row("read", docs)), WORKSPACE));
        assertEquals("ROLE_BINDING_EXCEEDS_CAP", refused.getCode());
    }

    @Test
    void wildcardCapCoversExactButExactCapDoesNotCoverWildcardOrAnotherId() {
        CapResolver resolver = caps();
        AgentBindingAtomPolicy scopedPolicy = new AgentBindingAtomPolicy(
                mock(GrantPresetAtomRepository.class), mock(GrantabilityGuard.class), resolver);
        String exact = "credential:" + UUID.randomUUID();
        String other = "credential:" + UUID.randomUUID();
        org.mockito.Mockito.when(resolver.resolveCapFor(PRINCIPAL, WORKSPACE))
                .thenReturn(cap("credential_use", exact));

        assertDoesNotThrow(() -> scopedPolicy.assertWithinCap(PRINCIPAL,
                List.of(row("credential_use", exact)), WORKSPACE));
        CpApiException otherId = assertThrows(CpApiException.class,
                () -> scopedPolicy.assertWithinCap(PRINCIPAL,
                        List.of(row("credential_use", other)), WORKSPACE));
        assertEquals("ROLE_BINDING_EXCEEDS_CAP", otherId.getCode());
        CpApiException wildcardRole = assertThrows(CpApiException.class,
                () -> scopedPolicy.assertWithinCap(PRINCIPAL,
                        List.of(row("credential_use", "credential:*")), WORKSPACE));
        assertEquals("ROLE_BINDING_EXCEEDS_CAP", wildcardRole.getCode());

        org.mockito.Mockito.when(resolver.resolveCapFor(PRINCIPAL, WORKSPACE))
                .thenReturn(cap("credential_use", "credential:*"));
        assertDoesNotThrow(() -> scopedPolicy.assertWithinCap(PRINCIPAL,
                List.of(row("credential_use", exact)), WORKSPACE));
    }

    private static CapResolver caps() {
        return mock(CapResolver.class);
    }

    private static GrantPresetAtom row(String action, String resource) {
        return new GrantPresetAtom(ROLE, action, resource);
    }

    private static ArrayNode cap(String action, String resource) {
        ArrayNode cap = MAPPER.createArrayNode();
        ObjectNode atom = cap.addObject();
        atom.put("actionClass", action);
        if (resource != null) {
            atom.put("resource", resource);
        }
        return cap;
    }
}
