package com.cc01cc.p.xihe.cp.policy;

/**
 * PLAN-0651 D51-37 / task-2200: bilingual descriptions for the permission-atom vocabulary.
 *
 * <p>The label table names an atom; this table explains what granting it means. Both strings are
 * resolved server-side from the explicit request locale, so the UI never grows a second atom
 * vocabulary. The description is derived from the label for every catalog atom, which keeps new
 * atoms covered automatically; only the few management atoms whose consequence is not obvious from
 * the label carry a hand-written override.</p>
 */
public final class PermissionAtomDescriptions {

    private PermissionAtomDescriptions() {
    }

    /** Description for {@code atom}; unknown atoms get a stable non-empty fallback. */
    public static String description(String atom, String locale) {
        String resolved = PermissionAtomLabels.normalize(locale);
        String key = canonical(atom);
        String override = override(key, resolved);
        if (override != null) {
            return override;
        }
        String label = PermissionAtomLabels.label(key, resolved);
        if (label.equals(key)) {
            return PermissionAtomLabels.EN_LOCALE.equals(resolved)
                    ? "Permission atom " + key
                    : "权限原子 " + key;
        }
        if (PermissionAtomCatalog.isCapabilityAtom(key)) {
            return PermissionAtomLabels.EN_LOCALE.equals(resolved)
                    ? "Grants the \"" + label + "\" instance capability."
                    : "授予「" + label + "」实例能力。";
        }
        return PermissionAtomLabels.EN_LOCALE.equals(resolved)
                ? "Grants the \"" + label + "\" action."
                : "授予「" + label + "」动作的权限。";
    }

    private static String override(String atom, String locale) {
        if (AtomNames.action(ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH).equals(atom)) {
            return PermissionAtomLabels.EN_LOCALE.equals(locale)
                    ? "Allows publishing announcements to the instance."
                    : "允许向实例发布公告。";
        }
        if (AtomNames.action(ToolFaceRegistry.ACTION_MANAGE_ROLES).equals(atom)) {
            return PermissionAtomLabels.EN_LOCALE.equals(locale)
                    ? "Allows creating, changing and binding authorization presets."
                    : "允许创建、修改和绑定授权预设。";
        }
        if (PermissionAtomCatalog.CAP_INSTANCE_ADMIN.equals(atom)) {
            return PermissionAtomLabels.EN_LOCALE.equals(locale)
                    ? "Administers instance-wide resources and every workspace."
                    : "管理实例级资源与全部工作区。";
        }
        if (PermissionAtomCatalog.CAP_INSTANCE_SUPER.equals(atom)) {
            return PermissionAtomLabels.EN_LOCALE.equals(locale)
                    ? "Holds the highest instance authority, including instance administration."
                    : "持有实例最高权限，包含实例管理员能力。";
        }
        return null;
    }

    private static String canonical(String atom) {
        if (atom == null || AtomNames.isPrefixed(atom)) {
            return atom;
        }
        return PermissionAtomCatalog.isCapabilityAtom(atom)
                ? AtomNames.capability(atom)
                : AtomNames.action(atom);
    }
}
