package com.cc01cc.p.xihe.cp.policy;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-0667 T0.4/T1.6: the agent-principal forbidden atom set is a <b>pinned contract</b>.
 *
 * <p>Why the expectation is <b>derived</b> instead of a hard-coded list: two plans are developing
 * this vocabulary in parallel (PLAN-0651 T2.1 grows the atom count 19&rarr;27 and the forbidden set
 * 13&rarr;21). A literal list would make whichever lane merges second fail for no product reason.
 * The rule is therefore restated from the atom metadata — something the implementation and the test
 * read through different doors:</p>
 * <ul>
 *   <li>every atom whose {@code scope_class} is {@code instance}, except {@code credential_use}
 *       (task-1659: an agent may hold that one exact credential resource);</li>
 *   <li>every capability atom (an agent is a grantee, never an administrator);</li>
 *   <li>the two workspace-administration atoms an agent may be managed <em>by</em>, never
 *       <em>with</em>.</li>
 * </ul>
 *
 * <p>Equality (not "contains") keeps both directions honest: dropping one forbidden atom, or
 * forgetting a newly invented instance-only/capability atom, turns red with a printed diff. The
 * three structural atoms are asserted separately so no refactor can quietly remove them.</p>
 */
class PermissionAtomCatalogAgentPrincipalForbiddenAtomsTest {

    /** Structural atoms: forgetting one of these is a security regression, not a vocabulary change. */
    private static final Set<String> STRUCTURAL = new TreeSet<>(Set.of(
            "action:MANAGE_AGENT_PRINCIPALS",
            "action:MANAGE_WORKSPACE_AGENTS",
            "action:MANAGE_WORKSPACE_MEMBERS"));

    @Test
    void forbiddenSetMatchesTheDerivedDefinition() {
        Set<String> derived = derivedForbiddenSet();
        Set<String> actual = new TreeSet<>(PermissionAtomCatalog.agentPrincipalForbiddenAtoms());

        Set<String> missing = new TreeSet<>(derived);
        missing.removeAll(actual);
        Set<String> unexpected = new TreeSet<>(actual);
        unexpected.removeAll(derived);

        assertEquals(derived, actual,
                "agent principal forbidden atoms drifted from their derivation "
                        + "(instance-only atoms + capability atoms + workspace-administration atoms). "
                        + "removed(derived has, code lost)=" + missing
                        + " added(code has, derivation lacks)=" + unexpected);
    }

    @Test
    void structuralAtomsAreAlwaysForbidden() {
        Set<String> forbidden = PermissionAtomCatalog.agentPrincipalForbiddenAtoms();
        assertTrue(forbidden.containsAll(STRUCTURAL),
                "these atoms must stay forbidden regardless of any vocabulary refactor: "
                        + STRUCTURAL + " missing=" + missingFrom(forbidden, STRUCTURAL));
    }

    @Test
    void everyCapabilityAndInstanceOnlyAtomIsForbidden() {
        Set<String> forbidden = PermissionAtomCatalog.agentPrincipalForbiddenAtoms();
        for (String capability : PermissionAtomCatalog.capabilityAtoms()) {
            assertTrue(forbidden.contains(capability),
                    "a capability atom must never be grantable to an agent principal: " + capability);
        }
        for (String instanceOnly : PermissionAtomCatalog.instanceOnlyAtoms()) {
            if (AtomNames.action(ToolFaceRegistry.ACTION_CREDENTIAL_USE).equals(instanceOnly)) {
                assertTrue(!forbidden.contains(instanceOnly),
                        "credential_use is the one instance-only atom an agent may hold, "
                                + "but only with an exact credential resource");
                continue;
            }
            assertTrue(forbidden.contains(instanceOnly),
                    "an instance-only atom must never be grantable to an agent principal: " + instanceOnly);
        }
    }

