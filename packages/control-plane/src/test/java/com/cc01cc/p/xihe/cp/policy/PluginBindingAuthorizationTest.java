package com.cc01cc.p.xihe.cp.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.Locale;
import java.util.Set;

class PluginBindingAuthorizationTest {
    private static final int ACTION_ATOM_COUNT = 64;
    @Test
    void pluginAtomsJoinTheCatalogWithTheSpecifiedScopes() {
        List<String> atoms = PluginBindingAuthorization.pluginAtoms().stream()
                .map(AtomNames::action).toList();
        assertEquals(4, atoms.size());
        assertEquals(ACTION_ATOM_COUNT, PermissionAtomCatalog.actionAtoms().size());
        assertEquals(ACTION_ATOM_COUNT, ToolFaceRegistry.builtinActionClasses().size());
        for (String atom : atoms) {
            assertTrue(PermissionAtomCatalog.actionAtoms().contains(atom), atom);
            assertTrue(ToolFaceRegistry.builtinActionClasses().stream()
                    .map(AtomNames::action).toList().contains(atom), atom);
            assertTrue(PermissionAtomCatalog.isActionAtom(atom), atom);
            assertEquals(AtomNames.action(AtomNames.bare(atom).toUpperCase(Locale.ROOT)), atom, atom);
            assertTrue(atom.startsWith(AtomNames.ACTION_PREFIX), atom);
        }
        assertEquals(PermissionAtomCatalog.SCOPE_CLASS_INSTANCE,
                PermissionAtomCatalog.scopeClassOf(ToolFaceRegistry.ACTION_PLUGIN_MANAGE));
        assertEquals(PermissionAtomCatalog.SCOPE_CLASS_INSTANCE,
                PermissionAtomCatalog.scopeClassOf(ToolFaceRegistry.ACTION_PLUGIN_DATA));
        assertEquals(PermissionAtomCatalog.SCOPE_CLASS_BOTH,
                PermissionAtomCatalog.scopeClassOf(ToolFaceRegistry.ACTION_PLUGIN_BIND));
        assertEquals(PermissionAtomCatalog.SCOPE_CLASS_BOTH,
                PermissionAtomCatalog.scopeClassOf(ToolFaceRegistry.ACTION_PLUGIN_INVOKE));
        Set<String> forbidden = PermissionAtomCatalog.agentPrincipalForbiddenAtoms();
        assertTrue(forbidden.contains(AtomNames.action(ToolFaceRegistry.ACTION_PLUGIN_MANAGE)));
        assertTrue(forbidden.contains(AtomNames.action(ToolFaceRegistry.ACTION_PLUGIN_BIND)));
        assertTrue(forbidden.contains(AtomNames.action(ToolFaceRegistry.ACTION_PLUGIN_DATA)));
        assertFalse(forbidden.contains(AtomNames.action(ToolFaceRegistry.ACTION_PLUGIN_INVOKE)));
    }
    @Test
    void builtinPluginIsInvokableByDefaultAndThirdPartyNeedsAGrant() {
        assertEquals(List.of(ToolFaceRegistry.ACTION_PLUGIN_INVOKE),
                PluginBindingAuthorization.defaultAtoms(
                        PluginBindingAuthorization.PluginSource.BUILTIN));
        assertTrue(PluginBindingAuthorization.defaultAtoms(
                PluginBindingAuthorization.PluginSource.THIRD_PARTY).isEmpty());
    }
    @Test
    void pluginBindingAuthorizationIsEvaluatedBeforeTheBindingTransaction() {
        List<PluginBindingAuthorization.GrantRow> held = List.of(
                new PluginBindingAuthorization.GrantRow(
                        ToolFaceRegistry.ACTION_PLUGIN_INVOKE, GrantSources.PLUGIN_BINDING, "b-1"));
        int[] committedBindings = {0};
        CpApiException denied = assertThrows(CpApiException.class,
                () -> gateThenBind(held, PluginBindingAuthorization.Op.BIND_TO_WORKSPACE,
                        committedBindings));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatus());
        assertEquals(PluginBindingAuthorization.CODE_PLUGIN_GRANT_DENIED, denied.getCode());
        assertEquals(0, committedBindings[0],
                "the binding must not be written when the gate denies");
        assertFalse(PluginBindingAuthorization.evaluate(held,
                ToolFaceRegistry.ACTION_PLUGIN_BIND).allowed());
    }
    @Test
    void matchedSourceIsAuditedAndRetiredSourcesCannotAuthorize() {
        PluginBindingAuthorization.Decision viaRole = PluginBindingAuthorization.evaluate(
                List.of(new PluginBindingAuthorization.GrantRow(
                        ToolFaceRegistry.ACTION_PLUGIN_INVOKE, GrantSources.ASSIGNED, null)),
                ToolFaceRegistry.ACTION_PLUGIN_INVOKE);
        assertTrue(viaRole.allowed());
        assertEquals(GrantSources.ASSIGNED, viaRole.matchedSource());
        PluginBindingAuthorization.Decision viaBinding = PluginBindingAuthorization.evaluate(
                List.of(new PluginBindingAuthorization.GrantRow(
                        ToolFaceRegistry.ACTION_PLUGIN_INVOKE, GrantSources.PLUGIN_BINDING, "b-9")),
                ToolFaceRegistry.ACTION_PLUGIN_INVOKE);
        assertTrue(viaBinding.allowed());
        assertEquals(GrantSources.PLUGIN_BINDING, viaBinding.matchedSource());
        PluginBindingAuthorization.Decision viaRetired = PluginBindingAuthorization.evaluate(
                List.of(new PluginBindingAuthorization.GrantRow(
                        ToolFaceRegistry.ACTION_PLUGIN_INVOKE, GrantSources.DEFAULT, null)),
                ToolFaceRegistry.ACTION_PLUGIN_INVOKE);
        assertFalse(viaRetired.allowed());
        assertNull(viaRetired.matchedSource());
        assertThrows(IllegalArgumentException.class, () -> PluginBindingAuthorization.evaluate(
                List.of(), "plugin:manage"));
    }
    private static void gateThenBind(List<PluginBindingAuthorization.GrantRow> held,
                                     PluginBindingAuthorization.Op op, int[] committedBindings) {
        PluginBindingAuthorization.require(held, PluginBindingAuthorization.requiredAtom(op));
        committedBindings[0]++;
    }
}
