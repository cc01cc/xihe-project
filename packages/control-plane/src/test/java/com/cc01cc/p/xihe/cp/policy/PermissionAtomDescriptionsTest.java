package com.cc01cc.p.xihe.cp.policy;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-2200 / WUI-020: every permission atom must carry a non-empty bilingual description, and the
 * catalog view must project it next to the already-localized display name.
 */
class PermissionAtomDescriptionsTest {

    private static Set<String> allAtoms() {
        Set<String> atoms = new LinkedHashSet<>(PermissionAtomCatalog.actionAtoms());
        atoms.addAll(PermissionAtomCatalog.capabilityAtoms());
        return atoms;
    }

    @Test
    void everyAtomHasANonEmptyDescriptionInBothLocales() {
        for (String atom : allAtoms()) {
            for (String locale : new String[]{PermissionAtomLabels.DEFAULT_LOCALE,
                    PermissionAtomLabels.EN_LOCALE}) {
                String description = PermissionAtomDescriptions.description(atom, locale);
                assertFalse(description == null || description.isBlank(),
                        "atom " + atom + " has no description for " + locale);
                assertNotEquals(atom, description,
                        "atom " + atom + " must not fall back to its wire name in " + locale);
            }
        }
    }

    @Test
    void descriptionsAreBilingualAndCoverNamedManagementAtoms() {
        for (String atom : allAtoms()) {
            assertNotEquals(
                    PermissionAtomDescriptions.description(atom, PermissionAtomLabels.DEFAULT_LOCALE),
                    PermissionAtomDescriptions.description(atom, PermissionAtomLabels.EN_LOCALE),
                    "atom " + atom + " needs distinct zh-CN and en-US descriptions");
        }
        assertTrue(PermissionAtomDescriptions.description(
                        ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH,
                        PermissionAtomLabels.DEFAULT_LOCALE)
                .contains("发布公告"));
        assertTrue(PermissionAtomDescriptions.description(
                        ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH,
                        PermissionAtomLabels.EN_LOCALE)
                .contains("publishing announcements"));
        assertTrue(PermissionAtomDescriptions.description(
                        ToolFaceRegistry.ACTION_MANAGE_ROLES,
                        PermissionAtomLabels.DEFAULT_LOCALE)
                .contains("创建、修改和绑定授权预设"));
        assertTrue(PermissionAtomDescriptions.description(
                        ToolFaceRegistry.ACTION_MANAGE_ROLES,
                        PermissionAtomLabels.EN_LOCALE)
                .contains("creating, changing and binding authorization presets"));
    }

    @Test
    void catalogViewCarriesNameAndDescription() {
        GrantPresetAdminViews.AtomView view = GrantPresetAdminViews.AtomView.of(
                PermissionAtomCatalog.atom(ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH),
                PermissionAtomLabels.EN_LOCALE);
        assertTrue(view.displayName().toLowerCase().contains("announcement"));
        assertTrue(view.description().contains("announcement"));
    }
}