    /**
     * task-1659: the capability is deliberately narrowed, not removed. An agent may hold
     * {@code credential_use}; it must still be refused {@code credential_reveal} and
     * {@code credential_manage}, and the wildcard confinement is enforced by
     * {@link CredentialUseCap}.
     */
    @Test
    void credentialUseIsBindableButRevealAndManageStayForbidden() {
        String use = AtomNames.action(ToolFaceRegistry.ACTION_CREDENTIAL_USE);
        assertTrue(PermissionAtomCatalog.instanceOnlyAtoms().contains(use),
                "credential_use keeps its instance-only bind scope");
        assertTrue(!PermissionAtomCatalog.agentPrincipalForbiddenAtoms().contains(use),
                "task-1659 removes credential_use from the blanket agent ban");
        assertTrue(PermissionAtomCatalog.canBindToAgentPrincipal(
                        java.util.List.of(ToolFaceRegistry.ACTION_CREDENTIAL_USE)),
                "a role carrying credential_use is bindable; the exact-resource rule is separate");

        for (String forbiddenAtom : java.util.List.of(
                ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL,
                ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE)) {
            assertTrue(PermissionAtomCatalog.agentPrincipalForbiddenAtoms()
                            .contains(AtomNames.action(forbiddenAtom)),
                    forbiddenAtom + " must stay forbidden to agent principals");
            assertTrue(!PermissionAtomCatalog.canBindToAgentPrincipal(java.util.List.of(forbiddenAtom)),
                    "a role carrying " + forbiddenAtom + " must not be bindable to an agent");
        }
    }

    @Test
    void canBindToAgentPrincipalUsesThePinnedSet() {
        assertTrue(PermissionAtomCatalog.canBindToAgentPrincipal(Set.of("read", "write", "exec")));
        assertTrue(PermissionAtomCatalog.canBindToAgentPrincipal(new LinkedHashSet<>()));
        assertTrue(!PermissionAtomCatalog.canBindToAgentPrincipal(Set.of("read", "MANAGE_ROLES")));
        assertTrue(!PermissionAtomCatalog.canBindToAgentPrincipal(Set.of("cap:workspace:admin")));
        assertEquals("MANAGE_WORKSPACE_AGENTS",
                PermissionAtomCatalog.firstForbiddenAgentPrincipalAtom(
                        new LinkedHashSet<>(java.util.List.of("read", "MANAGE_WORKSPACE_AGENTS", "MANAGE_ROLES"))));
    }

    /**
     * task-835 (Lead ruling): the bare capability spelling must resolve to the same atom as the
     * canonical one, and both must be agent-forbidden. Without the resolution the forbidden lookup
     * answers "bindable" for {@code workspace:admin} — a silent widening, not a 400.
     */
    @Test
    void bareAndCanonicalCapabilityNamesResolveToTheSameForbiddenAtom() {
        for (String bare : java.util.List.of("instance:super", "instance:admin", "workspace:admin")) {
            String canonical = "cap:" + bare;
            PermissionAtomCatalog.Atom byBare = PermissionAtomCatalog.atom(bare);
            PermissionAtomCatalog.Atom byCanonical = PermissionAtomCatalog.atom(canonical);
            assertEquals(byBare, byCanonical, bare + " and " + canonical + " are one atom");
            assertTrue(byCanonical.capability(), canonical + " stays a capability atom");
            assertEquals(canonical, byCanonical.name(), "the atom name is the canonical spelling");
            assertTrue(PermissionAtomCatalog.agentPrincipalForbiddenAtoms().contains(canonical),
                    canonical + " must be agent-forbidden");
            assertTrue(!PermissionAtomCatalog.canBindToAgentPrincipal(Set.of(bare)),
                    "a role holding the bare " + bare + " must not bind to an agent principal");
            assertTrue(!PermissionAtomCatalog.canBindToAgentPrincipal(Set.of(canonical)),
                    "a role holding the canonical " + canonical + " must not bind to an agent principal");
        }
    }

    /**
     * The rule re-derived from the per-atom metadata flag only (never from
     * {@code agentPrincipalForbiddenAtoms()}), so a change in the aggregate method is visible instead
     * of being compared with itself. Adding/removing an atom from the forbidden set is therefore a
     * one-line metadata edit whose effect this test sees automatically (Lead ruling 2026-11-05:
     * derive by flag, not by a hand-written predicate — the predicate is what went stale when the
     * set was narrowed 21&rarr;16).
     */
    private static Set<String> derivedForbiddenSet() {
        Set<String> derived = new TreeSet<>();
        for (String name : PermissionAtomCatalog.allAtomNames()) {
            if (PermissionAtomCatalog.atom(name).agentPrincipalForbidden()) {
                derived.add(name);
            }
        }
        return derived;
    }

    private static Set<String> missingFrom(Set<String> actual, Set<String> expected) {
        Set<String> missing = new TreeSet<>(expected);
        missing.removeAll(actual);
        return missing;
    }
}
