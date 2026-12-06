package com.cc01cc.p.xihe.cp.proxy;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D-2004 §2: the three layers resolve by narrowing only. The cases below are the acceptance
 * matrix: precedence, each widening rejection, and the freeze step.
 */
class ProxyPolicyResolverTest {

    private static ProxyLayerPolicy instance(String defaultSelection, boolean allowDirect,
                                             List<String> approvedKeys) {
        return ProxyLayerPolicy.instance(ProxySelection.parse(defaultSelection), allowDirect,
                approvedKeys);
    }

    @Test
    void sessionBeatsWorkspaceBeatsInstanceDefault() {
        ProxyLayerPolicy boundary = instance("proxy:corp-a", true, List.of("corp-a", "corp-b"));
        ProxyLayerPolicy workspace = ProxyLayerPolicy.narrowing(boundary, ProxySelection.parse("proxy:corp-b"));
        ProxyLayerPolicy session = ProxyLayerPolicy.narrowing(boundary, ProxySelection.parse("proxy:corp-a"));

        ProxyPolicyResolver.Resolution resolution =
                ProxyPolicyResolver.resolve(boundary, workspace, session, true);

        assertEquals("proxy:corp-a", resolution.selection().wireValue());
        assertEquals(ProxyPolicyResolver.Source.SESSION, resolution.source());
    }

    @Test
    void workspaceBeatsInstanceWhenSessionIsAbsent() {
        ProxyLayerPolicy boundary = instance("direct", true, List.of("corp-a"));
        ProxyLayerPolicy workspace = ProxyLayerPolicy.narrowing(boundary, ProxySelection.parse("proxy:corp-a"));

        ProxyPolicyResolver.Resolution resolution =
                ProxyPolicyResolver.resolve(boundary, workspace, null, true);

        assertEquals("proxy:corp-a", resolution.selection().wireValue());
        assertEquals(ProxyPolicyResolver.Source.WORKSPACE, resolution.source());
    }

    @Test
    void instanceDefaultAppliesWhenNeitherNarrowLayerHasARow() {
        ProxyLayerPolicy boundary = instance("proxy:corp-a", false, List.of("corp-a"));

        ProxyPolicyResolver.Resolution resolution =
                ProxyPolicyResolver.resolve(boundary, null, null, true);

        assertEquals("proxy:corp-a", resolution.selection().wireValue());
        assertEquals(ProxyPolicyResolver.Source.INSTANCE_DEFAULT, resolution.source());
    }

    @Test
    void directIsRejectedAtConstructionWhenTheInstanceBoundaryDisallowsIt() {
        ProxyLayerPolicy boundary = instance("proxy:corp-a", false, List.of("corp-a"));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> ProxyLayerPolicy.narrowing(boundary, ProxySelection.parse("direct")));

        assertTrue(failure.getMessage().contains("direct"));
    }

    @Test
    void aProxyOutsideTheApprovedSetIsRejected() {
        ProxyLayerPolicy boundary = instance("proxy:corp-a", true, List.of("corp-a"));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> ProxyPolicyResolver.resolve(boundary, null,
                        ProxyLayerPolicy.narrowing(boundary, ProxySelection.parse("proxy:corp-z")), true));

        assertTrue(failure.getMessage().contains("approved"));
    }

    @Test
    void aSessionOverrideCanBeForbiddenByTheHardBoundary() {
        ProxyLayerPolicy boundary = instance("proxy:corp-a", true, List.of("corp-a"));
        ProxyLayerPolicy session = ProxyLayerPolicy.narrowing(boundary, ProxySelection.parse("proxy:corp-a"));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> ProxyPolicyResolver.resolve(boundary, null, session, false));

        assertTrue(failure.getMessage().contains("hard boundary"));
    }

    @Test
    void aBoundaryWithNoProxiesAndNoDirectIsUnusable() {
        assertThrows(IllegalArgumentException.class,
                () -> new ProxyLayerPolicy(false, java.util.Set.of(), null));
    }

    @Test
    void aLayerMayCarryASelectionAndTheResolverChecksItAgainstTheBoundary() {
        ProxyLayerPolicy boundary = instance("proxy:corp-a", true, List.of("corp-a"));
        ProxyLayerPolicy workspace = new ProxyLayerPolicy(true, java.util.Set.of("corp-a"),
                ProxySelection.parse("proxy:corp-b"));

        assertThrows(IllegalArgumentException.class,
                () -> ProxyPolicyResolver.resolve(boundary, workspace, null, true));
    }

    @Test
    void freezeSnapshotsTheResolvedSelection() {
        ProxyLayerPolicy boundary = instance("direct", true, List.of("corp-a"));
        ProxyPolicyResolver.Resolution resolution =
                ProxyPolicyResolver.resolve(boundary, null, null, true);

        assertEquals("direct", ProxyPolicyResolver.freeze(resolution).wireValue());
        assertThrows(IllegalArgumentException.class, () -> ProxyPolicyResolver.freeze(null));
    }
}
